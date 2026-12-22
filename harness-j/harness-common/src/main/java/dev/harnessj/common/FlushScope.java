package dev.harnessj.common;

/**
 * 落库收尾的作用域 —— 决定一次 flush 要做到多深。
 *
 * <p>刻意只有两档，不做 MANUAL/PERIODIC 之类的扩展：本工程没有后台周期刷盘线程
 * （持久化优先，写路径本身同步落库），需要收尾的时机只有"一轮跑完"和"进程要走"。
 *
 * <ul>
 *   <li>{@link #RUN_END}：一次 run 收尾（{@code AgentEngine.run} 返回、REPL 每轮结束）。
 *       只做<b>无副作用</b>的收敛：把内存里的观测现场封存落库、把日志流刷干净。
 *       绝不 checkpoint WAL、绝不关流 —— 进程还要继续跑，关了下一轮就得重开。</li>
 *   <li>{@link #PROCESS_EXIT}：进程 stop（SIGTERM / {@code /api/shutdown} / 正常 {@code onClose}）。
 *       在 RUN_END 之上追加：写进程退出快照、SQLite WAL checkpoint 落主库、关闭日志流。</li>
 * </ul>
 */
public enum FlushScope {

    RUN_END("run-end"),
    PROCESS_EXIT("process-exit");

    /** 进日志与事件 payload 的稳定标识（可 grep，不靠 enum 名字，改名不破坏历史数据可读性）。 */
    public final String tag;

    FlushScope(String tag) {
        this.tag = tag;
    }
}
