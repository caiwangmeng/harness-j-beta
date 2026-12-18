/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { approvals, notify, questions, shortSid } from './card.js';
import { esc } from './md.js';
import { delSession, selectSession } from './revert.js';
import { el } from './scroll.js';
import { initSort, isDragging } from './sort.js';
import { $, api, state } from './state.js';
import { renderTiming } from './timing.js';
import { renameSession } from './workdir.js';

/* ---------------- 会话列表 ---------------- */
/*
 * "在等你"角标。缺了它会漏掉整类任务：SSE 的订阅过滤是按 sessionId 匹配事件文本，
 * 页面停在会话 A 就永远收不到会话 B 的 PermissionAsked / QuestionAsked（服务端也不重送），
 * 于是 B 挂在那儿等人，侧栏看起来一切正常，直到超时整轮作废。
 * 计数走 /api/waiting 轮询（一次遍历 pending 表，极轻）而不是 SSE，就是这个原因。
 */
const WAIT_POLL_MS = 8000;
const waiting = { sessions: {}, total: 0, orphan: 0 };
let waitTimer = 0;
// （原 `let titleTimer = 0;` 的初值已并入 state.js 的 state 字面量）
let baseTitle = document.title;

const waitOf = (sid) => waiting.sessions[sid] || null;
function waitLabel(w) {
  if (!w || !w.total) return '';
  const parts = [];
  if (w.questions) parts.push(w.questions + ' 问');
  if (w.approvals) parts.push(w.approvals + ' 批');
  return parts.join('·');
}
async function pollWaiting() {
  let r = null;
  try { r = await api('/api/waiting'); } catch (e) { return; }   // 后端重启/网络抖：保留旧角标，别清空
  if (!r || !r.sessions) return;
  const prev = waiting.sessions;
  // 只对"新增"的待办弹通知，别每 8 秒骚扰一次
  for (const sid of Object.keys(r.sessions)) {
    const cur = r.sessions[sid];
    const was = prev[sid] ? prev[sid].total : 0;
    if (cur.total > was && sid !== state.session) {
      notify('会话 ' + shortSid(sid) + ' 在等你：' + waitLabel(cur), '切过去处理，任务正挂起等待');
    }
  }
  waiting.sessions = r.sessions;
  waiting.total = r.total || 0;
  waiting.orphan = r.orphan || 0;
  paintWaiting();
}
/** 只改角标节点，不重建列表 DOM（重建会丢滚动位置并打断 hover）。 */
function paintWaiting() {
  document.querySelectorAll('#sessions .sess').forEach((d) => {
    const w = waitOf(d.dataset.sid);
    const slot = d.querySelector('.wait');
    const txt = waitLabel(w);
    if (!txt) { if (slot) slot.remove(); return; }
    if (!slot) {
      const b = document.createElement('span');
      b.className = 'wait' + (w.questions ? ' q' : '');
      d.querySelector('.ttl').appendChild(b);
    }
    const n = d.querySelector('.wait');
    n.textContent = txt;
    n.className = 'wait' + (w.questions ? ' q' : '') + (d.dataset.sid === state.session ? '' : ' alerting');
    n.title = '该会话有任务挂起等你处理：提问 ' + (w.questions || 0) + ' 项 / 审批 ' + (w.approvals || 0) + ' 项';
  });
  const hint = $('#waiting-hint');
  if (hint) {
    // orphan = 子智能体（sub-*）会话的挂起审批：Session 里没有 parentSessionId 可回溯，
    // 既进不了列表也无法折算到父会话，只能如实报数并说明去哪儿批，免得静默烂到超时。
    hint.className = 'waiting-hint' + (waiting.orphan ? ' orphan' : '');
    hint.textContent = waiting.orphan
      ? `另有 ${waiting.orphan} 项子智能体审批无归属会话，需在命令行 /approve <id>`
      : '';
  }
  paintTitle();
}
/** 后台标签页看不到侧栏，靠标题闪烁把人拉回来。 */
function paintTitle() {
  const on = waiting.total > 0;
  if (state.titleTimer) { clearInterval(state.titleTimer); state.titleTimer = 0; }
  if (!on) { document.title = baseTitle; return; }
  if (!document.hidden) { document.title = baseTitle; return; }
  let flip = false;
  state.titleTimer = setInterval(() => {
    flip = !flip;
    document.title = (flip ? '⚠ 等你处理 ' + waiting.total + ' 项 · ' : '· ') + baseTitle;
  }, 1500);
}
function startWaitPoll() {
  if (waitTimer) return;
  pollWaiting();
  waitTimer = setInterval(pollWaiting, WAIT_POLL_MS);
}

