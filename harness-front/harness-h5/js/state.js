/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */


/* harness-j 浏览器控制台 —— 零框架 vanilla JS，SSE 流式渲染 */
'use strict';

const $ = (s, el) => (el || document).querySelector(s);
const streamEl = $('#stream');

const state = {
  session: null,
  es: null,
  running: false,
  curBubble: null,     // 流式中的 assistant 文本节点
  curBuf: '',
  curThinking: null,
  curThinkBox: null,   // 正在生成的那段推理的折叠外壳（.foldable.think）：收尾时靠它就地收起
  pendingText: '',   // TextDelta 到下一帧之间的增量缓冲（配合 insertAdjacentText 单次落地）
  raf: 0,
  stats: { turns: 0, input: 0, cacheRead: 0, cacheWrite: 0, output: 0, prompt: 0, hit: -1 },
  ctx: null,           // 上下文窗口快照（后台 ContextMeter 出数，见 /api/stats 的 ctx 与 ContextWindow 事件）
  sideCollapsed: false, // 左侧会话栏收起（只留一条窄按钮栏）——真值在 localStorage，见 js/ui.js
  statsAt: 0,
  model: '',
  thinking: false,
  pinned: true,
  workdir: '',
  pagerTotalTurns: 0,
  pagerTotalMsgs: 0,
  loadedMsgs: 0,
  /* ---- 历史分页 / 渲染窗口（方案 §4.1）----
   * pager：游标与翻页状态。oldest 是下一次向上翻页的 before 游标，pages 防死循环，
   * capped 是熔断位（IO 反复命中却翻不动时置位，宁可停下也不能让页面自旋卡死）。
   * rawCache：seq -> 完整消息。展开原文命中缓存就不必再回源。 */
  pager: { newest: 0, oldest: 0, hasMore: true, loading: false, pages: 0, capped: false, maxChars: 4000 },
  rawCache: new Map(),
  turnEl: null,        // 当前轮的 .wrap.turn 宿主（DOM 组织单位 = 分页单位）
  loadedTurns: 0,      // 已渲染的轮数（服务端逐页回传 turns 累加，不用页数×页大小去估）
  lastSetTop: -1,       // 我们自己写 scrollTop 的回声（原顶层 let，跨 scroll/pager 写，故入 state）
  topIO: 0,             // 顶部哨兵的 IntersectionObserver（切会话时要 disconnect）
  titleTimer: 0,        // 后台标签页标题闪烁的定时器
  tailAt: 0,           // 上次整屏渲染完成的时刻，用于压掉刚渲染完就被 IO 触发的连锁加载
};

/* ---------------- api ---------------- */
async function api(path, body) {
  const opt = body ? { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) } : {};
  const r = await fetch(path, opt);
  return r.json();
}


export { $, api, state, streamEl };
