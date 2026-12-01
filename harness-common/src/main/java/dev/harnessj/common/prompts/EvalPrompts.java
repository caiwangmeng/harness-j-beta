package dev.harnessj.common.prompts;

/**
 * 内置评测用例发给引擎（LLM）的任务提示词。
 */
public final class EvalPrompts {

    public static final String TASK_EDIT_VERSION = "把 config.txt 中的 1.0.0 改成 2.0.0";
    public static final String TASK_WRITE_NOTES = "创建 NOTES.md 内容包含 TODO";

    private EvalPrompts() {
    }
}
