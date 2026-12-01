package dev.harnessj.permission;

import java.util.ArrayList;
import java.util.List;

/**
 * shell 命令拆分：按 | ; && || 换行拆成独立命令段（引号感知）。[OC shell.ts:123-125 tree-sitter 简化版]
 * v1 用 shlex 状态机近似，tree-sitter-bash AST 为演进项。
 */
public final class ShellParser {

    private ShellParser() {
    }

    public static List<String> split(String command) {
        List<String> out = new ArrayList<>();
        if (command == null) return out;
        StringBuilder cur = new StringBuilder();
        char q = 0;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (q != 0) {
                cur.append(c);
                if (c == q) q = 0;
                continue;
            }
            if (c == '\'' || c == '"') {
                q = c;
                cur.append(c);
            } else if (c == '\\' && i + 1 < command.length()) {
                cur.append(c).append(command.charAt(++i));
            } else if (c == '|') {
                flush(out, cur);
                if (i + 1 < command.length() && command.charAt(i + 1) == '|') i++; // ||
            } else if (c == '&') {
                if (i + 1 < command.length() && command.charAt(i + 1) == '&') {
                    flush(out, cur);
                    i++; // &&
                } else {
                    cur.append(c); // 后台 & 保留原样
                }
            } else if (c == ';' || c == '\n') {
                flush(out, cur);
            } else {
                cur.append(c);
            }
        }
        flush(out, cur);
        return out;
    }

    private static void flush(List<String> out, StringBuilder cur) {
        String s = cur.toString().trim();
        if (!s.isEmpty()) out.add(s);
        cur.setLength(0);
    }
}
