package dev.harnessj.common;

import dev.harnessj.common.prompts.ContextPrompts;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 上下文默认值的<b>跨常量不变式</b>（规则编号 A–F 与评审清单一一对应）。
 *
 * <p>单个阈值怎么填都不算错，错的是它们之间的<b>相对关系</b>——而这些错法编译期不报、运行期
 * 大多也不报，只会让压缩策略静默退化：该留的被裁、该裁的越裁越长、甚至 {@code substring} 越界。
 * 改本类任一 {@code DEF_} 值之前先跑这里。
 *
 * <p>依赖的方向性（记住这条就不会填反）：
 * <pre>
 *   PROTECT_TOOLCAP(12000) &gt; TOOL_RESULT_MASK_THRESHOLD(8000) &gt; 裁剪地板(2414) = MASK_HEAD + MASK_TAIL + 占位串
 * </pre>
 */
class ContextDefaultsInvariantTest {

    /**
     * 保护区掐头去尾后的<b>恒定长度</b>（头 + 占位 + 尾，与原文多长无关，见 Compactor.maskText）。
     * 所有"净收益"类判据都以它为地板——低于这个数的裁剪/掩码都是做负功。
     */
    private static final int CLIPPED_FLOOR = ContextDefaults.DEF_MASK_HEAD
            + ContextDefaults.DEF_MASK_TAIL
            + ContextPrompts.HEAD_TAIL_MARK.length();

    /** A 保护区门槛须高于远期掩码门槛：「保护」= 更宽容，否则这个词名不副实。 */
    @Test
    void 保护区门槛高于远期掩码门槛() {
        assertTrue(ContextDefaults.DEF_PROTECT_TOOLCAP > ContextDefaults.DEF_TOOL_RESULT_MASK_THRESHOLD,
                "保护区 cap 必须 > 远期掩码阈值：同一条输出落在最近轮应比落在两轮外更宽容"
                        + "（现状 cap=" + ContextDefaults.DEF_PROTECT_TOOLCAP
                        + " 阈值=" + ContextDefaults.DEF_TOOL_RESULT_MASK_THRESHOLD + "）");
    }

    /**
     * B 净收益（由 A∧F 蕴含，此处独立留一条是为了只改 cap 时报错直指本意）。
     * 被裁样本不能裁完反而变长。
     */
    @Test
    void 保护区cap高于裁剪地板_否则越裁越长() {
        assertTrue(ContextDefaults.DEF_PROTECT_TOOLCAP > CLIPPED_FLOOR,
                "cap 须 > 裁剪后恒定长度 " + CLIPPED_FLOOR + "（头"
                        + ContextDefaults.DEF_MASK_HEAD + "+尾" + ContextDefaults.DEF_MASK_TAIL
                        + "+占位" + ContextPrompts.HEAD_TAIL_MARK.length()
                        + "），否则刚过线的输出是越裁越长");
    }

    /**
     * C 防崩：{@code Compactor.maskText} 直接 {@code substring(0, HEAD)} 与
     * {@code substring(len - TAIL)}，而受害样本最短可低至 cap+1——头尾任一大于等于 cap 就抛
     * {@code StringIndexOutOfBoundsException}。这是 A–F 里唯一会真炸出异常的一条。
     */
    @Test
    void 头尾保留量小于cap_否则substring越界() {
        int cap = ContextDefaults.DEF_PROTECT_TOOLCAP;
        assertTrue(ContextDefaults.DEF_MASK_HEAD < cap,
                "MASK_HEAD(" + ContextDefaults.DEF_MASK_HEAD + ") 须 < cap(" + cap + ")");
        assertTrue(ContextDefaults.DEF_MASK_TAIL < cap,
                "MASK_TAIL(" + ContextDefaults.DEF_MASK_TAIL + ") 须 < cap(" + cap + ")");
    }

    /** D 送摘要的取样窗口不能比留在 prompt 里的还窄，否则摘要比现场更瞎。 */
    @Test
    void 摘要取样覆盖裁剪地板() {
        assertTrue(ContextDefaults.DEF_SUMMARY_TOOL_SAMPLE_CHARS > CLIPPED_FLOOR,
                "SUMMARY_TOOL_SAMPLE_CHARS(" + ContextDefaults.DEF_SUMMARY_TOOL_SAMPLE_CHARS
                        + ") 须 > 裁剪地板 " + CLIPPED_FLOOR
                        + "，否则一条输出被掐头去尾留在 body 里，送摘要的反而更少");
    }

    /** E 防手滑：阈值填 0 会让 {@code len > 0} 几乎恒真，全量无差别掩码；填负数同理且更隐蔽。 */
    @Test
    void 阈值均为正数() {
        assertTrue(ContextDefaults.DEF_TOOL_RESULT_MASK_THRESHOLD > 0, "掩码阈值非正 → 远期输出被无差别清空");
        assertTrue(ContextDefaults.DEF_PROTECT_TOOLCAP > 0, "cap 非正 → 保护区输出被无差别裁剪");
        assertTrue(ContextDefaults.DEF_MASK_HEAD > 0, "MASK_HEAD 非正 → 掐头去尾只剩尾巴，等于丢头部");
        assertTrue(ContextDefaults.DEF_MASK_TAIL > 0, "MASK_TAIL 非正 → 同上，丢尾部（报错/结论通常在尾部）");
        assertTrue(ContextDefaults.DEF_SUMMARY_TOOL_SAMPLE_CHARS > 0, "取样上限非正 → 送摘要的工具输出为空");
    }

    /**
     * F 整段抹掉是比"削中段保留 2414"更激进的一档，其触发线必须明显高于那个保留量。
     * 否则远期会把总量还不如保护区保留值的输出直接抹成 34 字符存根——激进操作落在小额样本上，
     * 两档之间失去量级差（保护区留 2414 vs 远期抹掉一个刚过阈值的东西）。
     */
    @Test
    void 远期掩码阈值高于裁剪地板() {
        assertTrue(ContextDefaults.DEF_TOOL_RESULT_MASK_THRESHOLD > CLIPPED_FLOOR,
                "掩码阈值须 > 裁剪地板 " + CLIPPED_FLOOR + "（现状阈值="
                        + ContextDefaults.DEF_TOOL_RESULT_MASK_THRESHOLD + "），否则激进程度与保留量不成比例");
    }
}
