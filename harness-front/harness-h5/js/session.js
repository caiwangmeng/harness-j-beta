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
/* 「本轮已收尾、人还没回去看」登记表。数据源是 /api/waiting 顺带回来的 done 段
 * （服务端 RunDone → recordDone 记账；前端切进该会话即 /api/done 作废）。
 *
 * 通知去重靠 localStorage 的 doneSeen 水位（记每个会话最后一次已弹的收尾时刻）：
 * 内存变量一刷新就忘，会把同一条"已完成"再弹一次；纯服务端已读态又太粗 ——
 * 手机/桌面两个窗口开着同一个控制台，一边看过不该让另一边永远不提醒。
 * 水位 + at 比较同时解决"重载后重弹"和"新收尾漏弹"两个方向。 */
const DONE_SEEN_KEY = 'harness.h5.doneSeen';
const done = { sessions: {}, skew: 0, boot: true };
/* stopReason → [类名, 图标, 文案, 是否推送]。分档刻意放在前端（服务端只回引擎原值）：
 * 「成功 / 没跑完 / 被拦 / 出错」是语义判断，和配色、图标、要不要打扰人绑在一起，
 * 两处各写一套必然漂移。cancelled 一类不推送 —— 人刚点的停止，再推一条"已结束"是噪音。
 * 未知原因一律走 DONE_FALLBACK 而不是当成功：绿勾骗人比不骗人更糟。 */
const DONE_KIND = [
  [/^natural$/, 'ok', '✓', '已答完', true],
  /* 外力截断（服务端 P0 新增，后接收口值 truncated:length / truncated:stream-truncated）：
   * 话没说完就停了。必须与"到轮数上限"分开——前者说明模型还想继续（多半是被 max_tokens
   * 或掐流打断），后者是预算用完。混在一起就又回到"中断了却查不出原因"。 */
  [/^truncated:length/, 'err', '✕', '输出被 max_tokens 截断，已自动续写仍未写完', true],
  [/^truncated:stream-truncated/, 'err', '✕', '响应流被掐断，已自动续写仍未写完', true],
  [/^truncated/, 'err', '✕', '输出被截断，未跑完', true],
  [/^(max_turns|safety_cap)/, 'part', '◑', '到轮数上限，未跑完', true],
  [/^blocked/, 'warn', '⚠', '被拦停（审批被拒/超时），需要你处理', true],
  [/^(llm_error|error|overflow)/, 'err', '✕', '模型出错，本轮中断', true],
  [/^(cancelled|stopped|abort)/, 'mute', '⏹', '已取消', false],
];
const DONE_FALLBACK = ['part', '■', '已结束'];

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
  syncDone(r);
}

/* ---------------- 「本轮已答完」角标与推送 ----------------
 * 解决的问题：同时开几个会话时，人只盯着当前会话，别的会话跑完了得一个个点开才知道。
 * 于是把服务端的收尾登记（RunDone → /api/waiting 的 done 段）画成会话项上的一个标记，
 * 并像"在等你"那样推一条系统通知。点进该会话即已读（/api/done 清登记）。
 */
