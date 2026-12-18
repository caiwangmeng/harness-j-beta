/* harness-j H5 · 计时（回答两个现场问题：这条 bash 跑了多久 / 这句话等了多久 → 要不要手工终止）
 *
 * 三条来源各管一段，缺任何一条都只降级不报错：
 *  1. SSE 实时事件 —— ToolCallStarted 起表、ToolTiming 给权威耗时、ToolTick 校正长命令、
 *     RunStarted/RunDone 界定"本轮"边界、RunTiming 给耗时分解；
 *  2. 本地 1s 走秒 —— 工具还在跑的时候服务端给不出 ms（它只在结束时知道），
 *     "已经 47 秒了要不要停"这个读数只能由前端算；
 *  3. GET /api/timing —— 刷新页面后接上现场（currentRun/live）与历史真值（runDetail/toolDetail）。
 *
 * 为什么历史工具耗时非要走 /api/timing 而不是从消息里读：工具落成 ToolState.Completed 时
 * 把 Running.startedAt 顶掉了，只剩一个 completedAt，消息本身推不出时长（见 AgentEngine.withToolState）。
 * 改这个要动 Part 记录与十几处构造点，而这里按 callId 回查就有答案 —— 故取回查，不动核心数据模型。
 */

import { fmtMs } from './md.js';
import { $, api, state, streamEl } from './state.js';

/* ---------------- 阈值（可配，存 localStorage） ---------------- */
const TH_KEY = 'harness.timingThresholds';
/* 两套尺度，别混：
 *   warnMs/critMs  —— 本轮（一次提问）的秒级阈值，回答"这轮是不是卡住了"；
 *   sumWarnMs/sumCritMs —— 本会话累计等待的小时级阈值，回答"这个会话是不是已经烧掉一下午"。
 * 累计值跨 run 增长、单位天然是小时，套用 90s 那套阈值会让它开口就红、等于没有分级。 */
const TH = { warnMs: 90000, critMs: 180000, warnTools: 8, sumWarnMs: 3600000, sumCritMs: 10800000 };
try { Object.assign(TH, JSON.parse(localStorage.getItem(TH_KEY) || '{}') || {}); } catch (e) {}
function saveTh() { try { localStorage.setItem(TH_KEY, JSON.stringify(TH)); } catch (e) {} }

/* ---------------- 现场 ---------------- */
/**
 * 心跳静默判定阈值（毫秒）。这是"终态事件丢了"的本地哨兵，也是本次修复的核心。
 *
 * <p>为什么不能只靠 ToolCallDone/ToolTiming：SSE 每 5 分钟主动断流（见 sse.js 注释），
 * 且 EventBus 的推送队列有上限、满了 offer 直接丢。这两个事件只要落在丢包窗口里，
 * 那张卡的 done 就永远是 false —— 于是秒表一路往上加、永不停。bash 默认超时 120s
 * 很容易横跨断流窗口，现象就是"超时之后那条命令的计时一直累加"。
 *
 * <p>为什么用"心跳静默"而不是"总时长上限"：服务端对**真在跑**的工具每秒推一条 ToolTick，
 * 所以只要还在跑，lastTick 就一直刷新；命令一旦结束（我们却没收到终态），心跳同时停掉。
 * 拿"最后一次服务端确认值"定格，比编一个绝对上限诚实 —— 后者会把合法的长 task 也误杀。
 */
const TICK_SILENT_MS = 5000;
/** 运行中定期补拉 /api/timing 的间隔（tick 次数，1s/次）：丢事件后自愈，不必等重连。 */
const SYNC_EVERY_TICKS = 5;

/* ---------------- 现场 ---------------- */
const T = {
  /** 本轮起点。localAt 走秒（单调时钟，不受改系统时间影响），startedAt 是服务端墙钟（跨刷新对齐用）。 */
  run: null,
  offset: 0,          // serverNow - Date.now()，/api/timing 回传时校准
  tools: new Map(),   // callId → { name, localAt, ms, done, lastTick }
  sum: null,          // 会话累计（跨 run）
  runDetail: [],      // 逐轮耗时（升序，最近若干条）
  toolDetail: new Map(),  // callId → ms（历史工具卡回查）
  last: null,         // 刚结束那一轮的分解（RunTiming），给结束 chip 用
  timer: 0,
  ticks: 0,
};

