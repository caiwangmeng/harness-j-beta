package dev.harnessj.cli.im;

/**
 * 桥接器需要的宿主能力（由 {@code ServeCommand} 在自己的作用域内用 lambda 实现）。
 *
 * <p><b>为什么是这个形状</b>：飞书入口必须与 Web 入口共用同一条 run 通道——
 * 「同会话单 run」的约束靠 {@code ServeCommand.busy} 这张表实现，若桥接器自己 new 线程跑
 * {@code engine.run(...)}，就会出现同一个会话两个并发 run（互相覆盖 active，
 * /api/stop 停不掉），这正是 ServeCommand 注释里记录过的线上事故。
 *
 * <p>所以这里只声明"要做什么"，实现留在 ServeCommand 内部（那里能访问 busy/active/thinking/stopped
 * 这些私有状态）。好处有二：
 * <ul>
 *   <li>ServeCommand 只需插入一处挂载点，不用把私有字段开成 public；</li>
 *   <li>桥接器不认识 HTTP，也就能被任何入口（将来的 CLI 远程、企微…）复用。</li>
 * </ul>
 */
public interface Runner {

    /**
     * 起一轮，或（会话正忙时）把消息落库注入。
     *
     * @return true=新起了一个 run；false=会话已在跑，prompt 已作为注入消息落库
     */
    boolean run(String sessionId, String prompt, boolean thinking);

    /** 停止该会话（含抑制注入自动续跑、取消挂起审批与提问）。 */
    void stop(String sessionId);

    boolean busy(String sessionId);

    /** 该会话的慢思考开关（null=未显式设置过）。 */
    Boolean thinkingOf(String sessionId);

    void setThinking(String sessionId, boolean on);

    /** 一个可当默认目标的已有会话 id（与 Web 的 defaultSession 同口径，可能新建）。 */
    String fallbackSession();

    /**
     * 确保会话存在并绑定工作区（不存在则创建 + reloadSkills）。
     *
     * @return 会话 id（可能因已存在而与入参不同——由实现决定是否复用）
     */
    String ensureSession(String sessionId, String workDir);

    /** 装配级工作区（新建会话的初值）。 */
    String defaultWorkDir();
}
