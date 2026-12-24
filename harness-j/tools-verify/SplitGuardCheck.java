import dev.harnessj.engine.AgentEngine;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * AgentEngine 拆分的两条<b>结构不变式</b>自检（拆分评估 §D6）。
 *
 * <p>为什么要做成能跑的自检，而不是写在注释里的规矩：
 * "新增代码不往 AgentEngine 里加""协作者不许反向引用引擎"这类约定，
 * 光靠评审口头承诺一定会被一个赶时间的改动绕过 —— 绕过的方式还特别自然
 * （"就先加个 int 计数器，回头再抽"）。反射检查 20 行，跑一次几秒钟，
 * 绕不过去。
 *
 * <p>与 {@code ConstantGuards}/{@code StartupGuards} 同理：{@code -DskipTests} 下 JUnit 根本不执行，
 * 而 {@code bin/harness-j.sh} 的重打包正是那条命令，所以"测试里锁住了"对线上毫无保护。
 * 本脚本走 tools-verify 那条 javac/java 通道。
 *
 * 用法：
 * <pre>
 *   $J -cp harness-cli/target/harness-cli-*.jar:tools-verify tools-verify/SplitGuardCheck.java
 * </pre>
 */
public class SplitGuardCheck {

    static int fail = 0;

    static void ok(boolean c, String m) {
        System.out.println((c ? "  PASS " : "  FAIL ") + m);
        if (!c) fail++;
    }

    /**
     * 允许出现在 AgentEngine 上的<b>协作者/装配</b>字段类型。
     * 新增项必须在这里显式登记 —— 这一步就是 review 点：
     * 想加字段，先想清楚它是不是又一个该独立出去的簇。
     */
    static final Set<String> ALLOWED = Set.of(
            "dev.harnessj.llm.LlmClient",
            "dev.harnessj.tool.ToolRegistry",
            "dev.harnessj.store.SessionStore",
            "dev.harnessj.permission.PermissionEngine",
            "dev.harnessj.permission.ApprovalManager",
            "dev.harnessj.context.PromptComposer",
            "dev.harnessj.context.Compactor",
            "dev.harnessj.engine.EngineConfig",
            "dev.harnessj.event.EventBus",
            "dev.harnessj.snapshot.SnapshotHook",
            "dev.harnessj.context.SummaryCompactor$CompactionService",
            // 拆分产物：引擎级单例协作者（生命周期 == 引擎，不是 run）
            "dev.harnessj.engine.WindowGauge",
            "dev.harnessj.engine.CompactionCoordinator",
            // 提前交卷簇（拆分第七步）：只拿 store + 开关，不回调引擎
            "dev.harnessj.engine.PrematureStopWatcher");

    /**
     * AgentEngine 的<b>行数棘轮上限</b>（检查⑤）。只能下调，上调必须进 diff 被 review。
     * 2026-12-23 基线 1160（S1~S6 拆分后）；S5b 删掉内联三重退出链与影子脚手架后应下调至 ~1120。
     *
     * <p><b>2026-12-24 上调至 1164，原因（拆分第七步 · 提前交卷簇）</b>：
     * 该簇的判定/留痕/nudge 共 65 行已整体抽到 {@code PrematureStopWatcher}，
     * 引擎侧只剩 4 行接线（字段声明、构造、{@code onStep} 一步自记、{@code detectAndNudge} 一处收口），
     * 每行都不可省 —— 移除任一行簇就停止工作。实测轨迹：
     * {@code 1160 → 1236}（簇内联在引擎里，本次违规）→ 抽出后 {@code 1164}。
     * 也就是说<b>抽取确实生效了（净降 72 行），只是接线成本 4 行消不掉</b>。
     *
     * <p>⚠ 另需知情的既有事实：上调前的 HEAD 已是 1165（提交「提交部分代码」把基线甩在后面
     * 且未跑本护栏），所以这次并非"新簇顶破基线"，而是把已越界的文件重新压回接近基线。
     *
     * <p><b>下次必须下调</b>：S5b 删掉内联三重退出链与影子脚手架时可回收数十行
     * （实测 {@code drift} + {@code verdictKey} 约 37 行、影子段约 25 行，且内联链本身还要减），
     * 届时基线应跟着降到实际值，别把这次+4 变成永久豁免。
     */
    static final int MAX_ENGINE_LINES = 1164;

    /** 一旦出现这些类型，就说明有人把"per-run 可变状态"挂成了引擎字段。 */
    static final Set<String> FORBIDDEN_SIMPLE = Set.of(
            "int", "long", "boolean", "double", "float", "short", "byte", "char",
            "Integer", "Long", "Boolean", "Double", "String",
            "AtomicInteger", "AtomicLong", "AtomicBoolean", "AtomicReference",
            "Map", "ConcurrentHashMap", "HashMap", "List", "ArrayList", "Set", "RunState");

