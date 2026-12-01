package dev.harnessj.common.prompts;

/**
 * 死循环防呆提醒（ReminderInjector 注入给模型的警告）。
 */
public final class ReminderPrompts {

    /**
     * 注入模板：%d = 连续失败次数。
     */
    public static final String DOOM_LOOP_REMINDER =
            "[SYSTEM REMINDER] 你已连续 %d 次以相同参数调用同一工具且都失败。立即停止无效重试："
                    + "1) 跳出局部思维、停止猜测参数；2) 彻底改变策略；"
                    + "3) 若确实无法解决，结束任务并向用户说明需要何种人工帮助。";

    private ReminderPrompts() {
    }
}
