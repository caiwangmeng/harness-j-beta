package dev.harnessj.context;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 空转探测的核心是「观测差分」：只有同参数且同输出才算空转。
 * 这两条性质分别防住旧实现的两类病灶——误伤正常探索、以及对换皮空转毫无察觉。
 */
class DoomTrackerTest {

    private static final String CMD = "{\"command\":\"sh /tmp/missing.sh\"}";

    /**
     * repeats() 的语义是「该调用已累计的同参同输出次数」，首次执行记 1（尚无重复可言）。
     * 引擎按 {@code repeats >= REPEAT_LIMIT} 在执行前判定，故阈值 3 时前 3 次真执行、
     * 第 4 次起拦停——不是"跑了 3 次就立刻拒第 3 次"。
     */
    @Test
    void sameArgsSameOutputIsDetectedAsStall() {
        DoomTracker t = new DoomTracker();
        assertEquals(0, t.repeats("bash", CMD), "没跑过就不该有历史");
        assertEquals(1, t.record("bash", CMD, "exit=127: no such file"));
        assertEquals(2, t.record("bash", CMD, "exit=127: no such file"));
        assertTrue(t.repeats("bash", CMD) < DoomTracker.REPEAT_LIMIT, "未触线前不得拦停");
        assertEquals(3, t.record("bash", CMD, "exit=127: no such file"));
        assertTrue(t.repeats("bash", CMD) >= DoomTracker.REPEAT_LIMIT,
                "第 3 次同参同输出后，下一次执行前应可判为触线");
    }

    @Test
    void changedOutputMeansProgressAndResetsCount() {
        // 轮询构建：BUILDING→BUILDING→SUCCESS 不能被当死循环（旧实现按动词必然误伤）
        DoomTracker t = new DoomTracker();
        String args = "{\"command\":\"mvn -o -q compile\"}";
        t.record("bash", args, "BUILDING");
        t.record("bash", args, "BUILDING");
        assertEquals(2, t.repeats("bash", args), "同输出连续两次");
        t.record("bash", args, "BUILD SUCCESS");
        assertEquals(1, t.repeats("bash", args), "输出变了就是在推进，计数须从头计");
        assertTrue(t.repeats("bash", args) < DoomTracker.REPEAT_LIMIT, "推进中的调用不得被拦");
    }

    @Test
    void distinctArgsAreNeverCollapsedTogether() {
        // 回归旧 bug：normalize 把 bash 归一到「动词」，导致 grep a.txt/grep b.txt 同指纹，
        // 连续几次正常探索就被判死循环（实测库里 bash/cd * 被人工批了 36 次）。
        DoomTracker t = new DoomTracker();
        String[] files = {"a.txt", "b.txt", "c.txt", "d.txt", "e.txt"};
        for (String f : files) {
            t.record("bash", "{\"command\":\"grep -rn TODO " + f + "\"}", "no matches found");
        }
        assertEquals(5, t.size(), "五条不同参数应各自留痕，而非归一成一个");
        for (String f : files) {
            int n = t.repeats("bash", "{\"command\":\"grep -rn TODO " + f + "\"}");
            assertEquals(1, n, "各自只跑过一次：计数应独立停在 1");
            assertTrue(n < DoomTracker.REPEAT_LIMIT, "正常探索谁都不该触线");
        }
    }

    @Test
    void forgetDropsTrackedCall() {
        DoomTracker t = new DoomTracker();
        t.record("bash", CMD, "same");
        t.record("bash", CMD, "same");
        t.forget("bash", CMD);
        assertEquals(0, t.repeats("bash", CMD));
    }

    @Test
    void nullAndBlankOutputsAreHandled() {
        DoomTracker t = new DoomTracker();
        String args = "{\"path\":\"/tmp/x\"}";
        assertEquals(1, t.record("read_file", args, null));
        assertEquals(2, t.record("read_file", args, null), "null 输出也应可比对（等价类）");
        t.reset();
        assertEquals(0, t.repeats("read_file", args));
        assertEquals(0, t.size());
    }
}
