package dev.harnessj.tool;

import dev.harnessj.common.prompts.ToolPrompts;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.ToolDefinition;

import java.nio.file.Path;
import java.util.*;

/**
 * 动态注册表 + 分发路由 + 中间件链。[JC F-05][详细设计 §5.0]
 *
 * <p>统一流水：参数解码(失败→Invalid 文案) → middleware.before 链 → tool.execute → 异常转 isError
 * → middleware.after 链(逆序)，工具不存在/崩溃均不抛出，转 isError 结果交模型自纠错。
 */
public final class ToolRegistry {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ToolRegistry.class);

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 中间件异常按异常类累计计数（限流日志用，见 {@link #guard}）。 */
    private static final Map<String, Long> MW_FAILURES = new java.util.concurrent.ConcurrentHashMap<>();

    private final Map<String, BaseTool> tools = new LinkedHashMap<>();
    private final List<ToolMiddleware> middlewares = new ArrayList<>();
    private final Truncate truncate;

    public ToolRegistry(Truncate truncate) {
        this.truncate = truncate;
    }

    private static String sanitize(String name) {
        return name.replaceAll("[^A-Za-z0-9_-]", "_");
    }

    /**
     * 便捷：JSON 序列化工具结果元数据等。
     */
    public static ObjectMapper mapper() {
        return MAPPER;
    }

    public void register(BaseTool tool) {
        if (tools.containsKey(tool.name())) {
            log.warn("工具重名覆盖 name={}（后注册者赢，检查工具注册顺序）", tool.name());
        }
        tools.put(tool.name(), tool);
    }

    /**
     * 注册横切中间件。执行顺序：{@code before} 按注册顺序，{@code after} 按逆序（洋葱模型）。
     */
    public void use(ToolMiddleware mw) {
        if (mw != null) middlewares.add(mw);
    }

    /**
     * 已注册的中间件（不可变视图）。子智能体的 registry 靠它继承父链 ——
     * 否则 {@code task} 里那些 bash 完全没有计时，而"子智能体卡在一条 find 上"恰是最难排查的场景。
     */
    public List<ToolMiddleware> middlewares() {
        return List.copyOf(middlewares);
    }

    /**
     * 把另一个 registry 的中间件链<b>按序</b>接过来（同一实例不重复挂）。
     *
     * <p>子智能体的 registry 是临时新建的（{@code AgentEngine#subRegistry}），不接过来就没有任何
     * 横切能力 —— 计时会完全看不见 {@code task} 内部那些 bash，而「子智能体卡在一条 find 上」
     * 恰是最难排查、也最该被看见的场景。
     */
    public void inheritMiddlewares(ToolRegistry parent) {
        if (parent == null || parent == this) return;
        for (ToolMiddleware mw : parent.middlewares) {
            if (!middlewares.contains(mw)) middlewares.add(mw);
        }
    }

    public boolean contains(String name) {
        return tools.containsKey(name);
    }

    public boolean readOnly(String name) {
        BaseTool t = tools.get(name);
        return t != null && t.readOnly();
    }

    /**
     * 按名排序，保证 payload 稳定（利于 prompt cache 与 diff）。[JC F-05]
     */
    public List<ToolDefinition> getAvailableTools() {
        return tools.values().stream()
                .map(BaseTool::definition)
                .sorted(Comparator.comparing(ToolDefinition::name))
                .toList();
    }

    /**
     * 分发执行。返回的 isError 恒不抛异常。
     *
     * @param rawArguments 模型给出的原始 JSON
     */
    public ToolOutput execute(Ctx ctx, String sessionId, String callId, Path workDir,
                              String name, String rawArguments, List<Message> history,
                              BaseTool.AskGateway ask) {
        BaseTool tool = tools.get(name == null ? "" : name);
        if (tool == null) {
            return ToolOutput.error(String.format(ToolPrompts.REG_UNKNOWN_TOOL, name, String.join(", ", tools.keySet())));
        }
        JsonNode args;
        try {
            args = (rawArguments == null || rawArguments.isBlank()) ? MAPPER.createObjectNode()
                    : MAPPER.readTree(rawArguments);
        } catch (Exception bad) {
            // 参数校验失败是一等公民错误，文案自带"请重写"。[OC tool.ts:24-34]
            return ToolOutput.error(String.format(ToolPrompts.REG_BAD_ARGS, bad.getMessage()));
        }
        // 调用身份：横切实现靠 (sessionId, callId) 配对，绝不能按工具名配对 —— 同一批只读调用
        // 会在虚拟线程上并发跑（AgentEngine#executeToolCalls），两个 bash 并发时按名字必然串数据。
        ToolMiddleware.Call call = new ToolMiddleware.Call(ctx, sessionId, callId, name);
        // entered = 已经跑过 before 的环数。必须在调用 before <b>之前</b>自增：拦截者自己也跑过
        // before（可能已登记状态），它同样要收到 after，否则那份临时状态永不回收。
        int entered = 0;
        for (ToolMiddleware mw : middlewares) {
            entered++;
            Optional<ToolOutput> block = guard(() -> mw.before(call, args, workDir), Optional.empty());
            if (block.isPresent()) return blocked(call, args, workDir, block.get(), entered);
        }
        ToolOutput out;
        Throwable failure = null;
        long tExec = System.nanoTime();
        try {
            out = tool.execute(new BaseTool.Context(ctx, sessionId, callId, workDir, args, history, ask));
            // 统一截断（工具不各自实现）；bash 自带 tail，用 metadata.skipTruncate 豁免。[JC F-27]
            if (truncate != null && !Boolean.TRUE.equals(out.metadata().get("skipTruncate"))) {
                Truncate.Result r = truncate.apply(sanitize(tool.name()), out.output(),
                        Boolean.TRUE.equals(out.metadata().get("tail")) ? Truncate.Direction.TAIL : Truncate.Direction.HEAD);
                if (r.truncated()) {
                    out = new ToolOutput(out.title(), r.text(), out.metadata(), out.attachments(), out.isError())
                            .withMeta("truncated", true).withMeta("outputPath", r.fullPath());
                }
            }
        } catch (Throwable t) {
            // panic 兜底 → isError（等价 Go recover）。[JC §2.3]
            failure = t;
            String msg = t.getMessage() == null ? t.getClass().getSimpleName() : t.getMessage();
            out = ToolOutput.error(String.format(ToolPrompts.REG_PANIC, msg));
        }
        // after 链：逆序（洋葱模型）。执行区间由本方法实测（nanoTime）而不是让中间件自己在
        // before/after 之间配对 —— 配对表在"被别的中间件拦截"时会留下永不回收的条目。
        // 未知工具 / 参数非法不进这里（那时连 args 都解不出来），所以耗时恒等于 tool.execute 的真实开销。
        final long execMs = (System.nanoTime() - tExec) / 1_000_000L;
        for (int i = middlewares.size() - 1; i >= 0; i--) {
            ToolMiddleware mw = middlewares.get(i);
            final ToolOutput cur = out;
            final Throwable err = failure;
            ToolOutput next = guard(() -> mw.after(call, execMs, args, workDir, cur, err), cur);
            if (next != null) out = next;
        }
        return out;
    }

    /**
     * 被 before 拦截时，回调<b>已经跑过 before 的那几环</b>的 after（含拦截者自己），未进入的环
     * 不打扰 —— 洋葱模型的应有语义。这样横切者在 before 里登记的临时状态一定会被回收。
     *
     * <p>传给 after 的 execMs 固定 -1 =「未真实执行」，计时类实现据此跳过落库。
     */
    private ToolOutput blocked(ToolMiddleware.Call call, JsonNode args, Path workDir,
                               ToolOutput block, int passed) {
        for (int i = passed - 1; i >= 0; i--) {
            ToolMiddleware mw = middlewares.get(i);
            final ToolOutput cur = block;
            ToolOutput next = guard(() -> mw.after(call, -1L, args, workDir, cur, null), cur);
            if (next != null) block = next;
        }
        return block;
    }

    /**
     * 横切实现的故障隔离。中间件是插件位，坏一个不该把整轮 run 带走：
     * 准入侧异常按"放行"降级（宁可少拦一次），收尾侧异常按"原样透传"降级（绝不改写结果）。
     * 静默是最坏的 —— 每次都打日志，但限流避免刷屏（同一异常类只报首次 + 每 100 次一条）。
     */
    private static <T> T guard(java.util.function.Supplier<T> f, T fallback) {
        try {
            return f.get();
        } catch (Throwable bad) {
            String key = bad.getClass().getName();
            long n = MW_FAILURES.merge(key, 1L, Long::sum);
            if (n == 1 || n % 100 == 0) {
                log.error(bad, "工具中间件异常（已降级放行/透传，不影响工具结果）累计=" + n);
            }
            return fallback;
        }
    }
}
