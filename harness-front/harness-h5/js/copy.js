/* harness-j H5 · 一键复制「提问 / 回答」的整段原文
 *
 * 与 md.js 给代码块挂的那个 .copy 是两码事，别混用：
 *  · .copy    —— 拷 pre.code 里**已渲染出来**的代码，节点里就是全文，读 innerText 即可；
 *  · .copymsg —— 拷一条消息的原文，而页面上显示的常常**不是全文**：
 *      - 后端按 WebDefaults.DEF_HISTORY_MAX_CHARS 截字段（回 part.cut / part.rawLen）；
 *      - 前端再按 SUM.user / SUM.text 行数折叠（putLong 只建前 N 行 DOM）。
 *    所以这里一律走「取原文」链路：内存里有全文就用全文，否则按 seq 回源 /api/raw。
 *    直接读 bubble.innerText 会把"展开全文（另有 N 行未显示）"那句按钮文案也一起拷进去，
 *    且只有半截正文 —— 复制出来的东西必须是用户没说出口的那句话本身，一个字都不能多。
 *
 * 按钮刻意挂在 .msg 上（而不是 .bubble 里）：气泡内容会被 md()/putLong 整块重写，
 * 塞在里面迟早被冲掉；挂在父节点上则一次追加就长期有效。 */

import { fetchRaw } from './pager.js';
import { state } from './state.js';

const ICON = '⧉';
const FLASH_MS = 1200;

/**
 * 写剪贴板。
 *
 * 旧代码是裸调 navigator.clipboard.writeText(...)：页面通过 http://192.168.x.x 这类
 * **非安全上下文**远程访问时 navigator.clipboard 根本是 undefined，一点就抛异常，
 * 表现为"按钮是死的、什么反馈都没有"。所以这里两级兜底 + 如实回报成败。
 */
async function writeClip(text) {
  const s = String(text == null ? '' : text);
  try {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      await navigator.clipboard.writeText(s);
      return true;
    }
  } catch (e) { /* 权限被拒/非安全上下文：落到 execCommand */ }
  try {
    const ta = document.createElement('textarea');
    ta.value = s;
    ta.setAttribute('readonly', '');
    // 不能用 display:none（iOS Safari 上不可见的 textarea 选不中、execCommand 直接返回 false），
    // 也不能让它影响布局 —— 挪出视口是唯一两边都稳的写法。
    ta.style.cssText = 'position:fixed;top:-1000px;left:0;height:20px;opacity:0';
    document.body.appendChild(ta);
    if (ta.focus) ta.focus();
    if (ta.select) ta.select();
    try { ta.setSelectionRange(0, s.length); } catch (e) {}
    const ok = typeof document.execCommand === 'function' && document.execCommand('copy');
    ta.remove();
    return !!ok;
  } catch (e) {
    return false;
  }
}

/** 按 seq 回源取某 part 的原文字段（与 addMore 展开走的是同一份缓存，命中就不再请求）。 */
async function rawField(seq, idx, field) {
  const m = await fetchRaw(seq);
  if (!m) return null;                       // fetchRaw 内部已 addNote，这里只回失败信号
  const p = (m.parts || [])[idx] || {};
  return String(p[field] || '');
}

/**
 * 解析出该消息的完整原文。
 * src = { text }（已有全文）或 { seq, idx, field }（被截断，需回源）。
 * 返回 null = 拿不到（调用方据此提示失败，绝不静默拷半截）。
 */
async function resolveText(src) {
  if (!src) return null;
  if (src.text != null) return String(src.text);
  if (!src.seq) return null;
  if (state.session == null) return null;    // 回源要带 session，没选中会话就是无主请求
  return await rawField(src.seq, src.idx || 0, src.field || 'text');
}

function flash(btn, ok) {
  btn.textContent = ok ? '✓' : '✕';
  btn.classList.add(ok ? 'done' : 'fail');
  if (btn._flash) clearTimeout(btn._flash);
  btn._flash = setTimeout(() => {
    btn.textContent = ICON;
    btn.classList.remove('done', 'fail');
  }, FLASH_MS);
}

/**
 * 给一条消息挂复制按钮（就地返回按钮节点，方便测试/复用）。
 * host = .msg；src 见 resolveText。label 只影响 title 文案。
 */
function addCopy(host, src, label) {
  if (!host || !host.appendChild) return null;
  const b = document.createElement('button');
  b.type = 'button';
  b.className = 'copymsg';
  b.textContent = ICON;
  b.title = '复制' + (label || '本条原文') + '（完整内容，不受页面折叠影响）';
  b.setAttribute('aria-label', '复制' + (label || '本条'));
  b.onclick = async (e) => {
    // 阻断冒泡：.msg.user 整行绑着 selectSession 之类交互（未来加在轮上时），
    // 复制不该顺手触发它们；同时 .tool .head 的 onclick 会切展开态。
    if (e && e.stopPropagation) e.stopPropagation();
    if (b._pending) return;
    b._pending = true;
    b.classList.add('busy');
    try {
      const t = await resolveText(src);
      if (t == null) { flash(b, false); b.title = '取原文失败，请重试或先展开全文'; return; }
      flash(b, await writeClip(t));
    } finally {
      b._pending = false;
      b.classList.remove('busy');
    }
  };
  host.appendChild(b);
  return b;
}

