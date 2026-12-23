/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { addCopy, markFinalCopy, markMsg, srcOf } from './copy.js';
import { foldStat, setFold } from './fold.js';
import { esc, fmtMs, md } from './md.js';
import { MAX_PAGES, PAGE_TURNS, SUM, TAIL_GUARD_MS, ensureChrome, paintPager, putLong } from './pager.js';
import { resetRail } from './rail.js';
import { el, settleBottom, stopSettle } from './scroll.js';
import { $, api, state, streamEl } from './state.js';
import { toolCard } from './tool.js';
import { reattach } from './timing.js';
import { addNote, ensureTurn, metaHtml, msgNode, thinkNode, turnNode } from './turn.js';

/* ---- 一条落库消息 → DOM（全部塞进给定轮宿主，绝不直接碰 streamEl） ---- */
function renderMessage(m, host) {
  const seq = m.seq || 0;
  if (m.role === 'SYSTEM') return;                 // 系统提示词不进回放视图
  if (m.role === 'USER') {
    // observation 的<b>工具原文</b>由工具卡片呈现（读的是 ToolCallPart.state，避免同一份输出建两遍节点），
    // 但同一个 observation 消息里可能另挂一段引擎尾注（origin=ENGINE，与工具原文分列）——
    // 那不是工具说的话，卡片不会呈现它，必须在这里显式补一条，否则排障提示只进模型不看给用户。
    if (m.toolCallId) {
      (m.parts || []).forEach((p) => {
        if (p.k === 'text' && p.origin === 'ENGINE' && p.text) addNote(p.text, true, host);
      });
      return;
    }
    (m.parts || []).forEach((p, i) => {
      if (p.k === 'compaction') { host.appendChild(el('divider', '上下文压缩')); return; }
      if (p.k !== 'text' || !p.text) return;
      // 引擎注入（doom-loop 提醒 / 压缩续跑提示）按 <b>origin 字段</b>识别，不再匹配文案前缀：
      // 前缀一改名这条隐式契约就静默失效，历史里的提醒会退化成「你」的气泡（用户以为是自己说的）。
      // p.synthetic 一并保留：压缩 marker 是 synthetic 且 origin=ENGINE。
      // SUBAGENT 同罪（子智能体报告也不是真人说的话，AgentEngine 正是标这个 origin 落库）：
      // 漏了它那一轮会把"Explore 的结论"显示成用户提问。本行判据必须与 isEngineInject、
      // 后端 ServeCommand.isRailTurnStart 三处一字不差，否则又是"索引有行、DOM 无宿主"。
      if (p.synthetic || p.origin === 'ENGINE' || p.origin === 'SUBAGENT') return void addNote(p.text, false, host);
      const mm = msgNode('user', null, host);
      // createdAt 落在 DOM 上：timing.js 靠它把「本轮耗时」对到落库的 run_timing 区间
      // （run 的起点就在 USER 消息落库之后几百毫秒内，见 AgentEngine.run）。
      if (m.createdAt) mm.dataset.created = String(m.createdAt);
      const b = el('bubble');
      mm.appendChild(b);
      putLong(b, p, 'text', seq, i, { lines: SUM.user, raw: true });
      // 页面可能只显示了前 SUM.user 行（或服务端已截字段），srcOf 判断该挂"本地全文"
      // 还是"按 seq 回源的描述符"——点复制永远拿到完整那句，不会拷到半截。
      addCopy(mm, srcOf(p, 'text', seq, i, SUM.user), '这条提问');
    });
    return;
  }
  if (m.role !== 'ASSISTANT') return;
  let last = null;
  (m.parts || []).forEach((p, i) => {
    if (p.k === 'reasoning' && p.text) {
      // 需求 a/b 的回放口径：历史里的推理早已定稿，没有"正在思考"可看，直接以收起态建出来，
      // 与 SSE 跑完一轮后的画面一致（否则刷新前后同一会话的观感完全不同）。
      const ms = p.endMs && p.startMs ? fmtMs(p.endMs - p.startMs) : '';
      const n = thinkNode(host, {
        plan: false, folded: true,
        label: '推理' + (ms ? ' · ' + ms : ''),
        title: '◌ 模型推理' + (ms ? ' · ' + ms : ''),
      });
      putLong(n.fb, p, 'text', seq, i, { lines: SUM.reasoning });
      setFold(n.box, true, { summary: foldStat(n.box) });
      last = n.msg;
    } else if (p.k === 'tool') {
      last = renderHistoryTool(p, i, seq, host);
    } else if (p.k === 'text' && p.text) {
      const mm = msgNode('assistant', p.synthetic ? 'system note' : ('assistant' + (m.summary ? ' · 压缩摘要' : '')), host);
      const b = el('bubble md');
      mm.appendChild(b);
      putLong(b, p, 'text', seq, i, { lines: SUM.text });
      // 只留定位信息，按钮统一由下面的 markFinalCopy 按"该轮最后一条"决定挂谁：
      // 一轮里模型可能连说几段，中间的属过程叙述，不给复制入口（需求口径）。
      markMsg(mm, seq, i);
      last = mm;
    }
  });
  const meta = metaHtml(m);
  if (meta && last) last.insertAdjacentHTML('beforeend', meta);
}

