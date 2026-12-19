/* harness-j H5 · 轮（turn）宿主 + 推理块
 *
 * 由原单文件 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价。
 * 本次新增（需求 a/b）：模型推理输出结束后**就地收起**，压成一行标题，点击再看。
 * 折叠原语（.folded / setFold / foldShell / collapseProcess）统一在 fold.js，
 * 这里只负责"什么时候建块、什么时候收"。 */

import { addCopy, noteLive, promote } from './copy.js';
import { scheduleCull } from './cull.js';
import { foldShell, foldStat, setFold } from './fold.js';
import { esc, fmtMs, fmtNum, md } from './md.js';
import { SUM } from './pager.js';
import { queueRail } from './rail.js';
import { autoScroll, el } from './scroll.js';
import { $, state, streamEl } from './state.js';

/* ---------------- 轮（turn）宿主 ----------------
 * DOM 组织单位 = 分页单位 = 一轮（一条 USER + 其后所有 ASSISTANT）。[方案 §4.1]
 * 这是 §4.2 首屏一页 / §4.3 上滑加载 / §4.5 运行期淘汰三项机制能成立的前提：
 * 都按整轮插入、移动、折叠，不会出现"半轮悬空的工具卡"。 */
function turnNode() {
  const w = el('wrap turn');
  w.dataset.turn = '1';
  return w;
}
/** 当前轮的宿主；没有就新建一个挂到尾部（SSE 实时写入全走这里）。 */
function ensureTurn() {
  if (state.turnEl && state.turnEl.isConnected) return state.turnEl;
  const w = turnNode();
  streamEl.appendChild(w);
  state.turnEl = w;
  scheduleCull();   // 新轮开出来 = 轮数 +1，越界就地折叠（rAF 合并，不额外花帧）
  return w;
}/** 下一条消息开新轮（用户发指令 / 注入指令时调）。 */
function beginTurn() {
  state.turnEl = null;
}
function msgNode(role, label, host) {
  const w = host || ensureTurn();
  const m = el('msg ' + role);
  m.appendChild(el('role', label || role));
  w.appendChild(m);
  return m;
}
function addUser(text, host) {
  // 这里<b>不</b>再按文案前缀判断"是不是引擎注入"。旧分支有两个问题：
  // ① 它是死代码——引擎提醒走 ReminderInjected 事件或历史回放的 part.origin，不会经过本函数
  //   （addUser 的唯一调用方是 input.js 里用户自己敲的那句）；
  // ② 它是个冒充入口——任何人（或模型回显的外部内容）只要让文本以该前缀开头，
  //   就会被渲染成引擎提示条，等于客户端用"文案长得像"代替"来源可判别"。
  // 判来源一律看 part.origin，见 history.js。
  const m = msgNode('user', null, host);
  const b = el('bubble');
  b.textContent = text;
  m.appendChild(b);
  // 提问的原文就在参数里（本页发出的那句），不必回源 —— 挂 { text } 而不是描述符
  addCopy(m, { text }, '这条提问');
  queueRail();   // 多了一条「你」的索引
  autoScroll();
}
function addNote(text, isErr, host) {
  const m = msgNode('note' + (isErr ? ' e' : ''), null, host);
  m.innerHTML = (isErr ? '⚠ ' : '◈ ') + esc(text).slice(0, 400);
  autoScroll();
}
function ensureBubble() {
  finalizeThinking();
  // isConnected 必须查：refreshTail()/上滑加载会整体替换节点，指针若还指着游离节点，
  // 后续 SSE 就全写进一个不在画面上的孤儿里（表现为"回答不见了"）。
  if (state.curBubble && state.curBubble.isConnected) return state.curBubble;
  const m = msgNode('assistant', 'assistant' + (state.running ? ' · 生成中' : ''));
  const b = el('bubble md');
  m.appendChild(b);
  state.curBubble = b;
  state.curBuf = '';
  state.pendingText = '';
  return b;
}
/**
 * 一个推理块的骨架：.msg.assistant > .foldable.think.thinking.(plan|model) > .fh + .fb。
 * SSE 实时与历史回放（history.renderMessage）共用它，两边结构一致，
 * 折叠态才由同一个 .folded 表达，不必为两种渲染各写一套收起逻辑。
 * opt.folded=true 直接以收起态建出来 —— 历史回放要的是这个（内容早就定稿了）。
 * 返回 { msg, box, fb }：fb = 正文宿主（流式文本 / putLong 的 .lt 往里塞）。
 */
