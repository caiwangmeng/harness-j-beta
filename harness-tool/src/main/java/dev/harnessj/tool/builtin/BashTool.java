package dev.harnessj.tool.builtin;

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

    private static final long DEFAULT_TIMEOUT_MS = 120_000L;
    private static final int MAX_CAPTURE_BYTES = 1_000_000; // ~1MB，尾保留
    private static final Pattern NETWORK = Pattern.compile("\\b(curl|wget|nc|ncat|ssh|scp|git\\s+(clone|fetch|pull|ls-remote))\\b");

    /**
     * 失败信号：命令不存在、DNS 不通、连接被拒/超时。只在短输出里判定，避免把正常内容里的同名词误判成错误。
     */
    private static String[] silentFailure(String out) {
        if (out.length() > 4000) return null;
        String t = out.toLowerCase();
        if (t.contains("command not found"))
            return new String[]{"ERR_CMD_NOT_FOUND", "命令不存在（本机没有该可执行文件）"};
        if (t.contains("could not resolve host") || t.contains("couldn't resolve host"))
            return new String[]{"ERR_NET_UNREACHABLE", "DNS 解析失败，域名不可达"};
        if (t.contains("connection refused")) return new String[]{"ERR_NET_UNREACHABLE", "连接被拒"};
        if (t.contains("operation timed out") || t.contains("connection timed out"))
            return new String[]{"ERR_NET_UNREACHABLE", "连接超时"};
        if (t.contains("ssl connect error") || t.contains("curl: (35)"))
            return new String[]{"ERR_NET_UNREACHABLE", "TLS 握手失败"};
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
        String schema = """
                {"type":"object","properties":{
                  "command":{"type":"string","description":"要在 bash 中执行的命令，支持 && 链式与管道。常驻服务请用 nohup ... & 转后台。"},
                  "timeout":{"type":"integer","description":"可选超时秒数，默认 120"}},
                 "required":["command"]}""";
        return new ToolDefinition("bash",
                "在绑定工作区目录下执行 shell 命令并返回合并的 stdout/stderr。命令失败会把错误原样返回以便你排障。"
                        + " 输出过长会保留尾部（错误多在结尾）并落盘给路径。", schema);
    }

    @Override
    public ToolOutput execute(Context ctx) throws Exception {
        String command = ctx.str("command", null);
        if (command == null || command.isBlank()) return ToolOutput.error("缺少 command 参数");
        ctx.ctx().checkCancelled();
        long timeout = ctx.integer("timeout", 0) > 0 ? ctx.integer("timeout", 0) * 1000L : DEFAULT_TIMEOUT_MS;

        // pipefail：管道任一段失败即非零（curl 失败被 sed/head 的 0 掩盖是真实踩过的坑）
        ProcessBuilder pb = new ProcessBuilder("bash", "-c", "set -o pipefail; " + command);
        pb.directory(ctx.workDir().toFile());
        pb.redirectErrorStream(true); // 合并 stdout+stderr [JC]
        pb.redirectInput(ProcessBuilder.Redirect.from(new java.io.File("/dev/null"))); // stdin 忽略 [OC shell.ts:303]

        Process p = pb.start();
        // 滚动缓冲保留尾部行，超限从头部丢弃；reader 独立虚拟线程，主轮询负责超时与取消。[OC shell.ts:439-450]
        Deque<String> tail = new ArrayDeque<>();
        int[] bytes = {0};
        Thread reader = Thread.ofVirtual().start(() -> {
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
                reader.join(2000);
                return ToolOutput.error("命令因任务取消被终止 (ERR_ABORTED)").withMeta("skipTruncate", true);
            }
            if (p.waitFor(300, TimeUnit.MILLISECONDS)) {
                finished = true;
                break;
            }
        }
        reader.join(2000);
        if (!finished) {
            killTree(p);
            String out;
            synchronized (tail) {
                out = String.join("\n", tail);
            }
            return ToolOutput.ok("命令超时(>" + timeout / 1000 + "s)，已终止。已捕获输出(尾部)：\n" + out
                    + "\n\n[提示] 若是常驻服务请转后台：nohup <cmd> > /tmp/x.log 2>&1 &").withMeta("tail", true).withMeta("skipTruncate", true);
        }
        int code = p.exitValue();
        String out;
        synchronized (tail) {
            out = String.join("\n", tail);
        }
        boolean netCmd = NETWORK.matcher(command).find();
        // 先看退出码：`false | true` 这类空输出的失败命令，绝不能因为"输出为空"被判成功。
        if (code != 0) {
            String body = out.isBlank() && netCmd
                    ? "（无输出）网络请求失败：多为 DNS 不通 / 连接被重置 / 超时。curl -s 会把错误吞掉，"
                    + "请改用 web_fetch（走 JVM 系统代理，实测可达），或显式加 -x \"$https_proxy\" 与 -w '%{http_code}'。"
                    : out;
            return ToolOutput.error("执行报错 (ERR_BASH_EXIT): exit=" + code + "\n" + body)
                    .withMeta("tail", true).withMeta("skipTruncate", true).withMeta("exit", code);
        }
        if (out.isBlank()) {
            // curl -sL 失败也可能返回 0（被 `;`/管道掩盖）：网络类命令空输出按错误回传，
            // 否则模型会一轮轮换域名试探（真实会话里为此烧掉 4 轮）。
            if (netCmd) {
                return ToolOutput.error("命令退出码为 0 但没有任何输出，且这是网络请求 (ERR_NET_EMPTY)："
                                + "\n  curl -sL 会静默吞掉失败（DNS 不通、被重置、超时都可能返回 0）。"
                                + "\n  请改用 web_fetch，或加 `-w '%{http_code}'` 显式取状态码再判断。")
                        .withMeta("tail", true).withMeta("skipTruncate", true).withMeta("exit", code);
            }
            return ToolOutput.ok("命令执行成功，无终端输出").withMeta("exit", code);
        }
        String[] hidden = silentFailure(out);
        if (hidden != null) {
            return ToolOutput.error("命令退出码为 0，但输出里有明确失败信号：" + hidden[1]
                            + " (" + hidden[0] + ")。若你写了 `cmd1; echo exit=$?`，shell 只会把最后一条命令的"
                            + "状态当整体退出码，harness 因此看不到失败——请去掉这类包装。\n" + out)
                    .withMeta("tail", true).withMeta("skipTruncate", true).withMeta("exit", code);
        }
        return ToolOutput.ok(out).withMeta("tail", true).withMeta("skipTruncate", true).withMeta("exit", code);
    }
}
