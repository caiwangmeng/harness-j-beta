/* harness-j H5 · 会话列表拖拽排序（手写 pointer 实现，不引库）
 *
 * 为什么不用 HTML5 draggable：
 *  · 它在 Safari/触控板上行为不一致（dragstart 常不触发、drop 目标判定飘），
 *    而这里的落点是"250px 窄栏里 30px 高的一行"，容错空间太小；
 *  · 松手后浏览器还会补发一次 click，pointer 自绘能把这次 click 精确吃掉。
 *
 * ⚠ 刻意不用 setPointerCapture：实测它会把后续 pointerup 以及**兼容的 click 目标**一并
 * 改写成捕获元素（也就是容器 #sessions），而"点会话=切会话"是绑在每个 .sess 自身的
 * onclick 上（js/session.js 里 d.onclick = () => selectSession(...)）。一旦捕获，
 * click 就再也落不到那一行上 —— 表现是列表能拖但**点不动任何会话**（整个页面废掉）。
 * 替代做法：拖拽生效期间把 move/up/cancel 挂到 window 上（鼠标移出容器也不会丢事件），
 * 结束立刻摘掉。非拖拽状态完全不碰指针，点击链路保持原生。
 *
 * 顺序真源在服务端 session.ord（见 /api/sort 与 SessionStore#setOrders）。本地刻意**不**再存
 * 一份 localStorage 副本：两个真相必然出现"换浏览器/重启后端后顺序不一致"，而每次拖完写
 * 几条 UPDATE 的成本可以忽略。
 *
 * 交互约定：
 *  · 按住一行竖着拖过 THRESHOLD 才进入拖拽，没超过就仍是一次普通"点击切换会话"；
 *  · 拖的是浮层、占位的是 .sess-drop —— 被拖节点若在文档流里被搬动会重排，落点判定会抖；
 *  · 松手整表提交（不是单条移动），后端才拿得到无歧义的完整序位；
 *  · 提交失败就把画面交回服务端真值重画，绝不停在"看着排好了、刷新又乱"。 */

import { api } from './state.js';

const THRESHOLD = 4;        // 位移超过 4px 才算拖拽：以下一律按点击处理
const LONG_PRESS_MS = 320;  // 触屏进拖拽的长按门槛：否则手指想滚动列表就会被抢成拖拽

let box = null;             // #sessions
let cand = null;            // pointerdown 的候选：{ el, y, type, timer }
let drag = null;            // 已生效的拖拽：{ el, ph, h }
let dragged = false;        // 本轮 pointerdown 是否真拖过 → 决定要不要吃掉紧随其后的 click
let onRevert = null;        // 提交失败/手势中断 → 按服务端真值重画（session.js 注入 loadSessions）
let onSettled = null;       // 提交成功 → 补做拖拽期间被推迟的刷新（session.js 注入 flushSessions）
let onNote = null;          // 需要向用户说明失败原因时（session.js 注入 addNote）
let noSort = false;         // 已提示过"后端过旧"：一次会话里只说一遍，别每拖一次刷一条

function isDragging() { return !!drag; }

function items() {
  return Array.from(box.querySelectorAll('.sess'));
}

/** 指针 Y 该插到谁前面：与各行**中线**比较（比 top 会在半山腰反复跳）。 */
function afterElement(y) {
  const cur = drag && drag.el;
  for (const el of items()) {
    if (el === cur) continue;
    const r = el.getBoundingClientRect();
    if (y < r.top + r.height / 2) return el;
  }
  return null;   // null = 落到列表末尾
}

/** 拖拽期间的全局监听：挂 window 而不挂容器，鼠标甩出侧栏也不会脱手。 */
function hook() {
  window.addEventListener('pointermove', onMove, { passive: false });
  window.addEventListener('pointerup', onUp);
  window.addEventListener('pointercancel', onCancel);
  window.addEventListener('blur', onCancel);
}
function unhook() {
  window.removeEventListener('pointermove', onMove);
  window.removeEventListener('pointerup', onUp);
  window.removeEventListener('pointercancel', onCancel);
  window.removeEventListener('blur', onCancel);
}

function start(el, y) {
  const r = el.getBoundingClientRect();
  // 占位插在原地：它代表"最终落点"，全程只挪它，被拖的节点抽出来变成浮层
  const ph = document.createElement('div');
  ph.className = 'sess-drop';
  ph.style.height = r.height + 'px';
  el.parentNode.insertBefore(ph, el);
  Object.assign(el.style, {
    position: 'fixed', left: r.left + 'px', top: r.top + 'px',
    width: r.width + 'px', zIndex: '30', pointerEvents: 'none',   // 浮层不得再接住指针
  });
  el.classList.add('dragging');
  box.classList.add('drag-mode');   // 拖拽期间关掉条目 transition，跟手才不黏
  document.body.classList.add('drag-sess');
  drag = { el, ph, h: r.height };
  dragged = true;
  hook();
  move(y);
}

function move(y) {
  if (!drag) return;
  drag.el.style.top = (y - drag.h / 2) + 'px';
  const ref = afterElement(y);
  if (ref) box.insertBefore(drag.ph, ref); else box.appendChild(drag.ph);
}