/* ---------------- 事件入口 ---------------- */
/** 用户按下发送即"开始等模型"——比 RunStarted 回包更早，且断线/事件丢失时仍有起点。 */
function markAskSent() {
  if (!T.run) T.run = { localAt: performance.now(), startedAt: Date.now() + T.offset, tools: 0, waitMs: 0 };
  startTimer();
  render();
}
function onRunStarted() {
  T.run = { localAt: performance.now(), startedAt: Date.now() + T.offset, tools: 0, waitMs: 0 };
  T.tools.clear();
  T.last = null;
  startTimer();
  render();
}
function onToolStart(callId, name) {
  if (!callId) return;
  if (!T.run) onRunStarted();   // 错过了 RunStarted（重连/注入指令起的 run）：就地补一个起点
  const now = performance.now();
  T.tools.set(callId, { name: name || '?', localAt: now, ms: -1, done: false, lastTick: now, tickSeen: false });
  if (T.run) T.run.tools++;   // 只数本轮的：工具调用次数异常高 = 模型在反复重试同一动作
  tick();
}
/** 服务端心跳：以服务端值为准回推起点，长命令的秒表不因本地起表时机偏早/偏晚而失真。 */
function onToolTick(callId, elapsedMs) {
  const t = T.tools.get(callId);
  if (!t || t.done === true) return;
  const now = performance.now();
  t.localAt = now - Math.max(0, elapsedMs);
  t.lastTick = now;   // 服务端确认"还在跑"的时刻，静默哨兵靠它
  t.tickSeen = true;
  // 心跳又来了 = 刚才那次"静默冻结"是误判（多半正卡在重连窗口里）。接回走秒，
  // 否则一张还在跑的卡会被永久标成 ~（读数停在冻结值，比继续走秒更误导）。
  if (t.done === 'lost') t.done = false;
  tick();
}
/** 权威耗时（tool.execute 真实区间，不含审批等待）。 */
function onToolTiming(callId, name, ms) {
  if (!callId) return;
  // 迟到的权威值直接覆盖：'lost' 只是断流期间的下限推断，真值到了就以真值为准
  const t = T.tools.get(callId) || { name: name || '?', localAt: performance.now() - (ms || 0), done: false };
  t.ms = Math.max(0, ms || 0);
  t.done = true;
  t.tickSeen = true;
  t.lastTick = performance.now();
  t.name = name || t.name;
  T.tools.set(callId, t);
  T.toolDetail.set(callId, t.ms);
  stampCard(callId, t.ms);
  render();
}
/** ToolCallDone 的兜底定格：ToolTiming 没到（未装配观测件/事件丢失）也得让秒表停下。 */
function onToolDone(callId) {
  const t = T.tools.get(callId);
  if (!t || t.done === true) return;
  // ToolTiming 没到（未装配观测件/事件丢失）时用 Done 时刻兜底定格，至少不留无限秒表
  t.done = true;
  t.ms = t.ms >= 0 ? t.ms : live(t);
  stampCard(callId, t.ms);
  render();
}
/** RunTiming：本轮分解（模型/工具/等你）。落库靠后端，页面只接事件与 /api/timing。 */
function onRunTiming(d) {
  T.last = d || null;
  if (d) {
    T.runDetail = T.runDetail.concat([{
      startedAt: Date.now() - (d.totalMs || 0), endedAt: Date.now(),
      totalMs: d.totalMs, toolMs: d.toolMs, waitMs: d.waitMs, modelMs: d.modelMs,
      turns: d.turns, tools: d.tools, slowestMs: d.slowestMs, slowest: d.slowestName,
    }]);
  }
  render();
}
function onRunDone() {
  // 残留的"在飞"条目一律先定格再清 —— 原先直接 clear 会让那些卡片的 .dur 停在
  // 最后一帧的数字上（看着像正常完成），而 run 已结束，任何还在走秒的读数都是错的。
  for (const [callId, t] of T.tools) {
    if (t.done) continue;
    t.done = 'lost';
    t.ms = Math.max(0, Math.round(live(t)));
    stampCard(callId, t.ms, true);
  }
  T.run = null;
  T.tools.clear();
  stopTimer();
  render();
}

