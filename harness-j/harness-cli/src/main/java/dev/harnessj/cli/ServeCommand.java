package dev.harnessj.cli;

import dev.harnessj.common.CliDefaults;
import dev.harnessj.common.RepoPaths;
import dev.harnessj.common.WebDefaults;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import dev.harnessj.ctx.Ctx;
import dev.harnessj.engine.AgentEngine;
import dev.harnessj.multiinput.AsrEngine;
import dev.harnessj.multiinput.AsrFactory;
import dev.harnessj.multiinput.Audio;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.QuestionManager;
import dev.harnessj.schema.Message;
import dev.harnessj.schema.MessageJson;
import dev.harnessj.store.Session;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * harness serve —— 浏览器端后端：静态页面托管 + REST + SSE 事件流。
 * 对应前端 harness-front/harness-h5（opencode 风格聊天 UI）。
 *
 * <pre>
 * GET  /                    前端页面（webDir 默认 ../harness-front/harness-h5 或 $HARNESS_WEB_DIR）
 * GET  /sessions            会话列表（含 turns/input/cacheRead/cacheWrite/output/hit/ctx）
 * GET  /stats?session=      会话累计计量（轮次 + 四档 token + 缓存命中率，服务端持久化）+ 上下文窗口快照 ctx
 * POST /delete {session}    删除会话（连消息/事件/任务/待办一起清；运行中的会话拒绝删）
 * GET  /api/asr-status      当前 ASR 后端可用性 {ready,engine,model,reason}
 * POST /api/asr             音频裸字节 → {text}（识别结果只回填输入框，不进消息历史）
 * POST /sessions {title?}   新建会话
 * GET  /api/history?session=&turns=&before=  分页历史（按轮切，长字段截断并标 cut/rawLen；turns 默认 8，before 为游标 seq）
 * GET  /api/rail?session=&turns=&before=  右缘速览栏的全会话轮次索引（一轮一行：提问首句/最终回答首句/轮首 seq；不渲染正文）
 * GET  /api/raw?session=&seq=    单条消息原文（截断视图点「展开全文/完整 diff」时按 seq 回源）
 * POST /run {session,prompt,thinking?} 空闲→开跑 started:true；运行中→落库注入 injected:true（引擎下一轮转向）
 * GET  /status?session=      {busy, thinking} —— 页面刷新后恢复按钮状态
 * POST /stop {session}      取消当前 run（状态安全落库）
 * POST /api/shutdown        优雅停服：摘 IM → 取消并等在途 run → 封计时现场 → 刷/关日志 → WAL 回放进主库 → System.exit(0)。
 *                           同步返回收尾报告 {ok,shutdownMs,totalMs,steps:{name:{status,ms}}}，ok=false 表示有步骤降级。
 *                           GET 亦收（手测方便），但带副作用，正式调用请用 POST。见 shutdownNow/shutdownAll。
 * GET  /api/workdir?session=     当前会话工作目录 {session,workdir,exists}
  * POST /api/workdir {session,workdir}  指定/切换会话工作目录（可反复；运行中拒绝）
  * POST /api/revert {session,steps?,all?}  影子 git 回滚最近 steps 轮（默认1）；运行中拒绝
  * POST /api/rename {session,title}     会话改名（可反复；以用户指定为准） * POST /approve {id,decision:once|always|reject,tool?}
 * POST /answer {id,answers:[..]|answer,session?}  按题序累加；收齐全部问题才唤醒引擎
 * GET  /api/pending?session=   挂起审批 pending[] + 挂起提问 questions[]（可重放）
 * GET  /event[?session=]    SSE 流（TextDelta/ThinkingDelta/ToolCallStarted/Done、PermissionAsked/RunDone...）
 * GET  /api/im              IM 会话管理台（飞书侧边栏 im.html）取数：绑定视图 + 会话列表 + 配置回显
 * POST /api/im {action,…}   管理台动作 switch/new/rename/push/nudge/bind/unbind（渲染与校验在 cli.im.ImConsole）
 * </pre>
 */
