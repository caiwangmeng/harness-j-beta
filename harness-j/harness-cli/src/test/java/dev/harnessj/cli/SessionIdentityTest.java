package dev.harnessj.cli;

import dev.harnessj.schema.Ids;
import dev.harnessj.schema.Message;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 会话身份的装配期门禁：重启必须开新会话，绝不能按 workDir 悄悄续上历史。
 *
 * <p><b>为什么要单独钉这一条</b>：旧实现是
 * {@code "cli-" + sha256(workDir.toRealPath()) 前 6 字节}——纯目录函数，没有时间/进程成分，
 * 于是同一目录隔多少天重启都算出同一个 id，{@code Assemble} 查到库里已有就直接复用。
 * 实测症状：一条 {@code cli-3b79b1f5156f} 从 12-22 攒到 12-25、750 条消息，
 * 用户以为开了新任务，实际带着上周的上下文在跑（模型行为随之漂移，且极难归因）。
 *
 * <p>这类失效不在任何单元测试的视野里：{@code deriveId} 是 private 纯函数，单测它"同输入同输出"
 * 反而会把它钉得更死；只有从 {@code Assemble.build} 打穿到真库，才能表达
 * "两次装配 = 两条会话"这个业务口径。所以本测试刻意复用同一份 SQLite 文件，
 * 前一个 App 关掉、后一个再装起来 —— 与真实的重启序列同形。
 */
class SessionIdentityTest {

    @TempDir
    Path dir;

    /** 一次"进程"：装配 → 用完关闭。两次调用即模拟两次重启。 */
    private Assemble.App boot(String session, boolean autoSession) {
        Assemble.Options o = new Assemble.Options();
        o.dir = dir;                    // 同一个工作区，这是旧 bug 的触发条件
        o.session = session;
        o.autoSession = autoSession;
        o.provider = "mock";
        o.noSnapshot = true;
        o.yolo = true;
        o.turns = 4;
        return Assemble.build(o);
    }

    @Test
    void 同一工作区重启两次必须得到两条会话而不是复用() {
        String first;
        Assemble.App a = autoBoot();
        try {
            first = a.sessionId();
            assertNotNull(first, "CLI 装配（autoSession=true）必须交出本次会话 id，否则入口层只能靠猜");
            // 装配就建好行：引擎/落库都假定 session 表里有这条（updateSession 是 UPDATE 不是 UPSERT）
            assertTrue(a.store().session(first).isPresent(), "会话行必须在装配期落库");
            a.store().appendMessage(first, Message.user(Ids.next(), "上一次进程留下的上下文"));
        } finally {
            a.onClose().run();
        }
        Assemble.App b = boot(null, true);
        try {
            String second = b.sessionId();
            assertNotEquals(first, second,
                    "同 workDir 重启复用了同一条会话——历史会被带进新任务（正是这次修的缺陷）");
            // id 必须带进程维度：Ids.next() 的序号只在进程内单调，两个进程同毫秒取号会撞，
            // 而建会话用 INSERT OR IGNORE → 撞上就是静默复用别人的会话（本次修的缺陷形状）。
            String pid36 = Long.toString(ProcessHandle.current().pid(), 36);
            assertTrue(first.endsWith("-" + pid36) && second.endsWith("-" + pid36),
                    "会话 id 缺进程后缀，跨进程同毫秒会撞：" + first + " / " + second);
            assertEquals(0, b.store().messages(second).size(), "新会话必须空历史");
            assertEquals(2, b.store().listSessions().size(), "两次启动该攒出两条会话");
            // 老会话仍在库里，只是不再自动挂上：用户想用 -s 显式续
            assertEquals(1, b.store().messages(first).size(), "旧会话内容不得被改动或清空");
        } finally {
            b.onClose().run();
        }
    }

    @Test
    void 显式指定会话仍然复用同一条_续跑能力保留() {
        Assemble.App a = boot("resume-me", false);
        try {
            a.store().appendMessage("resume-me", Message.user(Ids.next(), "第一段"));
            assertEquals(1, a.store().messages("resume-me").size());
        } finally {
            a.onClose().run();
        }
        Assemble.App b = boot("resume-me", false);
        try {
            assertEquals(1, b.store().messages("resume-me").size(),
                    "-s 指定同一 id 时必须接着原历史，不能新建也不能清零");
            assertEquals(1, b.store().listSessions().size(), "同一 id 二次装配不得重复建行");
        } finally {
            b.onClose().run();
        }
    }

    @Test
    void serve装配阶段不得往会话表塞记录() {
        Assemble.App app = boot(null, false);
        try {
            assertNull(app.sessionId(), "serve 没有『进程级会话』这个概念，装配层不该造一条");
            assertTrue(app.store().listSessions().isEmpty(),
                    "旧实现每启一次 serve 就建出一条恒定 cli-<hash>，还混进侧栏会话列表");
        } finally {
            app.onClose().run();
        }
    }

    @Test
    void 一句话没说的启动不留空会话_显式指定的除外() {
        Assemble.App a = autoBoot();
        try {
            Main.recycleEmptySession(a, null);          // 没说过话 + 本次自动新建 → 回收
            assertTrue(a.store().listSessions().isEmpty(), "空会话该被回收，否则侧栏攒满「未命名」");
            a.store().create("kept-empty", dir.toString(), "mock");
            Main.recycleEmptySession(a, "kept-empty");  // 用户显式 -s 指定的空会话 → 保留
            assertTrue(a.store().session("kept-empty").isPresent(),
                    "-s 指定的会话即使空也不能删，那是用户的续跑目标");
        } finally {
            a.onClose().run();
        }
    }

    @Test
    void 说过话的会话即使本轮失败也必须留着() {
        Assemble.App a = autoBoot();
        try {
            a.store().appendMessage(a.sessionId(), Message.user(Ids.next(), "只说一句就崩了"));
            Main.recycleEmptySession(a, null);
            assertEquals(1, a.store().messages(a.sessionId()).size(),
                    "有历史就不算空会话——run 失败时这条记录是唯一的排查线索");
        } finally {
            a.onClose().run();
        }
    }

    private Assemble.App autoBoot() {
        return boot(null, true);
    }
}