const doneOf = (sid) => done.sessions[sid] || null;
/** 收尾时刻（服务端时钟）折算到本地，避免客户端时钟偏差把"多久前"算成负数。 */
const doneAt = (rec) => (rec.at || 0) - done.skew;
/** stopReason → {cls, ic, txt, push}。正则表在前、兜底在后，未知原因绝不判成"成功"。 */
function doneKind(stop) {
  const s = String(stop || '');
  for (const [re, cls, ic, txt, push] of DONE_KIND) if (re.test(s)) return { cls, ic, txt, push };
  return { cls: DONE_FALLBACK[0], ic: DONE_FALLBACK[1], txt: DONE_FALLBACK[2] + (s ? '（' + s + '）' : ''), push: true };
}
function doneSeen() {
  try { return JSON.parse(localStorage.getItem(DONE_SEEN_KEY) || '{}') || {}; } catch (e) { return {}; }
}
function saveDoneSeen(m) {
  try { localStorage.setItem(DONE_SEEN_KEY, JSON.stringify(m)); } catch (e) {}
}
/** 拉平 done 段：落角标 + 给"新完成"推一条系统通知。 */
function syncDone(r) {
  done.skew = r.serverNow ? r.serverNow - Date.now() : 0;
  const cur = r.done || {};
  const seen = doneSeen();
  /* 首帧只记水位、不推送：boot 时挂着的收尾是上次离开期间攒下的历史，刚打开页面就连弹几条，
   * 看着像"这些活你都没看"，而事实是页面刚才是关着的 —— 人已经回到屏幕前了，
   * 通知的价值只在"把人叫回来"，此刻角标就够。 */
  const silent = done.boot;
  done.boot = false;
  /* 此刻正被看着的会话（页面可见 + 就是当前会话）→ 视为已读，不通知也不留角标。
   * 必须在这一轮就地剔掉：done.sessions 稍后整体替换，markDoneRead() 那时才反应过来
   * 会读到旧对象、把刚要落的登记当成不存在（本地没清、服务端也没作废，下次轮询又拉回来）。 */
  const read = [];
  const viewing = (sid) => !document.hidden && sid === state.session;
  for (const sid of Object.keys(cur)) {
    const rec = cur[sid];
    const at = rec.at || 0;
    const isNew = (seen[sid] || 0) < at;
    if (viewing(sid)) { read.push(sid); if (isNew) seen[sid] = at; continue; }
    if (!isNew) continue;                          // 已提醒过（含刷新之前），等用户自己点进去
    seen[sid] = at;
    if (silent) continue;
    const k = doneKind(rec.stop);
    if (!k.push) continue;                         // 自己取消的轮次只落角标、不打扰
    notify('会话 ' + shortSid(sid) + ' ' + k.ic + ' ' + k.txt,
      (rec.q ? '问：' + rec.q + '\n' : '') + (rec.a ? '答：' + rec.a : '（本轮没有文字回答）'));
  }
  for (const sid of read) {
    delete cur[sid];
    api('/api/done', { session: sid }).catch(() => {});   // 旧后端没这接口：本地已剔，忽略即可
  }
  // 水位按现存登记裁剪：服务端已作废（切回去看过 / 会话已删）就不该再占着一条记录，
  // 否则同一会话反复跑下去，doneSeen 会攒出一堆指向不存在登记的垃圾。
  for (const sid of Object.keys(seen)) if (!cur[sid]) delete seen[sid];
  saveDoneSeen(seen);
  done.sessions = cur;
  paintWaiting();
}
/**
 * 用户已经回到该会话（或正看着它跑完）→ 作废"已完成"提醒。
 *
 * <p>本地立刻删是必要的：等下一次 8s 轮询才熄掉的话，人已经在读答案了，侧栏还挂着
 * 待读脉动，等于继续催一件已经做完的事。quiet=true 供 syncDone 内部调用，
 * 避免在遍历中顺手触发整侧栏重绘（外面的 paintWaiting 会统一做）。
 */
