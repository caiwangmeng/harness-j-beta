/* harness-j H5 · 右缘速览栏（需求 c）
 *
 * 每一轮压成两条一句话索引：用户说了什么 / 模型最终答了什么。默认不可见，
 * 鼠标移到屏幕右缘才滑出；点一条就把对应内容滚到视口上方 1/4 处并短暂描边。
 *
 * 为什么浮在右缘而不是往左侧 #sidebar 里塞一节：
 *  · 左栏是「会话级」（会话列表 / 待办），速览是「轮次级」，混在一起两边都不能各自折叠；
 *  · 浮层不占布局宽度 —— 收起时 .wrap 排版完全不变，展开也不会把正文挤窄导致整屏 reflow 跳动；
 *  · 只有 #stream 一个滚动根（贴底跟随 pump/settleBottom 都建立在这之上）。面板内部的
 *    overflow:auto 仅在 hover 展开时存在，不影响主滚动区，也不会与滚轮打架。
 *
 * 为什么摘要缓存在 WeakMap 而不是 DOM dataset：
 * refreshTail()/上滑加载会整块替换 .wrap.turn 节点（见 cull.js §4.4），挂在节点上的派生
 * 数据会跟着变陈旧；WeakMap 随节点回收，不拖住已卸载的轮次。
 *
 * 成本口径：条目数 = 已渲染轮数（受 §4.2 分页 + §4.5 淘汰双重封顶，≈ ≤120 条/屏），
 * 每轮只截前 LEAD 个字符再压成一句话；重建只在离散事件后发生并走 rAF 合并，
 * 绝不挂进流式帧循环。 */

import { foldAllProcess, setFold } from './fold.js';
import { esc } from './md.js';
import { goBottom, syncJumpBtn } from './scroll.js';
import { state, streamEl } from './state.js';

const ONE = 46;            // 一句话的截断字数
const LEAD = 260;          // 只截前这么多字符就够压成一句话，避免读完整篇长回答
const THROTTLE = 240;      // 两次重建的最小间隔（ms）：上滑连翻几页时不至于反复重算
const LEAD_VIEW = 0.22;    // 跳转后目标停在视口上方 22% 处，留出上文
const HIDE_MS = 300;       // 鼠标离开热区后延迟这么久再收起面板，跨过缝隙/滚动让位的瞬间

let railEl = null;         // #rail 容器
let listEl = null;         // 条目列表
let queued = 0;            // rAF / timer 句柄
let lastAt = 0;            // 上次真正重建的时刻
let tickQueued = 0;        // 高亮跟滚的 rAF 句柄
let hideAt = 0;            // 离开热区后的延迟收起定时器
let seq = 0;

/* 气泡节点 -> { s: 指纹, rows:[{kind,node,text}] } */
const cache = new WeakMap();