/* ---------------- 读数 ---------------- */
const live = (t) => Math.max(0, performance.now() - t.localAt);
function runMs() { return T.run ? Math.max(0, performance.now() - T.run.localAt) : 0; }
function longestLive() {
  let best = null;
  for (const t of T.tools.values()) if (!t.done && (!best || live(t) > live(best))) best = t;
  return best;
}
function level() {
  if (runMs() >= TH.critMs) return 'crit';
  if (runMs() >= TH.warnMs) return 'warn';
  const live0 = longestLive();
  if (live0 && live(live0) >= TH.critMs) return 'crit';   // 单条命令跑爆阈值，比本轮总时长更该报警
  if (live0 && live(live0) >= TH.warnMs) return 'warn';
  if (T.run && T.run.tools >= TH.warnTools) return 'warn';
  return 'ok';
}
/** 累计耗时的色阶：>1h 黄、>3h 红（用户口径，刻意不可调 —— 这俩数是"人力成本"而非"卡死"信号）。 */
function sumLevel(ms) {
  if (ms >= TH.sumCritMs) return 'crit';
  if (ms >= TH.sumWarnMs) return 'warn';
  return 'ok';
}
/* 本轮"等你"多久只取服务端现场值（/api/timing 的 currentRun.waitMs）：
   前端虽然知道挂着几张审批卡，但那张卡的倒计时是本地估的，混进来会让三个数对不上总时长。 */

