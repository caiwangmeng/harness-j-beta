package dev.harnessj.tool;

import com.fasterxml.jackson.databind.JsonNode;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.schema.ToolDefinition;
import org.junit.jupiter.api.Test;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 中间件链（before 准入 + after 收尾）的分发契约。核心诉求只有一个：
 * <b>计时/审计这类横切逻辑绝不能改变工具结果、也绝不能打断本轮 run</b> ——
 * 所以异常必须被吞掉并降级，链序必须是洋葱序（后注册者先收尾），被拦截的调用
 * 只该回调<b>已通过 before 的那几环</b>。
 */
class ToolMiddlewareChainTest {

    private static final Path WD = Path.of("/tmp");

    /** 记录调用顺序的探针中间件。 */
    private static final class Probe implements ToolMiddleware {
        final String tag;
        final List<String> trace;
        final Optional<ToolOutput> block;
        final RuntimeException boom;

        Probe(String tag, List<String> trace, Optional<ToolOutput> block, RuntimeException boom) {
            this.tag = tag;
            this.trace = trace;
            this.block = block;
            this.boom = boom;
        }

        @Override
        public Optional<ToolOutput> before(Call call, JsonNode args, Path workDir) {
            trace.add("before:" + tag);
            if (boom != null && boom.getMessage().startsWith("B")) throw boom;
            return block;
        }

        @Override
        public ToolOutput after(Call call, long execMs, JsonNode args, Path workDir,
                                ToolOutput out, Throwable error) {
            trace.add("after:" + tag + ":" + execMs + (error == null ? "" : ":err"));
            if (boom != null && boom.getMessage().startsWith("A")) throw boom;
            return out;
        }
    }

    private static final class Echo implements BaseTool {
        final List<String> trace;
        final long sleepMs;
        final RuntimeException boom;

        Echo(List<String> trace, long sleepMs, RuntimeException boom) {
            this.trace = trace;
            this.sleepMs = sleepMs;
            this.boom = boom;
        }

        Echo(List<String> trace, long sleepMs) {
            this(trace, sleepMs, null);
        }

        @Override
        public String name() {
            return "echo";
        }

        @Override
        public ToolDefinition definition() {
            return new ToolDefinition(name(), "d", "{}");
        }

        @Override
        public boolean readOnly() {
            return true;
        }

        @Override
        public ToolOutput execute(Context ctx) {
            trace.add("execute");
            if (boom != null) throw boom;
            if (sleepMs > 0) {
                try {
                    Thread.sleep(sleepMs);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                }
            }
            return ToolOutput.ok("done");
        }
    }

    private static ToolRegistry reg(List<String> trace, BaseTool tool, ToolMiddleware... mws) {
        ToolRegistry r = new ToolRegistry(null);   // truncate=null：不碰截断，专测链
        r.register(tool);
        for (ToolMiddleware mw : mws) r.use(mw);
        return r;
    }

    private static ToolOutput run(ToolRegistry r, String callId) {
        return r.execute(Ctx.background(), "s1", callId, WD, "echo", "{}", List.of(), null);
    }

    /** 只比链序：after 记录带实测毫秒（时序敏感，写死就会偶发假失败），比对前剥掉。 */
    private static List<String> order(List<String> trace) {
        List<String> out = new ArrayList<>();
        for (String x : trace) {
            int i = x.indexOf(":", x.indexOf(':') + 1);
            out.add(i < 0 ? x : x.substring(0, i));
        }
        return out;
    }

    @Test
    void 收尾链按洋葱序且拿到真实执行耗时() {
        List<String> trace = new ArrayList<>();
        // execMs 由 registry 在 tool.execute 两侧实测，横切者不必自己配对
        ToolOutput out = run(reg(trace, new Echo(trace, 40),
                new Probe("A", trace, Optional.empty(), null),
                new Probe("B", trace, Optional.empty(), null)), "c1");

        assertFalse(out.isError(), "工具结果不受链影响");
        assertEquals("done", out.output());
        assertEquals(List.of("before:A", "before:B", "execute", "after:B", "after:A"), order(trace),
                "before 按注册序，after 按逆序（洋葱模型）：" + trace);
        long b = Long.parseLong(trace.get(3).split(":")[2]);
        assertTrue(b >= 35 && b < 4000, "after 拿到的应是真实执行区间，实得=" + b);
    }

