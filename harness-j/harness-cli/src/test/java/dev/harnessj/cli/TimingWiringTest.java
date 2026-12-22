package dev.harnessj.cli;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.event.EventBus;
import dev.harnessj.event.Events;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 计时链路的端到端装配测试：{@code Assemble.build} → registry 挂上采集器 → 引擎真跑一轮
 * （mock 脚本发一次 bash）→ 耗时落进 event 表 → /api/timing 的读回面（{@code summary}）有数。
 *
 * <p>存在的理由是这次实测踩到的坑：{@code App} 上曾有一个不传 timings 的便捷构造，装配点漏传参数时
 * <b>照样编译通过</b>，结果 {@code app.timings()} 静默为 null、页面永远拿不到计时，而后端日志里
 * {@code timing attached middleware=true} 一切正常 —— 单测采集器本身根本发现不了"没接到引擎上"。
 * 所以这里必须从装配入口打通，而不是只测 TimingCollector。
 */
class TimingWiringTest {

    private static final ObjectMapper M = new ObjectMapper();

    @TempDir
    Path dir;

    private Assemble.Options opts(String sid) {
        Assemble.Options o = new Assemble.Options();
        o.dir = dir;
        o.session = sid;
        o.provider = "mock";          // 无网络：Assemble.mock() 会注入 demoScript（含一次 bash）
        o.memoryOnly = true;          // 不建 .db，跑完即弃
        o.noSnapshot = true;          // 别在临时目录上动 git
        o.yolo = true;                // 免审批：测的是计时链路，不是权限
        o.turns = 6;
        return o;
    }

    @Test
    void 装配后引擎真跑一轮能把耗时送进汇总() throws Exception {
        Assemble.Options o = opts("wire-1");
        Assemble.App app = Assemble.build(o);
        try {
            // 1) 装配自检：这是最容易被漏掉的一环（历史上就是这里静默为 null）
            assertNotNull(app.timings(), "App.timings() 不得为 null —— 漏装就是页面静默无计时");
            assertTrue(app.registry().middlewares().contains(app.timings()),
                    "采集器必须挂在 registry 的中间件链上，否则拿不到 tool.execute 的真实区间");

            // 2) 采集器必须在跑之前 attach，才能接住 RunStarted/RunDone
            List<Events.RunTiming> runTimings = new CopyOnWriteArrayList<>();
            List<Events.ToolTiming> toolTimings = new CopyOnWriteArrayList<>();
            app.bus().subscribe(Events.RunTiming.class, runTimings::add);
            app.bus().subscribe(Events.ToolTiming.class, toolTimings::add);

            app.engine().run(Ctx.background(), "wire-1", "跑一下 echo");

            // 3) 工具耗时：demoScript 里那次 bash 必须被记到
            assertFalse(toolTimings.isEmpty(), "mock 脚本会发一次 bash，必须产生 ToolTiming");
            Events.ToolTiming bash = toolTimings.stream()
                    .filter(t -> "bash".equals(t.name())).findFirst().orElse(null);
            assertNotNull(bash, "应有一条 bash 的计时，实得=" + toolTimings);
            assertEquals("wire-1", bash.sessionId());
            assertTrue(bash.ms() >= 0, "耗时非负，实得=" + bash.ms());

            // 4) 本轮分解：三项不得互相重复计入（相加超过总时长 = 账目自相矛盾）
            //    「恰好一条」同时是一条<b>顺序契约</b>的回归点：run-end 收尾若改用
            //    subscribe(RunDone.class)（类型订阅先于通配订阅派发），就会抢在采集器
            //    （通配侧）之前封存并摘除现场，finish() 拿到 null 直接 return，
            //    这里变成 0 —— 事件与 run_timing 行双双消失。装配处注释同款说明。
            //    断言留在"事件"通道上是有意的：现场落库由 seal 兜底照样会有，
            //    只有事件能证明"是采集器自己正常收尾的，而不是被收尾出口抢先封的"。
            assertEquals(1, runTimings.size(),
                    "一次 run 收尾应给出且仅给出一条分解（为 0 = run-end 抢在 TimingCollector 之前封了现场）");
            Events.RunTiming rt = runTimings.get(0);
            assertTrue(rt.totalMs() > 0, "本轮总耗时应为正，实得=" + rt.totalMs());
            assertTrue(rt.modelMs() + rt.toolMs() + rt.waitMs() <= rt.totalMs() + 5,
                    "模型+工具+等你 不得超过本轮总时长：" + rt.modelMs() + "+" + rt.toolMs()
                            + "+" + rt.waitMs() + " > " + rt.totalMs());
            assertTrue(rt.tools() >= 1, "至少记到那次 bash，实得=" + rt.tools());

            // 5) 页面读回面：/api/timing 的 summary 必须能查到 callId 与本轮（前端靠它贴读数）
            String json = app.timings().summary("wire-1", 0);
            JsonNode n = M.readTree(json);
            assertTrue(n.get("toolCalls").asInt() >= 1, json);
            assertTrue(n.get("totalMs").asLong() > 0, json);
            JsonNode detail = n.get("toolDetail");
            assertTrue(detail.isArray() && detail.size() >= 1, "历史工具卡要靠 toolDetail 回查耗时：" + json);
            boolean found = false;
            for (JsonNode d : detail) {
                if ("bash".equals(d.path("tool").asText())) {
                    found = true;
                    assertFalse(d.path("callId").asText("").isEmpty(), "callId 是回查的唯一钥匙：" + d);
                    assertTrue(d.path("ms").asLong() >= 0);
                }
            }
            assertTrue(found, "明细里应能按工具名回查到那次 bash：" + json);
            // 现场读数：run 已结束，不该再凭空造出一个"进行中的本轮"
            assertTrue(n.get("runDetail").isArray());
            assertEquals("null", app.timings().currentRunJson("wire-1"),
                    "run 收尾后现场必须清空，否则页面会一直走秒");
        } finally {
            app.onClose().run();
        }
    }

    @Test
    void 还没跑过任何一轮时读数应是空而不是异常() throws Exception {
        // 刚装配、一次都没跑：接口面必须给出"无数据"的形状（0 值 + null 现场）而不是异常或脏值，
        // 前端据此显示"暂无计时数据"。老后端根本没这个接口时走的是另一条降级路径（见 js/timing.js）。
        EventBus bus = new EventBus();
        Assemble.Options o = opts("wire-2");
        Assemble.App app = Assemble.build(o);
        try {
            assertEquals("null", app.timings().currentRunJson("wire-2"));
            assertEquals("[]", app.timings().inFlightJson("wire-2"));
            JsonNode n = M.readTree(app.timings().summary("wire-2", 0));
            assertEquals(0, n.get("runs").asInt());
            assertEquals(0, n.get("totalMs").asInt());
            assertTrue(n.get("byTool").isArray());
        } finally {
            app.onClose().run();
        }
    }
}