/** 历史里的工具卡：与 SSE 共用 toolCard 骨架，但摘要态与回源入口由这里给。 */
function renderHistoryTool(p, idx, seq, host) {
  const s = (p.state && p.state.s) || 'pending';
  let st = s === 'completed' ? 'ok' : s === 'failed' ? 'err' : s === 'running' ? 'running' : 'pending';
  let out = String((p.state && (p.state.output || p.state.error)) || '');
  if ((st === 'running' || st === 'pending') && !state.running) {
    st = 'stale';
    out = out || '（本轮已中止，该调用没有回传结果）';
  }
  return toolCard(p.callId || ('tmp' + seq + '_' + idx), p.name, p.arguments, st, out,
    // callId 必带：一条 assistant 消息里可能有多个工具卡，展开时靠它挑回自己那一部分
    { host, seq, callId: p.callId, cut: !!p.cut, stateCut: !!(p.state && p.state.cut) });
}

/* 一条 USER 非 observation 消息是否是「引擎注入」（doom 提醒 / 压缩续跑提示 / 子任务报告 /
 * 压缩 marker）。判据只看 part.origin，不匹配文案前缀（前缀改名即静默失效，见 renderMessage 注释）。
 * SUBAGENT 必须与 ENGINE 同等对待（后端 Message.isEngineAuthored 就含两者）：漏了它，子任务报告
 * 会在页面上开出一个假的「你」气泡，而后端 /api/rail 已按真人轮切索引、不再为它出行 ——
 * DOM 里那个 data-seq 宿主在索引侧查无此轮，速览的条目与轮数就两侧对不上（同 web-1797933187331
 * 那条"点不到的防死循环提醒"是一对镜像症状）。 */
function isEngineInject(m) {
  if (!m || m.role !== 'USER' || m.toolCallId) return false;
  const tp = (m.parts || []).filter((p) => p.k === 'text');
  return tp.length > 0
    && tp.every((p) => p.origin === 'ENGINE' || p.origin === 'SUBAGENT' || p.synthetic);
}

/* ---- 一轮 = 一个 .wrap.turn ---- */
function buildTurns(items) {
  const frag = document.createDocumentFragment();
  let host = null, turns = 0, cont = false;
  for (const m of (items || [])) {
    const start = m.role === 'USER' && !m.toolCallId;   // 与后端 Seq.turnStart() 同判据
    // 引擎注入虽满足后端的轮边界判据（Seq.turnStart 含注入伪轮），但它不是"新一轮的提问"，
    // 而是本轮 ReAct 过程里引擎塞给模型的一句话——必须就地留在**当前轮**，与 SSE 实时布局一致。
    // 若在此开新 .wrap.turn，refreshTail(turns=1) 就会从最后一条注入起切走整页，把提问甩到上一页、
    // 并把当轮的注入/提问卡片挤到最终答案之后（正是"总结下面又把所有 doom_loop 输出一遍"的成因）。
    const breakTurn = start && !isEngineInject(m);
    if (breakTurn || !host) {
      if (host) markFinalCopy(host);   // 上一轮的节点齐了 → 按"最后一条真回答"挂复制入口
      host = turnNode();
      // data-seq = 本轮（或续块）首条消息的游标：速览栏靠它与 /api/rail 的索引行对齐，
      // 从而知道"这一轮已经渲染了"，不必把摘要再从 DOM 算一遍（见 rail.js §双轨合并）。
      if (m.seq) host.dataset.seq = String(m.seq);
      // 只有"真人提问"才算开了一轮；页首那个宿主（上一轮被裁掉的尾巴：observation /
      // assistant / 起页的引擎注入）一律标「⤒ 上文续」，本轮的提问在更早处。
      if (!breakTurn) { host.classList.add('cont'); host.appendChild(el('cont-hd', '⤒ 上文续（这一轮更早的内容在上一页）')); }
      else turns++;
      frag.appendChild(host);
      if (!breakTurn) cont = true;
    }
    renderMessage(m, host);
  }
  if (host) markFinalCopy(host);   // 收尾：最后一页的末尾那轮也得挂上
  return { frag, turns, cont };
}