/* ---------------- 渲染：顶栏计时 ---------------- */
function render() {
  const box = $('#timing');
  if (!box) return;
  if (T.run) {
    const ms = runMs();
    const lv = level();
    const tools = Array.from(T.tools.values());
    const done = tools.filter((t) => t.done).length;
    const wt = T.run.waitMs || 0;
    const w = longestLive();
    box.className = 'timing run ' + lv;
    // 工具调用数按需求不在页面上显示（要数的时候悬停看 title）——
    // 侧栏只有 250px，多一段 "12/15 工具" 会把"正在跑的那条命令跑了多久"挤到看不见，
    // 而后者才是"要不要点停止"的直接依据。
    // 两个次要段都没有时整段 .tm-s 不输出：容器是 flex + gap，留个空 span 会在数字右边
    // 挂出一截空白，累计态与运行态的左对齐就错位了。
    const sub = [w ? `${esc(w.name)} ${fmtMs(live(w))}` : '', wt ? `等你 ${fmtMs(wt)}` : '']
      .filter(Boolean).join(' · ');
    box.innerHTML = `<span class="tm-r">⏱ ${fmtMs(ms)}</span>`
      + (sub ? `<span class="tm-s">${sub}</span>` : '');
    box.title = `本轮已等 ${fmtMs(ms)}`
      + (wt ? `，其中等你 ${fmtMs(wt)}` : '')
      + (w ? `\n正在跑：${w.name} 已 ${fmtMs(live(w))}` : '\n当前没有在跑的工具')
      + (tools.length ? `\n已完成 ${done} 个工具调用` : '')
      + ((T.run.cut || 0) > 0 ? `\n其中被你停止 ${T.run.cut} 次` : '')
      + (lv === 'crit' ? '\n⚠ 已超过严重阈值 —— 若在看同一批动作反复重跑，建议点「停止」并改写指令' : '')
      + '\n双击可调阈值';
    return;
  }
  const s = T.sum;
  if (s && s.totalMs) {
    const sl = sumLevel(s.totalMs);
    box.className = 'timing idle ' + sl;
    box.innerHTML = `<span class="tm-r">${fmtMs(s.totalMs)}</span><span class="tm-s">本会话累计</span>`;
    box.title = `本会话累计等待模型 ${fmtMs(s.totalMs)}`
      + `\n模型 ${fmtMs(s.modelMs)} · 工具 ${fmtMs(s.toolMs)} · 等你 ${fmtMs(s.waitMs)}`
      + `\n${s.runs || 0} 轮`
      + (s.slowestMs ? `\n最慢一次：${s.slowestTool} ${fmtMs(s.slowestMs)}` : '')
      + (sl === 'crit' ? '\n⚠ 累计已超 3 小时，值得回头查是哪几轮烧掉的' : '')
      + '\n双击可调本轮阈值';
    return;
  }
  /* 空态必须整段不占位：这一行原本是「N 轮 · 输入/输出」的统计，撤掉后若留个空 div，
   * 会话项会凭空多一行空隙（列表高度不齐，看着像坏了）。用 .off 而不是 hidden 属性 ——
   * UA 的 [hidden]{display:none} 优先级低于作者样式 .timing{display:flex}，单设 hidden 不生效。
   * 三态一律走 className 整体赋值（含 .off），不要混用 classList：那样看着像生效、其实下一行就被覆盖。 */
  box.className = 'timing idle off';
  box.innerHTML = '';
}
/** 结束 chip 的追加段：■ 3 轮 · 输入… ┃ 本轮 1m42s（模型 58s·工具 44s·等你 0s） */
function runChip() {
  const d = T.last;
  if (!d || !d.totalMs) return '';
  const seg = (v) => fmtMs(v || 0);
  return ` <span class="tk">┃ 本轮 ${seg(d.totalMs)}`
    + `（模型 ${seg(d.modelMs)} · 工具 ${seg(d.toolMs)}`
    + (d.waitMs ? ` · 等你 ${seg(d.waitMs)}` : '') + `）`
    + (d.slowestMs ? ` · 最慢 ${esc(d.slowestName)} ${seg(d.slowestMs)}` : '')
    + (d.interrupted ? ` · 停止 ${d.interrupted} 次` : '') + '</span>';
}
const esc = (s) => String(s == null ? '' : s).replace(/[&<>"]/g,
  (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]));

/* ---------------- 工具卡上的耗时 ---------------- */
/**
 * 在卡头插/改一个 .dur。tool.js 每帧会重写 .body，但不动 .head 里我们自己的节点。
 *
 * @param lost  终态事件丢失（由心跳静默推断出来的定格值）。必须显式标出来：
 *              这个数只到"最后一次服务端确认"为止，比真值偏小，不能冒充权威耗时。
 *              标成 ~ 前缀而不是继续走秒 —— 让人知道这条读数不可全信，比一个假精确值有用。
 */
function stampCard(callId, ms, lost) {
  if (!callId) return;
  const card = document.querySelector(`.tool[data-id="${CSS.escape(callId)}"]`);
  if (!card) return;
  let d = card.querySelector('.dur');
  if (!d) {
    d = document.createElement('span');
    d.className = 'dur';
    const head = card.querySelector('.head');
    if (!head) return;
    head.insertBefore(d, card.querySelector('.peek') || null);
  }
  d.classList.remove('live');
  d.classList.toggle('lost', !!lost);
  d.textContent = (lost ? '~' : '') + fmtMs(ms);
  d.title = lost
    ? `本工具耗时 ≥ ${fmtMs(ms)}（终态事件在断流/丢包中丢失，这是最后一次服务端确认值，实际更久）`
    : `本工具执行耗时 ${fmtMs(ms)}（服务端实测，不含审批等待）`;
  d.classList.toggle('slow', ms >= TH.warnMs);
  card.classList.toggle('slow', ms >= TH.warnMs);
}
/**
 * 在飞工具卡的秒表（节点被 refreshTail 换掉后靠 isConnected 自愈，不必显式清理）。
 *
 * <p>关键约束：<b>心跳静默就停表</b>，不再无上限累加。服务端对真在跑的工具每秒推一条
 * ToolTick，所以"超过 TICK_SILENT_MS 没收到心跳"意味着命令已经结束（而我们丢了终态事件），
 * 或者这段连接已经不新鲜了。两种情况下继续往上加都是骗人 —— 它会让一条早就结束的
 * 120s 超时命令涨成"已跑 8 分钟"，把人推去点停止，而该点的其实是"这页数据不可信"。
 * 定格在服务端最后一次确认的值，并显式说出"读数可能不完整"。
 */