function markDoneRead(sid, quiet) {
  if (!sid || !done.sessions[sid]) return;
  delete done.sessions[sid];
  if (!quiet) paintWaiting();
  // 服务端登记必须一并作废：只清本地的话，下一次轮询它又被原样拉回来（角标闪回）。
  api('/api/done', { session: sid }).catch(() => {});   // 旧后端没这接口：本地已清，忽略即可
}
/** 只改角标节点，不重建列表 DOM（重建会丢滚动位置并打断 hover）。 */
function paintWaiting() {
  document.querySelectorAll('#sessions .sess').forEach((d) => {
    paintWaitBadge(d);
    paintDoneBadge(d);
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
/** 「在等你」角标（提问/审批计数）。 */
function paintWaitBadge(d) {
  const sid = d.dataset.sid;
  const w = waitOf(sid);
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
  n.className = 'wait' + (w.questions ? ' q' : '') + (sid === state.session ? '' : ' alerting');
  n.title = '该会话有任务挂起等你处理：提问 ' + (w.questions || 0) + ' 项 / 审批 ' + (w.approvals || 0) + ' 项';
}
/**
 * 「已答完」角标。与上面的「在等你」是两条独立信息，允许同时出现：
 * 一轮跑完后模型又发起了新提问，这时既该说"它答过一段了"，更该说"它在等你"。
 * 所以两类角标各自找自己的 slot，谁也不覆盖谁（DOM 里 done 排在 wait 之后）。
 */
function paintDoneBadge(d) {
  const sid = d.dataset.sid;
  const rec = doneOf(sid);
  let slot = d.querySelector('.done-b');
  // 当前会话不画：角标的语义是"那个会话跑完了你还没看"，正看着它就不存在待读。
  // 进入会话即调 markDoneRead 让服务端登记作废，这里只是把同一判断落到渲染上，
  // 免得 /api/done 往返期间（或旧后端不认识该接口时）闪出一个多余标记。
  if (!rec || sid === state.session) { if (slot) slot.remove(); return; }
  const k = doneKind(rec.stop);
  if (!slot) {
    slot = document.createElement('span');
    d.querySelector('.ttl').appendChild(slot);
  }
  slot.className = 'done-b ' + k.cls + ' unread';
  slot.textContent = k.ic;
  const ago = agoText(doneAt(rec));
  slot.title = '本轮已结束' + (ago ? ' · ' + ago : '') + '：' + k.txt
    + (rec.q ? '\n问：' + rec.q : '') + (rec.a ? '\n答：' + rec.a : '')
    + '\n点开该会话即清掉标记';
}
/** 收尾时刻 → "12 秒前"这类人话。超 1 小时转时分，避免"3600 秒前"这种没法读的数。 */
function agoText(at) {
  if (!at) return '';
  const s = Math.max(0, Math.round((Date.now() - at) / 1000));
  if (s < 60) return s + ' 秒前完成';
  if (s < 3600) return Math.floor(s / 60) + ' 分钟前完成';
  const h = Math.floor(s / 3600);
  return h < 24 ? h + ' 小时前完成' : Math.floor(h / 24) + ' 天前完成';
}
/** 后台标签页看不到侧栏，靠标题闪烁把人拉回来。 */
function paintTitle() {
  // 两类都要拉人回来：等你处理（审批/提问）优先级更高，所以它排在前面；
  // 只有"已完成"时也值得改标题 —— 用户切去别的 App 时，这是唯一的可见信号。
  const nd = doneTotal();
  const bits = [];
  if (waiting.total > 0) bits.push('⚠ 等你处理 ' + waiting.total + ' 项');
  if (nd > 0) bits.push('✓ 已完成 ' + nd + ' 个');
  const on = bits.length > 0;
  if (state.titleTimer) { clearInterval(state.titleTimer); state.titleTimer = 0; }
  if (!on) { document.title = baseTitle; return; }
  if (!document.hidden) { document.title = baseTitle; return; }
  const tag = bits.join(' · ');
  let flip = false;
  state.titleTimer = setInterval(() => {
    flip = !flip;
    document.title = (flip ? tag + ' · ' : '· ') + baseTitle;
  }, 1500);
}
/**
 * 未读且"值得回来看一眼"的收尾个数（标题闪烁用）。
 * 剔除当前会话（正看着就不算待读）与 cancelled 一类（人自己停的，无需被催）。
 */
function doneTotal() {
  let n = 0;
  for (const sid of Object.keys(done.sessions)) {
    if (sid === state.session) continue;
    if (doneKind(done.sessions[sid].stop).push) n++;
  }
  return n;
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
  // 深链优先：?session=xxx 让 IM 管理台（js/im.js）能把人直接送到某条对话。
  // 侧边栏里点链接是整窗导航，若只到首页、还要人在列表里再找一遍，等于丢掉刚建立的上下文。
  // 必须命中列表里的真实 id 才切（打错的链接就退回默认的"打开第一条"，不会停在空白会话上）。
  const deep = deepSession();
  if (deep && !state.session && (list || []).some((s) => s.id === deep)) { selectSession(deep); return; }
  if (!state.session && list && list.length) selectSession(list[0].id);
}

/** ?session= 取值。手写解析而不用 URLSearchParams：本文件其余部分都只用最基础的浏览器 API。 */
function deepSession() {
  const m = /[?&]session=([^&#]+)/.exec(location.search || '');
  if (!m) return '';
  try { return decodeURIComponent(m[1]); } catch (e) { return m[1]; }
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


export { DONE_KIND, DONE_SEEN_KEY, WAIT_POLL_MS, agoText, baseTitle, done, doneKind, doneOf, doneTotal, flushSessions, loadSessions, markDoneRead, paintDoneBadge, paintTitle, paintWaiting, pollWaiting, saveDoneSeen, startWaitPoll, syncDone, waitLabel, waitOf, waitTimer, waiting };