/** 关掉进场动画：几百个 .msg 同时跑 fadein 是首屏卡顿的组成部分。 */
function withAnimOff(fn) {
  streamEl.classList.add('no-anim');
  try { fn(); } finally {
    requestAnimationFrame(() => streamEl.classList.remove('no-anim'));
  }
}

async function loadPage(mode) {
  if (!state.session) return;
  const p = state.pager;
  if (mode === 'older') {
    if (p.loading || !p.hasMore || p.capped) return;
    // 还没有任何游标（首屏未落地 / 刚 resetPager 又被 IO 命中）时，before=0 等价于
    // "从最新一条取"，会把最新一页当成"更早一页"再插一遍 —— 画面直接出现重复轮次。
    // 此时正确动作是补一次整屏，而不是翻页。
    if (!p.oldest) return loadPage('tail');
    if (p.pages >= MAX_PAGES) {
      p.capped = true;
      paintPager(`⚠ 已连续加载 ${MAX_PAGES} 页，暂停自动翻页（点上方按钮继续）`);
      return;
    }
  }
  p.loading = true;
  paintPager();
  const sid = state.session;
  const q = mode === 'older' ? `&before=${p.oldest}` : '';
  let r = null;
  try {
    r = await api(`/api/history?session=${encodeURIComponent(sid)}&turns=${PAGE_TURNS}${q}`);
  } catch (e) {
    p.loading = false;
    addNote('历史加载失败，已保留当前画面：' + ((e && e.message) || e), true);
    return;
  }
  if (sid !== state.session) return;   // 请求期间切了会话：这批数据已经无主，直接丢
  p.loading = false;
  // 兼容老后端（裸数组）：退回旧的全量渲染并如实告知，绝不白屏
  if (Array.isArray(r)) {
    legacyRenderAll(r);
    addNote('后端版本过旧，历史未分页（升级 harness-j 后重开页面）', true);
    return;
  }
  if (!r || !Array.isArray(r.items)) {
    addNote('历史接口返回异常，已保留当前画面', true);
    return;
  }
  state.pagerTotalTurns = r.totalTurns || 0;
  state.pagerTotalMsgs = r.totalMsgs || 0;
  if (r.maxChars) p.maxChars = r.maxChars;
  const { frag } = buildTurns(r.items);   // 「⤒ 上文续」接缝说明在 buildTurns 内部已给出
  if (mode === 'older') {
    const prevH = streamEl.scrollHeight, prevT = streamEl.scrollTop;
    const anchor = firstTurnEl();
    if (anchor) streamEl.insertBefore(frag, anchor); else streamEl.appendChild(frag);
    // 滚动锚定用「高度差法」：刻意不记首个可见节点再对齐 —— .no-anim 的进场位移与
    // 代码块/表格撑高会让偏移算不准；配合"一次性 insert"，高度差才是稳定的。
    const next = streamEl.scrollHeight - prevH + prevT;
    streamEl.scrollTop = next;
    reattach();   // 新插入的这一页是刚建出来的节点：卡头耗时与轮次角标要补贴（否则翻上去就没数）
    state.lastSetTop = next;                    // 复用回声机制，别被 scroll 监听误判成"用户上翻"
    resetRail();                                // 首部插了一整页新轮 → 速览条目要重排
    // 用户在往上翻，贴底沉降到此为止：否则下一帧的 goBottom 会把刚锚好的位置甩回底部
    stopSettle();
    // 页边界接缝的说明在 buildTurns 里已随 .turn.cont 一起给出，这里不再补标记
    // 空页/游标不前进有两种成因，必须分开说：
    //  ① 已经翻到库底（oldest<=1，seq 从 1 起）—— 这是正常收口，不是故障。
    //     点速览跳到最老一轮后 scrollTop 落在 0，顶部哨兵会被 IO 再命中一次，
    //     before=1 必然取回空页；若此时报"熔断，请刷新页面"，就是把成功说成了坏了。
    //  ② 游标真的原地打转（未到底却不前进）—— 那才是必须熔断的死循环。
    if (p.oldest <= 1 && !r.items.length) {
      p.hasMore = false;
      paintPager();   // 走常规文案：「已加载全部 N 条 · M 轮」
    } else if (!r.items.length || r.oldest >= p.oldest) {
      p.capped = true;
      p.hasMore = false;
      paintPager('⚠ 翻页游标未前进，已停止自动加载（避免死循环请求）');
    } else {
      p.oldest = r.oldest;
      p.pages++;
      // 条数逐页累加即可；轮数只在"整轮齐了"时计（后端 countTurns 数的是页内 USER，
      // 页首那条上一轮的尾巴不算，等下一页把它的 USER 带回来才计一次 → 不重不漏）。
      state.loadedTurns += r.turns || 0;
      state.loadedMsgs += r.items.length;
    }
  } else {
    state.curBubble = null;
    state.curBuf = '';
    const pinned = state.pinned;
    withAnimOff(() => {
      streamEl.innerHTML = '';
      ensureChrome();
      // 引导页原先被 innerHTML='' 一起清掉后再也不回来（切到一个空会话就变纯白）。
      // 这里显式重建，且只在真的没有任何历史时给。
      if (!r.items.length) streamEl.appendChild(emptyGuide());
      streamEl.appendChild(frag);
    });
    p.newest = r.newest;
    p.oldest = r.oldest;
    p.hasMore = !!r.hasMore;
    p.capped = false;
    p.pages = r.hasMore ? 1 : 0;
    state.loadedTurns = r.turns || 0;
    state.loadedMsgs = r.items.length;
    state.tailAt = performance.now();
    state.pinned = pinned;                // 重建期间的事件不得改写用户意图
    // 必须走 settleBottom 而不是裸 goBottom：见上方「布局沉降期」注释——
    // content-visibility 下刚插入的轮次高度还没铺开，一次 scrollTop 会被夹回 0。
    settleBottom();
    reattach();    // 整屏重画后旧节点全作废：按回查表重贴耗时读数与轮次角标
    resetRail();   // 整屏重画（切会话/首屏）→ 速览按新节点重建，旧缓存随节点被 GC
  }
  paintPager();
  observeTop();
  return r;
}
function emptyGuide() {
  const d = el('empty');
  d.id = 'empty';
  d.innerHTML = `<div class="empty-logo">⌁</div><h2>给 Agent 一个任务</h2>`
    + `<p>例如：<code>分析当前目录结构并生成 README</code> · <code>找到最近的 Bug 并修复</code></p>`
    + `<p class="hint">运行中可继续输入 —— 会即时注入给模型转向；支持工具审批与流式输出</p>`;
  return d;
}
/**
 * 首个"内容"节点：轮本身，或被折叠成的胶囊。
 * 只查 .wrap.turn 会跳过胶囊 —— 那会把新拉到的**更早**内容插到"该轮已折叠"胶囊之后
 * （胶囊代表的是较老的轮），顺序直接错乱，看起来就像历史跳着缺。
 */
