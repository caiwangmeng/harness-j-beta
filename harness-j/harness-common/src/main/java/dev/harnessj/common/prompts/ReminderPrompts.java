package dev.harnessj.common.prompts;

/**
 * 死循环防呆提醒（ReminderInjector 注入给模型的警告）。
 */
public final class ReminderPrompts {

    /**
     * 注入模板：%d = 连续失败次数。
     *
     * <p>去掉了旧前缀（大写 SYSTEM + REMINDER 组成的方括号标签，撞模型对 system prompt 的先验，
     * 是"被泛化成系统要求停止"的直接诱因），改用 {@link RecoveryPrompts#NS} 命名空间；
     * 这里刻意不复写旧字面量——注释被工具读入后会成为历史里的同类字符串，本身就是回声源。
     * 同时把"以相同参数"改成
     * "针对同一目标"——实测指纹是「工具名+动词+host」<b>粗归一</b>的（119 组里 10 组把不同参数
     * 并成同指纹），原措辞会被模型按字面反驳成"我参数明明不一样"，反而降低遵从度。
     */
    public static final String DOOM_LOOP_REMINDER =
            RecoveryPrompts.label("防死循环提醒")
                    + "你已连续 %d 次针对同一目标调用同一工具且都失败。"
                    + "立即停止无效重试："
                    + "1) 跳出局部思维、停止猜测参数；2) 彻底改变策略；"
                    + "3) 若确实无法解决，结束任务并向用户说明需要何种人工帮助。";

    private ReminderPrompts() {
    }
}
