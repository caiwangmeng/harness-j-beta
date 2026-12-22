/* 尾轮重建（refreshTail）位置回归：纯 Node，无浏览器依赖。
 *
 * 症状（用户反馈）：一轮结束时，模型先输出「最终总结」，但其**下面**又冒出这期间的
 * 全部 doom_loop 提醒与「模型向用户的提问」——本该在当时那个 ReAct 轮次就地显示的内容，
 * 被排到了最终答案之后。
 *
 * 本脚本对照两个实现，证明「修复前会复现、修复后不复现」：
 *   OLD  = 旧 refreshTail：turns=1 + buildTurns 把注入当轮边界 + 活卡片 append 到末尾
 *   FIXED= 新 refreshTail：REFILL_TURNS 回捞 + 从最后一条真人提问回正 + 注入就地（不开新轮）
 *                          + 活卡片插到最终答案之前
 * 再各自与「SSE 实时布局」（基准，注入就地、卡片在答案之前）比对，断言 FIXED 等价、OLD 不等价。
 *
 * 移植来源（改这些真实函数须同步回来，否则测的是空气）：
 *   cutTurns     ← ServeCommand.cutTurns（后端轮边界 = Seq.turnStart，含引擎注入伪轮）
 *   buildTurns   ← js/history.js（OLD 用 start 分组；FIXED 用 breakTurn=start && !注入 分组）
 *   refreshTail  ← js/cull.js（OLD vs FIXED 见上）
 *
 * 跑法：node tools/h5-tailrebuild-test.js   （退出码非 0 = 回归失败） */
'use strict';

/* ---- 后端 cutTurns：轮边界 role==USER 且非 observation（Seq.turnStart，**含引擎注入伪轮**） ---- */
const turnStart = (m) => m.role === 'USER' && !m.toolCallId;
function cutTurns(asc, turns) {
  if (!asc || !asc.length || turns <= 0) return [];
  let count = 0, cut = -1;
  for (let i = asc.length - 1; i >= 0; i--) {
    if (!turnStart(asc[i])) continue;
    if (++count > turns) { cut = i + 1; break; }
  }
  if (cut < 0) return asc;
  while (cut < asc.length && !turnStart(asc[cut])) cut++;
  return asc.slice(Math.min(cut, asc.length));
}

/* 引擎注入（doom 提醒 / 压缩续跑提示）= USER 非 observation 且所有 text part 都是 ENGINE/synthetic。
 * 与 js/history.js isEngineInject 同判据。 */
function isEngineInject(m) {
  if (!m || m.role !== 'USER' || m.toolCallId) return false;
  const tp = (m.parts || []).filter((p) => p.k === 'text');
  return tp.length > 0 && tp.every((p) => p.origin === 'ENGINE' || p.synthetic);
}

/* ---- buildTurns（参数 injectBreaks：true=旧口径，注入也开新 wrapper；false=修复后，注入就地） ---- */
function renderInto(host, m) {
  if (m.role === 'ASSISTANT') {
    (m.parts || []).forEach((p) => {
      if (p.k === 'tool') host.push('TOOL:' + p.name);
      else if (p.k === 'text' && p.text) host.push('SAY:' + p.text);
      else if (p.k === 'reasoning') host.push('THINK');
    });
  } else if (isEngineInject(m)) {
    host.push('NOTE:' + m.parts[0].text);                       // addNote（引擎注入）
  } else if (m.toolCallId) {
    (m.parts || []).forEach((p) => {
      if (p.k === 'text' && p.origin === 'ENGINE') host.push('NOTE:' + p.text); // observation 尾注
    });
  } else {
    host.push('YOU:' + m.parts[0].text);
  }
  if (m.liveCards) m.liveCards.forEach((c) => host.push('LIVE:' + c)); // 提问/审批卡实时就地挂出
}
function buildTurns(items, injectBreaks) {
  const wraps = [];
  let host = null;
  for (const m of items) {
    const start = turnStart(m);
    const breakTurn = injectBreaks ? start : (start && !isEngineInject(m));
    if (breakTurn || !host) { host = []; wraps.push(host); }
    renderInto(host, m);
  }
  return wraps;
}

/* ---- SSE 实时布局（基准）：一整轮在一个 wrapper 里，注入就地、卡片在其 ReAct 位置 ---- */
function simulateLive(turn) {
  const seq = [];
  for (const m of turn) renderInto(seq, m);
  return seq;
}

