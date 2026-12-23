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
            "dev.harnessj.engine.CompactionCoordinator");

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
                "HistoryView", "EngineSupport", "RunState"};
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

        System.out.println(fail == 0 ? "\nSPLIT-GUARD OK" : "\nSPLIT-GUARD FAIL=" + fail);
        if (fail > 0) System.exit(1);
    }

    private static boolean refsEngine(Class<?> t) {
        return t != null && t.getName().startsWith("dev.harnessj.engine.AgentEngine");
    }
}
