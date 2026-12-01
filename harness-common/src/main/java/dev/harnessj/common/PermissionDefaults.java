package dev.harnessj.common;

/**
 * 权限层默认值：子智能体默认 DENY 集等。
 */
public final class PermissionDefaults {

    /** 通用通配 pattern。 */
    public static final String DEF_WILDCARD = "*";
    /** 子智能体默认 DENY 工具集（防递归 + 只读沙箱）。[OC subagent-permissions.ts:14-27] */
    public static final String[] DEF_SUBAGENT_DENY_TOOLS =
            {ToolNames.TASK, ToolNames.TODOWRITE, ToolNames.WRITE_FILE, ToolNames.EDIT_FILE};
    /** 非 bash 工具 always 授权时的 pattern 粒度。 */
    public static final String DEF_ALWAYS_PATTERN = "*";
    /** 命令 arity 未命中记忆表时的默认前缀词数。 */
    public static final int DEF_ARITY_DEFAULT = 1;

    private PermissionDefaults() {
    }
}