/** 压成一句话：剥掉 markdown 记号与换行，只留正文。 */
function oneLine(s) {
  const t = String(s || '')
    .replace(/```[\s\S]*?```/g, ' [代码] ')
    .replace(/^\s*#{1,6}\s+/gm, '')
    .replace(/^\s*[-*+]\s+/gm, '')
    .replace(/^\s*\d+[.)]\s+/gm, '')
    .replace(/\[([^\]]*)\]\([^)]*\)/g, '$1')
    .replace(/[*_`~>#|]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  if (!t) return '';
  return t.length > ONE ? t.slice(0, ONE).trimEnd() + '…' : t;
}

/** 稳定 id：写在 dataset 上（节点被换掉就重新分配），供条目与节点配对。 */
function rid(n) {
  if (!n.dataset.rid) n.dataset.rid = 'r' + (++seq);
  return n.dataset.rid;
}

/** 只截前 LEAD 字符的 textContent：长回答里省掉整棵子树的遍历。 */
function slice(n) {
  if (!n.firstChild || n.firstChild === n.lastChild) return (n.textContent || '').slice(0, LEAD);
  let out = '';
  for (const c of n.childNodes) {
    out += c.textContent || '';
    if (out.length >= LEAD) break;
  }
  return out.slice(0, LEAD);
}

/**
 * 一轮取两条：首条用户指令 + 最后一条"纯回答"的 assistant。
 * 判据贴着 DOM 结构写：工具卡也会挂进 assistant 的 .msg（见 tool.ensureBubbleHost），
 * 所以"最终答案" = 最后一个含 .bubble 且不含 .tool 的 assistant 气泡；
 * 推理块（无 .bubble）、note/banner（不是回答）都不参与。
 */
function rowsOf(turn) {
  const rows = [];
  let ans = null;
  for (const m of turn.querySelectorAll('.msg')) {
    const b = m.querySelector('.bubble');
    if (!b) continue;
    if (m.classList.contains('user')) {
      if (!rows.length) {
        const t = oneLine(slice(b));
        if (t) rows.push({ kind: 'u', node: b, text: t });
      }
    } else if (m.classList.contains('assistant') && !m.querySelector('.tool')) {
      ans = b;                                  // 反复覆盖，留下最后一条
    }
  }
  if (ans) {
    const t = oneLine(slice(ans));
    if (t) rows.push({ kind: 'a', node: ans, text: t });
  }
  return rows;
}

/** 轮指纹：子节点数 + 末节点身份/规模 + 气泡数，够快也够准。 */
function sig(turn) {
  const last = turn.lastElementChild;
  return turn.children.length + ':' + (last ? rid(last) + '/' + last.childElementCount : '')
    + ':' + turn.querySelectorAll('.bubble').length;
}

function build() {
  queued = 0;
  if (!listEl) return;
  const rows = [];
  for (const t of streamEl.querySelectorAll('.wrap.turn')) {
    const s = sig(t);
    const hit = cache.get(t);
    let rs = hit && hit.s === s ? hit.rows : null;
    if (!rs) {
      rs = rowsOf(t);
      cache.set(t, { s, rows: rs });
    }
    for (const r of rs) rows.push(r);
  }
  lastAt = performance.now();
  let html = '';
  rows.forEach((r, i) => {
    html += `<button type="button" class="rail-i ${r.kind}" data-i="${i}" data-r="${rid(r.node)}">`
      + `<i>${r.kind === 'u' ? '你' : 'AI'}</i><span>${esc(r.text)}</span></button>`;
  });
  listEl.innerHTML = html || '<div class="rail-empty">还没有可跳转的问答</div>';
  listEl._rows = rows;
  markActive();
  syncFoldAll();
}

/**
 * 「全部收起/展开」的文案跟着 DOM 现状走，而不是靠一个自记的开关位：
 * 历史回放建出来就是全收起的，若还写着「全部收起」，第一次点击就变成空操作
 * （用户以为没反应）。判据 = 屏幕上是否存在未收起的过程块。
 */
function syncFoldAll() {
  const all = railEl && railEl.querySelector('[data-foldall]');
  if (!all) return;
  const openProc = streamEl.querySelectorAll('.foldable.think:not(.folded), .tool.open').length;
  const folded = openProc === 0;
  if (railEl.classList.contains('all-folded') !== folded) railEl.classList.toggle('all-folded', folded);
  all.textContent = folded ? '全部展开' : '全部收起';
}

/** 条目点击：滚到目标并短暂描边。 */
function jump(i) {
  const rows = listEl && listEl._rows;
  const r = rows && rows[i];
  // 节点已被尾轮刷新/整屏重建换掉：按现状重画一次，别把点击吞掉
  if (!r || !r.node || !r.node.isConnected) return queueRail();
  const box = streamEl.getBoundingClientRect();
  const nb = r.node.getBoundingClientRect();
  const max = Math.max(0, streamEl.scrollHeight - box.height);
  const want = streamEl.scrollTop + (nb.top - box.top) - Math.round(box.height * LEAD_VIEW);
  const top = Math.max(0, Math.min(want, max));
  // 跳看历史 = 用户接管滚动，否则正在贴底的 pump 会把画面立刻拽回最新回复；
  // 跳到最后一条且已到底时保持贴底，新内容继续跟着走。
  state.pinned = i >= rows.length - 2 && top >= max - 2;
  streamEl.scrollTop = top;
  state.lastSetTop = top;        // 复用回声机制，别被 scroll 监听判成用户上翻
  syncJumpBtn();
  r.node.classList.add('rail-hit');
  setTimeout(() => r.node.classList.remove('rail-hit'), 1400);
  // 目标若在收起的过程块里（某段推理 / 某张工具卡），顺带展开，免得"定位到了却看不见"
  const fold = r.node.closest ? r.node.closest('.foldable') : null;
  if (fold) setFold(fold, false);
  const card = r.node.closest ? r.node.closest('.tool') : null;
  if (card) card.classList.add('open');
  setActive(r.node);
}

function setActive(node) {
  const id = node ? rid(node) : '';
  for (const b of listEl.children) b.classList.toggle('on', !!id && b.dataset.r === id);
}

/** 高亮跟随视口：把"当前正在看的那一轮"对应条目点亮。 */
function markActive() {
  if (!listEl || !listEl._rows || !listEl._rows.length) return;
  const box = streamEl.getBoundingClientRect();
  const line = box.top + box.height * LEAD_VIEW;
  let pick = null;
  for (const r of listEl._rows) {      // rows 即文档顺序，第一个越过基准线的就是当前
    if (!r.node || !r.node.isConnected) continue;
    if (r.node.getBoundingClientRect().top <= line + 8) pick = r.node; else break;
  }
  setActive(pick || listEl._rows[0].node);
}

function queueRail() {
  if (!listEl) return;
  if (queued) return;
  const wait = performance.now() - lastAt;
  // 面板没展开时不抢这一帧：延后到下个周期合并掉（上滑连翻几页尤其明显）
  if (wait < THROTTLE && !(railEl && railEl.classList.contains('open'))) {
    queued = setTimeout(() => { queued = 0; build(); }, THROTTLE - wait);
    return;
  }
  queued = requestAnimationFrame(build);
}

/** 整屏重建（切会话 / 首屏 / 撤销）后调：立刻按现状重画一次。 */
function resetRail() {
  if (queued) { clearTimeout(queued); cancelAnimationFrame(queued); queued = 0; }
  lastAt = 0;
  build();   // 文案/开关态由 syncFoldAll() 按新 DOM 现状重算，不靠上一个会话留下的标记
}

/** 面板开合（触屏没有 hover，靠右缘把手点击切换）。 */
function toggleRail(on) {
  if (!railEl) return;
  const open = on == null ? !railEl.classList.contains('open') : !!on;
  railEl.classList.toggle('open', open);
  if (open) {
    if (queued) { clearTimeout(queued); cancelAnimationFrame(queued); queued = 0; }
    build();
  }
}

function initRail() {
  if (railEl) return railEl;
  railEl = document.getElementById('rail');
  if (!railEl) {
    railEl = document.createElement('div');
    railEl.id = 'rail';
    (document.getElementById('main') || document.body).appendChild(railEl);
  }
  if (!railEl.querySelector('.rail-list')) {
    // 兜底：脱离 index.html 单独跑时也要有面板（正常路径由 index.html 首屏就带着，
    // 免得"面板先没有、boot 后闪出来"）
    railEl.innerHTML = '<div class="rail-hot"></div>'
      + '<button class="rail-tab" type="button"'
      + ' title="对话速览：鼠标移到屏幕右缘展开，点一条直接跳到该处">☰</button>'
      + '<div class="rail-panel"><div class="rail-hd">速览'
      + '<span class="rail-sub">你 / AI 各一句 · 点击定位</span>'
      + '<button class="rail-all" type="button" data-foldall="1">全部收起</button></div>'
      + '<div class="rail-list"></div></div>';
  }
  listEl = railEl.querySelector('.rail-list');
  const tab = railEl.querySelector('.rail-tab');
  if (tab) tab.onclick = (e) => { e.stopPropagation(); toggleRail(); };
  // 一键收/展：只动过程内容（推理块 + 工具卡），问答正文永不参与（见 fold.foldAllProcess）
  const all = railEl.querySelector('[data-foldall]');
  if (all) {
    all.onclick = (e) => {
      e.stopPropagation();
      const folded = !railEl.classList.contains('all-folded');   // 现状全收起 → 这次是展开
      foldAllProcess(folded);
      syncFoldAll();
      if (folded && state.pinned) goBottom();   // 收起会让画面大幅缩短，跟一次底部
    };
  }
  // 开合的事件源只能是"参与命中测试"的节点：#rail 自身 pointer-events:none，
  // 不会成为 event target，浏览器也不保证给它派发 mouseenter（Chrome 实测不派）——
  // 所以绑定点必须是 .rail-hot / .rail-tab / .rail-panel 这三个 auto 的节点本身，
  // 而不是它们的父容器。CSS 侧同理不用 #rail:hover。
  const show = () => {
    clearTimeout(hideAt);
    if (!railEl.classList.contains('open')) toggleRail(true); else queueRail();  // 展开即保证数据新鲜
  };
  const hide = () => {
    // 延时收：鼠标斜着划过热区与面板之间的缝隙、或面板内滚动瞬间让位，都不该立刻收走
    clearTimeout(hideAt);
    hideAt = setTimeout(() => railEl.classList.remove('open'), HIDE_MS);
  };
  for (const sel of ['.rail-hot', '.rail-tab', '.rail-panel']) {
    const n = railEl.querySelector(sel);
    if (!n) continue;
    n.addEventListener('mouseenter', show);
    n.addEventListener('mouseleave', hide);
  }
  railEl.addEventListener('click', (e) => {
    const b = e.target.closest ? e.target.closest('.rail-i') : null;
    if (b) jump(+b.dataset.i);
  });
  streamEl.addEventListener('scroll', () => {
    if (tickQueued) return;
    tickQueued = requestAnimationFrame(() => { tickQueued = 0; markActive(); });
  }, { passive: true });
  queueRail();
  return railEl;
}

export { HIDE_MS, syncFoldAll, LEAD, LEAD_VIEW, ONE, THROTTLE, build, cache, initRail, jump, markActive, oneLine, queueRail, resetRail, rid, rowsOf, setActive, sig, slice, toggleRail };