function paintLive() {
  const now = performance.now();
  for (const [callId, t] of T.tools) {
    if (t.done) continue;
    const silent = now - (t.lastTick || t.localAt);
    if (silent > TICK_SILENT_MS) {
      // 见过心跳：定格在"最后一次服务端确认"的那个值（把静默期减掉，不猜之后的时间）。
      // 从未见过心跳：说明这条压根没跑过 3s 起表阈值，真实值就在阈值之下，封顶到阈值即可 ——
      // 报一个 5s 起步的数去冒充"这条 read 很慢"是误导。
      const frozen = t.tickSeen
        ? Math.max(0, Math.round(now - t.localAt) - silent)
        : Math.min(Math.round(now - t.localAt), TICK_SILENT_MS);
      t.ms = Math.max(t.ms, frozen);
      t.done = 'lost';   // 三态：false=在跑 / true=有权威值 / 'lost'=终态丢失（值为下限）
      stampCard(callId, t.ms, true);
      continue;
    }
    const card = document.querySelector(`.tool[data-id="${CSS.escape(callId)}"]`);
    if (!card || !card.isConnected) continue;
    let d = card.querySelector('.dur');
    if (!d) {
      d = document.createElement('span');
      d.className = 'dur live';
      const head = card.querySelector('.head');
      if (!head) continue;
      head.insertBefore(d, card.querySelector('.peek') || null);
    }
    d.classList.add('live');
    // 必须显式清 lost：心跳恢复说明刚才那次冻结是误判（重连窗口），此时服务端已重新确认
    // "还在跑"，若留着 lost 样式，这张正在走秒的卡会一直挂着斜体警告色 = 假"读数不可信"。
    d.classList.remove('lost');
    d.textContent = fmtMs(live(t));
    d.title = '正在执行，已跑 ' + fmtMs(live(t));
  }
}

/* ---------------- 1s tick ---------------- */
function tick() {
  const anyLive = !!T.run || Array.from(T.tools.values()).some((t) => !t.done);
  if (!anyLive) { stopTimer(); return; }
  T.ticks++;
  // 定期与后端对账：ToolTick 只走 SSE（会丢），而 /api/timing 的 live 是后端现拉的权威现场。
  // 断流期间秒表停住后，靠这一步把它接回去（并顺手补上丢失的终值），不必等 EventSource 重连。
  if (T.run && T.ticks % SYNC_EVERY_TICKS === 0) sync();
  render();
  paintLive();
}
function startTimer() {
  if (T.timer) return;
  T.timer = setInterval(tick, 1000);
}
function stopTimer() {
  if (!T.timer) return;
  clearInterval(T.timer);
  T.timer = 0;
}
/** DOM 换过（SSE 建卡 / refreshTail / 上滑加载）之后重贴读数。 */
function reattach() {
  paintLive();
  paintHistory();
}

