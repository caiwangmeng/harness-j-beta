/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { scheduleCull } from './cull.js';
import { esc, fmtMs, fmtNum, md } from './md.js';
import { SUM } from './pager.js';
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
}
/** 下一条消息开新轮（用户发指令 / 注入指令时调）。 */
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
  if (text.startsWith('[SYSTEM REMINDER')) return addNote(text, false, host);
  const m = msgNode('user', null, host);
  const b = el('bubble');
  b.textContent = text;
  m.appendChild(b);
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
function ensureThinking(phase) {
  if (state.curThinking && state.curThinking.isConnected) return state.curThinking;
  const plan = phase === 'plan';
  const m = msgNode('assistant', plan ? '慢思考 · 规划轮' : '模型推理');
  const t = el('thinking ' + (plan ? 'plan' : 'model'),
    '<b>' + (plan ? '⚐ 无工具规划轮（开关启用）' : '◌ 模型自带 thinking（开关管不到）') + '</b>');
  m.appendChild(t);
  state.curThinking = t;
  return t;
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
  }
  state.curBubble = null;
  state.curBuf = '';
  state.pendingText = '';
  autoScroll();
}
function finalizeThinking() {
  state.curThinking = null;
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


export { addNote, addUser, beginTurn, ensureBubble, ensureThinking, ensureTurn, finalizeBubble, finalizeThinking, metaHtml, msgNode, thinkMs, turnNode };
