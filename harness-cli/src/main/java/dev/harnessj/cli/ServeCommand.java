package dev.harnessj.cli;

import dev.harnessj.common.CliDefaults;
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
 * GET  /                    前端页面（webDir 默认 ../harness-h5 或 $HARNESS_WEB_DIR）
 * GET  /sessions            会话列表（含 turns/input/cacheRead/cacheWrite/output/hit/ctx）
 * GET  /stats?session=      会话累计计量（轮次 + 四档 token + 缓存命中率，服务端持久化）+ 上下文窗口快照 ctx
 * POST /delete {session}    删除会话（连消息/事件/任务/待办一起清；运行中的会话拒绝删）
 * GET  /api/asr-status      当前 ASR 后端可用性 {ready,engine,model,reason}
 * POST /api/asr             音频裸字节 → {text}（识别结果只回填输入框，不进消息历史）
 * POST /sessions {title?}   新建会话
 * GET  /history?session=    全量消息（parts 结构化 JSON，首屏渲染）
 * POST /run {session,prompt,thinking?} 空闲→开跑 started:true；运行中→落库注入 injected:true（引擎下一轮转向）
 * GET  /status?session=      {busy, thinking} —— 页面刷新后恢复按钮状态
 * POST /stop {session}      取消当前 run（状态安全落库）
 * GET  /api/workdir?session=     当前会话工作目录 {session,workdir,exists}
 * POST /api/workdir {session,workdir}  指定/切换会话工作目录（可反复；运行中拒绝）
 * POST /api/rename {session,title}     会话改名（可反复；以用户指定为准）
 * POST /approve {id,decision:once|always|reject,tool?}
 * POST /answer {id,answers:[..]|answer,session?}  按题序累加；收齐全部问题才唤醒引擎
 * GET  /api/pending?session=   挂起审批 pending[] + 挂起提问 questions[]（可重放）
 * GET  /event[?session=]    SSE 流（TextDelta/ThinkingDelta/ToolCallStarted/Done、PermissionAsked/RunDone...）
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
    private volatile AsrEngine asr;   // 懒建：首个语音请求到达时才决定后端

    public ServeCommand(int port, String webDirArg) {
        this(port, webDirArg, null);
    }

    /**
     * @param workDirArg 装配级工作区（新建会话的默认目录）。null/空 = 沿用 {@code user.dir}。
     *                   这里必须由调用方（bin/harness-j）显式给，否则「在家目录误启动一次」就会
     *                   永久污染之后所有新建会话的 workdir——实测踩过，页面新会话全落在 /Users/apple。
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

    private static Path resolveWebDir(String arg, Path workDir) {
        if (arg != null && !arg.isBlank()) return Path.of(arg);
        Path guess = workDir.resolveSibling(CliDefaults.DEF_WEB_DIR_SIBLING).normalize();
        if (Files.isDirectory(guess)) return guess;
        return Path.of(CliDefaults.DEF_FALLBACK_WEB_DIR);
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
        if (s.equals("~") || s.startsWith("~/") || s.startsWith("~" + java.io.File.separator)) {
            s = System.getProperty("user.home") + s.substring(1);
        }
        return s;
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
        return app.store().listSessions().stream().filter(ServeCommand::isUserSession).findFirst()
                .map(Session::id).orElseGet(() -> {
                String id = CliDefaults.DEF_WEB_SESSION_PREFIX + System.currentTimeMillis();
                app.store().create(id, defaultWorkDir.toString(), CliDefaults.DEF_MOCK_MODEL);
                dev.harnessj.context.PromptComposer.reloadSkills(id, defaultWorkDir);
                return id;                });
    }

    public void start() throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress(port), 0);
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
                    .append(",\"serverNow\":").append(System.currentTimeMillis()).append('}');
            json(ex, 200, sb.toString());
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

        server.createContext("/api/delete", ex -> {
            JsonNode b = body(ex);
            String sid = b.path("session").asText("");
            if (Boolean.TRUE.equals(busy.get(sid))) {
                json(ex, 409, "{\"deleted\":false,\"error\":\"会话正在运行，请先停止\"}");
                return;
            }
            thinking.remove(sid);
            stopped.remove(sid);
            // 该会话的文件 CAS 基准一并清掉：不然删掉的会话条目会一直攒在进程级表里
            dev.harnessj.tool.builtin.FileStates.forgetSession(sid);
            json(ex, 200, "{\"deleted\":" + app.store().deleteSession(sid) + ",\"session\":\"" + esc(sid) + "\"}");
        });

        server.createContext("/api/asr-status", ex -> {
            AsrEngine.Status st = asr().status();
            json(ex, 200, "{\"ready\":" + st.ready() + ",\"engine\":\"" + esc(st.engine())
                    + "\",\"model\":\"" + esc(st.model()) + "\",\"reason\":\"" + esc(st.reason()) + "\"}");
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

        server.createContext("/api/history", ex -> {
            String sid = query(ex, "session");
            var msgs = app.store().messages(sid);
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < msgs.size(); i++) {
                if (i > 0) sb.append(',');
                sb.append(MessageJson.toJson(msgs.get(i)));
            }
            json(ex, 200, sb.append(']').toString());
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

        Map<LinkedBlockingQueue<String>, String> clients = new ConcurrentHashMap<>();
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

        server.start();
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
    }

    private static boolean isHomeDir(Path p) {
        return p.toAbsolutePath().equals(Path.of(System.getProperty("user.home")).toAbsolutePath());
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
    private void startRun(String sid, String prompt, boolean think) {
        // 同会话必须单 run：busy 原先是「先 put 再起线程」，两次 /api/run 撞进来就会
        // 并发跑两个同名线程 h-run-<sid>，active.put 互相覆盖 —— 前一个 run 的 Ctx
        // 再也拿不到，/api/stop 停不掉它（实测 11:13:12 与 11:16:31 存在重叠窗口）。
        // 用 compute 原子占位；已占用时把消息落库注入，交给正在跑的 run 下一轮转向。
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
            return;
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
                    if (!stopped.remove(sid) && hasUnanswered(sid)) startRun(sid, null, think);
                } catch (Throwable fatal) {
                    // finally 里再抛会让上面的 busy=false 失去意义（run 永久占位）；兜底释放。
                    busy.put(sid, false);
                    log.error(fatal, "serve run finally 收尾失败 sid={}", sid);
                }
            }
        });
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
        // 前端是本地迭代中的静态文件：禁止启发式缓存，避免刷新拿到旧 app.js。
        ex.getResponseHeaders().set("Cache-Control", "no-cache");
        ex.sendResponseHeaders(200, b.length);
        ex.getResponseBody().write(b);
        ex.close();
    }
}