/**
 * 「这段文本是不是已经完整」——决定要不要挂回源描述符。
 * part.cut 是服务端截断标记；rows 是前端 putLong 的行数闸门（超行就只渲染了前若干行）。
 */
function srcOf(part, field, seq, idx, rows) {
  const v = String((part && part[field]) || '');
  const truncated = !!(part && (part.cut || part.rawLen)) || (rows != null && v.split('\n').length > rows);
  if (!truncated) return { text: v };
  return { seq, idx, field };
}

/* ---------------- 「每轮最终输出」的复制入口 ----------------
 * 判据与 js/rail.js 的 rowsOf() 严格同源（那边把同一句当作「AI」索引行）：
 * 一轮里最后一个「含 .bubble 且不含 .tool」的 assistant 消息 = 模型这次最终交出的答案。
 * 刻意不自己再判一遍"哪段算最终"——两套判据必然漂移（工具卡也挂在 assistant 的 .msg 里，
 * 见 tool.ensureBubbleHost，凭感觉挑会拷到一段过程叙述）。
 *
 * 为什么按轮挂一个、而不是给每段 assistant 正文都挂：一轮里模型可能连说三四段
 * （中间夹工具调用），那些是过程叙述；用户要拷走的是最后那段结论。
 */
const liveSrc = new WeakMap();     // 流式定稿的 msg -> { text }（内存里就有全文，不必回源）

/** 历史回放侧把定位信息留在节点上，点击时按 seq 回源取全文。 */
function markMsg(msg, seq, idx) {
  if (!msg) return;
  if (seq) msg.dataset.cseq = String(seq);
  if (idx != null) msg.dataset.cidx = String(idx);
}
/** SSE 定稿时登记全文（refreshTail 换掉节点后自然失效，由回放侧接管）。 */
function noteLive(msg, text) {
  if (msg) liveSrc.set(msg, { text: String(text || '') });
}

function finalAnswerOf(turnEl) {
  if (!turnEl || !turnEl.querySelectorAll) return null;
  let last = null;
  for (const m of turnEl.querySelectorAll('.msg')) {
    if (!m.classList.contains('assistant') || m.classList.contains('note')) continue;
    if (!m.querySelector('.bubble') || m.querySelector('.tool')) continue;
    last = m;
  }
  return last;
}

/** 摘掉一条消息上的"最终答案"标记与按钮。 */
function demote(msg) {
  if (!msg || !msg.classList || !msg.classList.contains('hasfinal')) return;
  msg.classList.remove('hasfinal');
  const o = msg.querySelector('.copymsg');
  if (o) o.remove();
}

/** 该消息该拷什么：SSE 现场登记的全文优先，否则用回放侧留下的 seq/idx 回源取全文。 */
function srcFor(msg) {
  const live = liveSrc.get(msg);
  if (live) return live;
  if (msg.dataset.cseq) return { seq: +msg.dataset.cseq, idx: +(msg.dataset.cidx || 0), field: 'text' };
  return null;
}

/**
 * O(1) 版本：刚定稿的这段就是该轮"最后一段回答"，所以只需把上一条摘掉、把自己升上来。
 * SSE 每定稿一段都要调（一轮里可能几百次），所以刻意不扫整轮；模型后面又说了新的，
 * 下一次调用自然替换 —— 按钮永远只挂在那句最终输出上，一轮只有一颗。
 */
function promote(msg) {
  if (!msg || !msg.closest) return null;
  const host = msg.closest('.wrap.turn');
  if (!host) return null;                  // 不在任何轮里（临时 fragment）：等进文档后再挂
  const src = srcFor(msg);
  if (!src) return null;                   // 定位不到原文就不挂，绝不拷半截
  const prev = host.querySelector('.msg.hasfinal');
  if (prev && prev !== msg) demote(prev);
  if (!msg.querySelector('.copymsg')) {
    msg.classList.add('hasfinal');
    addCopy(msg, src, '模型这次最终的输出');
  }
  return msg;
}

/**
 * 全量重扫版：按 finalAnswerOf 找出该轮唯一的最终答案并挂上（幂等，O(该轮消息数)）。
 * 历史回放/尾轮重建后各调一次 —— 那些路径节点是新建的，没有"上一条"可继承。
 */
function markFinalCopy(turnEl) {
  if (!turnEl || !turnEl.querySelectorAll) return null;
  const f = finalAnswerOf(turnEl);
  for (const m of turnEl.querySelectorAll('.msg.hasfinal')) if (m !== f) demote(m);
  if (!f) return null;
  promote(f);
  return f;
}

export { ICON, addCopy, demote, finalAnswerOf, markFinalCopy, markMsg, noteLive,
  promote, resolveText, srcFor, srcOf, writeClip };