public final class ServeCommand {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ServeCommand.class);

    private static final ObjectMapper M = new ObjectMapper();

    private final int port;
    private final Assemble.App app;
    private final Path webDir;
    /** 装配级工作区：新建会话的 workdir 初值，也是 AGENTS.md/Skills 的发现根。绝不用 user.dir 兜。 */
    private final Path defaultWorkDir;
    private final Map<String, Ctx> active = new ConcurrentHashMap<>();
    private final Map<String, Boolean> busy = new ConcurrentHashMap<>();
    private final Map<String, Boolean> thinking = new ConcurrentHashMap<>();
    private final java.util.Set<String> stopped = ConcurrentHashMap.newKeySet();
    /**
     * 「本轮已收尾、用户还没回去看」的会话登记（侧栏完成角标 + 消息推送的数据源）。
     *
     * <p>刻意只放内存、不落库：真值（谁问了什么、最后答了什么）本来就在 message 表里，
     * 这里存的只是"该不该再提醒人一次"这类 UI 态。落库要新增列与迁移，换来的却是
     * 「重启后把几天前的旧轮次一并弹出来骚扰」——那种"已完成"通知比漏通知更讨厌。
     * 代价是 serve 重启会清空未读，此时点开对应会话仍能看到结果，可接受。
     *
     * <p>访问一律走本类的同步方法（登记来自 run 线程、读取来自 http 线程），
     * 用 {@link java.util.LinkedHashMap} 而不是 ConcurrentHashMap 就为了能按插入序淘汰最老记录。
     */
    private final Map<String, DoneRec> done = new LinkedHashMap<>();
    /**
     * sessionId → 本轮开工的初始指令（取自 {@link dev.harnessj.event.Events.RunStarted}）。
     *
     * <p>为什么不在收尾时去库里找提问：RunStarted 是它的权威来源，而库里一条 assistant 可能
     * 挂着上百次工具调用，尾扫窗口根本摸不到那次提问（表现为通知只说"答完了"却不说是哪件事）。
     * RunDone 时即摘除，不留跨 run 状态；放在 RunStarted 侧写而不是 startRun 里，
     * 是为了 CLI / IM（飞书卡片）起的 run 也能记上。
     */
    private final Map<String, String> runPrompt = new ConcurrentHashMap<>();

    /**
     * 进程正在收尾。置位后<b>不再自动续跑</b>注入的消息（见 {@code startRun} 的 finally），
     * 也不再接新 run —— 否则退出收尾刚把在途 run 等干净，一个残留注入又把下一轮点起来，
     * 收尾变成无限延后，最后被 harness-j-stop.sh 的 kill -9 掐死（正是要避免的那种死法）。
     */
    private volatile boolean shuttingDown;
    /** HTTP 服务器句柄：{@code /api/shutdown} 与退出收尾要用它停接受新连接。 */
    private volatile com.sun.net.httpserver.HttpServer server;
    /** SSE 连接登记表（start 内部建，提到字段好让收尾时能主动断开它们）。 */
    private final java.util.Map<java.util.concurrent.LinkedBlockingQueue<String>, String> clients =
            new ConcurrentHashMap<>();

    private volatile AsrEngine asr;   // 懒建：首个语音请求到达时才决定后端
    /** IM 通道挂载结果（未启用时为"空挂载"，字段非 null 但 mounted()=false）。 */
    private volatile dev.harnessj.cli.im.ImMount im;
    /** 实际监听端口（{@code port=0} 时由系统分配）；未 start 时为 0。IM 卡片的网页链接用它拼。 */
    private volatile int boundPort;

    public ServeCommand(int port, String webDirArg) {
        this(port, webDirArg, null);
    }

    /**
    /**
     * @param workDirArg 装配级工作区（新建会话的默认目录）。null/空 = 沿用 {@code user.dir}。
     *                   这里必须由调用方（bin/harness-j.sh）显式给，否则「在家目录误启动一次」就会
     *                   永久污染之后所有新建会话的 workdir——实测踩过，页面新会话全落在用户主目录。
     */
    public ServeCommand(int port, String webDirArg, String workDirArg) {
        this.port = port;
        // 显式参数优先，否则取 HARNESS_WORK_DIR / user.dir（解析逻辑与 Assemble 共用一处）
        Path work = workDirArg != null && !workDirArg.isBlank()
                ? Path.of(resolveWorkDirInput(workDirArg)).toAbsolutePath().normalize()
                : Assemble.defaultWorkDir();
        if (!Files.isDirectory(work)) {
            throw new IllegalStateException("工作区不存在或不是目录: " + work
                    + "（请改 HARNESS_WORK_DIR / serve --dir，或先创建该目录）");
        }
        this.defaultWorkDir = work;
        Assemble.Options o = new Assemble.Options();
        o.yolo = false; // 浏览器端展示完整审批卡片体验
        o.dir = work;   // 必须显式传：不传就只能靠 dataDir=user.dir/.harness，页面换工作区不影响落库位置
        // 装配阶段<b>不建会话</b>：serve 是多会话长驻入口，"进程级默认会话"这个概念在它这里不成立。
        // 旧实现按 sha256(workDir) 派生出一个恒定 id，于是 serve 每启动一次就顺手建出/复用同一条
        // cli-<hash>，它还因为不带 sub- 前缀而混进侧栏列表（实测攒了 750 条消息，跨重启"续跑"）。
        // 会话一律由页面 POST /api/sessions 或 IM 绑定显式创建（web-<ts> / im-<…>）。
        o.autoSession = false;
        // webDir 只是静态资源目录，与工作区无关
        this.app = Assemble.build(o);
        this.webDir = resolveWebDir(webDirArg, work);
    }

    /**
     * 参数解析：位置参仍兼容 {@code serve [port] [webDir]}；新增 {@code --dir}/{@code -d} 指定工作区，
     * 缺省由 {@link Assemble#defaultWorkDir()} 读环境变量 {@code HARNESS_WORK_DIR}。
     */
    public static void main(String[] args) throws Exception {
        int port = CliDefaults.DEF_SERVE_PORT;
        String web = null, work = null;
        java.util.List<String> pos = new java.util.ArrayList<>();
        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "-d", "--dir", "--workdir" -> {
                    if (i + 1 >= args.length) {
                        System.err.println(args[i] + " 需要一个目录参数");
                        System.exit(2);
                    }
                    work = args[++i];
                }
                case "--web" -> {
                    if (i + 1 >= args.length) {
                        System.err.println("--web 需要一个目录参数");
                        System.exit(2);
                    }
                    web = args[++i];
                }
                default -> pos.add(args[i]);
            }
        }
        if (!pos.isEmpty()) port = Integer.parseInt(pos.get(0));
        if (pos.size() > 1) web = pos.get(1);
        if (web == null) web = System.getenv(CliDefaults.DEF_WEB_DIR_ENV);
        new ServeCommand(port, web, work).start();
    }

    /**
     * 前端目录解析：显式参数/env → 工作区兄弟目录 → 运行时推断的仓库根 → 家目录约定。
     *
     * <p>兜底不再是"某台机器某个账号的绝对路径"（那个常量已删）：换机器/换账号时它必然指向空气，
     * 页面表现为一片 404 却看不出根因。现在按 {@link RepoPaths} 推断，全落空时退回工作区，
     * 并在 404 文案里带上实际生效的 webDir（见 {@link #staticFile}）便于自查。
     */
    private static Path resolveWebDir(String arg, Path workDir) {
        if (arg != null && !arg.isBlank()) return Path.of(RepoPaths.expandHome(arg));
        List<Path> candidates = RepoPaths.webDirCandidates(workDir);
        for (Path p : candidates) {
            if (Files.isDirectory(p)) return p;
        }
        Path last = candidates.isEmpty() ? workDir : candidates.get(candidates.size() - 1);
        log.warn("未找到前端目录（已试 {} 个候选，末位 {}）。请用 {} 指定，serve 本体与 API 不受影响",
                candidates.size(), last, CliDefaults.DEF_WEB_DIR_ENV);
        return last;
    }

    /**
     * 子智能体会话（sub-*）是内部上下文，不在控制台列表里露出。
     */
    private static boolean isUserSession(Session s) {
        return s.id() != null && !s.id().startsWith(CliDefaults.DEF_SUB_SESSION_PREFIX);
    }

    /** 同上但按 id 判断：挂起表里只有 sessionId，没有 Session 对象可查。 */
    private static boolean isUserSessionId(String sid) {
        return sid != null && !sid.isEmpty() && !sid.startsWith(CliDefaults.DEF_SUB_SESSION_PREFIX);
    }

    // ---------- 本轮收尾登记（侧栏「已完成」角标 + 消息推送） ----------

    /**
     * 一轮跑完留下的提醒条目。
     *
     * @param at         收尾时刻（epoch ms），侧栏据此显示"多久前完成"，前端自算相对时间
     * @param stopReason 引擎给的原值（natural / blocked / cancelled… / llm_error… / max_turns）。
     *                   <b>刻意不在后端折算成"成功/失败"两态</b>：怎么分档、配什么文案是 UI 的事，
     *                   前端 {@code js/session.js} 的 DONE_TXT 是唯一口径；这里再算一遍必然漂移。
     * @param q          本轮提问摘要（可空）
     * @param a          最终回答摘要（可空）——推送正文靠它，人不点开也知道"它答了什么"
     */
    record DoneRec(long at, String stopReason, String q, String a) {
    }

    /**
     * 登记一轮收尾。<b>必须在 run 线程上、页面状态切到"已结束"之前完成</b>，
     * 否则停在别的标签页/别的会话上的用户会看到"没结束"却已经收到通知。
     *
     * @param promptHint {@link dev.harnessj.event.Events.RunStarted} 带下来的本轮初始指令，
     *                   可为 null/空（续跑与 IM 触发的轮次没有它）。它是"这轮在等什么"的权威来源：
     *                   库里 tail 扫描只能看到最近几条，而一轮可能挂上百次工具调用，
     *                   真提问早被挤出窗口 —— 只靠库就会把摘要做成"没有提问"。
     */
    void recordDone(String sid, String stopReason, String promptHint) {
        if (!isUserSessionId(sid)) return;      // 子智能体的收尾不构成"某个会话完成了"
        String[] tail = tailSummary(sid);
        String a = tail[1];
        // 提问优先用事件原文；库里尾扫只在没有事件（续跑/IM 轮次）时兜底
        String q = doneLead(promptHint);
        if (q.isEmpty()) q = tail[0];
        synchronized (done) {
            putDone(done, sid, new DoneRec(System.currentTimeMillis(), stopReason, q, a));
        }
    }

    /**
     * 写入一条收尾登记并按容量淘汰最老的（包级可见：这条淘汰规则值得单测盯着）。
     *
     * <p>先 remove 再 put 是必需的：{@code LinkedHashMap} 默认按<b>插入序</b>排列，
     * 同键 put 只替换值、不挪位置 —— 少这一步，一个"很久以前完成过一次、刚刚又跑完"的会话
     * 仍坐在老位子上，容量满时会被最先淘汰掉，丢掉的偏偏是最新的那条提醒。
     */
    static void putDone(Map<String, DoneRec> map, String sid, DoneRec rec) {
        map.remove(sid);
        map.put(sid, rec);
        while (map.size() > WebDefaults.DEF_DONE_MAX) {
            map.remove(map.keySet().iterator().next());
        }
    }

    /** 用户已经回到该会话看过 → 未读提醒作废。 */
    void clearDone(String sid) {
        if (sid == null || sid.isEmpty()) return;
        synchronized (done) {
            done.remove(sid);
        }
    }

    /** {@code /api/waiting} 的 done 段（对象字面量，无待办时是 "{}"）。 */
    String doneJson() {
        synchronized (done) {
            return doneJson(done, this::isBusy);
        }
    }

    /**
     * 渲染 done 段。正又在跑的会话不输出 —— 上一轮的"已完成"对正在干新活的会话没有意义，
     * 画在侧栏上还会与"运行中"的读数打架。调用方负责持锁（同一把 {@code done} 锁）。
     */
    static String doneJson(Map<String, DoneRec> map, java.util.function.Predicate<String> skip) {
        StringBuilder sb = new StringBuilder("{");
        for (Map.Entry<String, DoneRec> e : map.entrySet()) {
            if (skip.test(e.getKey())) continue;
            DoneRec r = e.getValue();
            if (sb.length() > 1) sb.append(',');
            sb.append(jsonStr(e.getKey())).append(":{\"at\":").append(r.at())
                    .append(",\"stop\":").append(jsonStr(r.stopReason()))
                    .append(",\"q\":").append(jsonStr(r.q()))
                    .append(",\"a\":").append(jsonStr(r.a())).append('}');
        }
        return sb.append('}').toString();
    }

    /** done 段的条数（与 {@link #doneJson()} 同一把锁、同一过滤条件，别让前端数 JSON 长度）。 */
    int doneCount() {
        synchronized (done) {
            return doneCount(done, this::isBusy);
        }
    }

    static int doneCount(Map<String, DoneRec> map, java.util.function.Predicate<String> skip) {
        int n = 0;
        for (String sid : map.keySet()) if (!skip.test(sid)) n++;
        return n;
    }

    private boolean isBusy(String sid) {
        return Boolean.TRUE.equals(busy.get(sid));
    }

    /**
     * 从会话尾部回看有限几条，取「本轮提问 + 最终回答」各一句摘要（推送正文与角标 title 用）。
     *
     * <p>只回看 {@link WebDefaults#DEF_DONE_SCAN_MSGS} 条而不是整轮：{@code pageMessages} 会把命中的
     * 整条消息 JSON 读进内存，而一轮的尾巴可能挂着巨型工具输出（几十万字符）。收尾摘要要的只是
     * "最后说了什么"，从尾部数条足够。
     *
     * <p>代价与位置：本方法在 {@code bus.publish(RunDone)} 的订阅者里执行，即同步跑在 run 线程上，
     * 排在 SSE 转发之前。查询形状是 {@code WHERE session_id=? ORDER BY seq DESC LIMIT 8}，
     * 走 {@code msg_sid(session_id, seq)} 索引定位（见 SqliteSessionStore 建表），
     * 再回表取这 8 行的 data —— 不是覆盖查询，但行数恒定，与历史长度无关。
     * 换来的是"登记先于页面任何渲染落定"：改成异步补记的话，另一个标签页下一次轮询就可能读到
     * 空 done 段而永久漏掉这条通知。宁可在这里付一次定长查询，也不把通知做成会漏的。
     *
     * @return 长度 2 的数组 {提问, 回答}，取不到就是空串（页面按空串降级成通用文案）
     */
    private String[] tailSummary(String sid) {
        String a = "", q = "";
        List<dev.harnessj.schema.Seq> tail = List.of();
        try {
            tail = app.store().pageMessages(sid, 0, WebDefaults.DEF_DONE_SCAN_MSGS);
        } catch (Exception bad) {
            // 摘要只是"让通知更好读"，取不到也必须先把完成这件事报出去，不能因此丢登记。
            log.debug("收尾摘要取值失败 sid=" + sid + "：" + bad);
            return new String[]{"", ""};
        }
        // 倒着扫：先摸到最后一条 assistant 正文，再往前摸到最近一次真人提问
        for (int i = tail.size() - 1; i >= 0; i--) {
            Message m = tail.get(i).message();
            if (m == null || m.parts() == null) continue;
            if (a.isEmpty() && m.role() == Message.Role.ASSISTANT) {
                a = firstText(m.parts(), false);
            }
            if (q.isEmpty() && m.isHumanTurn()) {
                q = firstText(m.parts(), true);
            }
            if (!a.isEmpty() && !q.isEmpty()) break;
        }
        return new String[]{q, a};
    }

    /** 取一条消息里第一段可见正文（allTexts=false 时跳过 synthetic 的引擎注入段）。 */
    private static String firstText(List<dev.harnessj.schema.Part> parts, boolean allTexts) {
        for (dev.harnessj.schema.Part p : parts) {
            if (!(p instanceof dev.harnessj.schema.Part.Text t)) continue;
            if (!allTexts && t.synthetic()) continue;
            String v = doneLead(t.text());
            if (!v.isEmpty()) return v;
        }
        return "";
    }

    /** 摘要压平：换行/连续空白折成单空格再截断（通知正文与 title 都是单行容器）。 */
    static String doneLead(String raw) {
        if (raw == null) return "";
        String t = raw.strip().replaceAll("\\s+", " ");
        int n = WebDefaults.DEF_DONE_ANSWER_CHARS;
        return t.length() <= n ? t : t.substring(0, n).stripTrailing() + "…";
    }

    private static String suffix(Path f) {
        String n = f.getFileName().toString();
        int i = n.lastIndexOf('.');
        return i < 0 ? "" : n.substring(i + 1);
    }

    /**
     * 归一化用户输入的工作目录：去空白、展开开头的 {@code ~}；空输入返回 null（视为非法）。
     */
    private static String resolveWorkDirInput(String raw) {
        if (raw == null) return null;
        String s = raw.strip();
        if (s.isEmpty()) return null;
        return RepoPaths.expandHome(s);
    }

    private static String eventJson(Object e) {
        try {
            return M.writeValueAsString(Map.of("type", e.getClass().getSimpleName(), "data", e));
        } catch (Exception bad) {
            return "{\"type\":\"" + e.getClass().getSimpleName() + "\"}";
        }
    }

    private static JsonNode body(com.sun.net.httpserver.HttpExchange ex) throws IOException {
        try {
            return M.readTree(ex.getRequestBody());
        } catch (Exception e) {
            return M.createObjectNode();
        }
    }

    private static String query(com.sun.net.httpserver.HttpExchange ex, String key) {
        String q = ex.getRequestURI().getQuery();
        if (q == null) return null;
        for (String kv : q.split("&")) {
            String[] p = kv.split("=", 2);
            if (p[0].equals(key)) return p.length > 1 ? URLDecoder.decode(p[1], StandardCharsets.UTF_8) : "";
        }
        return null;
    }

    private static void json(com.sun.net.httpserver.HttpExchange ex, int code, String body) throws IOException {
        byte[] b = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().set("Content-Type", "application/json; charset=utf-8");
        ex.sendResponseHeaders(code, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }

    // ---------- static ----------

    private static String esc(String s) {
        return s == null ? "" : s.replace("\"", "'").replace("\n", " ");
    }

    /**
     * JSON 字符串字面量（含引号）。questionsJson 本身就是 JSON 文本，用 esc() 会把引号换成
     * 单引号、换行压成空格 → 前端 JSON.parse 直接失败，重建出来的卡片是空的。必须正式转义。
     */
    private static String jsonStr(String s) {
        try {
            return M.writeValueAsString(s == null ? "" : s);
        } catch (Exception bad) {
            return "\"\"";
        }
    }

    /** 字符串数组的 JSON 片段（不含外层方括号）。 */
    private static String jsonList(List<String> vs) {
        if (vs == null || vs.isEmpty()) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < vs.size(); i++) {
            if (i > 0) sb.append(',');
            sb.append(jsonStr(vs.get(i)));
        }
        return sb.toString();
    }

    /**
     * 从<b>升序</b>消息窗口里切出"最近 turns 轮"，切点落在 USER 上。[历史分页方案 §3.5]
     *
     * <p>一轮 = 一条非 observation 的 USER + 其后所有 ASSISTANT。反向数轮边界，第 turns+1 个
     * 边界之后再前移到下一个 USER —— 刻意不把某一轮劈成两半（§2-3 的分页语义：提问和它的
     * 执行过程必须同页）。被前移甩掉的窗口头部并不丢：调用方按 {@code before=oldest} 翻下一页
     * 时会把它连同更早的内容一起取回（游标是"严格小于"，天然无重叠、无空洞）。
     *
     * <p>整个窗口不足 turns 轮时全量返回：此时页首可能是"上一页未取完的轮"的尾巴（窗口受
     * {@code WebDefaults.DEF_HISTORY_MAX_MSGS} 截短所致），前端容忍并标「⤒ 上文续」。
     *
     * @return 升序子列表；{@code turns<=0} 或空输入返回空列表（不抛，免得一个坏参数打断页面）
     */
    /**
     * public 而非包内可见：IM 入口（{@code dev.harnessj.cli.im.ImView}）要渲染历史，
     * 必须与页面用<b>同一份</b>切轮口径——"一轮"的定义在两处各写一边，早晚算出不同的轮数
     * （与 {@code TouchedFiles.checkpoints} 为同一目的开放同理）。
     */
    public static List<dev.harnessj.schema.Seq> cutTurns(List<dev.harnessj.schema.Seq> asc, int turns) {
        if (asc == null || asc.isEmpty() || turns <= 0) return List.of();
        int count = 0, cut = -1;
        for (int i = asc.size() - 1; i >= 0; i--) {
            if (!asc.get(i).turnStart()) continue;
            if (++count > turns) {
                cut = i + 1;
                break;
            }
        }
        if (cut < 0) return asc;
        while (cut < asc.size() && !asc.get(cut).turnStart()) cut++;
        return asc.subList(Math.min(cut, asc.size()), asc.size());
    }

    /**
     * 速览栏的一轮索引行。[速览全量化 §2]
     *
     * @param seq  该轮首条消息的游标（前端据此与 DOM 里的 {@code .wrap.turn[data-seq]} 对齐、
     *             并作为"点击定位时还差几页"的判断依据）
     * @param cont 窗口头部那条"上一轮的尾巴"（本轮的 USER 在更早的页里）—— 与前端
     *             {@code buildTurns} 的「⤒ 上文续」同一判据，缺提问行只缺一条，不该整行丢失
     * @param q    用户提问的首段摘要（可空：纯 observation 开头的续轮）
     * @param a    模型最终回答的首段摘要（可空：整轮只有推理与工具调用、没有定稿答案）
     * @param tools 该轮的工具调用次数（索引行上的体量提示，也是"这轮干了活"的凭据）
     */
    record RailTurn(long seq, boolean cont, String q, String a, int tools) {
    }

    /**
     * 一页轮次索引的裁页结论（与 {@link HistoryPage} 同一套设计理由：最容易静默出错的
     * 是游标与 hasMore，必须能在单测里直接断言）。
     *
     * @param items   本页要发出去的索引行（升序，可能少于入参）
     * @param oldest  本页最小轮首 seq（下一页的 before 游标）；空页回入参窗口的首 seq，
     *                <b>绝不能回 0</b> —— 0 在前端等于"从最新一条取"，会让续拉原地打转
     * @param newest  最新一轮的轮首 seq
     * @param hasMore 库里是否还有更早的轮次
     */
    record RailPage(List<RailTurn> items, long oldest, long newest, boolean hasMore) {
    }

    /**
     * 由「索引行 + 消息窗口 + 页轮数」裁出一页索引。[速览全量化 §2]
     *
     * <p>两道闸：① 按轮数切（取最近 turns 行）；② 按字节切（{@link #trimToBytes} 从页首即最老
     * 那行丢起）。顺序必须是先轮数后字节 —— 先按字节算的话，早已被 turns 排除的最老那些行
     * 会白白吃掉预算，把本该发出去的一起裁没。
     *
     * @param win 原始消息窗口（用于判断是否已摸到库底），可为 null
     */
    static RailPage railPageOf(List<RailTurn> rows, List<dev.harnessj.schema.Seq> win, int turns) {
        List<RailTurn> all = rows == null ? List.of() : rows;
        // seq 从 1 起（StoreDefaults.DEF_SEQ_START）：窗口首条就是 1 → 已摸到库底，
        // 此时不能再报 hasMore，否则前端白翻一页并撞上熔断提示。
        boolean reachedFloor = win == null || win.isEmpty() || win.get(0).value() <= 1;
        int from = Math.max(0, all.size() - turns);
        boolean hasMore = from > 0 || !reachedFloor;
        List<RailTurn> page = all.subList(from, all.size());
        List<String> jsons = new ArrayList<>(page.size());
        for (RailTurn r : page) jsons.add(railTurnJson(r));
        int drop = trimToBytes(jsons, WebDefaults.DEF_RAIL_MAX_PAGE_BYTES);
        if (drop > 0) {
            page = page.subList(drop, page.size());
            hasMore = true;   // 被裁掉的行不是不存在，靠 before 下一页取回
        }
        // 整页被闸门裁空（前一行不可能发生：trimToBytes 至少留一条），兜底仍取首行 seq
        long oldest = page.isEmpty() ? (all.isEmpty() ? 0 : all.get(0).seq()) : page.get(0).seq();
        long newest = all.isEmpty() ? 0 : all.get(all.size() - 1).seq();
        return new RailPage(page, oldest, newest, hasMore);
    }

    /** 索引行的 JSON：只用 jsonStr() 正式转义（提问里常有引号/换行/中文，裸拼会打红接口）。 */
    static String railTurnJson(RailTurn r) {
        return "{\"seq\":" + r.seq()
                + (r.cont() ? ",\"cont\":1" : "")
                + ",\"q\":" + jsonStr(r.q())
                + ",\"a\":" + jsonStr(r.a())
                + ",\"t\":" + r.tools() + "}";
    }

    /**
     * 把升序消息流压成"一轮一行"的速览索引。[速览全量化 §2]
     *
     * <p>为什么在后端算而不是让前端把历史全翻一遍：速览的条目数必须与"已渲染轮数"解耦，
     * 否则 §4.2 的分页窗口一生效，速览就只剩首屏那 8 轮（用户报的现象）。前端翻完所有页
     * 能把速览补全，但那是拿"首屏卡顿"换"侧栏完整"——正是这次方案要否掉的取舍。
     *
     * <p>摘要口径刻意只做"折叠空白 + 截前 {@code maxChars} 字符"，与前端 {@code js/rail.js}
     * 喂给 {@code oneLine()} 的原料（{@code slice()} 取气泡 textContent 前 260 字）保持一致：
     * markdown 记号的剥离只在前端一处实现，两边才不会算出两句话。
     *
     * <p><b>轮边界用渲染轨 {@code Seq.renderTurn()}（{@link Message#isRenderTurn()}）而不是
     * UI 轨 {@code Seq.turnStart()}</b>，与 {@code turnCount()} 同口径。这是必须的：前端
     * {@code js/history.js#buildTurns} 分组时把引擎注入（doom-loop 防死循环提醒 / 压缩续跑提示 /
     * 子任务报告 / 压缩 marker）就地留在<b>当前</b> .wrap.turn 里（{@code isEngineInject} 判据），
     * 绝不为它开新轮。索引若按 UI 轨切，就会为一条注入产出一行 {@code seq=注入消息的 seq} 的索引，
     * 而那个 seq 在 DOM 里<b>结构性地不可能存在</b> —— 于是速览出现两类毛病（实测 web-1797933187331）：
     * <ol>
     *   <li>侧栏凭空多一条"你：[harness-j 防死循环提醒] …"，把引擎机制冒充成用户说的话；</li>
     *   <li>点它时 {@code rail.js#reveal} 的 {@code turnBySeq(seq, exact)} 永远 miss，一路空翻到库底，
     *       最后报"离当前画面太远，已翻了 24 页仍未到" —— 一条永远点不到的死条目。</li>
     * </ol>
     * 注入仍留在它所属的那一轮内（其工具计数一并归入），与 DOM 分组完全一致。
     *
     * <p><b>唯一仍用 UI 轨的地方是切页判据 {@code cutTurns}</b>：那是游标推进语义，换成更严的
     * 判据会改变每页装多少内容、连带影响已验收的"首屏 &lt; 300KB"（§7-1）。页内轮数
     * {@code countTurns} 已随本方法切到渲染轨，且渲染轨是 UI 轨的子集，所以
     * 「已加载 X / Y 轮」的分子分母同源、X 不可能大于 Y。
     *
     * @param asc      {@code pageMessages} 的产物（升序）
     * @param maxChars 每句话的截断长度（{@code WebDefaults.DEF_RAIL_LEAD_CHARS}）
     * @return 升序轮列表；输入为空返回空列表
     */
    static List<RailTurn> railTurns(List<dev.harnessj.schema.Seq> asc, int maxChars) {
        List<RailTurn> out = new ArrayList<>();
        if (asc == null || asc.isEmpty()) return out;
        int lead = maxChars <= 0 ? WebDefaults.DEF_RAIL_LEAD_CHARS : maxChars;
        long seq = asc.get(0).value();
        StringBuilder q = new StringBuilder(), a = new StringBuilder();
        int tools = 0;
        boolean started = isRailTurnStart(asc.get(0), asc.get(0).message()), cont = false;
        for (dev.harnessj.schema.Seq s : asc) {
            Message m = s.message();
            // 轮边界与"这句算不算提问"必须同源（一个真人轮判据），否则会出现
            // "不为它开新行、却把它的文案写进上一行的 q"这种更难查的错位。
            boolean human = isRailTurnStart(s, m);
            if (human) {
                if (q.length() > 0 || a.length() > 0 || tools > 0) out.add(new RailTurn(seq, cont, q.toString(), a.toString(), tools));
                seq = s.value();
                q.setLength(0);
                a.setLength(0);
                tools = 0;
                cont = false;
                started = true;
            } else if (!started) {
                cont = true;     // 页首是上一页那轮的尾巴：本轮的 USER 在更早处
            }
            if (m == null) continue;
            // 与前端 rowsOf 同判据：它取的是 .msg.user .bubble，而引擎注入在页面上渲染成
            // .msg.note（history.renderMessage 走 addNote），根本没有气泡 —— 所以索引里
            // 注入那句祈使句也不许冒充提问。直接复用上面的 human（同源，含 synthetic 分支），
            // 不另调 isHumanTurn()：那样老库 marker 的文案又会漏进 q。
            boolean userAsk = human;
            for (dev.harnessj.schema.Part p : m.parts()) {
                if (!(p instanceof dev.harnessj.schema.Part.Text t) || t.synthetic()) continue;
                String v = railLead(t.text(), lead);
                if (v.isEmpty()) continue;
                if (userAsk && q.length() == 0) q.append(v);
                else if (m.role() == Message.Role.ASSISTANT) { a.setLength(0); a.append(v); }  // 反复覆盖，留最后一条
            }
            tools += m.toolCalls().size();
        }
        if (q.length() > 0 || a.length() > 0 || tools > 0) out.add(new RailTurn(seq, cont, q.toString(), a.toString(), tools));
        return out;
    }

    /**
     * 速览索引的轮起点判据（渲染轨），委托 {@code Seq.renderTurn()}。
     *
     * <p>为什么必须有这条轨：{@code /api/rail} 的索引行要能被前端点得动，就必须在
     * "轮"的定义上等于 {@code js/history.js#buildTurns} 画出的 {@code .wrap.turn} 数。
     * UI 轨（{@code Seq.turnStart()}）把引擎注入（doom-loop 防死循环提醒 / 压缩续跑提示 /
     * 子任务报告 / 压缩 marker）也算作轮首，而渲染侧刻意让注入就地留在当前轮 ——
     * 于是索引里就会多出一行"DOM 里结构性不存在宿主"的死条目（实测 web-1797933187331
     * seq=412，症状是侧栏列出引擎文案 + 点它报"翻了 24 页仍未到"）。
     *
     * <p>判据本身只有一处实现（{@code Message.isRenderTurn()}），{@code turnCount()} 的
     * SQL 主路径 / Java 回退路径与 {@code countTurns()} 都用它，所以"共 N 轮"、
     * "已加载 X / Y 轮"、速览条目数三者必然一致。
     */
    static boolean isRailTurnStart(dev.harnessj.schema.Seq s, Message m) {
        // 判据只留一处实现：委托 Seq.renderTurn()（= Message.isRenderTurn），
        // 它同时是 turnCount()/countTurns() 的口径 —— 速览条目数、页内轮数、总轮数因此必然同源。
        // 与 UI 轨 Seq.turnStart() 的差（引擎注入算不算一轮）只在"索引/计数"这条轨上收敛，
        // 切页判据 cutTurns 仍用 UI 轨（游标推进语义，换判据会改变每页装多少内容、
        // 影响已验收的首屏 < 300KB）。m==null 的坏行退回 UI 轨，不因脏数据吞掉一轮。
        return m == null ? s.turnStart() : s.renderTurn();
    }

    /** 折叠连续空白后截到 lead 字符；被截时补省略号，让索引行一眼看出"这是节选"。 */
    static String railLead(String raw, int lead) {
        if (raw == null) return "";
        String t = raw.strip().replaceAll("\\s+", " ");
        if (t.length() <= lead) return t;
        return t.substring(0, lead).stripTrailing() + "…";
    }

    /** turns 参数（/api/rail 与 /api/history 同规则，只是上限更高：索引行本就极轻）。 */
    static int clampRailTurns(String raw) {
        int v;
        try {
            v = raw == null || raw.isBlank() ? WebDefaults.DEF_RAIL_TURNS : Integer.parseInt(raw.strip());
        } catch (NumberFormatException bad) {
            return WebDefaults.DEF_RAIL_TURNS;
        }
        if (v <= 0) return WebDefaults.DEF_RAIL_TURNS;
        return Math.min(v, WebDefaults.DEF_RAIL_TURNS_MAX);
    }

    /**
     * 一页历史的全部裁页结论。抽成纯函数产物，是为了让"轮边界/游标/hasMore"这套最容易出错的
     * 逻辑能在单测里直接断言，而不用为一个 boolean 去起整套服务。
     *
     * @param items   升序消息（页内容）
     * @param hasMore 是否还有更早的一页（前端 IO 触发条件的唯一依据）
     * @param oldest  本页最小 seq；空页 0 —— 下一页的 before 游标
     * @param newest  本页最大 seq；空页 0
     * @param turns   本页轮数
     */
    record HistoryPage(List<dev.harnessj.schema.Seq> items, boolean hasMore, long oldest, long newest, int turns) {
    }

    /**
     * 由「游标窗口 + 页大小」裁出一页。窗口必须是 {@code pageMessages} 返回的升序列表。
     */
    static HistoryPage pageOf(List<dev.harnessj.schema.Seq> window, int turns) {
        List<dev.harnessj.schema.Seq> win = window == null ? List.of() : window;
        List<dev.harnessj.schema.Seq> page = cutTurns(win, turns);
        // 两种"还有更早"：① 本轮裁页把窗口头部切掉了（留待下一页）；
        // ② 窗口被 MAX_MSGS 读满，库里可能还有更多。
        // 只按 ② 判会让"一轮就有 240 条消息"的会话永远翻不到头；只按 ① 判会在轮数刚好
        // 等于 turns 时提前收工 —— 都得算上。
        boolean windowFull = win.size() >= WebDefaults.DEF_HISTORY_MAX_MSGS;
        // seq 从 1 起（StoreDefaults.DEF_SEQ_START）：窗口首条就是 1 → 已摸到库底，
        // 此时即便读满也不能报 hasMore，否则前端白翻一页、还容易撞上熔断提示。
        boolean reachedFloor = !win.isEmpty() && win.get(0).value() <= 1;
        boolean hasMore = win.size() - page.size() > 0 || (windowFull && !reachedFloor);
        return new HistoryPage(page, hasMore,
                page.isEmpty() ? 0 : page.get(0).value(),
                page.isEmpty() ? 0 : page.get(page.size() - 1).value(),
                countTurns(page));
    }

    /**
     * 页体积闸门：从页首（最老）丢起，直到总字节回到预算内。[历史分页方案 §3.5]
     *
     * <p>为什么条数上限不够：线上真实会话存在"一条提问 + 几百条工具往返"（只有 1 轮），
     * 按轮裁页根本切不开，8 轮那一页实测 464KB。字节闸门是最后一道，且必须
     * <b>从头部丢</b>——尾部那条最新消息绝不能掉（§2-11：首屏永远少一段回答）。
     *
     * <p>预算按 <b>UTF-8 字节</b>算，不能用 {@code String.length()}：响应体是按 UTF-8 写出的，
     * 而中文一字占 3 个字节、占 1 个 char。用字符数比字节预算会少算近 4 成 —— 实测
     * 384KB 的闸门在裁完后仍返回 429KB，等于闸门形同虚设。
     *
     * <p>丢了东西就把 hasMore 置回 true：被丢的部分不是不存在，而是留给 before=oldest 下一页
     * 取回，所以不会丢消息，只会"首屏少显示几轮"。
     *
     * @param jsons  页内每条消息已序列化好的 JSON（顺序即升序）
     * @param budget 允许的总字节（UTF-8）
     * @return 起始下标（0 表示一个没丢）
     */
    static int trimToBytes(List<String> jsons, int budget) {
        if (jsons == null || jsons.isEmpty()) return 0;
        long total = 0;
        for (String j : jsons) total += utf8Len(j) + 1;   // +1 = 逗号
        if (total <= budget) return 0;
        int from = 0;
        // 至少留一条：宁可首屏超预算，也不能把最新消息裁没
        while (from < jsons.size() - 1 && total > budget) {
            total -= utf8Len(jsons.get(from)) + 1;
            from++;
        }
        return from;
    }

    /** UTF-8 编码长度（与响应体写出字节数同口径），避免整串 getBytes 的额外分配。 */
    static int utf8Len(String s) {
        int n = 0;
        for (int i = 0, len = s.length(); i < len; i++) {
            char c = s.charAt(i);
            if (c < 0x80) n += 1;
            else if (c < 0x800) n += 2;
            else if (Character.isHighSurrogate(c) && i + 1 < len && Character.isLowSurrogate(s.charAt(i + 1))) {
                n += 4;
                i++;
            } else n += 3;
        }
        return n;
    }

    /** 页内轮数（轮边界条数）。页首是上一轮尾巴时可能比"看起来的段数"少 1，这是有意口径。 */
    /**
     * 页内轮数（前端「已加载 X / Y 轮」的分子）。
     *
     * <p><b>必须与 {@code turnCount()}（分母）同一判据</b>，否则会出现"已加载 18 / 17 轮"这种
     * 分子超过分母的自相矛盾。分母已是渲染轨（{@code Message.isRenderTurn}），这里跟着走渲染轨。
     *
     * <p>注意它与切页判据 {@code cutTurns} 不同轨是<b>有意</b>的：{@code cutTurns} 用 UI 轨决定
     * 游标往哪推进（换成更严判据会改变每页装多少内容、影响已验收的首屏体积），
     * 而本方法只负责"这一页里有几轮是真人轮"。渲染轨是 UI 轨的子集，故两者都自洽。
     */
    static int countTurns(List<dev.harnessj.schema.Seq> asc) {
        int n = 0;
        if (asc != null) for (dev.harnessj.schema.Seq s : asc) if (s.renderTurn()) n++;
        return n;
    }

    /** turns：非法回默认，越界 clamp 到 [1, DEF_HISTORY_TURNS_MAX]，绝不放行 turns=99999 变成全表扫。 */
    static int clampTurns(String raw) {
        int v;
        try {
            v = raw == null || raw.isBlank() ? WebDefaults.DEF_HISTORY_TURNS : Integer.parseInt(raw.strip());
        } catch (NumberFormatException bad) {
            return WebDefaults.DEF_HISTORY_TURNS;
        }
        if (v <= 0) return WebDefaults.DEF_HISTORY_TURNS;
        return Math.min(v, WebDefaults.DEF_HISTORY_TURNS_MAX);
    }

    /**
     * 计时事件的读取条数：非法/缺省回 0，由 {@code TimingCollector.summary} 收敛到硬上限。
     * 刻意不在这里给默认值 —— 上限的真源在 store 侧（DEF_EVENT_SCAN_MAX），两处各设一份必然漂移。
     */
    static int clampLimit(String raw) {
        try {
            return raw == null || raw.isBlank() ? 0 : Math.max(0, Integer.parseInt(raw.strip()));
        } catch (NumberFormatException bad) {
            return 0;
        }
    }

    /** 游标 seq：非法/负数一律当 0（= 从最新一条开始），不做"猜意图"。 */
    static long clampCursor(String raw) {
        try {
            long v = raw == null || raw.isBlank() ? 0 : Long.parseLong(raw.strip());
            return Math.max(0, v);
        } catch (NumberFormatException bad) {
            return 0;
        }
    }

    /** 字节数说人话（/api/raw 拒绝过大响应时的提示文案）。 */
    private static String fmtBytes(int b) {
        return b < 1024 ? b + " 字节"
                : b < 1024 * 1024 ? String.format("%.1fKB", b / 1024.0)
                : String.format("%.1fMB", b / 1024.0 / 1024.0);
    }

    /**
     * 计量列：四档 token + 命中率 + 模型名（后端算好，页面只上色）。
     */
    private static String usageJson(Session s) {
        return "\"turns\":" + (s == null ? 0 : s.turns())
                + ",\"input\":" + (s == null ? 0 : s.inputTokens())
                + ",\"cacheRead\":" + (s == null ? 0 : s.cacheRead())
                + ",\"cacheWrite\":" + (s == null ? 0 : s.cacheWrite())
                + ",\"output\":" + (s == null ? 0 : s.outputTokens())
                + ",\"prompt\":" + (s == null ? 0 : s.promptTokens())
                + ",\"hit\":" + (s == null ? -1 : Math.round(s.cacheHitRate()))
                + ",\"model\":\"" + (s == null ? "" : esc(s.model())) + "\"";
    }

    /**
     * 上下文窗口快照（引擎每步两帧写 event 表，这里读回最后一条）。页面只拿数：
     * used/limit/watermark/guarded/estimated…，百分比与上色在前端算，口径全在后台 {@code ContextMeter}。
     *
     * @return {@code "ctx":{...}} 对象 JSON；该会话还没跑过（无快照）返回 {@code "ctx":null}
     */
    private String ctxJson(String sid) {
        String payload = sid == null ? null : app.store().latestEventPayload(sid, "context_window");
        return "\"ctx\":" + (payload == null || payload.isBlank() ? "null" : payload);
    }

    // ---------- helpers ----------

    private String defaultSession() {
        // listSessions 现在按用户在侧栏拖出来的顺序返回，故 findFirst = "列表第一条"（新会话建时
        // 落 MIN(ord)-1，仍在最上），不是旧的"最近更新"。对默认打开哪个会话而言两者等价可接受，
        // 且顺带让页面首屏跟着用户的自定义序走，不再随输出跳动。
        return app.store().listSessions().stream().filter(ServeCommand::isUserSession).findFirst()
                .map(Session::id).orElseGet(() -> {
                String id = CliDefaults.DEF_WEB_SESSION_PREFIX + System.currentTimeMillis();
                app.store().create(id, defaultWorkDir.toString(), CliDefaults.DEF_MOCK_MODEL);
                dev.harnessj.context.PromptComposer.reloadSkills(id, defaultWorkDir);
                return id;                });
    }

    public void start() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
        this.server = server;
        // 每请求一条虚拟线程；名字带序号，日志 [%t] 与 jstack 才能区分「哪条连接」（SSE 会长期占住一条）。
        server.setExecutor(Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("h-http-", 0).factory()));

        server.createContext("/", this::handleStatic);

        server.createContext("/api/sessions", ex -> {
            if ("POST".equals(ex.getRequestMethod())) {
                JsonNode b = body(ex);
                String id = CliDefaults.DEF_WEB_SESSION_PREFIX + System.currentTimeMillis();
                // 初值取「装配级工作区」而不是 user.dir：后者是启动 shell 的 pwd，
                // 在家目录敲一次 harness-j 就会让所有新会话永久落在 ~（实测踩过）。
                // 这里刻意不做「继承上一个会话的目录」——黏性会让误设的目录扩散到所有新会话，
                // 想换项目请在页面 /api/workdir 逐会话指定，或改 HARNESS_WORK_DIR 重启。
                String wd = defaultWorkDir.toString();
                app.store().create(id, wd,
                        app.store().listSessions().stream().filter(ServeCommand::isUserSession)
                                .findFirst().map(Session::model).orElse(CliDefaults.DEF_MOCK_MODEL));
                dev.harnessj.context.PromptComposer.reloadSkills(id, Path.of(wd));
                json(ex, 200, "{\"id\":\"" + id + "\"}");
                return;
            }
            StringBuilder sb = new StringBuilder("[");
            boolean first = true;
            // 挂起项按会话聚合一次即可：原先逐会话查要全表扫 2N 遍，侧栏轮询会把它打成热点
            Map<String, Integer> waitA = app.approvals().counts();
            Map<String, Integer> waitQ = app.questions().counts();
            for (Session s : app.store().listSessions()) {
                if (!isUserSession(s)) continue;
                if (!first) sb.append(',');
                first = false;
                // waiting = 审批数 + 提问数。缺了它，页面停在 A 会话时 B 会话的 question
                // 卡片推不到（SSE 按会话过滤）也查不到，人根本不知道有任务在等自己答完。
                int wa = waitA.getOrDefault(s.id(), 0);
                int wq = waitQ.getOrDefault(s.id(), 0);
                sb.append("{\"id\":\"").append(s.id()).append("\",\"title\":\"").append(esc(s.title()))
                        .append("\",\"workdir\":\"").append(esc(s.workDir()))
                        .append("\",").append(usageJson(s))
                        .append(",").append(ctxJson(s.id()))
                        .append(",\"waiting\":").append(wa + wq)
                        .append(",\"waitingApprovals\":").append(wa)
                        .append(",\"waitingQuestions\":").append(wq)
                        .append(",\"updated\":\"").append(s.updatedAt()).append("\"}");
            }
            json(ex, 200, sb.append(']').toString());
        });

        // 侧栏角标专用：比 /api/sessions 轻得多（不查 store、不算 ctx），供前端几秒一次轮询。
        // 为什么轮询而不是靠 SSE：SSE 的 clients filter 按 sessionId 匹配事件文本，页面停在 A 会话
        // 就收不到 B 会话的 PermissionAsked/QuestionAsked（服务端也不重送），跨会话感知只能靠拉。
        server.createContext("/api/waiting", ex -> {
            Map<String, Integer> a = app.approvals().counts();
            Map<String, Integer> q = app.questions().counts();
            java.util.Set<String> sids = new java.util.LinkedHashSet<>(a.keySet());
            sids.addAll(q.keySet());
            StringBuilder sb = new StringBuilder("{\"sessions\":{");
            boolean first = true;
            int total = 0;
            int orphan = 0;
            for (String sid : sids) {
                if (sid == null || sid.isEmpty()) continue;
                int wa = a.getOrDefault(sid, 0);
                int wq = q.getOrDefault(sid, 0);
                // 子智能体（sub-*）复用同一个 ApprovalManager 会发审批，但 Session 里没有
                // parentSessionId 可回溯，既进不了会话列表也无法折算到父会话（/api/pending 按
                // 精确 sid 查也查不到）→ 这类挂起在页面上无主。这里如实计入 orphan 并在
                // 侧栏提示，至少不再静默烂到超时。批准仍需回 CLI 用 /approve <id>。
                if (!isUserSessionId(sid)) {
                    orphan += wa + wq;
                    continue;
                }
                if (!first) sb.append(',');
                first = false;
                total += wa + wq;
                sb.append(jsonStr(sid)).append(":{\"approvals\":").append(wa)
                        .append(",\"questions\":").append(wq).append(",\"total\":").append(wa + wq).append('}');
            }
            sb.append("},\"total\":").append(total)
                    .append(",\"orphan\":").append(orphan)
                    // 搭这条轮询顺风车而不是新开一个接口：/api/waiting 每 8 秒一次、只遍历
                    // pending 内存表，是页面上最便宜的既有通道。多带一个 done 段就够让侧栏
                    // 在"停在 A 会话"时知道"B 答完了"——SSE 按会话过滤，跨会话只能靠拉。
                    .append(",\"done\":").append(doneJson())
                    .append(",\"doneTotal\":").append(doneCount())
                    .append(",\"serverNow\":").append(System.currentTimeMillis()).append('}');
            json(ex, 200, sb.toString());
        });

        // 「我看过了」：清掉某个会话的已完成提醒（前端切进该会话时调用）。
        // 与 /api/waiting 一样是纯内存态操作，不碰落库数据。
        server.createContext("/api/done", ex -> {
            JsonNode b = body(ex);
            String sid = b.path("session").asText("");
            clearDone(sid);
            json(ex, 200, "{\"ok\":true,\"session\":" + jsonStr(sid) + "}");
        });

        server.createContext("/api/stats", ex -> {
            String sid = query(ex, "session");
            Session s = sid == null ? null : app.store().session(sid).orElse(null);
            // 未选会话也回显装配级工作区，顶栏不会出现空白让人误判"目录丢了"
            String wd = s != null && s.workDir() != null && !s.workDir().isBlank()
                    ? s.workDir() : defaultWorkDir.toString();
            json(ex, 200, "{\"session\":\"" + esc(sid) + "\",\"workdir\":\""
                    + esc(wd) + "\"," + usageJson(s)
                    + "," + ctxJson(sid) + "}");
        });

        // 计时读数：正在跑的这一轮（现场 totalMs/分解/在飞工具）+ 本会话历史累计（跨 run）。
        // 页面刷新后靠 currentRun 接上「这句话已经等了多久」，靠 live 接上「哪个 bash 还在跑」——
        // 这两件事前端自己算不出来（RunStarted 时刻不落库、且刷新会丢掉本地秒表）。
        // app.timings() 为 null 时（未装配观测件）退回 {"ok":false}，让前端降级为本地 tick 而不是白屏。
        server.createContext("/api/timing", ex -> {
            String sid = query(ex, "session");
            dev.harnessj.observability.TimingCollector tc = app.timings();
            if (tc == null) {
                json(ex, 200, "{\"ok\":false,\"error\":\"timing 未装配（页面改用本地计时）\"}");
                return;
            }
            if (sid == null || sid.isBlank()) {
                json(ex, 200, "{\"ok\":true,\"session\":null,\"currentRun\":null,\"live\":[],\"summary\":null}");
                return;
            }
            int limit = clampLimit(query(ex, "limit"));
            json(ex, 200, "{\"ok\":true,\"session\":\"" + esc(sid) + "\""
                    + ",\"currentRun\":" + tc.currentRunJson(sid)
                    + ",\"live\":" + tc.inFlightJson(sid)
                    + ",\"serverNow\":" + System.currentTimeMillis()
                    + ",\"summary\":" + tc.summary(sid, limit) + "}");
        });

        // 工作目录：页面显示当前会话工作目录，并支持用户反复指定（对后续运行生效，运行中拒绝改）。
        server.createContext("/api/workdir", ex -> {
            if ("POST".equals(ex.getRequestMethod())) {
                JsonNode b = body(ex);
                String sid = b.path("session").asText("");
                String wd = b.path("workdir").asText("");
                if (sid.isBlank() || app.store().session(sid).isEmpty()) {
                    json(ex, 404, "{\"ok\":false,\"error\":\"会话不存在\"}");
                    return;
                }
                if (Boolean.TRUE.equals(busy.get(sid))) {
                    json(ex, 409, "{\"ok\":false,\"error\":\"会话正在运行，请先停止再切换工作目录\"}");
                    return;
                }
                String resolved = resolveWorkDirInput(wd);
                if (resolved == null) {
                    json(ex, 400, "{\"ok\":false,\"error\":\"工作目录不能为空\"}");
                    return;
                }
                Path p = Path.of(resolved);
                if (!Files.isDirectory(p)) {
                    json(ex, 400, "{\"ok\":false,\"error\":\"目录不存在或不是目录：" + esc(resolved) + "\"}");
                    return;
                }
                app.store().setWorkDir(sid, p.toAbsolutePath().normalize().toString());
                String now = app.store().session(sid).map(Session::workDir).orElse(resolved);
                dev.harnessj.context.PromptComposer.reloadSkills(sid, Path.of(now));
                json(ex, 200, "{\"ok\":true,\"session\":\"" + esc(sid) + "\",\"workdir\":\"" + esc(now) + "\"}");
                return;
            }
            String sid = query(ex, "session");
            String wd = sid == null ? "" : app.store().session(sid).map(Session::workDir).orElse("");
            if (wd.isBlank()) wd = defaultWorkDir.toString();   // 未选会话时回显装配值，页面不会显示空
            json(ex, 200, "{\"session\":\"" + esc(sid) + "\",\"workdir\":\"" + esc(wd)
                    + "\",\"exists\":" + Files.isDirectory(Path.of(wd)) + "}");
        });

        // 回滚：撤销本会话最近 N 轮对工作区的文件改动（影子 git 快照）。运行中拒绝，
        // 否则会与正在跑的 run 抢着写文件。与 CLI `harness revert` 同一套底层，
        // 只是这里给页面用、且必须把结构化结果回给前端展示。
        server.createContext("/api/revert", ex -> {
            JsonNode b = body(ex);
            String sid = b.path("session").asText("");
            if (sid.isBlank() || app.store().session(sid).isEmpty()) {
                json(ex, 404, "{\"ok\":false,\"error\":\"会话不存在\"}");
                return;
            }
            if (Boolean.TRUE.equals(busy.get(sid))) {
                json(ex, 409, "{\"ok\":false,\"error\":\"会话正在运行，请先停止再回滚\"}");
                return;
            }
            int steps = b.path("steps").asInt(1);
            if (steps < 1) steps = 1;
            boolean all = b.path("all").asBoolean(false);

            // 检查点收集与 CLI 共用一处实现（TouchedFiles.checkpoints），避免两边遍历逻辑漂移
            List<String> hashes = dev.harnessj.snapshot.TouchedFiles.checkpoints(app.store().messages(sid));
            if (hashes.isEmpty()) {
                json(ex, 200, "{\"ok\":false,\"error\":\"该会话没有快照记录（可能未开启快照或无 git）\"}");
                return;
            }
            int idx = hashes.size() - steps;
            if (idx < 0) idx = 0;
            String to = hashes.get(idx);

            // "null" 字面量与 CLI 侧同样要挡（历史落库把 null 目录写成字符串 "null"）
            Path wd = app.store().session(sid).map(Session::workDir)
                    .filter(w -> w != null && !w.isBlank() && !"null".equals(w))
                    .map(Path::of).orElse(defaultWorkDir);
            java.util.Set<Path> touched = all ? null
                    : dev.harnessj.snapshot.TouchedFiles.of(app.store().messages(sid), wd);
            if (!all && touched.isEmpty()) {
                json(ex, 200, "{\"ok\":false,\"error\":\"该会话没有通过 edit_file/write_file 改过文件，"
                        + "无内容可撤销（bash 产物不在识别范围，需要整仓回滚请传 all=true）\"}");
                return;
            }
            dev.harnessj.snapshot.SnapshotHook.RevertResult r =
                    app.snapshots().forSession(sid, wd).revert(sid, to, touched);
            if (!r.done()) {
                json(ex, 200, "{\"ok\":false,\"error\":" + jsonStr(r.reason() == null
                        ? "回滚未产生任何文件变化" : r.reason()) + "}");
                return;
            }
            log.info("/api/revert 完成 sid={} to={} 还原={} 删除={} 未动={}", sid,
                    to.substring(0, Math.min(8, to.length())), r.restored(), r.deleted(), r.skipped());
            json(ex, 200, "{\"ok\":true,\"session\":\"" + esc(sid) + "\",\"to\":\""
                    + esc(to.substring(0, Math.min(8, to.length()))) + "\",\"restored\":" + r.restored()
                    + ",\"deleted\":" + r.deleted() + ",\"skipped\":" + r.skipped()
                    + ",\"steps\":" + steps + "}");
        });

        // 会话改名：用户可反复修改，改名后以用户指定为准（首句自动命名只在默认名时生效，见引擎侧）。
        server.createContext("/api/rename", ex -> {
            JsonNode b = body(ex);
            String sid = b.path("session").asText("");
            String title = b.path("title").asText("").strip();
            if (sid.isBlank() || app.store().session(sid).isEmpty()) {
                json(ex, 404, "{\"ok\":false,\"error\":\"会话不存在\"}");
                return;
            }
            if (title.isEmpty()) {
                json(ex, 400, "{\"ok\":false,\"error\":\"名称不能为空\"}");
                return;
            }
            if (title.length() > 120) title = title.substring(0, 120);
            app.store().setTitle(sid, title);
            json(ex, 200, "{\"ok\":true,\"session\":\"" + esc(sid) + "\",\"title\":\"" + esc(title) + "\"}");
        });

        // 会话自定义顺序（侧栏拖拽）。整表提交而不是单条移动：
        // 拖一次只改一个位置的话，并发拖拽/中途丢包会让 ord 出现重复值，顺序就不可解释了；
        // 而前端手里本来就有完整可见列表，一次性写下全量序位最省事也最稳。
        // 只落序、不碰 updated —— 这正是"有新输出就不再自动置顶"的实现点。
        server.createContext("/api/sort", ex -> {
            JsonNode b = body(ex);
            JsonNode ids = b.path("ids");
            if (!ids.isArray() || ids.isEmpty()) {
                json(ex, 400, "{\"ok\":false,\"error\":\"ids 必须是非空数组\"}");
                return;
            }
            List<String> order = new ArrayList<>();
            for (JsonNode n : ids) {
                String v = n.asText("");
                if (!v.isBlank()) order.add(v);
            }
            if (order.isEmpty()) {
                json(ex, 400, "{\"ok\":false,\"error\":\"ids 全为空\"}");
                return;
            }
            app.store().setOrders(order);
            json(ex, 200, "{\"ok\":true,\"count\":" + order.size() + "}");
        });

        server.createContext("/api/delete", ex -> {
            JsonNode b = body(ex);
            String sid = b.path("session").asText("");
            if (Boolean.TRUE.equals(busy.get(sid))) {
                json(ex, 409, "{\"deleted\":false,\"error\":\"会话正在运行，请先停止\"}");
                return;
            }
            thinking.remove(sid);
            stopped.remove(sid);
            // 收尾提醒同样随会话作废：留着它，删掉的会话会在 /api/waiting 的 done 段里
            // 一直挂着一条"已完成"，而前端按会话 id 找节点渲染 → 侧栏再没有那个节点，
            // 角标虽然不会显形，推送却会照着这个不存在的会话弹一条出去。
            clearDone(sid);
            runPrompt.remove(sid);
            // 该会话的文件 CAS 基准一并清掉：不然删掉的会话条目会一直攒在进程级表里
            dev.harnessj.tool.builtin.FileStates.forgetSession(sid);
            // IM 绑定也必须跟着摘：chat→session 那张表只看映射不看库（ImBindings.peek 如此），
            // 留着它，这个 chat 之后发的每条消息都会落进一条不存在的会话 —— 表现为
            // 「机器人在飞书里突然再也不回话」，且没有任何报错。删除是 Web 侧发起的，
            // 所以由这里负责收尾（bindings 在未启用飞书时是空表，调它安全无副作用）。
            int freed = im == null ? 0 : im.forgetSession(sid);
            if (freed > 0) log.info("会话已删除，同步摘掉 {} 条 IM 绑定 sid={}", freed, sid);
            // 引擎侧的会话级计量缓存同步收尾（拆分评估 §D1③）：tokenRatios/limitOverrides 两个
            // per-session 缓存的生命周期 == 会话，删除是唯一清理点（limitOverrides 无真源，不钩就攒）。
            app.engine().onSessionDeleted(sid);
            // imFreed 只在真摘掉东西时才输出：未启用飞书时它恒为 0，多这一个字段就会让
            // /api/delete 的响应与接入飞书之前不再是逐字节一致（那是"可摘除"的验收试金石）。
            json(ex, 200, "{\"deleted\":" + app.store().deleteSession(sid) + ",\"session\":\"" + esc(sid)
                    + "\"" + (freed > 0 ? ",\"imFreed\":" + freed : "") + "}");
        });

        server.createContext("/api/asr-status", ex -> {
            AsrEngine.Status st = asr().status();
            json(ex, 200, "{\"ready\":" + st.ready() + ",\"engine\":\"" + esc(st.engine())
                    + "\",\"model\":\"" + esc(st.model()) + "\",\"reason\":\"" + esc(st.reason()) + "\"}");
        });

        // IM 网页应用（飞书侧边栏会话管理台）：一条 chat 一行的绑定视图 + 会话搜索/重命名/切换。
        // 渲染与动作全在 cli.im.ImConsole 里，本处只留这一个挂载点（CR-11.3：删掉这段即彻底摘除）。
        server.createContext("/api/im", ex -> {
            // im 字段在 server.start() 之后才由 mountIm() 赋值（端口要先定下来才能拼卡片链接），
            // 所以这里必须判空 —— 否则"启动瞬间有人打这个接口"会 NPE 成 500。
            dev.harnessj.cli.im.ImMount m = im;
            if (m == null) {
                json(ex, 200, "{\"ok\":false,\"mounted\":false,\"error\":\"IM 装配尚未完成\"}");
                return;
            }
            json(ex, 200, "POST".equals(ex.getRequestMethod())
                    ? m.consoleAction(body(ex))
                    : m.consoleOverview());
        });

        // 语音 → 文字：请求体就是音频裸字节（MediaRecorder 的 webm/opus 或 wav），识别结果只回填输入框
        server.createContext("/api/asr", ex -> {
            byte[] audio = ex.getRequestBody().readAllBytes();
            String mime = ex.getRequestHeaders().getFirst("Content-Type");
            String lang = query(ex, "lang");
            if (audio.length == 0) {
                json(ex, 400, "{\"error\":\"空音频\"}");
                return;
            }
            if (audio.length > Audio.MAX_BYTES) {
                json(ex, 413, "{\"error\":\"音频过大（上限 " + (Audio.MAX_BYTES / 1024 / 1024) + "MB）\"}");
                return;
            }
            long t0 = System.currentTimeMillis();
            try {
                String text = asr().transcribe(audio, mime, lang);
                json(ex, 200, "{\"text\":" + M.writeValueAsString(text)
                        + ",\"engine\":\"" + esc(asr().name()) + "\""
                        + ",\"ms\":" + (System.currentTimeMillis() - t0)
                        + ",\"bytes\":" + audio.length + "}");
            } catch (Exception e) {
                json(ex, 502, "{\"error\":" + M.writeValueAsString(String.valueOf(e.getMessage()))
                        + ",\"engine\":\"" + esc(asr().name()) + "\"}");
            }
        });

        // 分页历史（按「轮」切，长正文按 WebDefaults.DEF_HISTORY_MAX_CHARS 截断并标 cut/rawLen）。
        // 打开会话只取最新一页，上滑到接近顶部时带 before=oldest 取更早一页 —— 见实施方案 §3.5。
        server.createContext("/api/history", ex -> {
            String sid = query(ex, "session");
            if (sid == null || sid.isBlank() || app.store().session(sid).isEmpty()) {
                json(ex, 404, "{\"ok\":false,\"error\":\"会话不存在\"}");
                return;
            }
            // all=1：退回旧的「全量 + 裸数组」，仅供排障（新前端不使用）。先发后端再发前端时，
            // 它同时也是旧前端的续命通道，稳定后再摘。
            if ("1".equals(query(ex, "all"))) {
                long t0 = System.currentTimeMillis();
                List<Message> msgs = app.store().messages(sid);
                StringBuilder sb = new StringBuilder("[");
                for (int i = 0; i < msgs.size(); i++) {
                    if (i > 0) sb.append(',');
                    sb.append(MessageJson.toJson(msgs.get(i)));
                }
                log.warn("/api/history 命中 all=1 全量回退 sid={} msgs={} bytes={} ms={}"
                        + "（老前端在打新后端，或有人在排障；该路径不分页、不截断，会随轮次线性变慢）",
                        sid, msgs.size(), sb.length(), System.currentTimeMillis() - t0);
                json(ex, 200, sb.append(']').toString());
                return;
            }
            int turns = clampTurns(query(ex, "turns"));
            long before = clampCursor(query(ex, "before"));
            long t0 = System.currentTimeMillis();
            // 一次读满硬上限条数，再按轮切：cutTurns 保证结果必然 <= MAX_MSGS（"轮数超宽先截到此"），
            // 且切点尽量落在 USER 上，页边界不会把提问和它的执行过程切开。
            List<dev.harnessj.schema.Seq> win =
                    app.store().pageMessages(sid, before, WebDefaults.DEF_HISTORY_MAX_MSGS);
            HistoryPage p = pageOf(win, turns);
            List<dev.harnessj.schema.Seq> page = p.items();
            boolean hasMore = p.hasMore();
            long oldest = p.oldest();
            long newest = p.newest();
            int pageTurns = p.turns();

            // 先序列化到列表，再按字节闸门裁页。裁完才知道最终页体积，而 oldest/turns/hasMore
            // 都必须按**实际发出去**的内容回写 —— 否则前端拿到的 oldest 会指向一条没发出去的消息，
            // 下一页就永远取不回来（表现为"翻页翻不到头"）。
            List<String> jsons = new ArrayList<>(page.size());
            List<long[]> stats = new ArrayList<>(page.size());   // 逐条 {截断字段数, 最大 rawLen}
            for (dev.harnessj.schema.Seq s : page) {
                long[] c = new long[2];
                jsons.add(MessageJson.toHistoryJson(s.message(), s.value(),
                        WebDefaults.DEF_HISTORY_MAX_CHARS, c));
                stats.add(c);
            }
            int from = trimToBytes(jsons, WebDefaults.DEF_HISTORY_MAX_PAGE_BYTES);
            if (from > 0) {
                List<dev.harnessj.schema.Seq> kept = page.subList(from, page.size());
                oldest = kept.get(0).value();
                pageTurns = countTurns(kept);
                hasMore = true;   // 裁掉的是更老的部分，不是不存在 —— 留给下一页
                log.info("/api/history 页体积超闸门，从页首裁掉 {} 条 sid={} 闸门={} 裁后 msgs={}",
                        from, sid, WebDefaults.DEF_HISTORY_MAX_PAGE_BYTES, kept.size());
            }
            long[] cut = new long[2];  // 汇总只算实际发出的部分，否则排障时数字与现场对不上
            for (int i = from; i < stats.size(); i++) {
                cut[0] += stats.get(i)[0];
                if (stats.get(i)[1] > cut[1]) cut[1] = stats.get(i)[1];
            }
            StringBuilder sb = new StringBuilder("{\"session\":").append(jsonStr(sid)).append(",\"items\":[");
            for (int i = from; i < jsons.size(); i++) {
                if (i > from) sb.append(',');
                sb.append(jsons.get(i));
            }
            sb.append("],\"newest\":").append(newest)
                    .append(",\"oldest\":").append(oldest)
                    .append(",\"hasMore\":").append(hasMore)
                    .append(",\"turns\":").append(pageTurns)
                    .append(",\"totalMsgs\":").append(app.store().messageCount(sid))
                    .append(",\"totalTurns\":").append(app.store().turnCount(sid))
                    // maxChars 回传：页面显示的"共 N 字符"以此为准，杜绝前后端两套阈值漂移
                    .append(",\"maxChars\":").append(WebDefaults.DEF_HISTORY_MAX_CHARS)
                    .append('}');
            String body = sb.toString();
            // bytes 报真实 UTF-8 字节数（响应体就是这个）：早先用 body.length() 是 UTF-16 字符数，
            // 中文会话下比实际小近 4 成，会让人误判"闸门生效了"而其实没生效。
            log.info("/api/history sid={} before={} turns={} → msgs={} turns={} bytes={} hasMore={} trimmed={} ms={}",
                    sid, before, turns, jsons.size() - from, pageTurns, utf8Len(body), hasMore, from,
                    System.currentTimeMillis() - t0);
            // 每页汇总一条，别逐字段刷屏：这是"视图是否失真/页体积为何这么大"的唯一现场
            if (cut[0] > 0) {
                log.debug("/api/history 截断生效 sid={} fields={} maxRawLen={} 阈值={}",
                        sid, cut[0], cut[1], WebDefaults.DEF_HISTORY_MAX_CHARS);
            }
            json(ex, 200, body);
        });

        // 右缘速览栏的「全会话轮次索引」：一轮一行（提问首句 + 最终回答首句 + 轮首 seq）。
        // 与 /api/history 的分工：那边是"渲染用的正文页"（受轮数/条数/字节三道闸，一页 8 轮），
        // 这边是"索引"（一轮几行短文本、2000 条消息扫一次），所以速览能列出全部轮次，
        // 而不必把整条历史灌进 DOM。见 历史迭代/速览全量索引-实施方案。
        server.createContext("/api/rail", ex -> {
            String sid = query(ex, "session");
            if (sid == null || sid.isBlank() || app.store().session(sid).isEmpty()) {
                json(ex, 404, "{\"ok\":false,\"error\":\"会话不存在\"}");
                return;
            }
            int turns = clampRailTurns(query(ex, "turns"));
            long before = clampCursor(query(ex, "before"));
            long t0 = System.currentTimeMillis();
            List<dev.harnessj.schema.Seq> win =
                    app.store().pageMessages(sid, before, WebDefaults.DEF_RAIL_MAX_MSGS);
            RailPage p = railPageOf(railTurns(win, WebDefaults.DEF_RAIL_LEAD_CHARS), win, turns);
            List<RailTurn> rows = p.items();
            int kept = rows.size();
            StringBuilder sb = new StringBuilder("{\"session\":").append(jsonStr(sid))
                    .append(",\"turns\":[");
            for (int i = 0; i < kept; i++) {
                if (i > 0) sb.append(',');
                sb.append(railTurnJson(rows.get(i)));
            }
            sb.append("],\"oldest\":").append(p.oldest())
                    .append(",\"newest\":").append(p.newest())
                    .append(",\"hasMore\":").append(p.hasMore())
                    .append(",\"count\":").append(kept)
                    .append(",\"totalTurns\":").append(app.store().turnCount(sid))
                    .append(",\"maxChars\":").append(WebDefaults.DEF_RAIL_LEAD_CHARS)
                    .append('}');
            String body = sb.toString();
            log.info("/api/rail sid={} before={} turns={} → rows={} 扫描={} bytes={} hasMore={} ms={}",
                    sid, before, turns, kept, win.size(), utf8Len(body), p.hasMore(),
                    System.currentTimeMillis() - t0);
            json(ex, 200, body);
        });

        // 单条原文：截断视图点「展开全文/完整 diff」时按 seq 回源。整条消息返回（实现简单、
        // 单条上限由 ToolDefaults.DEF_TRUNCATE_MAX_BYTES=50KB 兜住），过大直接拒绝而不是吐巨型响应。
        server.createContext("/api/raw", ex -> {
            String sid = query(ex, "session");
            if (sid == null || sid.isBlank() || app.store().session(sid).isEmpty()) {
                json(ex, 404, "{\"ok\":false,\"error\":\"会话不存在\"}");
                return;
            }
            long seq = clampCursor(query(ex, "seq"));
            if (seq < 1) {
                json(ex, 400, "{\"ok\":false,\"error\":\"需要 seq（会话内游标，>=1）\"}");
                return;
            }
            // 借 msg_sid(session_id,seq) 索引点查：seq 严格小于 seq+1 的最近一条即为目标行
            List<dev.harnessj.schema.Seq> hit = app.store().pageMessages(sid, seq + 1, 1);
            if (hit.isEmpty() || hit.get(0).value() != seq) {
                log.warn("/api/raw 未命中 sid={} seq={}（消息可能已被删除或游标来自旧会话）", sid, seq);
                json(ex, 404, "{\"ok\":false,\"error\":\"消息不存在\"}");
                return;
            }
            String data = MessageJson.toJson(hit.get(0).message());
            int bytes = data.getBytes(StandardCharsets.UTF_8).length;
            if (bytes > WebDefaults.DEF_RAW_MAX_BYTES) {
                log.warn("/api/raw 过大拒绝 sid={} seq={} bytes={} 上限={}", sid, seq, bytes,
                        WebDefaults.DEF_RAW_MAX_BYTES);
                // 200 + error：让前端能在卡片位置显示提示，而不是抛异常打断展开动作
                json(ex, 200, "{\"seq\":" + seq + ",\"error\":"
                        + jsonStr("该条过大（" + fmtBytes(bytes) + "），已拒绝返回原文") + "}");
                return;
            }
            // data 是"JSON 文本"而非嵌套对象：前端 JSON.parse 一次即得消息，服务端不必二次建树
            json(ex, 200, "{\"seq\":" + seq + ",\"bytes\":" + bytes + ",\"data\":" + jsonStr(data) + "}");
        });

        server.createContext("/api/run", ex -> {
            JsonNode b = body(ex);
            String sid = b.path("session").asText(defaultSession());
            String prompt = b.path("prompt").asText("");
            // 慢思考开关：显式传参则记住；未传一律默认关闭（Web 端不跟随 CLI 的 --thinking）。
            if (b.has("thinking")) thinking.put(sid, b.get("thinking").asBoolean());
            boolean think = thinking.getOrDefault(sid, false);
            if (Boolean.TRUE.equals(busy.get(sid))) {
                // 运行中 → 注入（等价 CLI 的"已注入，引擎下一轮转向"）
                app.store().appendMessage(sid, Message.user(dev.harnessj.schema.Ids.next(), prompt));
                json(ex, 200, "{\"injected\":true,\"session\":\"" + sid + "\",\"thinking\":" + think + "}");
                return;
            }
            startRun(sid, prompt, think);
            json(ex, 200, "{\"started\":true,\"session\":\"" + sid + "\",\"thinking\":" + think + "}");
        });

        server.createContext("/api/stop", ex -> {
            JsonNode b = body(ex);
            String sid = b.path("session").asText("");
            stopped.add(sid);                     // 抑制"注入消息自动续跑"
            Ctx c = active.remove(sid);
            if (c != null) c.cancel("ui-stop");
            app.approvals().cancelSession(sid, "任务已停止");
            // 挂起中的提问也要停：否则 question 工具线程一直 park 到超时，run 不会真正结束。
            app.questions().cancelSession(sid, "任务已停止");
            json(ex, 200, "{\"stopped\":" + (c != null) + "}");
        });

        // 优雅停机：把所有数据落库后再退进程。给 harness-j-stop.sh / 运维页 / 脚本用。
        //
        // 为什么要有 HTTP 端点而不是只靠 SIGTERM：① bin/harness-j-stop.sh 的 kill 走的是
        // JVM shutdown hook 那条路，而 hook 里能做的事受"日志流还在不在"影响，见 RunLog.onExit；
        // ② 更关键的是**同步反馈** —— 页面/脚本需要知道"到底落全了没有"，SIGTERM 给不了这个答案，
        // 只能靠翻日志。本端点直接返回 flush 报告（每步 status + 耗时），一次调用就能判停得干净不干净。
        //
        // 允许 POST 也允许 GET：curl 手测时 GET 更快，而带副作用的接口规范上该 POST，故都收。
        server.createContext("/api/shutdown", ex -> {
            if (!"POST".equals(ex.getRequestMethod()) && !"GET".equals(ex.getRequestMethod())) {
                json(ex, 405, "{\"ok\":false,\"error\":\"method not allowed\"}");
                return;
            }
            // json() 声明 throws IOException，而 reply 是 Consumer（不允许受检异常）：
            // 浏览器在停机瞬间断开是常态，写不回不影响落库，故在回调里就地吞掉并留痕。
            shutdownNow(text -> {
                try {
                    json(ex, 200, text);
                } catch (IOException clientGone) {
                    log.debug("停机响应写回失败（收尾已完成）: {}", clientGone.toString());
                }
            });
        });

        server.createContext("/api/status", ex -> {
            String sid = query(ex, "session");
            boolean t = sid != null && thinking.getOrDefault(sid, false);
            json(ex, 200, "{\"busy\":" + Boolean.TRUE.equals(busy.get(sid)) + ",\"thinking\":" + t + "}");
        });

        server.createContext("/api/approve", ex -> {
            JsonNode b = body(ex);
            String id = b.path("id").asText("");
            // decision 缺省值原本是 "reject"：前端字段名写错/漏传会静默变成「拒绝」，
            // 而拒绝在 continueOnDeny=false 下等于终止整轮 —— 静默误杀。改为显式 400。
            String decision = b.path("decision").asText("");
            ApprovalManager.Reply r = switch (decision) {
                case "once" -> ApprovalManager.Reply.APPROVE_ONCE;
                case "always" -> ApprovalManager.Reply.APPROVE_ALWAYS;
                case "reject" -> ApprovalManager.Reply.REJECT;
                default -> null;
            };
            if (r == null || id.isBlank()) {
                json(ex, 400, "{\"resolved\":false,\"error\":\"需要 id 与 decision(once|always|reject)\"}");
                return;
            }
            // 越权校验：只能批准属于自己会话的审批（隔离要求）。不带 session 的老前端放行。
            String caller = b.path("session").asText("");
            String owner = app.approvals().owner(id);
            if (!caller.isBlank() && owner != null && !caller.equals(owner)) {
                log.warn("拒绝跨会话批准 id={} caller={} owner={}", id, caller, owner);
                json(ex, 403, "{\"resolved\":false,\"error\":\"该审批属于其它会话\"}");
                return;
            }
            app.approvals().resolve(id, r,
                    b.hasNonNull("tool") ? b.get("tool").asText() : null, null,
                    caller.isBlank() ? null : caller);
            json(ex, 200, "{\"resolved\":true}");
        });

        // 待审批可查：PermissionAsked 只在事件流里推一次，SSE 按会话过滤 + 每 5 分钟主动断流，
        // 错过就永久丢了（这就是「页面根本没收到审批」→ 15 分钟后整轮作废的成因）。
        // 页面在 boot / SSE 重连 / 切回会话三个时机主动拉这个接口重建卡片。
        server.createContext("/api/pending", ex -> {
            String sid = query(ex, "session");
            StringBuilder sb = new StringBuilder("{\"pending\":[");
            List<ApprovalManager.PendingApproval> ps = app.approvals().snapshot(sid);
            for (int i = 0; i < ps.size(); i++) {
                ApprovalManager.PendingApproval p = ps.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"id\":\"").append(esc(p.requestId()))
                        .append("\",\"session\":\"").append(esc(p.sessionId()))
                        .append("\",\"tool\":\"").append(esc(p.tool()))
                        .append("\",\"resource\":\"").append(esc(dev.harnessj.log.Redaction.truncate(p.resource(), 600)))
                        // reason 必带：卡片靠它说明「为什么被拦、建议记忆粒度」，缺了重放出来就是半残的
                        .append("\",\"reason\":\"").append(esc(dev.harnessj.log.Redaction.truncate(p.reason(), 300)))
                        .append("\",\"askedAt\":").append(p.askedAt())
                        .append(",\"deadlineAt\":").append(p.deadlineAt()).append('}');
            }
            // serverNow：前端据此折算时钟偏移，避免客户端时间不准把倒计时算成负数直接作废。
            sb.append("],\"count\":").append(ps.size());
            // 挂起提问一并重放：提问与审批同样只在 SSE 里推一次，刷新/切走再切回必须能重建卡片，
            // 否则用户看不到待答问题 → 120s 超时 → 半截答案被当"已答完"喂回模型（本轮白跑）。
            sb.append(",\"questions\":[");
            List<QuestionManager.PendingQuestion> qList = app.questions().snapshot(sid);
            for (int i = 0; i < qList.size(); i++) {
                QuestionManager.PendingQuestion q = qList.get(i);
                if (i > 0) sb.append(',');
                sb.append("{\"id\":\"").append(esc(q.requestId()))
                        .append("\",\"session\":\"").append(esc(q.sessionId()))
                        // questionsJson 里是模型原话，必然带换行与引号：走 JSON 转义，不能只用 esc() 糊掉
                        .append("\",\"questionsJson\":").append(jsonStr(q.questionsJson()))
                        // 已答内容一并回传：刷新页面后回填勾选，用户不必从头再答一遍
                        .append(",\"answers\":[").append(jsonList(q.answers())).append(']')
                        .append(",\"answered\":").append(q.answered())
                        .append(",\"total\":").append(q.total())
                        .append(",\"askedAt\":").append(q.askedAt())
                        .append(",\"deadlineAt\":").append(q.deadlineAt()).append('}');
            }
            sb.append("],\"questionCount\":").append(qList.size())
                    .append(",\"serverNow\":").append(System.currentTimeMillis()).append('}');
            json(ex, 200, sb.toString());
        });

        server.createContext("/api/answer", ex -> {
            JsonNode b = body(ex);
            var answers = new java.util.ArrayList<String>();
            b.path("answers").forEach(a -> answers.add(a.asText()));
            String id = b.path("id").asText("");
            // 越权校验同 /api/approve：别的会话不能替本会话作答。
            String caller = b.path("session").asText("");
            String owner = app.questions().owner(id);
            if (!caller.isBlank() && owner != null && !caller.equals(owner)) {
                log.warn("拒绝跨会话作答 id={} caller={} owner={}", id, caller, owner);
                json(ex, 403, "{\"answered\":false,\"complete\":false,\"error\":\"该提问属于其它会话\"}");
                return;
            }
            // 收齐才唤醒：只答了部分问题时 resolve 返回 false，引擎线程继续挂着等（这正是本次修复点）。
            boolean existed = app.questions().owner(id) != null;
            boolean complete = answers.isEmpty()
                    ? app.questions().answerNext(id, b.path("answer").asText(""))
                    : app.questions().resolve(id, answers);
            int remaining = app.questions().remaining(id);
            // answered=false = 该提问已终结（超时/被停止/重复提交），页面据此收起僵尸卡片
            json(ex, 200, "{\"answered\":" + existed + ",\"complete\":" + complete
                    + ",\"remaining\":" + remaining + "}");
        });

        // clients 已提为字段：/api/shutdown 要把挂着的 SSE 长连接一并摘掉，
        // 否则 server.stop(0) 之后它们还堵在 queue.poll 里，进程靠非守护线程挂着不退。
        // 收尾登记：RunDone 一到就记账，比页面任何渲染都早 —— 停在别的会话/别的标签页上的人
        // 靠它在下一次 8s 轮询里看到"那个会话答完了"，不必逐个点开查。
        // 订阅在 bus 层而不是塞进 startRun 的 finally：IM 入口（飞书卡片）与 CLI 起的 run
        // 同样会收尾，只有事件总线能一网打尽，否则页面会漏掉非本页发起的任务。
        app.bus().subscribe(dev.harnessj.event.Events.RunDone.class, e -> {
            // 先摘本轮指令再登记：done 表只留"该提醒谁"，指令本身没必要跨 run 挂着。
            recordDone(e.sessionId(), e.stopReason(), runPrompt.remove(e.sessionId()));
        });
        // 新一轮开工 → 上一轮的"已完成"提醒作废（否则跑新任务时侧栏还挂着旧绿勾，
        // 而 doneJson() 的 busy 过滤只在同一进程视角下可靠：并发跑别的会话时不该连带失效）。
        app.bus().subscribe(dev.harnessj.event.Events.RunStarted.class, e -> {
            clearDone(e.sessionId());
            if (e.prompt() != null && !e.prompt().isBlank()) runPrompt.put(e.sessionId(), e.prompt());
        });
        app.bus().subscribeAll(e -> {
            String line = eventJson(e);
            clients.forEach((q, filter) -> {
                if (filter.isEmpty() || line.contains("\"" + filter + "\"")) {
                    q.offer(line);
                }
            });
        });

        server.createContext("/api/event", ex -> {
            String sid = query(ex, "session");
            LinkedBlockingQueue<String> queue = new LinkedBlockingQueue<>(CliDefaults.DEF_SSE_QUEUE_SIZE);
            clients.put(queue, sid == null ? "" : sid);
            ex.getResponseHeaders().set("Content-Type", "text/event-stream");
            ex.getResponseHeaders().set("Cache-Control", "no-cache");
            ex.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            ex.sendResponseHeaders(200, 0);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(CliDefaults.DEF_SSE_HELLO.getBytes(StandardCharsets.UTF_8));
                long lastBeat = System.currentTimeMillis();
                while (System.currentTimeMillis() - lastBeat < CliDefaults.DEF_SSE_IDLE_TIMEOUT_MS) {
                    String line = queue.poll(CliDefaults.DEF_SSE_POLL_SEC, TimeUnit.SECONDS);
                    if (line != null) {
                        os.write(("data: " + line + "\n\n").getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        lastBeat = System.currentTimeMillis();
                    } else {
                        os.write(CliDefaults.DEF_SSE_BEAT.getBytes(StandardCharsets.UTF_8));
                        os.flush();
                        lastBeat = System.currentTimeMillis();
                    }
                }
            } catch (Exception clientGone) {
                /* 浏览器断开即清理 */
            } finally {
                clients.remove(queue);
            }
        });

        // 给收尾出口接上"怎么取消一个 run"。
        // 为什么由 serve 注入而不是写在 Assemble 里：取消动作要动 active/stopped 这两张
        // 本类私有表（还有 approvals/questions 的解挂），装配层看不见它们 —— 与 Runner 用 lambda
        // 交给 IM 是同一个理由：能力交出去、状态留在原地。
        app.ledger().bindCancel(sid -> {
            stopped.add(sid);
            Ctx c = active.remove(sid);
            if (c != null) c.cancel("process-stop");
            app.approvals().cancelSession(sid, "进程停机");
            app.questions().cancelSession(sid, "进程停机");
        });

        server.start();
        // 实际监听端口（port=0 时由系统分配）：IM 卡片上的「打开会话管理台」链接要用它。
        boundPort = server.getAddress().getPort();
        // 横幅是排查「会话目录为什么不是预期值」的第一现场，两个值必须分开打：
        //   work    = 新建会话的默认工作区（HARNESS_WORK_DIR / serve --dir）
        //   cwd     = 进程真实 pwd，决定 .harness 数据目录落哪（Assemble 用 user.dir 之外还派生 dataDir）
        // 两者不一致说明启动器没传工作区，多半是 Home 目录，快照会被自动关闭。
        String cwd = System.getProperty("user.dir");
        System.out.println("harness-j serve: http://localhost:" + port);
        System.out.println("  web:  " + webDir);
        System.out.println("  work: " + defaultWorkDir);
        System.out.println("  cwd:  " + cwd + (defaultWorkDir.toString().equals(cwd) ? "" : "   <-- 与工作区不一致"));
        System.out.println("  data: " + app.dataDir());
        if (isHomeDir(defaultWorkDir)) {
            System.out.println("  WARN  工作区=家目录，快照已关闭；建议在项目目录启动或设 HARNESS_WORK_DIR");
        }
        mountIm();
    }

    /**
     * IM 通道（飞书）挂载点——serve 里唯一与它有关的代码，删掉这半个方法即彻底摘除，
     * Web/CLI 行为一字不变（CR-11.3）。
     *
     * <p>Runner 在这里用 lambda 实现，是因为 busy/active/thinking/stopped 都是本类私有状态：
     * 开成 public 会让"同会话单 run"的约束失去保护（外部能绕过 busy 直接起 run），
     * 而 IM 侧又必须复用同一个 startRun 才有注入语义。故能力交出去、状态留在原地。
     */
    private void mountIm() {
        dev.harnessj.cli.im.Runner runner = new dev.harnessj.cli.im.Runner() {
            @Override
            public boolean run(String sessionId, String prompt, boolean thinking) {
                return startRun(sessionId, prompt, thinking);
            }

            @Override
            public void stop(String sessionId) {
                stopped.add(sessionId);                 // 与 /api/stop 同：抑制注入消息自动续跑
                Ctx c = active.remove(sessionId);
                if (c != null) c.cancel("im-stop");
                app.approvals().cancelSession(sessionId, "任务已停止（IM）");
                app.questions().cancelSession(sessionId, "任务已停止（IM）");
            }

            @Override
            public boolean busy(String sessionId) {
                return Boolean.TRUE.equals(busy.get(sessionId));
            }

            @Override
            public Boolean thinkingOf(String sessionId) {
                return sessionId == null ? null : thinking.get(sessionId);
            }

            @Override
            public void setThinking(String sessionId, boolean on) {
                thinking.put(sessionId, on);
            }

            @Override
            public String fallbackSession() {
                return defaultSession();
            }

            @Override
            public String ensureSession(String sessionId, String workDir) {
                if (app.store().session(sessionId).isPresent()) return sessionId;
                String wd = workDir == null || workDir.isBlank() ? defaultWorkDir.toString() : workDir;
                app.store().create(sessionId, wd,
                        app.store().listSessions().stream().filter(ServeCommand::isUserSession)
                                .findFirst().map(Session::model).orElse(CliDefaults.DEF_MOCK_MODEL));
                dev.harnessj.context.PromptComposer.reloadSkills(sessionId, Path.of(wd));
                return sessionId;
            }

            @Override
            public String defaultWorkDir() {
                return defaultWorkDir.toString();
            }
        };
        im = dev.harnessj.cli.im.ImMount.mount(runner, app.store(), app.bus(), app.approvals(),
                app.questions(), defaultWorkDir, app.dataDir());
        // 停机时先摘 IM —— 它是唯一会在收尾期间<b>新起 run</b> 的外部源，所以排 GATE 档
        // （早于"等在途 run 收尾"）。只在 enabled() 时注册：禁用态必须与没接飞书时逐字节一致
        // （CR-11.3 的可摘除试金石），不能让报告里凭空多出一个 im 步骤。
        if (im.enabled()) {
            // exitOnly 工厂兜住作用域判断（见 FlushCoordinator.exitOnly 的注释）：
            // unmount() 不可逆，若每轮 run-end 都跑，服务答完第一句话起飞书就永久收不到消息了。
            app.flusher().register(dev.harnessj.observability.FlushCoordinator.exitOnly(
                    "im-unmount",
                    dev.harnessj.observability.FlushCoordinator.Step.PHASE_GATE,
                    (deadlineMs, session) -> {
                        dev.harnessj.cli.im.ImMount m = im;
                        if (m != null) m.unmount();
                    }));
        }
        // 把真实监听地址交给 IM：会话列表卡片上的「打开会话管理台」按钮要用它拼链接。
        // 只能在 server 起来之后拿得到端口（port=0 时由系统分配），故放这里而不是构造期。
        im.setWebBase("http://127.0.0.1:" + boundPort);
        // 横幅刻意只在"配置启用过 IM"时才提它：禁用态必须零飞书字样——
        // 《20261218_飞书停用与禁用》的验收判据是"禁用态飞书日志/输出 0 行、Web/CLI 逐字节一致"，
        // 顺手加一行"提示你去配飞书"就会把那条试金石弄脏（每次启动都刷一行，看着像禁了但有副作用）。
        if (im.enabled()) {
            System.out.println("  im:   " + im.describe()
                    + " · 会话管理台 http://localhost:" + boundPort + "/im.html"
                    + (im.mounted() ? "" : "（未连上长连接，管理台仍可搜索/重命名）"));
        }
    }

    /**
     * 优雅停机：把在途 run 收敛、观测数据/日志/业务数据全部落库，再退进程。
     *
     * <h2>为什么顺序是这样</h2>
     * <ol>
     *   <li><b>先摘 IM</b>：飞书长连接是唯一会在收尾期间<b>新起 run</b> 的外部源。不先关掉，
     *       第 2 步刚等在途 run 结束，一条新消息又把 run 点起来 —— 收尾变成追不上的移动靶。</li>
     *   <li><b>置 {@link #shuttingDown} 抑制自动续跑</b>：serve 的"注入消息未消费就续跑下一轮"
     *       是正常语义，但停机时它会让 flush 的等待永远等不到 live 表变空。</li>
     *   <li><b>再 flush(PROCESS_EXIT)</b>：coordinator 内部按阶段跑
     *       等在途 run 收尾 → 封计时现场 → 刷日志 → 落退出记录 → 关日志流 → WAL 回放进主库。
     *       同步执行，所以返回时报告是<b>终态</b>，可以直接回给调用方。</li>
     *   <li><b>最后停 HTTP</b>：{@code stop(0)} 立刻断开发起的连接与在途 SSE，
     *       这样 JVM 里没有非守护线程挡着退出（executor 是虚拟线程，不 stop 会拖到 SSE 空闲超时）。</li>
     * </ol>
     *
     * <p>{@code System.exit} 会触发 shutdown hook，而 hook 里挂的是同一次 flush
     * （{@code Assemble} 用 {@code RunLog.onExit} 登记的）—— coordinator 对 PROCESS_EXIT 幂等，
     * 第二次直接跳过，不会写出两条退出记录。
     *
     * @param reply 把报告 JSON 回给调用方的回调（测试/内部调用可传只吞不发的实现）
     */
    void shutdownNow(java.util.function.Consumer<String> reply) {
        String json;
        try {
            json = shutdownAll();
        } catch (Throwable bad) {
            // 收尾本身炸了（理论上不该发生：每步都吞 Throwable）。如实回，但仍然要退出 ——
            // 停在一个"页面能开、但没人知道它是不是在收尾"的半死状态更糟。
            log.error(bad, "停机收尾异常，仍继续退出");
            json = "{\"ok\":false,\"error\":\"" + esc(String.valueOf(bad)) + "\"}";
        }
        // 停机结果当面回给触发者（页面/脚本）。走 stdout 而不是 log：此刻日志流已按收尾序关掉，
        // 而"停得干净不干净"是操作者必须立刻看到的东西 —— 属产品输出，不是诊断日志（CR-1.4）。
        System.out.println("[serve] stop flushed " + json);
        try {
            reply.accept(json);
        } catch (Throwable bad) {
            log.warn("停机响应写回失败（收尾已完成，不影响数据）: {}", bad.toString());
        }
        // 停 HTTP。0 = 不等在途请求：数据已经落完，剩下的只是连接。
        // 不 stop 的话在途 SSE 会堵到空闲超时（默认 5 分钟），远超 stop 脚本的 5s 强杀窗口。
        HttpServer sv = server;
        if (sv != null) {
            try {
                sv.stop(0);
            } catch (Throwable bad) {
                log.warn("HTTP server 停止异常: {}", bad.toString());
            }
        }
        // exit 0：停服是正常操作，不该把非零码留给外层脚本去判"启动失败"。
        System.exit(0);
    }

    /**
     * 只做收尾、<b>不退进程</b>的那一半。{@link #shutdownNow} 是它加上"停 HTTP + exit"。
     *
     * <p>拆开的理由是职责而不是测试：{@code System.exit} 属于端点处理器的决定（"页面点了停止按钮
     * 就把服务关掉"），而"把所有数据落库"是任何入口都该复用的能力 —— 将来 CLI 退出、
     * REPL 的 {@code /exit}、以及 shutdown hook 要的都只是这一半。
     *
     * @return 收尾报告 JSON（{@code ok/totalMs/steps}），可直接回给调用方
     */
    String shutdownAll() {
        long t0 = System.currentTimeMillis();
        if (shuttingDown) {
            // 幂等：重复请求不再跑第二遍收尾（coordinator 自己也会挡），但要把已有报告回出去，
            // 否则调用方拿到空响应会以为"没落库"。
            dev.harnessj.observability.FlushCoordinator.Report old = app.flusher().lastReport();
            log.warn("停机已在进行中，返回上次收尾结果");
            return old == null ? "{\"ok\":true,\"deduped\":true}"
                    : "{\"ok\":" + !old.degraded() + ",\"deduped\":true,\"totalMs\":" + old.totalMs()
                            + ",\"steps\":" + stepsJson(old) + "}";
        }
        shuttingDown = true;
        log.info("shutdown start busy={} sse={}", busy.size(), clients.size());
        // 统一收尾出口。IM 摘除、在途 run 的取消与等待、观测封存、日志刷/关、WAL 回放
        // 全在 coordinator 的步骤序里（见 Assemble.registerFlushSteps）。
        // 这里<b>不</b>再自己等一遍 active 清空：quiesce 步骤已经按预算等过（RunLedger.settle），
        // 等不到也会兜底封存 —— 再等一次只会把同一个预算花两遍，而对面 kill -9 的钟一直在走。
        app.flusher().flush(dev.harnessj.common.FlushScope.PROCESS_EXIT);
        long cost = System.currentTimeMillis() - t0;
        dev.harnessj.observability.FlushCoordinator.Report rep = app.flusher().lastReport();
        // shutdownMs（入口总耗时）与 totalMs（flush 自身耗时）都给：两者不等说明有步骤之外的开销，
        // 而"停机慢"绝大多数正是慢在这里（HTTP 线程排队、库被写锁占住）。
        String json = rep == null
                ? "{\"ok\":false,\"shutdownMs\":" + cost
                        + ",\"error\":\"flush 未产生报告（收尾步骤没注册上？）\"}"
                : "{\"ok\":" + !rep.degraded() + ",\"shutdownMs\":" + cost
                        + ",\"totalMs\":" + rep.totalMs() + ",\"steps\":" + stepsJson(rep) + "}";
        // 这里<b>不打</b> log：flush 序列末尾已把日志后端与文件流关掉，此刻 log.info 只会进控制台，
        // 形成"屏幕上有一条、会话日志里查不到"的错位 —— 比不打更容易骗到事后翻日志的人。
        // 进文件的权威记录已由 coordinator 在 PHASE_REPORT 打过（含 pending，且当时流还开着）。
        return json;
    }

    /** 报告步骤的结构化片段（手工拼而不引 Jackson：与 recordDone 等处同口径，避免序列化器改动字段名）。 */
    private static String stepsJson(dev.harnessj.observability.FlushCoordinator.Report rep) {
        StringBuilder sb = new StringBuilder("{");
        boolean first = true;
        for (dev.harnessj.observability.FlushCoordinator.Result r : rep.results()) {
            if (!first) sb.append(',');
            first = false;
            sb.append(jsonStr(r.name())).append(":{\"status\":").append(jsonStr(r.status()))
                    .append(",\"ms\":").append(r.ms());
            if (r.error() != null) sb.append(",\"error\":").append(jsonStr(r.error()));
            sb.append('}');
        }
        if (!rep.pending().isEmpty()) {
            if (sb.length() > 1) sb.append(',');   // 已有 steps 条目才补逗号（sb 起始是 "{"）
            sb.append("\"pending\":[");
            for (int i = 0; i < rep.pending().size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(jsonStr(rep.pending().get(i)));
            }
            sb.append(']');
        }
        return sb.append('}').toString();
    }

    private static boolean isHomeDir(Path p) {
        return p.toAbsolutePath().equals(Path.of(RepoPaths.home()).toAbsolutePath());
    }

    private AsrEngine asr() {
        AsrEngine a = asr;
        if (a == null) {
            synchronized (this) {
                if (asr == null) asr = AsrFactory.fromEnv(Assemble::conf);
                a = asr;
            }
        }
        return a;
    }

    /**
     * busy 跟踪 + EOF 兜底续跑（与 CLI startRun 同逻辑）。
     */
    /**
     * 起一轮，或（会话正忙时）把消息落库注入。
     *
     * @return true=新起了 run；false=会话已在跑，prompt 已作为注入消息落库。
     *         返回值是给 IM 入口用的（{@code Runner.run}）——它必须如实告诉用户"开工了"
     *         还是"已注入下一轮"，否则人在群里连发两条会以为两条都在跑。
     */
    private boolean startRun(String sid, String prompt, boolean think) {
        // 同会话必须单 run：busy 原先是「先 put 再起线程」，两次 /api/run 撞进来就会
        // 并发跑两个同名线程 h-run-<sid>，active.put 互相覆盖 —— 前一个 run 的 Ctx
        // 再也拿不到，/api/stop 停不掉它（实测 11:13:12 与 11:16:31 存在重叠窗口）。
        // 用 compute 原子占位；已占用时把消息落库注入，交给正在跑的 run 下一轮转向。
        // 停机闸门：收尾期间<b>不再起新 run</b>，但 prompt 必须照常落库（这正是本次需求的落点之一：
        // "进程 stop 时把所有数据落库"包含了"停机瞬间收到的那条指令"）。
        // 返回 false 与"会话正忙走注入"同口径 —— 调用方（IM/Web）据此说"已排入队列"而不是谎报"开工了"，
        // 而消息本身已在库里，下次启动接得上（引擎每轮从 store 重载历史）。
        // 不拦住的话：flush 刚把在途 run 等干净，这条新 run 又把 live 表填上，
        // 收尾变成追不上的移动靶，最后被 harness-j-stop.sh 的 kill -9 掐死。
        if (shuttingDown) {
            if (prompt != null && !prompt.isBlank()) {
                app.store().appendMessage(sid, Message.user(dev.harnessj.schema.Ids.next(), prompt));
            }
            log.warn("停机中拒绝新 run（消息已落库待下次启动消费）sid={}", sid);
            return false;
        }
        boolean[] started = {false};
        busy.compute(sid, (k, running) -> {
            if (Boolean.TRUE.equals(running)) return running;
            started[0] = true;
            return Boolean.TRUE;
        });
        if (!started[0]) {
            if (prompt != null && !prompt.isBlank()) {
                app.store().appendMessage(sid, Message.user(dev.harnessj.schema.Ids.next(), prompt));
            }
            return false;   // 已在跑：这条 prompt 走的是"注入"，不是新 run
        }
        Ctx runCtx = Ctx.background();
        active.put(sid, runCtx);
        Thread.ofVirtual().name("h-run-" + sid).start(() -> {
            RunLog.setSession(sid); // serve 多会话：本线程输出落到 harness-<sid>.log
            try {
                AgentEngine.RunResult r = app.engine().run(runCtx, sid, prompt, think);
                System.out.println("[serve] done " + sid + " " + r.stopReason() + " turns=" + r.turns());
            } catch (Throwable t) {
                // 原先只 catch(Exception)：Error 会逃逸（实测 NoClassDefFoundError 打死 run 线程），
                // 结果「■ 结束」与 [serve] done 一个都不打 —— 全日志 176 次 run start 只有 98 次 done。
                log.error(t, "serve run 失败 sid={}", sid);
            } finally {
                try {
                    RunLog.clearSession();
                    active.remove(sid);
                    busy.put(sid, false);
                    // 用户主动停止 → 不自动续跑；否则若注入消息未被消费 → 续跑
                    // shuttingDown 也必须在此拦住：停机收尾正等着 live 表变空，
                    // 续跑一个"没人会看的下一轮"会把 flush 的等待预算整段烧掉，最后被 kill -9。
                    if (!shuttingDown && !stopped.remove(sid) && hasUnanswered(sid)) {
                        startRun(sid, null, think);
                    }
                } catch (Throwable fatal) {
                    // finally 里再抛会让上面的 busy=false 失去意义（run 永久占位）；兜底释放。
                    busy.put(sid, false);
                    log.error(fatal, "serve run finally 收尾失败 sid={}", sid);
                }
            }
        });
        return true;
    }

    private boolean hasUnanswered(String sid) {
        String lastUser = null, lastAssistant = null;
        for (Message m : app.store().messages(sid)) {
            if (m.role() == Message.Role.USER && !m.isObservation()) lastUser = m.id();
            if (m.role() == Message.Role.ASSISTANT) lastAssistant = m.id();
        }
        return lastUser != null && (lastAssistant == null || lastUser.compareTo(lastAssistant) > 0);
    }

    private void handleStatic(com.sun.net.httpserver.HttpExchange ex) throws IOException {
        String p = URLDecoder.decode(ex.getRequestURI().getPath(), StandardCharsets.UTF_8);
        if (p.startsWith("/api/")) {
            json(ex, 404, "{\"error\":\"no such api\"}");
            return;
        }
        if ("/".equals(p)) p = "/index.html";
        Path f = webDir.resolve(p.substring(1)).normalize();
        if (!f.startsWith(webDir) || !Files.isRegularFile(f)) {
            byte[] b = ("404: 前端页面未找到。webDir=" + webDir + "，请用 HARNESS_WEB_DIR 指定。").getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(404, b.length);
            ex.getResponseBody().write(b);
            ex.close();
            return;
        }
        String ct = switch (suffix(f)) {
            case "html" -> "text/html; charset=utf-8";
            case "js" -> "text/javascript; charset=utf-8";
            case "css" -> "text/css; charset=utf-8";
            case "svg" -> "image/svg+xml";
            default -> "application/octet-stream";
        };
        byte[] b = Files.readAllBytes(f);
        ex.getResponseHeaders().set("Content-Type", ct);
        // 前端是本地迭代中的静态文件：禁止启发式缓存，避免刷新拿到旧的 js/*.js。
        // 按 webDir 取任意路径 + 上面那张后缀表，已足以直接伺服 ES Module（import 无需构建）。
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }
}
