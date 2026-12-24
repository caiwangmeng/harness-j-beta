package dev.harnessj.cli.im;

import dev.harnessj.common.CliDefaults;
import dev.harnessj.common.RepoPaths;
import dev.harnessj.im.ImCard;
import dev.harnessj.im.ImChannel;
import dev.harnessj.im.ImConfig;
import dev.harnessj.im.ImDefaults;
import dev.harnessj.im.ImHost;
import dev.harnessj.im.ImInbound;
import dev.harnessj.permission.ApprovalManager;
import dev.harnessj.permission.QuestionManager;
import dev.harnessj.schema.Message;
import dev.harnessj.store.Session;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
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
    /** serve 报来的网页基址（配置项 web_base_url 优先）；空串表示卡片不放网页按钮。 */
    private volatile String webBase = "";

    /** 长连接活性看门狗（复用待办轮询线程，不另起线程）。阈值 0=关闭，见 ImConfig#watchdogStaleSeconds。 */
    private final ImLiveness liveness;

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
        this.liveness = new ImLiveness(cfg.watchdogStaleSeconds());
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

            // 菜单事件里没有 chat_id，所以"点新建会话"时我们只能把会话暂挂在操作人 open_id 下。
            // 第一条真实消息进来时把它归位到这条 chat —— 不迁就会表现为
            // 「点了新建、发出去的话却还接在老对话后面」（豆包文档那条坑的实际落点）。
            String adopted = bindings.adopt(in.senderId(), in.chatId());
            String sid = adopted != null ? adopted : sessionOf(in.chatId());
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
            case "sessions", "ls", "list" -> sendSessions(in.chatId(), sid);
            case "history", "h" -> sendHistory(in.chatId(), sid, arg);
            case "switch" -> doSwitch(in.chatId(), arg);
            case "new" -> doNew(in.chatId());
            // 网页应用入口（与机器人菜单「会话管理台」同一个 doConsole，两条入口一份实现）。
            case "console", "web", "im" -> doConsole(in.chatId());
            case "rename" -> doRename(in.chatId(), sid, arg);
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
                /console — 回一条「会话管理台」链接（飞书侧边栏网页应用：搜索/重命名/删除）
                直接发文字 — 发新指令；会话正忙时自动作为追加消息注入
                /stop — 停止当前会话
                /thinking on|off — 慢思考开关
                /dir <绝对路径> — 改本会话工作区
                /pending — 待我处理（审批+提问）
                /approve <id> [always] · /reject <id> — 审批文本口令兜底
                /answer <id> <回答> — 回答模型提问
                /rename <名称> — 给当前会话改名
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
                // 「步数」不是「轮次」：Session.turns 由引擎在 ReAct 内层循环里每次真实 LLM
                // 调用 +1，一次提问可以跑几十步（实测某会话 234 步 / 真人轮只有 17）。
                // 与页面顶栏同文案，别一处叫轮次一处叫步数。
                .kv("步数", s == null ? 0 : s.turns())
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

    /**
     * 新建一条会话并切过去（{@code /new}、菜单「新建会话」、卡片按钮三条入口共用）。
     *
     * @param target 投递目标：chat_id（正常路径）或 open_id（菜单事件还没有 chat 映射时兜底）
     */
    private void doNew(String target) {
        String sid = newSession(target);
        // 只回一句"已新建"是不够的：人不清楚新会话与旧会话的差别，会以为机器人没反应。
        // 需求原话是"回一张卡片告诉用户已开启新会话，请提问"，所以这里给卡片而不是纯文本：
        // 手机上打字麻烦，把"看列表/回旧会话/开管理台"做成按钮比写一串斜杠命令有用得多。
        // 旧卡片发不出去时 channelSend 会自动降级成 asText() 纯文本，不会一条都不剩。
        Session s = store.session(sid).orElse(null);
        String wd = s == null || s.workDir() == null || s.workDir().isBlank()
                ? runner.defaultWorkDir() : s.workDir();
        ImCard.Builder b = ImCard.of("已开启新会话，请提问").template(ImCard.T_OK)
                .kv("会话", sid)
                .kv("标题", s == null || s.title() == null || s.title().isBlank() ? "（默认）" : ImView.cut(s.title(), 40))
                .kv("工作区", wd)
                .kv("慢思考", Boolean.TRUE.equals(runner.thinkingOf(sid)) ? "开" : "关")
                .text("直接发文字就会在这条新会话里开工；会话正忙时再发的消息会作为追加指令注入。")
                .div();
        b.button("📃 会话列表（可切回旧的）", "sessions");
        b.button("➕ 再开一条", "newSession");
        String console = consoleUrl(target);
        if (!console.isEmpty()) b.linkButton("🖥 管理台", console);
        b.footer("不想点按钮就发文字：/sessions 看列表 · /switch <序号> 切回去 · /rename <名称> 改名");
        channelSend(target, b.build());
    }

    /** 建会话 + 落绑定 + 回一句确认，返回新会话 id。 */
    private String newSession(String target) {
        // id 里带时间戳：同一条 chat 可以开任意多条会话（飞书单聊 chat_id 恒定一条，
        // 只靠 chat_id 做 key 就永远只有那一条会话——这正是"没有新建会话"的根因）。
        String id = ImBindings.sessionIdFor(target + "-" + System.currentTimeMillis());
        String sid = runner.ensureSession(id, runner.defaultWorkDir());
        bindings.rebind(target, sid);
        log.info("IM 新建会话 target={} → session={}", ImBindings.briefId(target), sid);
        return sid;
    }

    /** 改当前会话的名字（{@code /rename}，与网页管理台同一份存储）。 */
    private void doRename(String chatId, String sid, String arg) {
        if (arg.isBlank()) {
            reply(chatId, "用法：/rename <新名称>（当前会话 " + sid + "）");
            return;
        }
        rename(sid, arg);
        reply(chatId, "会话 " + sid + " 已改名为「" + ImView.cut(arg, 40) + "」。");
    }

    private void rename(String sid, String name) {
        // 命名同时写两处：IM 侧自有表（立刻生效、且 Web/IM 共用），并把引擎标题一起改掉
        // 让页面列表也一致。写引擎失败不影响 IM 显示 —— 名单是 IM 的私有状态。
        bindings.setName(sid, name);
        try {
            store.setTitle(sid, ImView.cut(name, 120));
        } catch (Exception bad) {
            log.debug("IM 改引擎标题失败 sid={}: {}", sid, bad.getMessage());
        }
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

    /**
     * 卡片上点一行切换会话。
     *
     * <p>校验为什么必须有：卡片按钮的 {@code value} 是客户端可写的，且列表卡片可能被转发进群。
     * 不加判据的话，任何拿到这张卡片的人都能把<b>他自己那条 chat</b> 指向别人的会话，
     * 之后他发的每句话都进那个会话（跨会话越权）。判据取"可归属"而不是"在本 chat 历史里"，
     * 是因为 {@code share_web_sessions=true} 时列表里本来就会列出网页建的其它会话
     * —— 那些不在本 chat 历史中，但也没被别的 chat 占着，切过去正是用户要的"切回去"。
     */
    private void doSwitchCard(String chatId, String target) {
        if (target == null || target.isBlank()) {
            reply(chatId, "这一行没带上会话 id，切不了。发 /sessions 重新列一次。");
            return;
        }
        if (store.session(target).isEmpty()) {
            reply(chatId, "会话 " + target + " 已不存在（可能已被删除）。发 /sessions 重新列一次。");
            return;
        }
        String cur = bindings.peek(chatId);
        if (target.equals(cur)) {
            reply(chatId, "已经在会话 " + label(target, 40) + " 上了。");
            return;
        }
        boolean owned = cur == null || bindings.history(chatId).contains(target);
        String bound = bindings.chatOf(target);
        if (!owned && bound != null && !bound.equals(chatId)) {
            log.warn("IM 拒绝切换到他人使用中的会话 chat={} target={} bound={}",
                    ImBindings.briefId(chatId), target, ImBindings.briefId(bound));
            reply(chatId, "该会话正在被另一个聊天使用，不能从这里切换。");
            return;
        }
        bindings.rebind(chatId, target);
        log.info("IM 卡片切换会话 chat={} → session={}", ImBindings.briefId(chatId), target);
        reply(chatId, "已切到会话「" + label(target, 40) + "」（" + target + "）。直接发文字即可继续。");
        // 重发一张新列表而不是原地改旧卡片：飞书只能整卡替换，改不动单个按钮的高亮；
        // 旧卡片留在聊天记录里按钮仍可点，但每次都重新过上面这道校验，点错也无害。
        sendSessions(chatId, target);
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
                && !p.toAbsolutePath().normalize().startsWith(Path.of(RepoPaths.home()))) {
            // 与 Web 的 /api/workdir 同一道闸：避免一条群消息把工作区指到 / 或别人的家目录。
            reply(chatId, "为安全起见只允许切到 " + runner.defaultWorkDir() + " 或家目录之下。");
            return;
        }
        store.setWorkDir(sid, p.toString());
        dev.harnessj.context.PromptComposer.reloadSkills(sid, p);
        reply(chatId, "会话 " + sid + " 的工作区已设为 " + p);
    }

    // ==================== 只读视图 ====================

    /**
     * 会话列表卡片（点一行就切过去）。
     *
     * <p><b>排序刻意不是"全局最近更新"</b>：先列<b>本 chat 用过的会话</b>（最近在前），
     * 再补其它会话。飞书单聊只有一条 chat，全局倒序会让人在 IM 里新建的会话
     * 被网页上的活动挤到十几名开外 —— 表现就是"我刚建的会话找不到了"。
     * {@code share_web_sessions=true} 时网页会话仍然可见，只是排在后面。
     */
    private void sendSessions(String chatId, String currentSid) {
        try {
            String err = writeSessions(chatId, currentSid);
            if (err != null) reply(chatId, err);
        } catch (Exception e) {
            log.warn("会话列表推送失败 chat={}: {}", chatId, brief(e));
            reply(chatId, "取会话列表失败：" + brief(e));
        }
    }

    /**
     * 渲染并发出会话列表卡片，返回错误信息（null=已发出）。
     *
     * <p>为什么把"失败原因"交回调用方而不是只 reply 一句：网页管理台点了「推卡片」后，
     * 人不会立刻回头盯飞书窗口——如果这里只是内部吞掉，页面就会显示"已发送"而实际什么都没发，
     * 这是排障入口最坏的假成功。聊天路径（{@link #sendSessions}）忽略返回值、照旧回一句文字。
     */
    private String writeSessions(String chatId, String currentSid) {
        int limit = cfg.sessionListLimit();
        List<Session> mine = orderedSessions(chatId, limit);
        String now = currentSid == null ? "" : currentSid;
        ImCard.Builder b = ImCard.of("会话列表（" + mine.size() + " 条）")
                .text("点一行即可切换。当前：" + label(now, 30));
        int i = 0;
        for (Session s : mine) {
            i++;
            boolean cur = s.id().equals(now);
            String mark = cur ? "▶ " : "";
            String t = label(s.id(), 26);
            // 同 ImBridge 卡片：Session.turns 是模型步数，不是轮次（一次提问可跑几十步）
            String meta = s.turns() + " 步 · $" + String.format(java.util.Locale.ROOT, "%.4f", s.totalCost())
                    + " · " + ImView.when(s.updatedAt()) + (runner.busy(s.id()) ? " · 运行中" : "");
            // 一行一个按钮（rowButton）：普通 button 在飞书里是横排，
            // 十几条会话挤成三五行会把标题压成几个字，那就不叫列表了。
            b.rowButton(mark + i + ". " + ImView.cut(t, 26), "switchSession",
                    "session", s.id(), "meta", meta);
        }
        if (mine.isEmpty()) b.text("还没有会话。直接发一句指令即可开始。");
        b.div();
        // 动作按钮刻意不占整行：列表行已经一屏十几条，再叠两条大按钮会把"当前在哪条会话"
        // 挤出首屏。短标签横排即可（飞书单容器上限 5 个，见 FeishuCards）。
        b.button("➕ 新建会话", "newSession");
        b.button("🔄 刷新列表", "sessions");
        // 网页应用（侧边栏）：卡片列表只能"看+切"，重命名/删除/搜索这种真正的列表操作得走网页。
        // 链接刻意带上 chat_id —— 飞书侧边栏打开后不必再手选"我在跟哪条聊天说话"。
        // base 拿不到时 linkButton 自动不建按钮，不会贴一条死链。
        String console = consoleUrl(chatId);
        if (!console.isEmpty()) b.linkButton("🖥 会话管理台（搜索 / 重命名 / 删除）", console);
        b.footer("手机上懒得点按钮就发文字：/new · /sessions · /switch <序号> · /rename <名称>");
        ImCard card = b.build();
        ImChannel c = channel;
        if (c == null) return "IM 通道未接入，发不出去";
        if (!c.isConnected()) return "长连接当前不通（见 serve 日志的飞书行），没发出去";
        // 不复用 channelSend()：它把异常吞掉后自己降级成纯文本，调用方永远看到"成功"。
        // 聊天路径那样降级没问题（人就在窗口里，收到文字也算收到），但管理台要点明
        // "到底有没有到飞书"，所以这里自己发、自己判，并把降级这件事也回话给调用方。
        try {
            c.sendCard(chatId, card);
            return null;
        } catch (Exception cardBad) {
            log.debug("会话列表卡片发送失败，退回纯文本 chat={}: {}", ImBindings.briefId(chatId), brief(cardBad));
        }
        try {
            c.sendText(chatId, card.asText());
            return null;
        } catch (Exception textBad) {
            log.warn("会话列表卡片与纯文本都发不出去 chat={}: {}", ImBindings.briefId(chatId), brief(textBad));
            return "发不出去（卡片与文本两条路都失败）：" + brief(textBad);
        }
    }

    /** 本 chat 用过的会话在前（最近在前），其余按更新时间补在后面。 */
    private List<Session> orderedSessions(String chatId, int limit) {
        List<Session> all = ImView.userSessions(store, Math.max(limit * 4, 40));
        java.util.Map<String, Session> byId = new java.util.LinkedHashMap<>();
        for (Session s : all) byId.put(s.id(), s);
        List<Session> out = new ArrayList<>();
        for (String sid : bindings.history(chatId)) {
            Session s = byId.remove(sid);
            if (s != null) out.add(s);
        }
        String cur = bindings.peek(chatId);   // 当前会话一定露出（可能没进 history，比如刚在网页里建的）
        if (cur != null) {
            Session s = byId.remove(cur);
            if (s != null) out.add(0, s);
        }
        for (Session s : byId.values()) {
            if (out.size() >= limit) break;
            out.add(s);
        }
        return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
    }

    /**
     * 会话显示名：引擎标题 &gt; IM 别名 &gt; 会话 id（口径与 Web 管理台共用
     * {@link ImView#displayTitle}，两处不一致就会有一端"改名看不到"）。
     *
     * <p>旧优先级是别名优先，会把 PC 端 {@code /api/rename}（只写引擎标题）的改名遮蔽掉。
     */
    private String label(String sessionId, int max) {
        if (sessionId == null || sessionId.isBlank()) return "无";
        String n = ImView.displayTitle(store.session(sessionId).orElse(null),
                bindings.nameOf(sessionId), sessionId);
        return ImView.oneLine(n, max);
    }

    /** 网页管理台基址：配置项优先，退回 serve 报来的实际监听地址；都没有就空串（卡片不贴死链）。 */
    private String webBase() {
        String c = cfg.webBaseUrl();
        if (c != null && !c.isBlank()) return trimSlash(c);
        return trimSlash(webBase);
    }

    private static String trimSlash(String s) {
        String t = s.trim();
        while (t.endsWith("/")) t = t.substring(0, t.length() - 1);
        return t;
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

    // ==================== 机器人自定义菜单 ====================

    /** 入站消息里学到的 open_id→chat：菜单事件没有 chat_id，全靠这条映射定位该发给谁。 */
    @Override
    public void onSenderSeen(String openId, String chatId) {
        try {
            bindings.bindOpenId(openId, chatId);
        } catch (Throwable t) {
            // 记不住映射最坏是"菜单点了没反应"，绝不能把异常抛回 SDK 的事件循环。
            log.debug("IM 记录 open→chat 失败: {}", brief(t));
        }
    }

    /**
     * 菜单点击（{@code application.bot.menu_v6}）。
     *
     * <p>飞书只提供这一种按钮位置，且<b>事件体里只有操作人 open_id、没有 chat_id</b>
     * （豆包文档强调的那条限制）。所以这里的目标解析顺序是：
     * <ol>
     *   <li>该 open_id 最近在用的<b>单聊</b> chat_id —— 正常路径；</li>
     *   <li>没发过消息时退回 open_id 本身：飞书出站支持 {@code receive_id_type=open_id}
     *       直发单聊，所以"第一次点菜单"也能收到回复，只是会话暂时挂在 open_id 下，
     *       等第一条真实消息进来由 {@link ImBindings#adopt} 归位。</li>
     * </ol>
     *
     * <p>群聊不渲染自定义菜单，因此这里收到的必然想回到单聊；解析不到目标就只记日志，
     * 不猜一个群发出去（把私人会话列表贴到群里是泄露）。
     */
    @Override
    public void onMenuEvent(String operatorId, String eventKey) {
        try {
            if (!cfg.menuEnabled()) {
                log.debug("IM 菜单事件被配置关闭，忽略 event={}", eventKey);
                return;
            }
            if (operatorId == null || operatorId.isBlank()) {
                // 没有操作人就无法定位会话。此时任何回复都可能发错人，只记日志。
                log.warn("IM 菜单事件缺少操作人 open_id，忽略 event={}", eventKey);
                return;
            }
            // 菜单事件是反射注入 dispatcher 拿到的，<b>不经过 SDK 的 PolicyGate</b>
            //（PolicyGate.evaluate 只作用于 NormalizedMessage，即只拦消息入站）。
            // 所以 dm_mode/dm_allowlist 必须在这里自己判：否则 dm_mode=allowlist 时，
            // 名单外的人点一下菜单就能驱动机器人、并收到一条主动私聊 —— 比菜单不响应严重得多。
            if (!cfg.dmAllowed(operatorId)) {
                log.info("IM 菜单事件 operator={} 未被 dm_mode/dm_allowlist 放行，忽略 event={}",
                        ImBindings.briefId(operatorId), eventKey);
                return;
            }
            String group = cfg.menuGroup(eventKey);
            String target = bindings.menuTarget(operatorId);
            if (target == null || target.isBlank()) {
                // 这个人从没私聊过机器人：menuTarget 解析不到单聊 chat_id。
                // 飞书出站支持 receive_id_type=open_id 直发单聊（ou_ 前缀，实测见
                // OutboundRouting 常量池），所以这里直接朝 open_id 回一句人话提示，
                // 而不是继续静默 —— 否则"点了菜单没反应"分不清是没生效还是没学到 chat。
                // 注意发的是 open_id 单聊、不是群 id（群里不存在菜单事件，
                // 把会话信息贴进群也是泄露）。
                reply(operatorId, "这条单聊还没学到你的会话绑定 —— 先发一句 `/sessions`（或任意消息），再点菜单就能用了。");
                log.info("IM 菜单事件无可投递的单聊 operator={} event={}，已回执引导提示",
                        ImBindings.briefId(operatorId), eventKey);
                return;
            }
            log.info("IM 菜单事件 operator={} event={} → 分组={} 目标={}",
                    ImBindings.briefId(operatorId), eventKey, group == null ? "?" : group,
                    ImBindings.briefId(target));
            switch (group == null ? "" : group) {
                case dev.harnessj.im.ImConfig.GROUP_NEW -> doNew(target);
                case dev.harnessj.im.ImConfig.GROUP_LIST ->
                        sendSessions(target, bindings.peek(target));
                case dev.harnessj.im.ImConfig.GROUP_HELP -> replyMd(target, help());
                case dev.harnessj.im.ImConfig.GROUP_CONSOLE -> doConsole(target);
                default -> reply(target, "我还没实现菜单项「" + eventKey + "」的服务端逻辑。"
                        + "可用 /help 看指令，或在 serve 侧的 config 里把它映射到已有动作"
                        + "（menu_new_session_keys / menu_list_session_keys / menu_console_keys / menu_help_keys）。");
            }
        } catch (Throwable t) {
            log.error(t, "IM 菜单事件处理失败 event={}", eventKey);
        }
    }

    /**
     * 网页应用（侧边栏会话管理台）的入口链接。
     *
     * <p>裸 http 链接在飞书客户端里会开成独立浏览器窗口，需求文档要的是"侧边栏"，
     * 所以套一层 AppLink（{@code web_url/open?mode=…&url=…}）。两条都发：AppLink 只在
     * 飞书<b>客户端内</b>可解析，裸地址是电脑浏览器/手机端飞书打不开侧边栏时的兜底。
     *
     * <p>带上 chat：侧边栏一打开就知道在给哪条聊天选会话，不必让人先认自己的 open_id。
     *
     * @return 空串表示拿不到网页基址（此时卡片不贴死链）
     */
    String consoleUrl(String chatId) {
        String base = webBase();
        if (base.isEmpty()) return "";
        String page = base + ImDefaults.WEB_APP_PATH
                + (chatId == null || chatId.isBlank() ? "" : "?chat=" + urlEncode(chatId));
        String mode = cfg.webAppMode();
        if (mode.isEmpty()) return page;
        return ImDefaults.DEF_APPLINK_PREFIX + "?mode=" + mode + "&url=" + urlEncode(page);
    }

    /** AppLink 的 url 参数必须整体转义（chat_id 安全，但 page 里有 :?/= 这些子参数分隔符）。 */
    private static String urlEncode(String s) {
        try {
            return java.net.URLEncoder.encode(s, java.nio.charset.StandardCharsets.UTF_8)
                    .replace("+", "%20");
        } catch (Exception bad) {
            return s;
        }
    }

    /**
     * 菜单「会话管理台」：回一条带侧边栏链接的卡片（{@link #consoleUrl} 是唯一拼链处）。
     *
     * <p>为什么用卡片而不是 markdown 消息：markdown 里的链接在飞书单聊会变成纯文本
     * （不渲染 <a>），而卡片按钮是唯一"点了就跳"的形态；同时把裸地址放进 code 块，
     * 侧边栏模式在低版本客户端不生效时人还能复制。
     */
    private void doConsole(String target) {
        String url = consoleUrl(target);
        if (url.isEmpty()) {
            // 只说"拿不到地址"是不够的：用户分不清是 serve 没起、还是配置写错。
            // 也不在这里猜端口（port=0 时由系统分配），照抄一个 48080 反而是新的误导。
            reply(target, "还拿不到网页地址：serve 未就绪，或配置里的 web_base_url 写坏了。"
                    + "看启动横幅的「harness-j serve: http://localhost:<端口>」那一行确认端口，"
                    + "页面路径是 /im.html。");
            return;
        }
        String sid = bindings.peek(target);
        ImCard.Builder b = ImCard.of("会话管理台（侧边栏网页应用）")
                .text("卡片列表只能看和切；搜索、重命名、删除、以及谁在用哪条会话，都在这个页面里。")
                .kv("当前会话", sid == null ? "（还没绑）" : label(sid, 40))
                .kv("本条聊天", ImBindings.briefId(target));
        b.linkButton("🖥 在飞书侧边栏打开", url);
        b.div();
        b.text("侧边栏不生效时（旧客户端）复制这个地址到浏览器：" + plainPage(target));
        b.button("🔄 刷新会话列表", "sessions");
        b.footer("页面打不开多半是这条 chat 还没被学到：先在单聊里随便发一句话（/sessions 也行）。");
        channelSend(target, b.build());
    }

    /** AppLink 之外再给一条裸地址（code 块里可长按复制，浏览器直接开）。 */
    private String plainPage(String chatId) {
        String base = webBase();
        if (base.isEmpty()) return "（serve 地址未知）";
        return base + ImDefaults.WEB_APP_PATH
                + (chatId == null || chatId.isBlank() ? "" : "?chat=" + chatId);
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
                // 列表卡片上的"➕ 新建会话"。与 /new 同一实现，保证两条入口的语义不分叉。
                case "newSession" -> doNew(chatId);
                // 列表卡片上的一行 = 切到那条会话。必须校验它确实是本 chat 用过的会话
                //（或至少是当前已绑定的），否则一条被转发的卡片就能把这个人绑到别人的会话上，
                // 之后他在单聊里发的每句话都会进那个会话 —— 这是跨会话越权。
                case "switchSession" -> doSwitchCard(chatId, value.getOrDefault("session", ""));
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

    /**
     * 网页管理台的「发到飞书」：把会话列表卡片推给某条 chat，返回错误信息（null=已发出）。
     *
     * <p>为什么这里要把失败交回调用方，而聊天路径（{@link #sendSessions}）自己回一句就行：
     * 点了按钮的人不会立刻回头盯飞书窗口。若这里只内部吞掉，页面就显示"已发送"而实际什么都没发
     * —— 排障入口最坏的就是这种假成功。
     */
    String pushSessions(String chatId) {
        try {
            return writeSessions(chatId, bindings.peek(chatId));
        } catch (Throwable t) {
            log.warn("会话列表推送失败 chat={}: {}", ImBindings.briefId(chatId), brief(t));
            return "取会话列表失败：" + brief(t);
        }
    }

    /**
     * 网页管理台新建会话并绑到这条 chat。
     *
     * @param workDir 空串表示用装配级工作区
     * @return 新会话 id
     */
    String newSessionFromWeb(String chatId, String workDir) {
        String id = ImBindings.sessionIdFor(chatId + "-" + System.currentTimeMillis());
        String sid = runner.ensureSession(id, workDir == null || workDir.isBlank() ? runner.defaultWorkDir() : workDir);
        bindings.rebind(chatId, sid);
        log.info("IM 网页新建会话 chat={} → session={}", ImBindings.briefId(chatId), sid);
        return sid;
    }

    /** 网页改名：与 {@code /rename} 同一实现（两处写口径必须一致，否则 IM 与页面显示不同名）。 */
    void renameFromWeb(String sessionId, String name) {
        rename(sessionId, name);
    }

    /**
     * 网页切换当前会话。返回错误信息，null 表示成功。
     *
     * <p>校验与卡片路径同源：不能把一条 chat 指向<b>别的 chat 正在用</b>的会话，
     * 否则两个人会在同一条会话里互相插话。{@code share_web_sessions} 只放开"读"，
     * 不放开"抢"。
     */
    String switchFromWeb(String chatId, String sessionId) {
        if (chatId == null || chatId.isBlank()) return "缺少 chat（这条 open_id 还没在单聊里发过消息）";
        if (sessionId == null || sessionId.isBlank()) return "缺少会话 id";
        if (store.session(sessionId).isEmpty()) return "会话不存在或已删除";
        String bound = bindings.chatOf(sessionId);
        if (bound != null && !bound.equals(chatId)) {
            log.warn("IM 网页拒绝接管他人会话 chat={} target={} bound={}",
                    ImBindings.briefId(chatId), sessionId, ImBindings.briefId(bound));
            return "该会话正被另一个聊天使用";
        }
        bindings.rebind(chatId, sessionId);
        log.info("IM 网页切换会话 chat={} → session={}", ImBindings.briefId(chatId), sessionId);
        return null;
    }

    /** 会话被网页删除后的收尾：摘掉所有指向它的绑定（返回受影响 chat 数）。 */
    int forgetSession(String sessionId) {
        int n = bindings.forget(sessionId);
        if (n > 0) log.info("IM 绑定已清理 session={} 摘掉 {} 条 chat", sessionId, n);
        return n;
    }

    /**
     * 手工补一条 open_id→chat 映射（网页管理台的「我自己填」入口）。
     *
     * <p>为什么需要：菜单事件只有 open_id，映射完全靠"这个人先在单聊里发过一句话"学到。
     * 首次配置时人往往正卡在"菜单点了没反应"上，而这恰恰是因为还没有映射 ——
     * 死循环。给他一条从飞书开发者后台/API 调试台抄来的 id 手工绑定的路，是唯一的破局口。
     *
     * @return 错误信息；null=成功
     */
    String bindOpenChat(String openId, String chatId) {
        if (openId == null || !openId.startsWith("ou_") || openId.length() < 8) {
            return "open_id 看起来不对（应以 ou_ 开头，取自开发者后台事件体或 /status）";
        }
        if (chatId == null || !chatId.startsWith("oc_") || chatId.length() < 8) {
            return "chat_id 看起来不对（应以 oc_ 开头，取自单聊会话的 URL 或消息事件体）";
        }
        bindings.bindOpenId(openId, chatId);
        log.info("IM 手工绑定 open={} → chat={}", ImBindings.briefId(openId), ImBindings.briefId(chatId));
        return null;
    }

    /**
     * 网页管理台把一条提醒主动发到某个 chat（"我改完配置了，重新推一张卡片给我"）。
     *
     * <p>只做只读推送，不起 run：起 run 的入口必须唯一（{@code Runner.run}），
     * 而管理台没有"发什么指令"这个语义，硬塞一个输入框反而诱导人在这里绕开 busy 表。
     *
     * @return 错误信息；null=已发出
     */
    String nudge(String chatId, String what) {
        ImChannel c = channel;
        if (c == null || !c.isConnected()) return "IM 通道未连接（先在单聊里发一句话，或看 serve 日志的飞书行）";
        if (chatId == null || chatId.isBlank()) return "缺少 chat（这条 open_id 还没被学到）";
        String kind = what == null ? "sessions" : what.trim().toLowerCase();
        if ("console".equals(kind) || "web".equals(kind)) {
            doConsole(chatId);
            return null;
        }
        if ("pending".equals(kind)) {
            sendPending(chatId);
            return null;
        }
        sendSessions(chatId, bindings.peek(chatId));
        return null;
    }

    /**
     * 网页管理台（侧边栏）的左栏数据：一条 chat 一行。
     *
     * <p><b>为什么以 chat 为轴而不是以 session 为轴</b>：飞书单聊的 chat_id 恒定一条，
     * 需求要的是「这条聊天现在对着哪条会话、以前用过哪些会话」。会话本身的全量列表
     * 页面已经有 {@code /api/sessions}，这里只补 IM 侧才有的那三件事（绑定、命名、历史序），
     * 免得出现第二份会话渲染口径。
     *
     * <p>{@code openIds} 是反向学到的人：手工绑定与排障时要能看出「这条 chat 是谁的」。
     */
    List<ChatRow> chats() {
        Map<String, Integer> waitA = approvals.counts();
        Map<String, Integer> waitQ = questions.counts();
        List<ChatRow> out = new ArrayList<>();
        for (Map.Entry<String, String> e : bindings.snapshot().entrySet()) {
            String chat = e.getKey();
            String sid = e.getValue();
            // busy 只问引擎，不校验 sid 是否还在库里：绑定指向已删会话是可达状态（见测试），
            // 此时 busy 返回 false、label 退回 id —— 页面要能把这行露出来标成"已删"，
            // 而不是当它不存在（"我明明绑过，列表里找不到"正是本需求要治的静默失效）。
            boolean run = sid != null && !sid.isBlank() && runner.busy(sid);
            int a = sid == null ? 0 : waitA.getOrDefault(sid, 0);
            int q = sid == null ? 0 : waitQ.getOrDefault(sid, 0);
            StringBuilder opens = new StringBuilder();
            for (String o : bindings.opensOf(chat)) {
                if (opens.length() > 0) opens.append(' ');
                opens.append(ImBindings.briefId(o));
            }
            out.add(new ChatRow(chat, ImBindings.briefId(chat), sid, label(sid, 40),
                    ImView.cut(bindings.touchedAt(chat), 32), bindings.history(chat),
                    run, a + q, opens.toString()));
        }
        // 正在跑的那条排前面：侧边栏很窄，一屏只放得下两三行，先看到自己在用的才有用。
        out.sort((x, y) -> Boolean.compare(!y.running(), !x.running()));
        return List.copyOf(out);
    }

    /**
     * 网页管理台的配置回显（一行话说明「后台菜单该填什么事件标识」）。
     *
     * <p>为什么摊到页面上而不是只写在 config 注释里：菜单项是在飞书开发者后台配的，
     * 事件标识必须与服务端认得的别名<b>逐字相同</b>，而这份别名又能被 config 改掉。
     * 让人在页面上直接抄，比让他去翻 example.json 更不容易配错 —— 配错的表现是
     * 「点了毫无反应」，属于最难自查的那一类。
     */
    Map<String, String> consoleMeta() {
        Map<String, String> m = new java.util.LinkedHashMap<>();
        m.put("mounted", String.valueOf(channel != null));
        m.put("connected", String.valueOf(channel != null && channel.isConnected()));
        m.put("channel", channel == null ? "-" : channel.name());
        m.put("bot", channel == null ? "" : ImBindings.briefId(nullToEmpty(channel.botOpenId())));
        m.put("base", webBase());
        m.put("appMode", cfg.webAppMode());
        m.put("menuEnabled", String.valueOf(cfg.menuEnabled()));
        m.put("menuNew", String.join(" / ", cfg.menuNewSessionKeys()));
        m.put("menuList", String.join(" / ", cfg.menuListSessionKeys()));
        m.put("menuConsole", String.join(" / ", cfg.menuConsoleKeys()));
        m.put("menuHelp", String.join(" / ", cfg.menuHelpKeys()));
        m.put("listLimit", String.valueOf(cfg.sessionListLimit()));
        m.put("shareWeb", String.valueOf(cfg.shareWebSessions()));
        // 活性摘要摊到页面上，而不是只进日志：长连接假死时唯一还能打开的就是这个页面
        //（它走局域网 HTTP，不依赖那条坏掉的 wss）。让人在这里看见"最后一次入站是 3 小时前"，
        // 比让他去翻服务端日志快得多 —— 本次排障正是缺这份回显才绕了十几轮。
        ImChannel c = channel;
        if (c != null) {
            try {
                java.util.Map<String, String> lv = c.liveness();
                // 键名<b>原名透传</b>，不加前缀：管理台 js 就是按 heartbeat/lastInboundMs 这些名字读的，
                // 改成 liveXxx 会让前后端各说各话（我第一版就踩了，页面永远显示"—"）。
                // 刻意不搬 "connected" —— 上面已按契约层口径写过一次，值相同，重复覆盖只是噪音。
                for (String k : new String[]{"lastInboundMs", "sinceStartMs", "lastInboundKind",
                        "inboundCount", "heartbeat", "everConnected", "reconnecting", "reconnectCount"}) {
                    String v = lv.get(k);
                    if (v != null && !v.isEmpty()) m.put(k, v);
                }
                long lastMs = parseLong(lv.get("lastInboundMs"));
                if (lastMs > 0) {
                    m.put("lastInboundAgo", ImLiveness.ago(System.currentTimeMillis() - lastMs));
                } else if ("true".equals(lv.get("connected"))) {
                    m.put("lastInboundAgo", "本次启动以来无入站");
                }
            } catch (Throwable ignored) {
                // 活性只是锦上添花：读不到就不显示，绝不能让它把管理台接口整体打挂
            }
        }
        return m;
    }

    private static long parseLong(String s) {
        try {
            return s == null || s.isBlank() ? 0L : Long.parseLong(s.trim());
        } catch (NumberFormatException bad) {
            return 0L;
        }
    }

    private static String nullToEmpty(String s) {
        return s == null ? "" : s;
    }

    /** 网页管理台左栏的一行（一条 IM chat 的绑定视图）。 */
    public record ChatRow(String chat, String chatBrief, String session, String sessionLabel,
                          String lastActive, List<String> history, boolean running,
                          int waiting, String openIds) {
    }

    /** 供 ServeCommand 注入网页基址：配置没写时用真实监听端口拼，卡片上的链接才不会是死链。 */
    void setWebBase(String base) {
        this.webBase = base == null ? "" : base.trim();
    }

    // ==================== 出站 ====================

    private void reply(String chatId, String markdown) {
        ImChannel c = channel;
        if (c == null) return;
        // 菜单/cardAction 事件在极少数情况下给不出 chat_id（SDK 未解析到 chat 场景）。
        // 空串会让 SDK 直接报参数错误并把一次正常操作变成一条 warn 日志，这里提前挡掉。
        if (chatId == null || chatId.isBlank()) {
            log.debug("IM 无投递目标，跳过发送：{}", ImView.cut(markdown, 40));
            return;
        }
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

    /** 本通道当前绑定的 chat 列表（网页管理台的左栏：谁在用哪条会话）。 */
    java.util.Map<String, String> boundChats() {
        return bindings.snapshot();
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
     * 长连接活性检查（看门狗），由 {@code ImMount} 的轮询线程<b>每轮独立调用</b>。
     *
     * <p>刻意不放进 {@link #pollPending()}：那里第一行是 {@code if (!isConnected()) return}，
     * 而"SDK 已承认断开"恰恰是最该报警的一种，会被那句直接跳过；另外待办轮询有自己的开关
     * （{@code pending_poll_seconds<=0} 时线程压根不起），两个功能不该互相绑死。
     *
     * <p>为什么需要它：飞书长连接会<b>假活</b>——TCP 挂着、{@code isConnected()} 恒 true，
     * 但平台侧早把这条 device_id 摘了，于是菜单点了没反应、消息发进来也无响应，
     * 而日志里<b>一行错误都没有</b>。本次排障就是被这个静默困住，一度误判成"后台没订阅"。
     *
     * <p>分级判据在 {@link ImLiveness}（那里说清为什么单看零入站会误报夜间盘、
     * 单看 isConnected 又永远发现不了）。这里<b>不做自动重连</b>：serve 上可能正跑长任务，
     * 重启通道会打断进行中的 run 与卡片流，重连交给人。
     */
    void checkLiveness() {
        if (liveness.disabled()) return;
        ImChannel c = channel;
        if (c == null) return;
        ImLiveness.Verdict v;
        try {
            v = liveness.judge(c.liveness(), System.currentTimeMillis());
        } catch (Throwable bad) {
            log.debug("IM 活性检查异常（忽略，不影响收发）: {}", brief(bad));
            return;
        }
        if (!liveness.shouldWarn(v, System.currentTimeMillis())) return;
        log.warn("IM 长连接可能已失效（{}）：{}。阈值 {} 秒；恢复办法是重启 serve（本进程刻意不自动重连）",
                v.level(), v.detail(), liveness.staleSeconds());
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
