package dev.harnessj.tool.builtin;

import dev.harnessj.common.RepoPaths;
import dev.harnessj.common.ToolDefaults;
import dev.harnessj.common.prompts.ToolPrompts;
import dev.harnessj.schema.ToolDefinition;
import dev.harnessj.tool.BaseTool;
import dev.harnessj.tool.ToolOutput;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * bash 工具：模型最强的四肢。[JC F-06][详细设计 §5.3]
 *
 * <p>四底线：超时(默认 120s)、工作目录绑定、错误原样回传（探索性失败是宝贵信号）、输出尾保留。
 * stdin=ignore 防常驻服务卡死；进程终止用 ProcessHandle.descendants 递归杀（macOS 无 setsid）。
 * 危险命令防护不在这里——交 permission 层（无黑名单）。[OC shell.ts]
 */
public final class BashTool implements BaseTool {

    private static final long DEFAULT_TIMEOUT_MS = ToolDefaults.DEF_BASH_TIMEOUT_MS;
    private static final int MAX_CAPTURE_BYTES = ToolDefaults.DEF_BASH_MAX_CAPTURE_BYTES;
    private static final Pattern NETWORK = Pattern.compile("\\b(curl|wget|nc|ncat|ssh|scp|git\\s+(clone|fetch|pull|ls-remote))\\b");
    /** `sudo find /tmp .` 这类前缀词：不是命令本身，跳过它再看下一个 token。 */
    private static final String[] CMD_PREFIXES = {"sudo", "env", "time", "nohup", "command", "do", "then", "!"};

    /**
     * 整树扫描判定：处于命令位（行首或 ; & | 之后）的 find/fd，或带 -r|-R|--recursive 的 grep/ls。
     * 命中即把默认超时从 120s 钳到 20s 并在文案里指路 glob/grep——撞满两分钟才拿到一句"超时"
     * 是最烧轮次的失败。按"命令位 + token 全等"匹配，避免误伤 `echo find the bug`、`git grep foo`。
     */
    public static boolean wholeTreeScan(String command) {
        if (command == null || command.isBlank()) return false;
        for (String seg : command.split("[;&|\n]+")) {
            String[] tok = seg.trim().split("\s+");
            int i = 0;
            while (i < tok.length && (tok[i].isEmpty() || isPrefix(tok[i]))) i++;
            if (i >= tok.length) continue;
            String head = tok[i].replaceAll("^['\"]|['\"]$", "");
            if (head.equals("find") || head.equals("fd")) return true;
            if ((head.equals("grep") || head.equals("ls")) && recursiveAfter(tok, i + 1)) return true;
        }
        return false;
    }

    private static boolean isPrefix(String tok) {
        for (String p : CMD_PREFIXES) {
            if (tok.equals(p)) return true;
        }
        return false;
    }

    /** 只看紧跟命令的那串 flag（遇到非 - 开头的 token 就停），杜绝 "grep foo -r" 之外的误判。 */
    private static boolean recursiveAfter(String[] tok, int from) {
        for (int i = from; i < tok.length; i++) {
            String t = tok[i];
            if (!t.startsWith("-")) return false;
            if (t.equals("--recursive") || t.equals("-r") || t.equals("-R")) return true;
            for (int c = 1; c < t.length() && t.charAt(c) != '='; c++) {
                if (t.charAt(c) == 'r' || t.charAt(c) == 'R') return true;
            }
        }
        return false;
    }

    /**
     * 失败信号：命令不存在、DNS 不通、连接被拒/超时。只在短输出里判定，避免把正常内容里的同名词误判成错误。
     */
    private static String[] silentFailure(String out) {
        if (out.length() > ToolDefaults.DEF_BASH_SILENT_FAIL_MAX_CHARS) return null;
        String t = out.toLowerCase();
        if (t.contains("command not found"))
            return new String[]{"ERR_CMD_NOT_FOUND", ToolPrompts.BASH_ERR_CMD_NOT_FOUND_DESC};
        if (t.contains("could not resolve host") || t.contains("couldn't resolve host"))
            return new String[]{"ERR_NET_UNREACHABLE", ToolPrompts.BASH_ERR_DNS_DESC};
        if (t.contains("connection refused")) return new String[]{"ERR_NET_UNREACHABLE", ToolPrompts.BASH_ERR_REFUSED_DESC};
        if (t.contains("operation timed out") || t.contains("connection timed out"))
            return new String[]{"ERR_NET_UNREACHABLE", ToolPrompts.BASH_ERR_CONN_TIMEOUT_DESC};
        if (t.contains("ssl connect error") || t.contains("curl: (35)"))
            return new String[]{"ERR_NET_UNREACHABLE", ToolPrompts.BASH_ERR_TLS_DESC};
        return null;
    }

    private static void killTree(Process p) {
        p.descendants().forEach(ph -> ph.destroyForcibly());
        p.destroyForcibly();
    }

    @Override
    public String name() {
        return "bash";
    }

    @Override
    public String permissionKey() {
        return "bash";
    }