/* ---- OLD refreshTail ---- */
function refreshTailOld(allItems) {
  const page = cutTurns(allItems, 1);
  const wraps = buildTurns(page, true);        // 旧：注入开新 wrapper
  const fresh = wraps[0] ? wraps[0].slice() : [];
  // 真实 OLD cull.js 的活卡片来自**旧尾轮 DOM**（last.querySelectorAll('.msg.live')，实时建的
  // 提问/审批卡一定在里面），抓出后无脑 append 到 fresh **末尾** → 落到最终总结之后。
  const liveCards = [];
  allItems.forEach((m) => (m.liveCards || []).forEach((c) => liveCards.push('LIVE:' + c)));
  liveCards.forEach((b) => fresh.push(b));
  return fresh;
}
/* ---- FIXED refreshTail ---- */
function refreshTailFixed(allItems) {
  const page = cutTurns(allItems, 8);          // REFILL_TURNS=8 回捞，保证整轮都在页内
  // 从页尾回正到最后一条真人提问
  let from = 0;
  for (let i = page.length - 1; i >= 0; i--) {
    if (turnStart(page[i]) && !isEngineInject(page[i])) { from = i; break; }
  }
  const items = page.slice(from);
  const wraps = buildTurns(items, false);      // 修复后：注入就地（不开新轮）
  const fresh = wraps[0] ? wraps[0].slice() : [];
  // 落库历史里没有活卡片（未答完的提问/审批不落 history items）——FIXED 里它们在 renderInto 时
  // 已随其消息就地渲染（liveCards）。真实 DOM 里 cull.js 会把旧尾轮的 .msg.live 插到最终答案之前，
  // 这里已等价体现，无需再搬。
  return fresh;
}

/* ================= 一轮真实尾部形态 ================= */
const TURN = [
  { role: 'USER', parts: [{ k: 'text', origin: 'HUMAN', text: '帮我修 bug' }] },
  { role: 'ASSISTANT', parts: [{ k: 'reasoning' }, { k: 'tool', name: 'bash' }] },
  { role: 'USER', toolCallId: 'c1', parts: [{ k: 'text', origin: 'TOOL', text: 'obs1' }] },
  { role: 'USER', parts: [{ k: 'text', origin: 'ENGINE', text: 'doom#1' }] },
  { role: 'ASSISTANT', parts: [{ k: 'tool', name: 'question' }], liveCards: ['要A还是B'] },
  { role: 'USER', toolCallId: 'c2', parts: [{ k: 'text', origin: 'TOOL', text: 'obs2' }] },
  { role: 'USER', parts: [{ k: 'text', origin: 'ENGINE', text: 'doom#2' }] },
  { role: 'ASSISTANT', parts: [{ k: 'tool', name: 'grep' }] },
  { role: 'USER', toolCallId: 'c3', parts: [{ k: 'text', origin: 'TOOL', text: 'obs3' }] },
  { role: 'ASSISTANT', parts: [{ k: 'text', text: '★总结' }] },
];

const live = simulateLive(TURN);
const old = refreshTailOld(TURN);
const fixed = refreshTailFixed(TURN);

const fmt = (a) => a.map((x, i) => '  ' + (i + 1) + '. ' + x).join('\n');
process.stderr.write('=== 基准：SSE 实时（RunDone 之前）===\n' + fmt(live) + '\n');
process.stderr.write('=== OLD refreshTail（修复前）===\n' + fmt(old) + '\n');
process.stderr.write('=== FIXED refreshTail（修复后）===\n' + fmt(fixed) + '\n');

const results = [];
const check = (name, ok, detail) => {
  results.push({ name, ok: !!ok, detail });
  process.stderr.write((ok ? '  ✓ ' : '  ✗ ') + name + (detail ? '  → ' + detail : '') + '\n');
};
const eq = (a, b) => a.length === b.length && a.every((x, i) => x === b[i]);

// 1) 症状定位：OLD 把 doom 提醒/提问卡甩到最终总结之后（复现用户反馈）
const oldSayIdx = old.findIndex((x) => x.startsWith('SAY:★'));
const oldBadAfter = old.some((x, i) => i > oldSayIdx && (x.startsWith('NOTE:') || x.startsWith('LIVE:')));
check('OLD 复现症状：最终总结之后仍有注入/提问卡', oldSayIdx >= 0 && oldBadAfter,
  'SAY@' + oldSayIdx + ' 之后=' + JSON.stringify(old.slice(oldSayIdx + 1)));

// 2) OLD 丢了本轮内容（提问/早期注入不在 turns=1 那一页）→ 与实时不等价
check('OLD 与实时布局不等价（确有回归）', !eq(old, live), '');

// 3) 修复核心：FIXED 与 SSE 实时布局逐块一致
check('FIXED 与实时布局逐块一致（注入就地、卡片在答案前、无遗漏）', eq(fixed, live),
  '\n     FIXED=' + JSON.stringify(fixed) + '\n     live =' + JSON.stringify(live));

// 4) 修复核心：最终总结是 FIXED 画面的最后一段内容
check('FIXED：最终总结排在最末（其后无注入/卡片）', fixed[fixed.length - 1] === 'SAY:★总结',
  '末元素=' + fixed[fixed.length - 1]);

const pass = results.every((r) => r.ok);
process.stderr.write(pass ? '\nPASS\n' : '\nFAIL\n');
process.exit(pass ? 0 : 1);