/* ---------------- /api/timing：刷新后接上现场 + 历史真值 ---------------- */
async function sync() {
  if (!state.session) return null;
  const sid = state.session;
  let r = null;
  try { r = await api('/api/timing?session=' + encodeURIComponent(sid)); } catch (e) { return null; }
  if (sid !== state.session) return null;      // 请求期间切了会话
  if (!r || !r.ok) return null;                // 老后端没这接口：退回"只有 SSE + 本地走秒"
  T.offset = (r.serverNow || 0) - Date.now();
  const s = r.summary || null;
  T.sum = s;
  if (s) {
    T.runDetail = s.runDetail || [];
    for (const d of (s.toolDetail || [])) if (d && d.callId && !T.toolDetail.has(d.callId)) T.toolDetail.set(d.callId, d.ms);
    // 对账补终值：被静默哨兵冻结成 'lost' 的卡，只要后端库里已有权威值就直接转正
    // （toolDetail 是 appendEvent 落库的，与 SSE 丢包无关，所以它一定比本地推断可信）
    for (const [callId, t] of T.tools) {
      if (t.done !== 'lost') continue;
      const real = T.toolDetail.get(callId);
      if (real != null) { t.done = true; t.ms = real; stampCard(callId, real); }
    }
  }
  const c = r.currentRun;
  if (c && c.startedAt) {
    // 服务端说这一轮还在跑：按它给的已耗时把本地起点回推，刷新也接得上
    T.run = {
      localAt: performance.now() - (c.totalMs || 0), startedAt: c.startedAt,
      waitMs: c.waitMs || 0, tools: c.tools || 0, cut: c.interrupted || 0,
    };
    for (const l of (r.live || [])) {
      const now = performance.now();
      const cur = T.tools.get(l.callId);
      if (!cur) {
        // 页面起表前就已在跑的工具（典型是刷新后）：按服务端已跑时长补一条在飞记录
        T.tools.set(l.callId, { name: l.tool, localAt: now - l.ms, ms: -1, done: false, lastTick: now, tickSeen: true });
      } else if (cur.done === 'lost') {
        // 后端说它还在跑 → 刚才的静默冻结是误判（多半正处在重连窗口），接回走秒并以服务端值校准起点
        cur.done = false;
        cur.localAt = now - l.ms;
        cur.lastTick = now;
      }
    }
    startTimer();
  } else if (state.running) {
    // 页面还挂着"运行中"但后端已无该轮现场（事件错过/乱序）：以服务端为准收口，
    // 否则顶栏会一直走秒，反而成了新的误判源。
    T.run = null;
    T.tools.clear();
    stopTimer();
  }
  render();
  paintLive();
  paintHistory();
  return r;
}
/** 给历史节点贴真值：工具卡按 callId 回查，轮次按 startedAt/endedAt 区间命中。 */
function paintHistory() {
  if (!streamEl) return;
  for (const card of streamEl.querySelectorAll('.tool[data-id]')) {
    const id = card.dataset.id;
    const t = T.tools.get(id);
    if (t && t.done === false) continue;               // 在飞的由秒表接管
    // 后端库里的权威值优先于本地推断：'lost' 只是断流期间的下限，toolDetail 来自 appendEvent，
    // 与 SSE 丢包无关，一定更可信 —— 拿到就顺便把该条目转正，免得重贴时又退回 ~ 形态。
    const real = T.toolDetail.get(id);
    if (t && t.done === 'lost' && real != null) { t.done = true; t.ms = real; }
    if (t && t.done) { stampCard(id, t.ms, t.done === 'lost'); continue; }
    if (real != null) stampCard(id, real);
  }
  if (!T.runDetail.length) return;
  for (const w of streamEl.querySelectorAll('.wrap.turn[data-turn]')) {
    if (w.dataset.timing) continue;                    // 只贴一次（refreshTail 换的新节点会被重贴）
    const r = runOfTurn(w);
    if (!r) continue;
    const ms = r.totalMs;
    w.dataset.timing = '1';
    const tag = document.createElement('span');
    tag.className = 'turn-ms' + (ms >= TH.warnMs ? ' slow' : '');
    tag.textContent = '⏱ ' + fmtMs(ms) + (r.interrupted ? ` ⟲${r.interrupted}` : '');
    tag.title = `本轮（提问 → 结论）墙钟 ${fmtMs(ms)}`
      + `\n模型 ${fmtMs(r.modelMs != null ? r.modelMs : Math.max(0, ms - (r.toolMs || 0) - (r.waitMs || 0)))}`
      + ` · 工具 ${fmtMs(r.toolMs)} · 等你 ${fmtMs(r.waitMs)}`
      + (r.slowestMs ? `\n最慢一次：${esc(r.slowest)} ${fmtMs(r.slowestMs)}` : '')
      + (r.interrupted ? `\n⟲ 本轮被你停止 ${r.interrupted} 次` : '')
      + '\n口径同后端 run_timing 事件';
    const anchor = w.querySelector('.msg.user') || w.firstElementChild;
    if (anchor) anchor.appendChild(tag);
  }
}
/** 轮次 → 该轮的 run_timing 行（整行返回，角标要用 totalMs 之外的 toolMs/slowest 等）。 */
function runOfTurn(turnEl) {
  const m = turnEl.querySelector('.msg.user[data-created]');
  const ts = m ? Number(m.dataset.created) : 0;
  if (!ts) return null;
  for (const r of T.runDetail) {
    // ±2s 容差：USER 消息落库与 RunStarted 发布之间有装配开销，且跨进程时钟有毫秒级偏差
    if (r.startedAt && ts >= r.startedAt - 2000 && (r.endedAt ? ts <= r.endedAt + 2000 : true)) return r;
  }
  return null;
}

