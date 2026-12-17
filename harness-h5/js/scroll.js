/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { scheduleCull } from './cull.js';
import { $, state, streamEl } from './state.js';

/* ---------------- dom helpers ---------------- */
function el(cls, html) {
  const d = document.createElement('div');
  d.className = cls;
  if (html != null) d.innerHTML = html;
  return d;
}
const PIN_MARGIN = 80;      // 距底 ≤80px 视为「贴在最新回复」
function gapBottom() {
  return streamEl.scrollHeight - streamEl.scrollTop - streamEl.clientHeight;
}
function nearBottom() { return gapBottom() <= PIN_MARGIN; }
// （原 `let lastSetTop = -1;` 的初值已并入 state.js 的 state 字面量）
function goBottom() {       // 只滚，不改 pinned 意图
  const t = streamEl.scrollHeight;
  if (Math.abs(streamEl.scrollTop - t) <= 1) return;
  streamEl.scrollTop = t;
  state.lastSetTop = streamEl.scrollTop;   // 取回写值（内容不足时会被浏览器夹到最大值）
  syncJumpBtn();
}
function stick() { state.pinned = true; settleBottom(); }   // 用户主动发送/切会话/载入历史
function autoScroll() { if (state.pinned) goBottom(); } // 各处仍调它；未贴底则完全不动

/* ---------------- 贴底的「布局沉降期」(修：点会话/刷新后不停在最上面) ----------------
 * content-visibility: auto（§4.6 P1，.wrap.turn 上）让刚插入、尚在视口外的轮次
 * 先按 contain-intrinsic-size 估高（140px/轮），真实高度要等浏览器分帧铺开才长出来。
 * 于是整屏重建那一刻 goBottom() 读到的 scrollHeight 只有一屏高（实测 610），
 * scrollTop 被浏览器夹回 0；等高度长成 5620 之后，再没有任何人补这一刀 ——
 * 结果就是"点一个会话，画面停在最上面，且因为 pinned 仍为 true，连 ↓最新 按钮都不显示"。
 * 单个 requestAnimationFrame 兜不住：铺开要好几帧（实测 2500ms 后仍是 0）。
 * 所以这里给一个有终止条件的沉降定时器，而不是把 cv 关掉（那会退回首屏卡顿）。 */
const SETTLE_MS = 1500;      // 沉降期上限：超大页也够铺完，到点就收手
const SETTLE_STILL = 3;      // 连续 N 帧高度不再变化 = 布局已沉降
let settleRaf = 0, settleUntil = 0, settleH = -1, settleStill = 0, settleWrote = -1;
function settleBottom(ms) {
  if (!state.pinned) return;
  settleUntil = Math.max(settleUntil, performance.now() + (ms || SETTLE_MS));
  settleH = -1; settleStill = 0;
  if (settleRaf) { goBottom(); settleWrote = streamEl.scrollTop; return; }
  const step = () => {
    settleRaf = 0;
    // 用户上翻（scroll/wheel/touch 会把 pinned 置回 false）或沉降超时 → 交还控制权
    if (!state.pinned || performance.now() > settleUntil) { settleUntil = 0; return; }
    // 流式 pump 已经在逐帧贴底了，不必再叠一份（每帧两次 scrollHeight 读取 = 两次 reflow）
    if (pump) { settleUntil = 0; return; }
    goBottom();
    settleWrote = streamEl.scrollTop;    // 记下游标写入值，供 scroll 监听区分程序/用户
    const h = streamEl.scrollHeight;
    settleStill = h === settleH ? settleStill + 1 : 0;
    settleH = h;
    if (settleStill >= SETTLE_STILL && gapBottom() <= 1) return;   // 已贴稳，收工
    settleRaf = requestAnimationFrame(step);
  };
  goBottom();
  settleWrote = streamEl.scrollTop;
  settleRaf = requestAnimationFrame(step);
}
function stopSettle() {
  if (settleRaf) { cancelAnimationFrame(settleRaf); settleRaf = 0; }
  settleUntil = 0; settleH = -1; settleStill = 0; settleWrote = -1;
}
function syncJumpBtn() {
  const b = $('#bottom');
  // 兜底：原先只看 pinned，可 content-visibility 下"pinned=true 但根本没贴到底"是可能出现的
  // （见 settleBottom 注释），那样连 ↓最新 入口都被藏掉，用户只能硬滚。故再加一条距离判定。
  if (b) b.classList.toggle('hidden', (state.pinned && gapBottom() <= PIN_MARGIN) || gapBottom() <= 4);
}
/* scroll 是高频事件，而 nearBottom()/syncJumpBtn() 都要读 scrollHeight（每次触发 reflow）。
   合并到一帧一次：拖滚动条期间的 reflow 从几十次降到个位数（§1-8 / §4.6）。 */
let scrollEval = 0;
streamEl.addEventListener('scroll', () => {
  if (state.lastSetTop >= 0 && Math.abs(streamEl.scrollTop - state.lastSetTop) <= 2) {
    state.lastSetTop = -1;                 // 程序自己滚的，忽略
    return;
  }
  // 沉降期内的 scroll 多数是我们逐帧写 scrollTop 的副产物，此时 state.lastSetTop 很可能已被
  // 下一帧的更大目标值覆盖（回声匹配不上），照常重算会把"程序滚动"误判成"用户上翻"，
  // 于是自己把 settleBottom 取消掉 —— 表现就是仍然停在上面。
  // 但也不能无条件吞：拖滚动条只发 scroll 不发 wheel/touch，所以拿"我们最后写入的游标"
  // 比对，对不上就是用户介入 → 正常走 pinned 重算并终止沉降。
  if (settleRaf) {
    if (Math.abs(streamEl.scrollTop - settleWrote) <= 2) { syncJumpBtn(); return; }
    stopSettle();
  }
  if (scrollEval) return;
  scrollEval = requestAnimationFrame(() => {
    scrollEval = 0;
    state.pinned = nearBottom();     // 用户上翻 → 立刻停止跟随；翻回底部 → 恢复
    syncJumpBtn();
    scheduleCull();                  // 上翻途中节点数越界就顺手折叠（只在 !pinned 时动手）
  });
}, { passive: true });
streamEl.addEventListener('wheel', (e) => {
  if (e.deltaY < 0) { state.pinned = false; syncJumpBtn(); }   // 上滚即刻交还控制权
  else if (nearBottom()) { state.pinned = true; syncJumpBtn(); }
}, { passive: true });
/* 流式期间逐帧补一次贴底（代码块/表格撑高会不断抬高 scrollHeight）。
   是否需要跟随完全由 state.pinned 决定：wheel/touch/scroll 三个入口都会同步更新它，
   不再加时间窗防抖，否则用户刚滚轮子的几十毫秒内会被误伤。 */
let pump = 0;
streamEl.addEventListener('touchstart', () => { state.pinned = nearBottom(); syncJumpBtn(); }, { passive: true });
function startPump() {
  if (pump) return;
  const step = () => {
    if (!state.running) { pump = 0; return; }
    if (state.pinned) goBottom();
    pump = requestAnimationFrame(step);
  };
  pump = requestAnimationFrame(step);
}
function stopPump() {
  if (pump) { cancelAnimationFrame(pump); pump = 0; }
}


export { PIN_MARGIN, SETTLE_MS, SETTLE_STILL, autoScroll, el, gapBottom, goBottom, nearBottom, pump, scrollEval, settleBottom, settleRaf, startPump, stick, stopPump, stopSettle, syncJumpBtn };
