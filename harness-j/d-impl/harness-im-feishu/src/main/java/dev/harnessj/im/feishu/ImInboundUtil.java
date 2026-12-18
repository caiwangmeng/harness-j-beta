package dev.harnessj.im.feishu;

/**
 * 飞书入站的小工具：@ 清理、资源占位判定、id 缩写。
 *
 * <p>放在实现层——只有这里懂飞书的文本形状（{@code @_user_1}、{@code <audio key="…"/>）。
 * 宿主（harness-cli）拿到的已经是清洗过的 {@code ImInbound}，不认识这些标记。
 */
final class ImInboundUtil {

    private ImInboundUtil() {
    }

    /**
     * 飞书 @ 占位形如 {@code @_user_1}；去掉它们与多余空白，剩下的才是真正的用户输入。
     *
     * <p>不清零宽字符会踩坑：从别的消息复制粘贴过来常带 U+200B，斜杠指令 {@code /history}
     * 前多一个不可见字符就判不出是指令了（表现为"当普通文本发给模型"）。
     */
    static String stripMentions(String raw) {
        if (raw == null) return "";
        String s = raw.replaceAll("@_user_\\d+", " ").replaceAll("@_all", " ");
        s = s.replace('\u3000', ' ').replace('\u200b', ' ').replace('\ufeff', ' ');
        return s.trim();
    }

    /**
     * 飞书把语音/图片/视频/文件消息写成 content 里的占位标签，形如
     * {@code <audio key="file_v3_0018…" duration="1s"/>}、{@code <img key="img_v2_…"/>}。
     *
     * <p>它们<b>不是</b>用户说的话。原样透传的实测后果（本机 fs-bb45435b827e 会话）：
     * 一条语音变成一串 XML 进了 prompt，模型只能硬猜（reasoning 写着 "The user sent an
     * audio message. I should transcribe it or..."），于是真跑掉一整轮、烧掉 token，
     * 还把会话标题污染成 {@code <audio key='file_v3_0018}。
     */
    private static final java.util.regex.Pattern RESOURCE_TAG = java.util.regex.Pattern.compile(
            "<\\s*(audio|img|image|media|video|file)\\b[^>]*\\bkey\\s*=[^>]*/?>",
            java.util.regex.Pattern.CASE_INSENSITIVE);

    /**
     * 要求标签内出现 {@code key=}，是因为飞书每条占位都带资源 key
     * （{@code <audio key="file_v3_…"/>}）。这个约束直接挡掉误伤：代码里的
     * {@code a<img && b>file} 与 HTML 的 {@code <img src="…">} 都没有 key=，
     * 不会被当成占位而静默删掉（实测踩过，见 ImInboundUtilTest）。
     */
    static String stripResourceTags(String s) {
        return s == null ? "" : RESOURCE_TAG.matcher(s).replaceAll(" ").trim();
    }

    /**
     * 整条消息是否"只有资源占位、没有实质文字"。
     *
     * <p><b>判据刻意保守</b>：没有资源标签一律返回 false；有标签时还要看剥完后剩几个字
     * （≤{@link #TRIVIAL_LEFTOVER_CHARS} 才算纯资源）。带话的（"这图里是什么"）走混排分支——
     * 剥掉标签后<b>照常执行</b>，只是不再把 XML 塞进 prompt。
     *
     * <p>不能无条件剥标签：本工程的日常用法是往机器人贴代码与 XML 片段，
     * 无脑剥等于静默篡改用户输入，比误触发更糟。
     */
    static boolean placeholderOnly(String raw) {
        if (raw == null || raw.isBlank()) return true;
        if (!RESOURCE_TAG.matcher(raw).find()) return false;
        String left = RESOURCE_TAG.matcher(raw).replaceAll("");
        // 残留里有字母或汉字就算人在说话（"看"／"这是啥"都是完整指令）；
        // 只数长度不行：一个"看"字长度才 1，会被当成标点吞掉。
        return left.chars().noneMatch(Character::isLetterOrDigit);
    }


    /** 日志/展示用短 id：open_id 与 chat_id 都是 20+ 字符的 ou_/oc_ 串，全量打出来刷屏。 */
    static String shortId(String s) {
        if (s == null || s.isEmpty()) return "-";
        return s.length() <= 10 ? s : s.substring(0, 6) + "…" + s.substring(s.length() - 4);
    }
}