function onMove(e) {
  if (!drag) return;
  e.preventDefault();      // 挡掉原生拖拽/文本选中的默认行为
  move(e.clientY);
}
function onUp() { finish(true); }
function onCancel() { finish(false); }

/**
 * 收尾。dropped=true 把节点落到占位处并提交；
 * false（手势被抢走/窗口失焦）撤掉占位并交回服务端真值重画 —— 宁可不生效也不要半截顺序。
 */
function finish(dropped) {
  unhook();
  const d = drag;
  drag = null;
  cand = null;
  if (!d) return;
  box.classList.remove('drag-mode');
  document.body.classList.remove('drag-sess');
  d.el.classList.remove('dragging');
  d.el.style.cssText = '';   // 内联样式必须清干净：留着 position:fixed 会让这一行永远飘着
  // ph.parentNode 可能为 null：loadSessions 虽然被 isDragging() 推迟，但 selectSession 等
  // 路径仍可能在这半秒里把整块 innerHTML='' 掉。此时不该再往已消失的父节点上插。
  const parent = d.ph.parentNode;
  if (dropped && parent) {
    parent.insertBefore(d.el, d.ph);
    d.ph.remove();
    commit();
    return;
  }
  d.ph.remove();
  if (parent) parent.appendChild(d.el);   // 占位没了就退回列表末尾，别让这一行悬在文档外
  if (!dropped && onRevert) onRevert();
}

async function commit() {
  const ids = items().map((n) => n.dataset.sid).filter(Boolean);
  if (!ids.length) { if (onSettled) onSettled(); return; }
  let r = null;
  try { r = await api('/api/sort', { ids }); } catch (e) {}
  if (r && r.ok) { if (onSettled) onSettled(); return; }
  // 老后端没有 /api/sort：handleStatic 对 /api/ 前缀统一回 {"error":"no such api"}（404 也是这个体），
  // 此时静默回滚会让用户以为"拖不动"。必须说清是版本问题 —— 实测线上 48080 就是这个态。
  if (r && r.error && !noSort) {
    noSort = true;
    if (onNote) onNote('后端版本过旧（缺少 /api/sort），会话顺序不会保存：升级 harness-j 并重启后生效', true);
  }
  // 服务端没落上：按真值重画。留在"本地已排好、库里还是旧序"是最坏的中间态 ——
  // 下一次 loadSessions（RunDone / 8s 轮询）会把列表猛地打回原样，看着像随机乱跳。
  if (onRevert) onRevert();
}

function bind() {
  // capture + 只在"真拖过"时吃 click：pointerup 之后浏览器补发的那次 click 会被 d.onclick
  // 接住并切会话（拖完顺手跳进刚拖的那条），所以要挡。用 dragged 标志而不是定时器，
  // 免得超时窗口没对上就把用户下一次正常点击也吞了。
  box.addEventListener('click', (e) => {
    if (!dragged) return;
    dragged = false;      // 只吃这一次：不复位就会把用户下一次正常点击也吞掉
    e.stopPropagation();
    e.preventDefault();
  }, true);

  box.addEventListener('pointerdown', (e) => {
    dragged = false;
    if (e.button != null && e.button !== 0 && e.pointerType === 'mouse') return;
    const el = e.target.closest ? e.target.closest('.sess') : null;
    if (!el || !box.contains(el)) return;
    if (e.target.closest('.del, .ren, .grip-btn')) return;   // 按钮上的按下不参与拖拽
    cand = { el, y: e.clientY, type: e.pointerType || 'mouse', timer: 0 };
    if (cand.type !== 'mouse' && cand.type !== 'pen') {
      // 触屏/手写笔：先长按确立意图，之后才接管手势（否则竖着滚列表滚不动）
      cand.timer = setTimeout(() => {
        const c = cand;
        cand = null;
        start(c.el, c.y);
      }, LONG_PRESS_MS);
    }
  });

  box.addEventListener('pointermove', (e) => {
    if (drag) return;                     // 已进拖拽：由 window 上的 onMove 接管
    if (!cand) return;
    const dy = Math.abs(e.clientY - cand.y);
    if (cand.type === 'mouse' || cand.type === 'pen') {
      if (dy < THRESHOLD) return;
      const c = cand;
      cand = null;
      start(c.el, e.clientY);
    } else if (dy > THRESHOLD) {
      clearTimeout(cand.timer);   // 手指已经动了 = 想滚动，撤掉长按候选
      cand = null;
    }
  });

  box.addEventListener('pointerup', () => {
    if (drag) return;                     // 由 window 上的 onUp 收尾
    if (cand) { clearTimeout(cand.timer); cand = null; }   // 只是点了一下：完整交还给原生 click
  });
  // 注意：容器上的 pointercancel 刻意**不**清 dragged —— 没拖过就没有 click 需要吃
  box.addEventListener('pointercancel', () => {
    if (cand) { clearTimeout(cand.timer); cand = null; }
  });
}

/** 入口：session.js 每次建完会话列表调它（容器 #sessions 常驻，故只绑一次）。 */
function initSort(revert, settled, note) {
  const s = document.getElementById('sessions');
  if (!s || s._sortBound) return;
  box = s;
  onRevert = revert;
  onSettled = settled;
  onNote = note;
  box._sortBound = 1;
  bind();
}

export { LONG_PRESS_MS, THRESHOLD, afterElement, commit, initSort, isDragging, items };