function firstTurnEl() {
  return streamEl.querySelector('.wrap.turn, .turn-fold');
}
/** loadHistory 保留为「整屏重画最新一页」的入口（selectSession / 撤销等既有调用点不变）。 */
function loadHistory() { return loadPage('tail'); }

/* 老后端（/api/history 返回裸数组）降级：旧的全量渲染路径，只在新前端遇旧后端时走一次。 */
function legacyRenderAll(msgs) {
  const pinned = state.pinned;
  withAnimOff(() => {
    streamEl.innerHTML = '';
    ensureChrome();
    const { frag } = buildTurns(msgs.map((m, i) => Object.assign({ seq: i + 1 }, m)));
    streamEl.appendChild(frag);
  });
  state.pager.hasMore = false;   // 没有游标可用：hasMore=false 就让 IO 与按钮双双收口
  state.loadedMsgs = msgs.length;
  state.pagerTotalMsgs = msgs.length;
  state.pinned = pinned;
  settleBottom();
  resetRail();   // 同样整屏重画，速览条目全换了
}
function addDivider(label) {
  ensureTurn().appendChild(el('divider', esc(label)));
}

/* ---------------- 上滑按需加载（方案 §4.3） ----------------
 * 用 IntersectionObserver 而不是 scroll 计算：scroll 里读 scrollHeight 每次触发 reflow
 * （§1-8 的既有病灶），而哨兵可见与否由浏览器在合成阶段给出，零 reflow。 */
// （原 `let topIO = 0;` 的初值已并入 state.js 的 state 字面量）
function observeTop() {
  const s = document.getElementById('top-sentinel');
  if (!s) return;
  if (!('IntersectionObserver' in window)) return;   // 老浏览器：顶部手动胶囊兜底
  if (state.topIO) state.topIO.disconnect();
  state.topIO = new IntersectionObserver((entries) => {
    if (!entries.some((e) => e.isIntersecting)) return;
    if (performance.now() - state.tailAt < TAIL_GUARD_MS) return;   // 刚整屏渲染完，别连锁拉页
    loadPage('older');
  }, { root: streamEl, rootMargin: '240px 0px 0px 0px' });
  state.topIO.observe(s);
}


export { addDivider, buildTurns, emptyGuide, firstTurnEl, isEngineInject, legacyRenderAll, loadHistory, loadPage, observeTop, renderHistoryTool, renderMessage, withAnimOff };