    @Override
    public boolean readOnly() {
        return false;
    }

    @Override
    public ToolDefinition definition() {
        return new ToolDefinition(name(), ToolPrompts.BASH_DESCRIPTION, ToolPrompts.BASH_SCHEMA);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        String command = ctx.str("command", null);
        if (command == null || command.isBlank()) return ToolOutput.error(ToolPrompts.BASH_MISSING_COMMAND);
        ctx.ctx().checkCancelled();
        boolean scan = wholeTreeScan(command);
        long fallback = scan ? ToolDefaults.DEF_BASH_SCAN_TIMEOUT_MS : DEFAULT_TIMEOUT_MS;
        long timeout = ctx.integer("timeout", 0) > 0 ? ctx.integer("timeout", 0) * 1000L : fallback;

        // pipefail：管道任一段失败即非零（curl 失败被 sed/head 的 0 掩盖是真实踩过的坑）
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", ToolDefaults.DEF_BASH_PIPEFAIL_PREFIX + command);
        pb.directory(ctx.workDir().toFile());
        pb.redirectErrorStream(true); // 合并 stdout+stderr [JC]
        pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File(RepoPaths.nullDevice()))); // stdin 忽略 [OC shell.ts:303]

        Process p = pb.start();
        // 滚动缓冲保留尾部行，超限从头部丢弃；reader 独立虚拟线程，主轮询负责超时与取消。[OC shell.ts:439-450]
        Deque<String> tail = new ArrayDeque<>();
        int[] bytes = {0};
        Thread reader = Thread.ofVirtual().name("h-bash-" + p.pid()).start(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    synchronized (tail) {
                        tail.addLast(line);
                        bytes[0] += line.length() + 1;
                        while (bytes[0] > MAX_CAPTURE_BYTES && tail.size() > 1)
                            bytes[0] -= tail.removeFirst().length() + 1;
                    }
                }
            } catch (IOException ignore) {
                /* 进程被杀时流关闭属预期 */
            }
        });
        boolean finished = false;
        long deadline = System.currentTimeMillis() + timeout;
        while (System.currentTimeMillis() < deadline) {
            if (ctx.ctx().isCancelled()) {           // 停止按钮要能杀掉正在跑的命令
                killTree(p);
                reader.join(ToolDefaults.DEF_BASH_READER_JOIN_MS);
                return ToolOutput.error(ToolPrompts.BASH_ABORTED).withMeta("skipTruncate", true);
            }
            if (p.waitFor(ToolDefaults.DEF_BASH_POLL_MS, TimeUnit.MILLISECONDS)) {
                finished = true;
                break;
            }
        }
        reader.join(ToolDefaults.DEF_BASH_READER_JOIN_MS);
        if (!finished) {
            killTree(p);
            String out;
            synchronized (tail) {
                out = String.join("\n", tail);
            }
            String clamp = scan && ctx.integer("timeout", 0) <= 0
                    ? String.format(ToolPrompts.BASH_SCAN_CLAMPED, timeout / 1000, DEFAULT_TIMEOUT_MS / 1000) : "";
            return ToolOutput.ok(String.format(ToolPrompts.BASH_TIMEOUT_TMPL, timeout / 1000, out) + clamp)
                    .withMeta("tail", true).withMeta("skipTruncate", true).withMeta("scanClamped", scan);
        }
        int code = p.exitValue();
        String out;
        synchronized (tail) {
            out = String.join("\n", tail);
        }
        boolean netCmd = NETWORK.matcher(command).find();
        // 先看退出码：`false | true` 这类空输出的失败命令，绝不能因为"输出为空"被判成功。
        if (code != 0) {
            String body = out.isBlank() && netCmd ? ToolPrompts.BASH_NET_EMPTY_OUTPUT_HINT : out;
            return ToolOutput.error(ToolPrompts.BASH_EXIT_PREFIX + code + "\n" + body)
                    .withMeta("tail", true).withMeta("skipTruncate", true).withMeta("exit", code);
        }
        if (out.isBlank()) {
            // curl -sL 失败也可能返回 0（被 `;`/管道掩盖）：网络类命令空输出按错误回传，
            // 否则模型会一轮轮换域名试探（真实会话里为此烧掉 4 轮）。
            if (netCmd) {
                return ToolOutput.error(ToolPrompts.BASH_NET_ZERO_EXIT_HINT)
                        .withMeta("tail", true).withMeta("skipTruncate", true).withMeta("exit", code);
            }
            return ToolOutput.ok(ToolPrompts.BASH_OK_NO_OUTPUT).withMeta("exit", code);
        }
        String[] hidden = silentFailure(out);
        if (hidden != null) {
            return ToolOutput.error(String.format(ToolPrompts.BASH_HIDDEN_FAILURE_TMPL, hidden[1], hidden[0], out))
                    .withMeta("tail", true).withMeta("skipTruncate", true).withMeta("exit", code);
        }
        return ToolOutput.ok(out).withMeta("tail", true).withMeta("skipTruncate", true).withMeta("exit", code);
    }
}