/* 拖拽期间的刷新意图：SSE 的 RunDone、8s 的 pollWaiting 都可能正好撞上"用户正在拖"，
 * 那一刻重建列表会把被拖节点连同浮层定位一起换掉（表现为拖到一半卡片乱飞）。
 * 这里只记一个待刷位，等松手提交完再补一次 —— 数据不会丢，只是晚半秒落地。 */
let pendingRefresh = false;

async function loadSessions() {
  if (isDragging()) { pendingRefresh = true; return; }
  const list = await api('/api/sessions');
  const box = $('#sessions');
  box.innerHTML = '';
  (list || []).forEach(s => {
    const shown = s.title === 'new session' ? s.id : s.title;
    const active = s.id === state.session;
    const d = el('sess' + (active ? ' active' : ''));
    d.dataset.sid = s.id;
    // 标题下方这行原来是「N 轮 · 输入/输出 · 命中 · 上下文」——按需求撤掉，改为计时：
    // 顶栏挤不下（撤销/上下文/计量/命中率都要占位），而"这句话等了多久"是贴在
    // 当前会话上看的，放会话项里比放全局顶栏更贴语义（切会话即切读数，不会串台）。
    // id=timing 只给当前会话：js/timing.js 的 render() 走全局 $('#timing')，
    // 所以这里重建列表把节点换掉也不要紧 —— 下面 renderTiming() 会立刻重贴。
    d.innerHTML = `<span class="grip" title="拖动可调整会话顺序（顺序存在服务端，重启仍有效）">⠿</span>`
      + `<div class="ttl"><span class="nm">${esc(shown)}</span></div>`
      + (active ? `<div class="stat timing idle" id="timing"></div>` : '')
      + `<button class="ren" title="重命名会话（可反复修改）">✎</button>`
      + `<button class="del" title="删除会话（不可恢复）">✕</button>`;
    d.onclick = () => selectSession(s.id);
    d.querySelector('.ren').onclick = (ev) => { ev.stopPropagation(); renameSession(s.id, shown); };
    d.querySelector('.del').onclick = (ev) => { ev.stopPropagation(); delSession(s.id); };
    box.appendChild(d);
    // 首轮先用 /api/sessions 自带的计数落角标，之后由 pollWaiting 覆盖
    const w = waitOf(s.id) || (s.waiting ? { total: s.waiting, approvals: s.waitingApprovals, questions: s.waitingQuestions } : null);
    if (w) { waiting.sessions[s.id] = w; }
  });
  paintWaiting();
  // 列表是 innerHTML='' 整块重建的，计时节点随之换掉：把读数重贴到新节点上，
  // 否则运行中每刷新一次会话列表，顶栏/侧栏的秒表就空白一秒。
  renderTiming();
  if (!state.session && list && list.length) selectSession(list[0].id);
}

/**
 * 拖拽落定后的补刷：把拖拽期间被推迟（pendingRefresh）的那次刷新补上。
 * 顺序本身已由 /api/sort 落到服务端，这次刷新只为带回可能在等待期间变化的标题/角标。
 */
function flushSessions() {
  if (!pendingRefresh) return;
  pendingRefresh = false;
  loadSessions();
}


export { WAIT_POLL_MS, baseTitle, flushSessions, loadSessions, paintTitle, paintWaiting, pollWaiting, startWaitPoll, waitLabel, waitOf, waitTimer, waiting };