    public static void main(String[] a) {
        System.out.println("== AgentEngine 结构护栏 ==");

        // ① 引擎不得持有 per-run / 可变裸状态
        List<String> bad = new ArrayList<>();
        for (Field f : AgentEngine.class.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;      // static 常量/日志不管
            String type = f.getType().getName();
            String simple = f.getType().getSimpleName();
            // 严格白名单：曾写过 `|| type.startsWith("dev.harnessj.")` 兜宽松，结果负向验证
            // （从白名单拿掉一个类型）根本不报警 —— 等于任何 harness 类型都能加字段，
            // 白名单形同虚设。这条检查的全部意义就在"加字段必须先来这里登记"。
            if (FORBIDDEN_SIMPLE.contains(simple)) {
                bad.add(f.getName() + ":" + simple);
            } else if (!ALLOWED.contains(type)) {
                bad.add(f.getName() + ":" + type + "(未登记)");
            }
        }
        ok(bad.isEmpty(), "AgentEngine 无非协作者/可变裸状态字段"
                + (bad.isEmpty() ? "" : " → " + bad));

        // ② 拆出去的协作者不得反向引用引擎（依赖必须单向）
        //    只看字段类型与方法签名/父类，注释里的提及不算依赖。
        String[] collaborators = {"WindowGauge", "CompactionCoordinator", "TurnDecider",
                "HistoryView", "EngineSupport", "RunState", "PrematureStopWatcher"};
        List<String> cycles = new ArrayList<>();
        for (String cn : collaborators) {
            Class<?> c;
            try {
                c = Class.forName("dev.harnessj.engine." + cn);
            } catch (ClassNotFoundException e) {
                cycles.add(cn + ":类不存在");
                continue;
            }
            for (Field f : c.getDeclaredFields()) {
                if (refsEngine(f.getType())) cycles.add(cn + "." + f.getName() + " → " + f.getType().getName());
            }
            for (var m : c.getDeclaredMethods()) {
                if (refsEngine(m.getReturnType())) cycles.add(cn + "#" + m.getName() + " 返回 " + m.getReturnType());
                for (Class<?> p : m.getParameterTypes()) {
                    if (refsEngine(p)) cycles.add(cn + "#" + m.getName() + " 入参 " + p.getName());
                }
            }
            if (refsEngine(c.getSuperclass())) cycles.add(cn + " extends 引擎");
            for (Class<?> itf : c.getInterfaces()) {
                if (refsEngine(itf)) cycles.add(cn + " implements " + itf.getName());
            }
        }
        ok(cycles.isEmpty(), "协作者对 AgentEngine 零代码依赖（§D6 单向）"
                + (cycles.isEmpty() ? "" : " → " + cycles));

        // ③ 关键不变式类型仍在（拆分不回退）
        boolean runStateSeparate = false;
        try {
            Class<?> rs = Class.forName("dev.harnessj.engine.RunState");
            runStateSeparate = rs.getDeclaredConstructor().getName() != null
                    && !AgentEngine.class.getName().contains("$" + rs.getSimpleName());
        } catch (Throwable ignore) {
        }
        ok(runStateSeparate, "RunState 是独立类型（非 AgentEngine 内联类）");

        // ④ 影子脚手架的"到期日" —— 防两种腐化，缺一种都不算护栏
        //
        // (a) 只加"脚手架存在就 FAIL"的话，在 S5a 阶段（就是现在）会立刻变红，
        //     于是大家习惯它的红，等真该修的时候这条已经被无视了 —— 等于没有检查。
        //     所以用一个显式标志表达"脚手架此刻是合法的"，把到期时点变成<b>一次代码改动</b>：
        //     想做 S5b 的人必须先把它翻成 true，翻了之后只要内联链还在就报警。
        //     "临时"这件事由此获得可执行的定义，而不是靠注释里一句"S5b 才删"。
        // (b) 反向也要查：TurnDecider 若不再被 AgentEngine 调用，说明影子期结束但代码没收尾，
        //     或被整体绕过 —— 那 16 条 TurnDeciderTest 就在测一段没有生产调用点的死逻辑。
        String code = null;
        try {
            java.nio.file.Path src = engineSource();
            if (src != null) code = java.nio.file.Files.readString(src);
        } catch (Exception e) {
            System.out.println("  SKIP 影子检测（读源码失败：" + e + "）");
        }
        if (code == null) {
            // 找不到源码时必须 SKIP 而不是判 FAIL：两个标志默认 false 会让下面每条都必然变红，
            // 一个"因为工作目录不对而报警"的自检，和大家习惯的常红噪音没有区别。
            System.out.println("  SKIP 影子检测（找不到 AgentEngine.java，请在 harness-j 目录下运行）");
        } else {
            boolean inlineGateAlive = code.contains("!lastAssistant.hasUnresolvedTools()")
                    && code.contains("innerNatural");   // 三重退出的内联写法是否还在
            boolean shadowAlive = code.contains("TurnDecider.decide(")
                    && code.contains("drift(sessionId"); // 影子脚手架是否还在
            if (!S5B_DONE) {
                ok(shadowAlive && inlineGateAlive,
                        "S5a 影子期成立：内联链与 TurnDecider <b>并存</b>（内联=权威，Decider=被比较）"
                                + " [shadow=" + shadowAlive + " inline=" + inlineGateAlive + "]");
            } else {
                // 消息按结果分支写：ok() 会同时用于 PASS/FAIL 两种前缀，
                // 首版把失败语气（"但…仍在"）写死在消息里，通过时读起来自相矛盾，
                // 排查时会让人误以为已经红了。
                ok(!inlineGateAlive, inlineGateAlive
                        ? "内联三重退出链仍在，但 S5B_DONE=true 已声明切换完成（删内联链 + drift/verdictKey + 本标志）"
                        : "S5b 已切换：内联三重退出链已删除");
                ok(!shadowAlive, shadowAlive
                        ? "S5B_DONE=true 但影子脚手架仍在（drift/verdictKey 应随内联链一起删）"
                        : "S5b 已切换：影子脚手架已删除");
            }
        }
        // 切换完成与否都适用：Decider 必须真在被使用，否则它就是另一个没人调的抽象层。
        // 首版这里写成"AgentEngine 有 drift/verdictKey 方法 || S5B_DONE"，被负向验证否掉了：
        // S5B_DONE=true 时它短路成恒 PASS，而那恰恰是最该发现"脚手架被整个删掉、连 Decider 调用
        // 一起删没"的时点。改成源码里是否还引用 TurnDecider —— S5a（影子）与 S5b（分派）两阶段都成立。
        if (code != null) {
            ok(code.contains("TurnDecider."), "AgentEngine 仍在使用 TurnDecider（不是无主的抽象层）");

            // ⑤ 反增长棘轮：AgentEngine 只能变短，不能变长。
            //    "以后别往引擎里加代码"写进口头约定一定会被绕过，绕过方式还很自然
            //    （"先塞这儿，回头再抽"）。棘轮把规矩变成一个数字：基线随每次成功的抽取下调，
            //    要上调就必须改动本常量 —— 于是它会出现在 diff 里，成为必须被 review 的那一行。
            //    基线取当前实测 1160；S5b 删掉内联链与影子脚手架后应下调到 ~1120 以下。
            long lines = code.lines().count();
            ok(lines <= MAX_ENGINE_LINES,
                    "AgentEngine 行数 " + lines + " ≤ 基线 " + MAX_ENGINE_LINES
                            + "（新增簇请先抽到协作者；确需上调基线，改本常量并在提交说明写清原因）");
        }

        System.out.println(fail == 0 ? "\nSPLIT-GUARD OK" : "\nSPLIT-GUARD FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }

    /**
     * S5b 是否已完成。<b>这是影子模式的到期开关。</b>
     *
     * <p>当前为 {@code false}：主循环里的三重退出判定仍是内联写法（权威），{@code TurnDecider}
     * 只在影子比较中被调用。做完 S5b（删内联链、改 {@code switch(shadow)} 分派）时把它翻成
     * {@code true}，本检查随即开始要求脚手架一起删除。
     *
     * <p>翻之前必须满足：真机评测会话跑满一轮且 {@code 决策漂移} 日志为 0（不是只有单测的 0，
     * 见拆分评估 §D4 第 5 步）；且注意 {@code TruncationGaveUp} 在真实 loop 里要 break 但不是
     * {@code Verdict.Break} 实例 —— 分派必须按"是否终止本轮"归类（该坑已写在 AgentEngine 注释里）。
     */
    static final boolean S5B_DONE = false;

    /**
     * 定位 AgentEngine 源码。支持两种工作目录：monorepo 根（{@code harness-j/} 下）与
     * 模块根（{@code harness-engine/} 下）—— 与 {@code SplitGuardCheck} 其余检查一样，
     * 找不到就返回 null 由调用方 SKIP，<b>不能</b>默认成 false 再判 FAIL。
     */
    private static java.nio.file.Path engineSource() {
        String[] cands = {
                "harness-engine/src/main/java/dev/harnessj/engine/AgentEngine.java",
                "src/main/java/dev/harnessj/engine/AgentEngine.java",
                "../harness-engine/src/main/java/dev/harnessj/engine/AgentEngine.java",
        };
        for (String c : cands) {
            java.nio.file.Path p = java.nio.file.Path.of(c);
            if (java.nio.file.Files.exists(p)) return p;
        }
        return null;
    }

    private static boolean refsEngine(Class<?> t) {
        return t != null && t.getName().startsWith("dev.harnessj.engine.AgentEngine");
    }
}