function thinkNode(host, opt) {
  const o = opt || {};
  const plan = !!o.plan;
  const m = msgNode('assistant', o.label || (plan ? '慢思考 · 规划轮' : '模型推理'), host);
  const box = foldShell(m, 'think thinking ' + (plan ? 'plan' : 'model'),
    o.title || (plan ? '⚐ 无工具规划轮（开关启用）' : '◌ 模型自带 thinking（开关管不到）'));
  if (o.folded) setFold(box, true, { summary: o.summary || '' });
  return { msg: m, box, fb: box.querySelector('.fb') };
}
function ensureThinking(phase) {
  if (state.curThinking && state.curThinking.isConnected) return state.curThinking;
  // 新建时保持展开：正在生成的这段推理必须看得见，否则用户以为页面卡住没在思考
  const n = thinkNode(null, { plan: phase === 'plan' });
  state.curThinking = n.fb;
  state.curThinkBox = n.box;
  return n.fb;
}
/**
 * 流式收尾：整篇 md() 只在这里跑一次（§1-7），并按 §4.4 的摘要态给行数上限。
 * 超长时保留「展开全文」入口，正文留在 curBuf 里就地切，不必回源。
 */
function finalizeBubble() {
  const b = state.curBubble;
  if (b && b.isConnected) {
    const buf = String(state.curBuf || '');   // 快照：下面就把 curBuf 清空了，闭包不能引用活状态
    const lines = buf.split('\n');
    if (lines.length > SUM.text) {
      b.innerHTML = md(lines.slice(0, SUM.text).join('\n'))
        + `<button type="button" class="fold">⤓ 展开全文（另有 ${fmtNum(lines.length - SUM.text)} 行，流式期间未整篇解析）</button>`;
      const fold = b.querySelector('.fold');
      fold.onclick = () => { b.innerHTML = md(buf); fold.remove(); };
    } else {
      b.innerHTML = md(buf) || '<span style="color:#6a6a74">…</span>';
    }
    // 这段就是"模型目前最后说出的话"：登记全文（免回源）并升为唯一带复制入口的那条。
    // 后面模型又说了新的，下一次 finalizeBubble 自然把按钮挪过去 —— 一轮只有一颗。
    if (buf.trim()) { noteLive(b.parentElement, buf); promote(b.parentElement); }
    queueRail();   // 这段回答定稿 → 刷新「AI」一句话索引
  }
  state.curBubble = null;
  state.curBuf = '';
  state.pendingText = '';
  autoScroll();
}
/**
 * 一段推理结束（需求 a 的落点）：assistant 开始输出正文、发起工具调用、整轮收尾
 * 这三条路径都会先调到这里 → 就地收起这一段，"这次模型推理"压成一行标题。
 * 刻意保留 DOM 节点而不是 remove：点开是零成本、零回源、且不丢流式期间已渲染的内容。
 * collapsed=false 只收指针不收起（回放路径按需保留展开态）。
 */
function finalizeThinking(collapsed) {
  const box = state.curThinkBox;
  if (box && box.isConnected && collapsed !== false) setFold(box, true, { summary: foldStat(box) });
  state.curThinking = null;
  state.curThinkBox = null;
}

/* 消息尾行：▣ model · in/out/think/cache · 思考耗时（数据全来自落库的 usage） */
function thinkMs(m) {
  let t = 0;
  for (const p of (m.parts || [])) if (p.k === 'reasoning' && p.endMs && p.startMs) t += p.endMs - p.startMs;
  return t;
}
function metaHtml(m) {
  const u = m.usage;
  if (!u) return '';
  const bits = [`<span class="in">in ${fmtNum(u.input)}</span>`, `<span class="out">out ${fmtNum(u.output)}</span>`];
  if (u.reasoning) bits.push(`<span class="k">think ${fmtNum(u.reasoning)}</span>`);
  if (u.cacheRead || u.cacheWrite) bits.push(`<span class="cache">cache ${fmtNum(u.cacheRead)}/${fmtNum(u.cacheWrite)}</span>`);
  const ms = thinkMs(m);
  if (ms) bits.push(`<span class="ms">${fmtMs(ms)}</span>`);
  return `<div class="meta">▣ ${esc(state.model || 'model')} · ${bits.join(' · ')}</div>`;
}


export { addNote, addUser, beginTurn, ensureBubble, ensureThinking, ensureTurn, finalizeBubble, finalizeThinking, metaHtml, msgNode, thinkMs, thinkNode, turnNode };
