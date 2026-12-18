package dev.harnessj.cli.im;

import dev.harnessj.common.CliDefaults;
import dev.harnessj.im.ImCard;
import dev.harnessj.im.ImChannel;
import dev.harnessj.im.ImConfig;
import dev.harnessj.im.ImHost;
import dev.harnessj.im.ImInbound;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.QuestionManager;
import dev.harnessj.schema.Message;
import dev.harnessj.store.Session;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * IM 通道 → harness 引擎的桥接器（实现契约层的 {@link ImHost}）。
 *
 * <p>本类是飞书（以及将来的其它 IM）进入 harness 的唯一入口，做四件事：
 * 路由入站（指令 / 新任务 / 运行中注入）、渲染只读视图（会话列表 / 历史 / 状态）、
 * 推送待办（审批与提问卡片）、以及把卡片按钮动作翻译回 {@code ApprovalManager}/{@code QuestionManager}。
 *
 * <p><b>它不碰引擎</b>：所有"跑一轮"的诉求都经 {@link Runner} 交回 ServeCommand，
 * 于是 busy/active/thinking 这些单 run 约束只有一处实现（详见 Runner 的说明）。
 *
 * <p><b>生命周期</b>：只在配置启用且发现到通道实现时被创建；关闭时 {@link #stop()} 幂等收尾。
 * 本类任何异常都不该冒泡到 serve —— 对外只影响 IM，对内不能带崩会话。
 */
public final class ImBridge implements ImHost {

    private static final dev.harnessj.log.Log log = dev.harnessj.log.Logs.get(ImBridge.class);

    private final Runner runner;
    private final dev.harnessj.store.SessionStore store;
    private final ApprovalManager approvals;
    private final QuestionManager questions;
    private final ImConfig cfg;
    private final ImBindings bindings;
    private volatile ImChannel channel;
    /** 是否连"无正文的收尾汇总"也推一条（默认否，避免刷屏）。 */
    private volatile boolean verbosePush;

    /** 已推过审批/提问卡片的 requestId，避免兜底轮询重复推送。 */
    private final Map<String, String> pushedAsks = new ConcurrentHashMap<>();
    /** requestId → 卡片消息 id，用于点完后原地刷成"已处理"。 */
    private final Map<String, String> askCards = new ConcurrentHashMap<>();

    ImBridge(Runner runner, dev.harnessj.store.SessionStore store, ApprovalManager approvals,
             QuestionManager questions, ImConfig cfg, ImBindings bindings) {
        this.runner = runner;
        this.store = store;
        this.approvals = approvals;
        this.questions = questions;
        this.cfg = cfg;
        this.bindings = bindings;
    }

    void attach(ImChannel channel) {
        this.channel = channel;
    }

    @Override
    public ImConfig config() {
        return cfg;
    }

    // ==================== 入站路由 ====================

    @Override
    public void onMessage(ImInbound in) {
        if (in == null || in.chatId() == null) return;
        try {
            // 群聊里没 @ 机器人的一律不看（SDK 的 policy 也会挡，但 requireMention=false 时它会放行，
            // 这里再兜一道：否则群里别人聊天我们也会去跑一轮，费用与误触发都很可怕）。
            if (in.isGroup() && cfg.requireMention() && !in.mentionedBot()) return;

            String sid = sessionOf(in.chatId());
            if (sid == null) return;

            String text = in.payload();
            if (text.isEmpty()) {
                reply(in.chatId(), "我看不懂这条消息（可能是图片/文件）。可以直接发文字指令，"
                        + "或发 /help 看支持哪些命令。");
                return;
            }
            if (text.startsWith("/")) {
                handleCommand(in, sid, text);
                return;
            }
            // 纯文本 = 发新指令：忙则注入，空则起 run（与 Web 的 /api/run 完全同一入口）。
            boolean started = runner.run(sid, text, Boolean.TRUE.equals(runner.thinkingOf(sid)));
            reply(in.chatId(), started
                    ? "已开工（会话 " + sid + "）。跑完我会把结果贴回来；期间再发消息即为追加指令。"
                    : "该会话正在跑，你的消息已注入，模型会在下一轮看到它。");
        } catch (Throwable t) {
            log.error(t, "IM 入站处理失败 chat={}", in.chatId());
            safeReply(in.chatId(), "处理这条消息时出错了：" + brief(t));
        }
    }

    /** 斜杠指令。命令集与 CLI/Web 保持同源语义（不做第二套规则）。 */
    private void handleCommand(ImInbound in, String sid, String text) {
        String[] tok = text.substring(1).split("\\s+");
        String cmd = tok.length == 0 ? "" : tok[0].toLowerCase();
        String arg = tok.length > 1 ? text.substring(1 + cmd.length() + 1).trim() : "";

        switch (cmd) {
            case "help" -> replyMd(in.chatId(), help());
            case "status" -> replyMd(in.chatId(), statusText(sid));
            case "sessions", "ls" -> sendSessions(in.chatId(), sid);
            case "history", "h" -> sendHistory(in.chatId(), sid, arg);
            case "switch" -> doSwitch(in.chatId(), arg);
            case "new" -> doNew(in.chatId());
            case "stop" -> {
                runner.stop(sid);
                reply(in.chatId(), "已请求停止会话 " + sid + "（挂起的审批/提问同时作废）。");
            }
            case "thinking" -> {
                boolean on = !arg.equalsIgnoreCase("off") && !arg.equalsIgnoreCase("false");
                runner.setThinking(sid, on);
                reply(in.chatId(), "会话 " + sid + " 的慢思考已" + (on ? "开启" : "关闭") + "。");
            }
            case "dir" -> doDir(in.chatId(), sid, arg);
            case "approve" -> doApprove(in, sid, arg, true);
            case "reject" -> doApprove(in, sid, arg, false);
            case "answer" -> doAnswer(in, sid, arg);
            case "pending", "todo" -> sendPending(in.chatId());
            case "compact" -> {
                boolean started = runner.run(sid, "/compact", Boolean.TRUE.equals(runner.thinkingOf(sid)));
                reply(in.chatId(), started ? "已触发上下文压缩。" : "会话正忙，压缩指令已注入下一轮。");
            }
            default -> reply(in.chatId(), "不认识的指令 /" + cmd + "。发 /help 看支持列表。");
        }
    }

    private String help() {
        return """
                **harness-j 可用指令**
                /status — 当前会话状态
                /sessions — 历史会话列表（可切换）
                /history [轮数] — 最近几轮摘要，默认 %d 轮
                /new — 新建并切到一条会话
                /switch <会话序号或 id> — 切会话
                直接发文字 — 发新指令；会话正忙时自动作为追加消息注入
                /stop — 停止当前会话
                /thinking on|off — 慢思考开关
                /dir <绝对路径> — 改本会话工作区
                /pending — 待我处理（审批+提问）
                /approve <id> [always] · /reject <id> — 审批文本口令兜底
                /answer <id> <回答> — 回答模型提问
                /compact — 手动压缩上下文
                """.formatted(cfg.historyTurns());
    }

    private String statusText(String sid) {
        Session s = store.session(sid).orElse(null);
        Map<String, Integer> ac = approvals.counts();
        Map<String, Integer> qc = questions.counts();
        return ImCard.of("会话状态")
                .template(runner.busy(sid) ? ImCard.T_WARN : ImCard.T_INFO)
                .kv("会话", sid)
                .kv("标题", s == null ? "(未落库)" : (s.title() == null || s.title().isBlank() ? "—" : s.title()))
                .kv("工作区", s == null || s.workDir() == null ? runner.defaultWorkDir() : s.workDir())
                .kv("模型", s == null ? "—" : s.model())
                .kv("轮次", s == null ? 0 : s.turns())
                .kv("花费", s == null ? "$0" : String.format(java.util.Locale.ROOT, "$%.4f", s.totalCost()))
                .kv("运行中", runner.busy(sid) ? "是" : "否")
                .kv("慢思考", Boolean.TRUE.equals(runner.thinkingOf(sid)) ? "开" : "关")
                .kv("等待审批", ac.getOrDefault(sid, 0))
                .kv("等待回答", qc.getOrDefault(sid, 0))
                .kv("通道", channel == null ? "未启用" : channel.describe())
                .kv("绑定数", bindings.size())
                .build()
                .asText();
    }

    // ==================== 会话归属 ====================

    /** chat → session；没有就建一条并绑定（落盘，跨重启复用）。 */
    private String sessionOf(String chatId) {
        String workDir = runner.defaultWorkDir();
        return bindings.resolve(chatId, () -> {
            String id = ImBindings.sessionIdFor(chatId);
            // id 撞上已有会话（比如同 id 的会话已被删除但 store 仍有残留）时退回默认会话，
            // 宁可共用一条也别在 IM 侧造出无主会话。
            if (store.session(id).isPresent()) return id;
            return runner.ensureSession(id, workDir);
        });
    }

    private void doNew(String chatId) {
        String id = ImBindings.sessionIdFor(chatId + "-" + (System.currentTimeMillis() % 100000));
        String sid = runner.ensureSession(id, runner.defaultWorkDir());
        bindings.rebind(chatId, sid);
        reply(chatId, "已新建并切换到会话 " + sid + "。直接发文字即可开始。");
    }

    private void doSwitch(String chatId, String arg) {
        if (arg.isBlank()) {
            sendSessions(chatId, bindings.peek(chatId));
            return;
        }
        List<Session> user = ImView.userSessions(store, cfg.sessionListLimit());
        String target = null;
        if (arg.matches("\\d+")) {
            int i = Integer.parseInt(arg) - 1;
            if (i >= 0 && i < user.size()) target = user.get(i).id();
        }
        if (target == null && store.session(arg).isPresent()) target = arg;
        if (target == null) {
            // 再试一次标题匹配（人在手机上打不全 id）
            for (Session s : user) {
                if (s.title() != null && s.title().contains(arg)) {
                    target = s.id();
                    break;
                }
            }
        }
        if (target == null) {
            reply(chatId, "没找到会话「" + arg + "」。发 /sessions 看列表（用序号切换最省事）。");
            return;
        }
        bindings.rebind(chatId, target);
        reply(chatId, "已切到会话 " + target + "。");
    }

    private void doDir(String chatId, String sid, String arg) {
        if (arg.isBlank()) {
            reply(chatId, "当前工作区：" + store.session(sid).map(Session::workDir).orElse(runner.defaultWorkDir())
                    + "\n用法：/dir /绝对路径");
            return;
        }
        Path p = ImView.expandPath(arg);
        if (p == null || !Files.isDirectory(p)) {
            reply(chatId, "目录不存在或不是目录：" + arg + "\n（需要绝对路径，且已在工作区白名单内）");
            return;
        }
        if (!p.toAbsolutePath().normalize().startsWith(Path.of(runner.defaultWorkDir()).toAbsolutePath().normalize())
                && !p.toAbsolutePath().normalize().startsWith(Path.of(System.getProperty("user.home")))) {
            // 与 Web 的 /api/workdir 同一道闸：避免一条群消息把工作区指到 / 或别人的家目录。
            reply(chatId, "为安全起见只允许切到 " + runner.defaultWorkDir() + " 或家目录之下。");
            return;
        }
        store.setWorkDir(sid, p.toString());
        dev.harnessj.context.PromptComposer.reloadSkills(sid, p);
        reply(chatId, "会话 " + sid + " 的工作区已设为 " + p);
    }

    // ==================== 只读视图 ====================

    private void sendSessions(String chatId, String currentSid) {
        try {
            List<Session> user = ImView.userSessions(store, cfg.sessionListLimit());
            String now = currentSid == null ? "" : currentSid;   // 入参已是 sessionId（各调用点保证）
            ImCard.Builder b = ImCard.of("历史会话（共 " + user.size() + " 条）")
                    .text("回复 `/switch <序号>` 切换。当前：" + (now == null ? "无" : now));
            int i = 0;
            for (Session s : user) {
                i++;
                String mark = s.id().equals(now) ? "▶ " : "";
                String t = s.title() == null || s.title().isBlank() ? "(无名)" : ImView.oneLine(s.title(), 24);
                b.kv(mark + i + ". " + t, s.turns() + " 轮 · $" + String.format(java.util.Locale.ROOT, "%.4f", s.totalCost())
                        + " · " + ImView.when(s.updatedAt()));
            }
            if (user.isEmpty()) b.text("还没有会话。直接发一句指令即可开始。");
            channelSend(chatId, b.build());
        } catch (Exception e) {
            log.warn("会话列表推送失败 chat={}: {}", chatId, brief(e));
            reply(chatId, "取会话列表失败：" + brief(e));
        }
    }

    /** 历史：复用 Web 同一套「按轮切 + 截断」逻辑，只换渲染成 markdown。 */
    private void sendHistory(String chatId, String sid, String arg) {
        int turns = ImView.parseInt(arg, cfg.historyTurns());
        if (turns < 1) turns = 1;
        if (turns > 10) turns = 10;   // 一次最多 10 轮：再多就得走分页，不适合聊天窗口
        try {
            List<Message> msgs = ImView.recentTurns(store, sid, turns);
            if (msgs.isEmpty()) {
                reply(chatId, "会话 " + sid + " 还没有内容。");
                return;
            }
            replyMd(chatId, ImView.historyMarkdown(sid, msgs, turns));
        } catch (Exception e) {
            log.warn("历史渲染失败 sid={}: {}", sid, brief(e));
            reply(chatId, "取历史失败：" + brief(e));
        }
    }

    private void sendPending(String chatId) {
        try {
            StringBuilder sb = new StringBuilder("待我处理\n");
            int n = 0;
            for (ApprovalManager.PendingApproval p : approvals.snapshot(null)) {
                if (p == null) continue;
                n++;
                sb.append("· 审批 ").append(p.requestId()).append(" — ").append(ImView.oneLine(p.tool(), 24))
                        .append("（会话 ").append(p.sessionId()).append("）\n");
            }
            for (QuestionManager.PendingQuestion q : questions.snapshot(null)) {
                if (q == null) continue;
                n++;
                sb.append("· 提问 ").append(q.requestId()).append("（会话 ").append(q.sessionId())
                        .append("，还剩 ").append(questions.remaining(q.requestId())).append(" 题）\n");
            }
            if (n == 0) sb.append("（无。会话都在正常推进）");
            else sb.append("\n用 /approve <id> 或 /reject <id> 处理；点卡片按钮更快。");
            reply(chatId, sb.toString());
        } catch (Exception e) {
            reply(chatId, "取待办失败：" + brief(e));
        }
    }

    // ==================== 审批 / 提问 ====================

    @Override
    public void onCardAction(String chatId, String messageId, String action, Map<String, String> value) {
        try {
            String id = value == null ? "" : value.getOrDefault("id", "");
            switch (action == null ? "" : action) {
                case "approve", "reject" -> resolveApproval(id, action.startsWith("approve"),
                        action.endsWith(":always") || "always".equals(value.get("mode")), chatId, messageId);
                case "stop" -> {
                    String sid = value.getOrDefault("session", "");
                    runner.stop(sid);
                    refreshCard(messageId, "已停止", ImCard.T_DANGER);
                }
                case "history" -> sendHistory(chatId, value.getOrDefault("session", sessionOf(chatId)), "");
                case "sessions" -> sendSessions(chatId, sessionOf(chatId));
                case "pending" -> sendPending(chatId);
                // 提问按钮：先做与 /api/answer 同一道跨会话校验，否则飞书就成了绕过隔离的后门
                // （Web 端传 callerSessionId 给 ApprovalManager，提问这条只能自己比 owner）。
                case "answer" -> {
                    String text = value.getOrDefault("text", "");
                    String owner = questions.owner(id);
                    String caller = sessionOf(chatId);
                    if (owner == null) {
                        pushedAsks.remove(id);
                        refreshCard(messageId, "该提问已结束（超时或任务已停止）", ImCard.T_INFO);
                    } else if (caller != null && !caller.equals(owner)) {
                        log.warn("IM 拒绝跨会话作答 id={} caller={} owner={}", id, caller, owner);
                        safeReply(chatId, "这个提问属于其它会话（" + owner + "），不能在这里回答。");
                    } else if (text.isBlank()) {
                        safeReply(chatId, "这个按钮没带回答内容，请用 /answer " + id + " <文本>。");
                    } else {
                        boolean complete = questions.answerNext(id, text);
                        safeReply(chatId, complete
                                ? "已收齐全部回答，任务继续。"
                                : "已记录该题回答，还剩 " + questions.remaining(id) + " 题（答完才继续跑）。");
                        // 卡片刷新交给 QuestionReplied 事件；这里只在事件没来（已终结）时兜底清账。
                    }
                }
                case "rejectAsk" -> {
                    String owner = questions.owner(id);
                    if (owner == null) {
                        pushedAsks.remove(id);
                        refreshCard(messageId, "该提问已结束", ImCard.T_INFO);
                    } else {
                        questions.reject(id);
                        safeReply(chatId, "已把该问题交回模型自行判断。");
                    }
                }
                default -> log.debug("未识别的卡片动作 action={} id={}", action, id);
            }
        } catch (Throwable t) {
            log.error(t, "IM 卡片动作处理失败 chat={} action={}", chatId, action);
            safeReply(chatId, "处理这个按钮时出错了：" + brief(t));
        }
    }

    private void resolveApproval(String id, boolean allowed, boolean always, String chatId, String messageId) {
        if (id.isBlank()) {
            safeReply(chatId, "这个按钮没带上审批 id，无法处理。发 /pending 看当前待办。");
            return;
        }
        String owner = approvals.owner(id);
        if (owner == null) {
            // 已终结（超时/别处已处理/会话已停）：如实告知，别让人以为点生效了。
            pushedAsks.remove(id);
            refreshCard(messageId, "该审批已结束（超时或已在别处处理）", ImCard.T_INFO);
            return;
        }
        // callerSessionId 传这条 chat 映射出来的会话：跨会话点别人的审批会被 ApprovalManager 拒掉，
        // 这是既有隔离语义，飞书这边必须照守（Web 端同样传 sid）。
        // 解析不出 caller 就必须拒绝而不是传 null —— ApprovalManager 见 null 会跳过归属校验，
        // 一条被伪造/畸形的卡片回调于是能批准任意会话的审批。卡片只推给已绑定的 chat，
        // 正常路径下 caller 必然有值，走到这里说明入参可疑。
        String caller = sessionOf(chatId);
        if (caller == null || caller.isBlank()) {
            log.warn("IM 审批缺少可核验的会话归属，拒绝处理 id={} owner={}", id, owner);
            safeReply(chatId == null ? "" : chatId, "无法确认这条卡片属于哪个会话，已拒绝处理。请用 /approve <id>。");
            return;
        }
        ApprovalManager.Reply r = !allowed ? ApprovalManager.Reply.REJECT
                : always ? ApprovalManager.Reply.APPROVE_ALWAYS : ApprovalManager.Reply.APPROVE_ONCE;
        // 第 3/4 参（tool / alwaysPattern）留 null：与 /api/approve 一致，由 ApprovalManager 依
        // pending 里记的 tool/resource 自己推导出该记住的授权模式，IM 侧不猜。
        approvals.resolve(id, r, null, null, caller);
        pushedAsks.remove(id);
        refreshCard(messageId, allowed ? (always ? "已批准（并记住该模式）" : "已批准（仅本次）") : "已拒绝",
                allowed ? ImCard.T_OK : ImCard.T_DANGER);
        log.info("IM 审批已处理 id={} allowed={} always={} caller={}", id, allowed, always, caller);
    }

    private void doApprove(ImInbound in, String sid, String arg, boolean allowed) {
        if (arg.isBlank()) {
            reply(in.chatId(), "用法：/approve <审批id> [always]　或　/reject <审批id>");
            return;
        }
        String[] t = arg.split("\\s+");
        boolean always = t.length > 1 && t[1].equalsIgnoreCase("always");
        // 直接用入站 chatId：绕一圈 sid→chat 反查，在未绑定时会退化成空串，
        // 进而让 callerSessionId=null —— 那等于把 ApprovalManager 的跨会话校验关掉。
        resolveApproval(t[0], allowed, always, in.chatId(), null);
    }

    private void doAnswer(ImInbound in, String sid, String arg) {
        if (arg.isBlank()) {
            reply(in.chatId(), "用法：/answer <提问id> <回答内容>");
            return;
        }
        int sp = arg.indexOf(' ');
        String id = sp < 0 ? arg : arg.substring(0, sp);
        String text = sp < 0 ? "" : arg.substring(sp + 1).trim();
        if (text.isEmpty()) {
            reply(in.chatId(), "回答内容不能为空。");
            return;
        }
        // 归属校验：与 /api/answer 和卡片路径同判据。漏掉它的话，任何绑定了飞书的群
        // 都能凭猜到的 requestId 回答别的会话正在等的问题（requestId 是可枚举的短串）。
        String owner = questions.owner(id);
        if (owner == null) {
            reply(in.chatId(), "没找到进行中的提问 " + id + "（可能已超时或任务已停止）。发 /pending 看当前待办。");
            return;
        }
        if (!owner.equals(sid)) {
            log.warn("IM 拒绝跨会话作答 id={} caller={} owner={}", id, sid, owner);
            reply(in.chatId(), "该提问属于会话 " + owner + "，不能在这里回答。");
            return;
        }
        try {
            // 逐题累加：多题提问要答完才唤醒引擎（与 Web 卡片同一语义）。
            boolean complete = questions.answerNext(id, text);
            pushedAsks.remove(id);
            reply(in.chatId(), complete
                    ? "已收到全部回答，任务继续。"
                    : "已记录该题回答，还剩 " + questions.remaining(id) + " 题待答。");
        } catch (Exception e) {
            reply(in.chatId(), "提交回答失败：" + brief(e));
        }
    }

    // ==================== 出站 ====================

    private void reply(String chatId, String markdown) {
        ImChannel c = channel;
        if (c == null) return;
        try {
            c.sendText(chatId, markdown);
        } catch (Exception e) {
            log.warn("IM 发送失败 chat={}: {}", chatId, brief(e));
        }
    }

    /**
     * 发一段带 markdown 语法的内容（{@code /help}、{@code /status}、{@code /history}）。
     *
     * <p>与 {@link #reply} 分开而不是让 reply 一律走 markdown：模型输出/错误文本里常有裸的
     * {@code *} 与反引号（路径、glob），喂进 markdown 消息会被解析成斜体/代码而显示错乱。
     * 谁该用哪个由调用点决定，一眼可查。
     */
    private void replyMd(String chatId, String markdown) {
        ImChannel c = channel;
        if (c == null) return;
        try {
            c.sendMarkdown(chatId, markdown);
        } catch (Exception e) {
            log.debug("IM markdown 发送失败，退回纯文本 chat={}: {}", chatId, brief(e));
            reply(chatId, markdown);   // sendMarkdown 内部已兜底，这里只防它整个抛出来
        }
    }

    /** 出错时的兜底发送：连发送都在抛时只记日志，绝不再往外抛。 */
    private void safeReply(String chatId, String text) {
        try {
            reply(chatId, text);
        } catch (Throwable ignored) {
            log.debug("IM 兜底提示也发不出去 chat={}", chatId);
        }
    }

    private void channelSend(String chatId, ImCard card) {
        ImChannel c = channel;
        if (c == null) return;
        try {
            c.sendCard(chatId, card);
        } catch (Exception e) {
            log.debug("卡片发送失败，退回纯文本 chat={}: {}", chatId, brief(e));
            reply(chatId, card.asText());
        }
    }

    private void refreshCard(String messageId, String line, String template) {
        if (messageId == null || messageId.isBlank()) return;
        ImChannel c = channel;
        if (c == null) return;
        c.updateCard(messageId, ImCard.of(line).template(template).build());
    }

    /** 流式句柄登记与释放（供引擎事件订阅用）。 */
    // ==================== 待办卡片（审批 / 提问） ====================

    /** 该会话是否被某个 IM chat 绑定（没绑定就不往飞书推）。 */
    boolean bound(String sessionId) {
        return chatOf(sessionId) != null;
    }

    /**
     * sessionId → chatId。
     *
     * <p>注意方向：{@code ImBindings.peek} 是 chat→session（正向），本方法是反查，
     * 必须走 {@code bindings.chatOf}。早先这里误用 peek(sessionId)，返回恒为 null，
     * 表现是"卡片一条也推不出去、但入站指令正常"——一个只有真机联调才会暴露的静默失效。
     */
    String chatOf(String sessionId) {
        return sessionId == null ? null : bindings.chatOf(sessionId);
    }

    boolean verbose() {
        return verbosePush;
    }

    void setVerbose(boolean v) {
        this.verbosePush = v;
    }

    /** 开流式句柄；失败返回 null（Reporter 会退回"一轮一条"）。 */
    ImChannel.ImReply openReply(String chatId) {
        ImChannel c = channel;
        if (c == null) return null;
        try {
            return c.openReply(chatId);
        } catch (Exception e) {
            log.debug("IM 流式句柄创建失败 chat={}: {}", chatId, brief(e));
            return null;
        }
    }

    void sendMarkdown(String sessionId, String md) {
        String chatId = chatOf(sessionId);
        ImChannel c = channel;
        if (chatId == null || c == null || md == null || md.isBlank()) return;
        try {
            c.sendMarkdown(chatId, md);
        } catch (Exception e) {
            log.warn("IM markdown 发送失败 chat={}: {}", chatId, brief(e));
        }
    }

    void sendCard(String sessionId, ImCard card) {
        String chatId = chatOf(sessionId);
        ImChannel c = channel;
        if (chatId == null || c == null) return;
        try {
            c.sendCard(chatId, card);
        } catch (Exception e) {
            log.debug("IM 卡片发送失败，退回文本: {}", brief(e));
            reply(chatId, card.asText());
        }
    }

    /**
     * 审批卡片。deadlineAt 换算成"剩多久"而非绝对时刻——手机上看不清时间戳，
     * 但"还有 13 分钟"一眼就知道要不要立刻点。
     */
    void onPermissionAsked(dev.harnessj.event.Events.PermissionAsked e) {
        String chatId = chatOf(e.sessionId());
        ImChannel c = channel;
        if (chatId == null || c == null) return;
        if (pushedAsks.putIfAbsent(e.requestId(), chatId) != null) return;   // 已推过（轮询兜底会重入）
        try {
            ImCard.Builder b = ImCard.of("需要审批").template(ImCard.T_WARN)
                    .kv("会话", e.sessionId())
                    .kv("工具", e.tool())
                    .kv("资源", ImView.cut(e.resource(), dev.harnessj.im.ImDefaults.DEF_CARD_RESOURCE_CHARS));
            if (e.reason() != null && !e.reason().isBlank()) {
                b.text("为什么被拦：" + ImView.cut(e.reason(), dev.harnessj.im.ImDefaults.DEF_CARD_REASON_CHARS));
            }
            b.kv("有效期", ImView.countdown(e.deadlineAt()));
            b.button("✅ 允许一次", "approve", "id", e.requestId());
            b.button("🔓 始终允许", "approve:always", "id", e.requestId());
            b.button("⛔ 拒绝", "reject", "id", e.requestId());
            String mid = c.sendCard(chatId, b.build());
            if (mid != null) askCards.put(e.requestId(), mid);
            log.info("IM 审批卡片已推送 id={} chat={}", e.requestId(), chatId);
        } catch (Exception bad) {
            pushedAsks.remove(e.requestId());
            log.warn("IM 审批卡片推送失败 id={}: {}", e.requestId(), brief(bad));
        }
    }

    /** 提问卡片：questionsJson 两种形状都吃（裸数组 / {questions:[...]}，与 QuestionManager.count 同判据）。 */
    void onQuestionAsked(dev.harnessj.event.Events.QuestionAsked e) {
        String chatId = chatOf(e.sessionId());
        ImChannel c = channel;
        if (chatId == null || c == null) return;
        if (pushedAsks.putIfAbsent(e.requestId(), chatId) != null) return;
        try {
            java.util.List<ImQuestions.Q> qs = ImQuestions.parse(e.questionsJson());
            int n = qs.size();
            StringBuilder body = new StringBuilder();
            for (int i = 0; i < n; i++) {
                ImQuestions.Q q = qs.get(i);
                body.append("**").append(i + 1).append(". ").append(q.question()).append("**");
                if (q.header() != null && !q.header().isBlank()) body.append("  _( ").append(q.header()).append(" )_");
                body.append('\n');
                if (!q.options().isEmpty()) {
                    // 选项直接列成文字：卡片按钮点选与"回文本"两条路都给，
                    // 手机上打字麻烦，但按钮挂了时人还能用 /answer 兜底。
                    body.append("可选：").append(String.join(" ｜ ", q.options())).append('\n');
                }
            }
            ImCard.Builder b = ImCard.of(n > 1 ? "模型在提问（共 " + n + " 题）" : "模型在提问")
                    .template(ImCard.T_WARN)
                    .kv("会话", e.sessionId())
                    .text(body.toString().trim())
                    .kv("有效期", ImView.countdown(e.deadlineAt()));
            // 多题时按钮只能答"当前未答的第一题"（answerNext 的语义），文案里说清楚，
            // 否则人会以为点完三个按钮就答完了三题。
            for (ImQuestions.Q q : qs) {
                for (String opt : q.options()) {
                    b.button(ImView.cut(opt, 20), "answer", "id", e.requestId(), "text", opt);
                }
            }
            b.button("⛔ 交回模型自行判断", "rejectAsk", "id", e.requestId());
            String mid = c.sendCard(chatId, b.build());
            if (mid != null) askCards.put(e.requestId(), mid);
        } catch (Exception bad) {
            pushedAsks.remove(e.requestId());
            log.warn("IM 提问卡片推送失败 id={}: {}", e.requestId(), brief(bad));
        }
    }

    /** 审批终结：把卡片原地刷成终态，别留一组还能点的僵尸按钮。 */
    void onPermissionResolved(dev.harnessj.event.Events.PermissionResolved e) {
        pushedAsks.remove(e.requestId());
        String mid = askCards.remove(e.requestId());
        if (mid == null) return;
        String mode = e.mode() == null ? "" : e.mode();
        String line = switch (mode) {
            case "timeout" -> "审批已超时（本轮已按拒绝处理）";
            case "cancelled" -> "审批已作废（任务停止）";
            default -> e.allowed() ? ("always".equals(mode) ? "已批准（模式已记住）" : "已批准（仅本次）") : "已拒绝";
        };
        refreshCard(mid, line, e.allowed() ? ImCard.T_OK : ImCard.T_DANGER);
    }

    void onQuestionReplied(dev.harnessj.event.Events.QuestionReplied e) {
        pushedAsks.remove(e.requestId());
        String mid = askCards.remove(e.requestId());
        if (mid == null) return;
        String m = e.mode() == null ? "" : e.mode();
        refreshCard(mid, switch (m) {
            case "timeout" -> "提问已超时";
            case "cancelled" -> "提问已作废";
            case "rejected" -> "提问已取消";
            default -> "已收到回答，任务继续";
        }, e.rejected() ? ImCard.T_DANGER : ImCard.T_OK);
    }

    @Override
    public void onPendingRefresh() {
        pollPending();
    }

    /**
     * 待办兜底轮询。
     *
     * <p>PermissionAsked 只在事件流里推一次、错过不重送（ApprovalManager 的类注释同样说明这点），
     * 而 IM 侧没有 SSE 的重连补发机制。所以除了订阅事件，还要定时扫 snapshot，
     * 把"事件推失败/推早了没人看"的条目重新推一遍——否则就是一条 15 分钟后整轮作废的悬空审批。
     */
    void pollPending() {
        ImChannel c = channel;
        if (c == null || !c.isConnected()) return;
        try {
            for (ApprovalManager.PendingApproval p : approvals.snapshot(null)) {
                if (p == null || pushedAsks.containsKey(p.requestId())) continue;
                onPermissionAsked(new dev.harnessj.event.Events.PermissionAsked(p.requestId(), p.sessionId(),
                        p.tool(), p.resource(), p.reason(), p.askedAt(), p.deadlineAt()));
            }
            for (QuestionManager.PendingQuestion q : questions.snapshot(null)) {
                if (q == null || pushedAsks.containsKey(q.requestId())) continue;
                onQuestionAsked(new dev.harnessj.event.Events.QuestionAsked(q.requestId(), q.sessionId(),
                        q.questionsJson(), q.askedAt(), q.deadlineAt()));
            }
            // 清理已结束却仍占位的记录（别让人换会话后再也推不进来）
            pushedAsks.keySet().removeIf(id -> approvals.owner(id) == null && questions.owner(id) == null);
        } catch (Throwable t) {
            log.debug("IM 待办轮询异常（下轮再来）: {}", brief(t));
        }
    }

    @Override
    public void onChannelError(String where, Throwable err) {
        log.warn("IM 通道异常 where={} err={}", where, brief(err));
    }

    /** 收尾：停流式句柄、关通道。幂等。 */
    public void stop() {
        ImChannel c = channel;
        channel = null;
        if (c != null) {
            try {
                c.close();
            } catch (Throwable bad) {
                log.debug("IM 通道关闭异常（忽略）: {}", bad.getMessage());
            }
        }
    }

    /** 会话 id 与默认前缀（便于其它处判断这是 IM 侧会话）。 */
    static String imSessionPrefix() {
        return CliDefaults.DEF_WEB_SESSION_PREFIX;
    }

    private static String brief(Throwable t) {
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + (m.length() > 120 ? m.substring(0, 120) + "…" : m));
    }
}