    @Test
    void 被拦截时只回调已通过准入的那几环() {
        List<String> trace = new ArrayList<>();
        ToolOutput out = run(reg(trace, new Echo(trace, 0),
                new Probe("A", trace, Optional.empty(), null),
                new Probe("B", trace, Optional.of(ToolOutput.error("拒绝")), null),
                new Probe("C", trace, Optional.empty(), null)), "c1");

        assertTrue(out.isError());
        assertTrue(out.output().contains("拒绝"));
        assertFalse(trace.contains("execute"), "拦截后不得执行工具");
        // B 自己拦的，A 已放行 → 只有这两环收到收尾；C 从未进入，不该收到
        // A 已放行、B 自己拦的 → 两环都要收到收尾（B 在 before 里可能已登记状态，不回收就是泄漏）；
        // C 从未进入，不该被打扰。
        assertTrue(order(trace).contains("after:A"), trace.toString());
        assertTrue(order(trace).contains("after:B"), "拦截者自己也该收到收尾：" + trace);
        assertFalse(order(trace).contains("after:C"), "没进过的环不该收到收尾：" + trace);
        assertFalse(trace.contains("before:C"), "B 拦下后 C 不必再跑");
        // 未真实执行 → execMs 固定 -1，计时类实现据此跳过落库
        assertTrue(trace.stream().anyMatch(x -> x.endsWith(":-1")), trace.toString());
    }

    @Test
    void 中间件抛异常不得污染工具结果() {
        List<String> trace = new ArrayList<>();
        ToolOutput out = run(reg(trace, new Echo(trace, 0),
                new Probe("A", trace, Optional.empty(), new RuntimeException("B-boom")),
                new Probe("Z", trace, Optional.empty(), new RuntimeException("A-boom"))), "c1");
        assertFalse(out.isError(), "准入侧异常降级为放行");
        assertEquals("done", out.output());
        // 收尾侧异常降级为原样透传（Z 先收尾并抛，A 仍应收到）
        assertTrue(order(trace).contains("after:A"), trace.toString());
    }

    @Test
    void 工具抛异常时收尾链仍能看见原始异常() {
        List<String> trace = new ArrayList<>();
        RuntimeException boom = new RuntimeException("工具炸了");
        ToolOutput out = run(reg(trace, new Echo(trace, 0, boom),
                new Probe("A", trace, Optional.empty(), null)), "c1");
        assertTrue(out.isError(), "工具异常按既有契约转 isError");
        assertTrue(out.output().contains("工具炸了"), out.output());
        assertEquals(1, trace.stream().filter(x -> x.endsWith(":err")).count(),
                "error 参数应透传给收尾链（审计要按异常类型分级）：" + trace);
    }

    @Test
    void 子注册表继承中间件链且幂等() {
        List<String> trace = new ArrayList<>();
        ToolMiddleware probe = new Probe("A", trace, Optional.empty(), null);
        ToolRegistry parent = new ToolRegistry(null);
        parent.use(probe);
        parent.use(new Probe("B", trace, Optional.empty(), null));

        ToolRegistry child = new ToolRegistry(null);
        child.register(new Echo(trace, 0, null));
        child.inheritMiddlewares(parent);
        child.inheritMiddlewares(parent);   // 重复接同一链不得把探针挂两遍

        assertEquals(2, child.middlewares().size(), "继承应去重：" + child.middlewares());
        run(child, "c1");
        assertEquals(List.of("before:A", "before:B", "execute", "after:B", "after:A"), order(trace),
                "子注册表（子智能体沙箱）必须同样具备横切能力，否则 task 里的 bash 完全没计时：" + trace);
    }

    @Test
    void 未知工具与坏参数不进收尾链() {
        List<String> trace = new ArrayList<>();
        ToolRegistry r = reg(trace, new Echo(trace, 0, null), new Probe("A", trace, Optional.empty(), null));
        ToolOutput unknown = r.execute(Ctx.background(), "s1", "c1", WD, "no_such_tool", "{}", List.of(), null);
        assertTrue(unknown.isError());
        ToolOutput bad = r.execute(Ctx.background(), "s1", "c2", WD, "echo", "{不是json", List.of(), null);
        assertTrue(bad.isError());
        assertTrue(trace.isEmpty(), "连 args 都解不出来时不该产生任何计时（否则会把无效调用记成耗时）：" + trace);
    }
}