/* ---------------- 阈值编辑（双击顶栏计时区） ---------------- */
function editThresholds() {
  const a = prompt('警告阈值（秒）：本轮跑过转橙', String(Math.round(TH.warnMs / 1000)));
  if (a == null) return;
  const b = prompt('严重阈值（秒）：转红并提示可能死循环', String(Math.round(TH.critMs / 1000)));
  const c = prompt('工具调用数阈值（超过提示疑似反复重试）', String(TH.warnTools));
  const av = Math.round(Number(a) * 1000), bv = Math.round(Number(b) * 1000), cv = Math.round(Number(c));
  if (av > 0) TH.warnMs = av;
  if (bv > 0) TH.critMs = Math.max(bv, TH.warnMs);
  if (cv > 0) TH.warnTools = cv;
  saveTh();
  render();
}
/**
 * 绑定入口：双击改阈值 + 首帧拉一次现场。
 *
 * <p>刻意不在这里建节点 —— 计时条是会话列表项里 `#timing` 那一段，随列表重建（见 js/session.js）。
 * 所以列表每次重建后都要再喊一次 render()，否则运行中的秒表会空白一秒。
 */
function initTiming() {
  sync();
}
/**
 * 切会话：现场必须整体作废。
 *
 * <p>计时条现在挂在**当前会话的列表项**里，而 selectSession 是先改 state.session、
 * 再异步拉历史与 /api/timing —— 中间这段时间若不清零，新会话那一行显示的就是上一个会话的
 * "已经等了 N 秒"（正是本仓一堆「串台」注释反复警告的那类）。同步清一遍再按服务端重建。
 */
function resetTiming() {
  T.run = null;
  T.tools.clear();
  T.sum = null;
  T.runDetail = [];
  T.toolDetail.clear();   // callId 回查表随会话走：留着旧会话的值，新会话同 id 卡片会被贴错耗时
  T.last = null;
  T.ticks = 0;
  stopTimer();
  render();
}
/** 会话列表整块重建后重贴读数（节点换了，ondblclick 与内容都得重新挂）。 */
function renderTiming() {
  const box = $('#timing');
  if (box) box.ondblclick = editThresholds;
  render();
}

export {
  TH, T, editThresholds, initTiming, level, longestLive, live, markAskSent, onRunDone, onRunStarted,
  onRunTiming, onToolDone, onToolStart, onToolTick, onToolTiming, paintHistory, paintLive, reattach,
  render, renderTiming, resetTiming, runChip, runMs, runOfTurn, saveTh, startTimer, stopTimer, stampCard, sync, tick,
};
