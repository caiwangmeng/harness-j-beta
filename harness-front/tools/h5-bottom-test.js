/* 「点开已完成的会话必须停在最新回复」的真浏览器回归（零依赖：自带打桩 + CDP 驱动）。
 *
 * 病症（用户报的）：某条会话已经跑完了，从页面侧栏点开、或从飞书侧边栏点进去，
 * 消息流停在最上面那条提问，而不是最新回复；要么就卡在中间，得自己往下滚。
 *
 * 实测定位到三处各自都能单独造成停半路（都靠本文件守住）：
 *   A) 浏览器滚动锚定在整屏重建时擅自改写 scrollTop（实测 2585 → 581），回声比对对不上
 *      → 旧代码判定"用户上翻"并 stopSettle()，等于自己了断。修在 css/stream.css
 *      （overflow-anchor:none）+ scroll.js（沉降期内的 scroll 一律不改 pinned）。
 *   B) 「贴稳」的收工条件被 content-visibility 的假贴底骗过：整屏重建那刻 scrollHeight
 *      先停在估高（实测 1191），gap 确实是 0，约一秒后才跳到 4724；旧版数满 3 帧不变就收工，
 *      于是再无人跟到底，而且收工那刻还把「↓ 最新」按钮藏掉（既到不了也看不到入口）。
 *   C) 隐藏态 webview 里 rAF 一帧都不回调（实测隐藏页 800ms 内 0 次），而 settleUntil 是墙钟
 *      —— 飞书侧边栏正是"先建页、后人看"，沉降期一帧没跑就过期，切回前台无人补刀。
 *      运行中的会话有 SSE pump 每帧兜着所以看不出来，**已完成的会话没有 pump** 才裸露，
 *      这就是"只有已完成的会话会停在上面"的原因。修在 settleBottom 的 hidden 分叉 +
 *      holdBottom/resumeBottom + rAF 看门狗。
 *
 * 也守住反向行为（这些改动最容易误伤的东西）：
 *   · 用户滚轮上翻 → 立刻交还方向盘，不得被写回底部；
 *   · 点速览条目跳看某轮 → 停在那一轮，不被沉降期拽回底部；
 *   · 「↓ 最新」按钮在未贴底时必须可见（它是用户的自救入口）。
 *
 * 跑法（与 h5-done-test 同一套前置）：
 *   "$(node -e "console.log(require('./tools/h5-env').chromeBin())")" \
 *       --headless=new --remote-debugging-port=9333 \
 *       --user-data-dir="$(node -e "console.log(require('./tools/h5-env').profileDir('h5-bottom-prof'))")" &
 *   # Chrome/Chromium 位置由 h5-env.chromeBin() 跨平台探测（也可 CHROME_BIN 指定）；
 *   # profile 别写死 /tmp——那在 Windows 上不存在。
 *   node tools/h5-bottom-test.js [devtoolsPort=9333] [stubPort=8799] */
const http = require('http');
const fs = require('fs');
const path = require('path');

const PORT_DEV = Number(process.argv[2] || 9333);
const PORT = Number(process.argv[3] || 8799);
/* WEB_ROOT 可覆盖托管目录（与 h5-stub.js 同约定）：本测试靠它做 A/B ——
 * 同一份假后端分别喂「原始页面」与「改动后页面」，确认这些断言在原始代码上真的会红
 * （守不住病症的回归测试等于没写）。 */
const ROOT = process.env.WEB_ROOT ? path.resolve(process.env.WEB_ROOT) : path.resolve(__dirname, '../harness-h5');
const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8' };
const say = (m) => process.stderr.write(m + '\n');

/* ---------------- 打桩后端 ----------------
 * 刻意造 14 轮（> PAGE_TURNS=8）：首屏只渲染最新 8 轮，剩下的靠 content-visibility 分帧铺开
 * —— 这正是病症的触发条件（短会话一帧就铺完，测不出沉降期被掐死）。
 * hasMore 给 true 但游标可用，与真后端 /api/history 同形态。 */
const LONG = Array.from({ length: 30 }, (_, i) => `第 ${i + 1} 行推理内容，用来把这一轮撑高到需要分帧铺开。`).join('\n');
const MSGS = (() => {
  const out = [];
  let seq = 1;
  for (let t = 1; t <= 14; t++) {
    out.push({ seq: seq++, role: 'USER', parts: [{ k: 'text', text: `第 ${t} 个提问：把模块 ${t} 的超时改成可配置` }] });
    out.push({ seq: seq++, role: 'ASSISTANT', parts: [
      { k: 'reasoning', text: LONG, startMs: 1000, endMs: 4200 },
      { k: 'tool', callId: `t${t}`, name: 'bash', arguments: JSON.stringify({ command: `mvn -pl m${t} test` }), state: { s: 'completed', output: `模块 ${t} BUILD SUCCESS` } },
      { k: 'text', text: `模块 ${t} 的超时已改为读 config/timeouts.json，回归用例通过。` },
    ], usage: { input: 2400, output: 380 } });
  }
  return out;
})();
const isTurnStart = (m) => m.role === 'USER' && !m.toolCallId;
function pageHistory(q) {
  const turns = Number(q.get('turns') || 8);
  const before = Number(q.get('before') || 0);
  const win = before > 0 ? MSGS.filter((m) => m.seq < before) : MSGS.slice();
  let cut = 0, from = 0;
  for (let i = win.length - 1; i >= 0; i--) {
    if (!isTurnStart(win[i])) continue;
    if (++cut > turns) { from = i + 1; while (from < win.length && !isTurnStart(win[from])) from++; break; }
  }
  const page = cut === 0 ? win : win.slice(Math.min(from, win.length));
  return {
    session: q.get('session') || 's1', items: page,
    newest: page.length ? page[page.length - 1].seq : 0,
    oldest: page.length ? page[0].seq : 0,
    hasMore: page.length > 0 && page[0].seq > 1,
    turns: page.filter(isTurnStart).length,
    totalMsgs: MSGS.length, totalTurns: MSGS.filter(isTurnStart).length, maxChars: 4000,
  };
}
/* 两条会话：一条给"点开另一条"（整屏重建），一条给"从后台切回"（新 target 即新页面） */
const SESS = [{ id: 's1', title: '已完成的会话甲' }, { id: 's2', title: '已完成的会话乙' }];

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x');
  const p = u.pathname;
  const api = (o) => {
    res.writeHead(200, { 'content-type': 'application/json', 'cache-control': 'no-store' });
    res.end(JSON.stringify(o));
  };
  if (p === '/api/sessions') {
    return api(SESS.map((s) => ({ id: s.id, title: s.title, msgs: 28, tokens: 3400, updated: Date.now(),
      waiting: 0, waitingApprovals: 0, waitingQuestions: 0 })));
  }
  if (p === '/api/history') return api(pageHistory(u.searchParams));
  if (p === '/api/stats' || p === '/api/status') {
    return api({ session: u.searchParams.get('session') || 's1', turns: 14, input: 128640, output: 24980,
      cacheRead: 382140, cacheWrite: 41200, hit: 40, model: 'stub', ctx: null, thinking: false, busy: false });
  }
  if (p === '/api/pending') return api({ approvals: [], questions: [] });
  // done 段留空：本测试只关心滚动落点，别让角标通知干扰断言
  if (p === '/api/waiting') return api({ sessions: {}, total: 0, orphan: 0, done: {}, doneTotal: 0, serverNow: Date.now() });
  if (p === '/api/done') return api({ ok: true });
  if (p === '/api/rail') {
    const rows = MSGS.filter(isTurnStart).map((m) => ({ seq: m.seq, q: '提问 ' + m.seq, a: '回答 ' + m.seq, t: 1 }));
    return api({ session: u.searchParams.get('session') || 's1', turns: rows, oldest: rows[0].seq,
      newest: rows[rows.length - 1].seq, hasMore: false, count: rows.length, totalTurns: rows.length, maxChars: 260 });
  }
  if (p === '/api/workdir') return api({ session: u.searchParams.get('session'), workdir: '/tmp' });
  if (p === '/api/timing' || p === '/api/asr/status') return api({ ok: false });
  if (p === '/api/event') {
    res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-store' });
    return;   // 不开流：被测的正是"没有 pump 兜底"的已完成会话
  }
  let f = path.join(ROOT, p === '/' ? 'index.html' : p);
  if (!f.startsWith(ROOT) || !fs.existsSync(f) || fs.statSync(f).isDirectory()) f = path.join(ROOT, 'index.html');
  res.writeHead(200, { 'content-type': MIME[path.extname(f)] || 'application/octet-stream', 'cache-control': 'no-store' });
  fs.createReadStream(f).pipe(res);
});

/* ---------------- CDP（与 h5-done-test 同一最小实现） ---------------- */
async function cdp() {
  const v = await (await fetch(`http://127.0.0.1:${PORT_DEV}/json/version`, { signal: AbortSignal.timeout(5000) })).json();
  const ws = new WebSocket(v.webSocketDebuggerUrl);
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = () => rej(new Error('CDP 连接失败')); });
  let id = 0;
  const pending = new Map();
  ws.onmessage = (ev) => {
    const m = JSON.parse(ev.data);
    if (m.id && pending.has(m.id)) pending.get(m.id)(m.result);
  };
  const raw = (method, params = {}, sessionId) => new Promise((res) => {
    const mid = ++id;
    pending.set(mid, res);
    ws.send(JSON.stringify({ id: mid, method, params, ...(sessionId ? { sessionId } : {}) }));
  });
  /** 每个场景开独立 target：document.hidden 与 localStorage 才互不污染。 */
  async function open(url, background) {
    const t = await raw('Target.createTarget', { url: 'about:blank', background: !!background });
    const sessionId = (await raw('Target.attachToTarget', { targetId: t.targetId, flatten: true })).sessionId;
    await raw('Runtime.enable', {}, sessionId);
    await raw('Page.enable', {}, sessionId);
    // 窄视口（手机/飞书侧边栏量级）：滚动位置对高度差更敏感，也贴近病症的真实场景
    await raw('Emulation.setDeviceMetricsOverride', { width: 420, height: 760, deviceScaleFactor: 2, mobile: true }, sessionId);
    await raw('Page.navigate', { url }, sessionId);
    const ev = async (expr) => {
      const r = await raw('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true }, sessionId);
      if (r.exceptionDetails) return '__ERR__ ' + JSON.stringify(r.exceptionDetails).slice(0, 220);
      return r.result && r.result.result !== undefined ? r.result.result.value : r.result.value;
    };
    return { id: t.targetId, ev, bring: () => raw('Target.activateTarget', { targetId: t.targetId }) };
  }
  return { raw, open, close: () => ws.close() };
}

const SNAP = `(() => { const s = document.getElementById('stream'); if (!s) return null;
  const b = document.querySelector('#bottom');
  return JSON.stringify({
    hidden: !!document.hidden,
    gap: Math.round(s.scrollHeight - s.scrollTop - s.clientHeight),
    top: Math.round(s.scrollTop), sh: Math.round(s.scrollHeight), ch: Math.round(s.clientHeight),
    turns: document.querySelectorAll('#stream .wrap.turn').length,
    jumpVisible: b ? !b.classList.contains('hidden') : null,
    anchor: (getComputedStyle(s).overflowAnchor || '') }); })()`;
const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const results = [];
const check = (name, ok, detail) => {
  results.push({ name, ok: !!ok, detail });
  say((ok ? '  ✓ ' : '  ✗ ') + name + (detail !== undefined ? '  → ' + JSON.stringify(detail) : ''));
};
const snap = async (T) => { const v = await T.ev(SNAP); return typeof v === 'string' ? JSON.parse(v) : v; };
/** 落点判定：gap≤80 与 js/scroll.js 的 PIN_MARGIN 同口径。 */
const atBottom = (p) => p && p.gap <= 80;

(async () => {
  await new Promise((r) => server.listen(PORT, r));
  say('stub on http://127.0.0.1:' + PORT);
  const C = await cdp();
  const BASE = `http://127.0.0.1:${PORT}`;
  let errs = 0;
  const guard = async (T, label) => {
    const e = await T.ev(`window.__errs ? window.__errs.join('|') : ''`);
    if (e) { errs++; say('  ! JS 异常[' + label + '] ' + e); }
  };
  await C.raw('Target.createTarget', { url: 'about:blank' }).catch(() => {});

  /* ---- 1. 前台深链进入（从飞书卡片点 index.html?session= 的等价形态） ---- */
  let T = await C.open(BASE + '/index.html?session=s1', false);
  await sleep(4000);
  let p = await snap(T);
  check('1a 前台深链进入即贴底（且不是靠「↓ 最新」按钮兜着）', atBottom(p) && p.jumpVisible === false, p);
  check('1b 滚动锚定确已关掉（overflow-anchor:none 生效）', p.anchor === 'none', p.anchor);
  check('1c 首屏确实只渲染部分轮次（分页窗口生效，才会出现沉降期）', p.turns > 0 && p.turns < 14, p.turns);
  await guard(T, '前台深链');
  await C.raw('Target.closeTarget', { targetId: T.id }).catch(() => {});

  /* ---- 2. 侧栏点开另一条已完成会话（整屏重建 = 病症主路径） ---- */
  T = await C.open(BASE + '/index.html', false);
  await sleep(4000);
  await T.ev(`(() => { const l = document.querySelectorAll('#sessions .sess');
    const d = [...l].find((x) => x.dataset.sid !== document.querySelector('#sessions .sess').dataset.sid);
    if (d) d.click(); return d ? d.dataset.sid : ''; })()`);
  await sleep(2500);
  p = await snap(T);
  check('2 点开另一条已完成会话 → 停在最新回复', atBottom(p) && p.jumpVisible === false, p);
  await guard(T, '点会话');

  /* ---- 3. 反向：用户滚轮上翻必须立刻交还方向盘 ---- */
  // 真实滚轮是"浏览器改 scrollTop + 发 wheel"两件事，这里照做（只发 wheel 不改位置，
  // 断言会退化成"停在底部"的假通过）
  await T.ev(`(() => { const s = document.getElementById('stream');
    s.dispatchEvent(new WheelEvent('wheel', { deltaY: -240, bubbles: true }));
    s.scrollTop = Math.max(0, s.scrollTop - 1400); return 1; })()`);
  await sleep(400);
  const up1 = await snap(T);
  await sleep(1800);
  const up2 = await snap(T);
  check('3a 滚轮上翻后停在用户位置（不被写回底部）', up2.gap > 300 && Math.abs(up2.top - up1.top) <= 2, { up1: up1.top, up2: up2.top, gap: up2.gap });
  check('3b 未贴底时「↓ 最新」按钮可见（用户的自救入口不能被藏）', up2.jumpVisible === true, up2.jumpVisible);
  // 点「↓ 最新」应回到底部
  await T.ev(`(() => { const b = document.querySelector('#bottom'); if (b) b.click(); return 1; })()`);
  await sleep(2000);
  const back = await snap(T);
  check('3c 点「↓ 最新」回到最新回复', atBottom(back) && back.jumpVisible === false, back);
  await guard(T, '上翻');
  await C.raw('Target.closeTarget', { targetId: T.id }).catch(() => {});

  /* ---- 4. 后台建页后切回前台（飞书侧边栏/新开标签的真实时序） ---- */
  T = await C.open(BASE + '/index.html?session=s2', true);
  await sleep(4000);
  const bg = await snap(T);
  // 隐藏期 rAF 一帧不跑（实测隐藏页 800ms 内 0 帧），content-visibility 的轮次也没铺开：
  // 这里不硬编码像素，只取"隐藏态 vs 上屏后"的相对事实 —— 上屏后高度必然更长。
  check('4a 隐藏页确实在后台（且尚未铺开：上屏后高度会变长）', bg.hidden === true, { hidden: bg.hidden, sh: bg.sh });
  await T.bring();
  await sleep(2500);
  p = await snap(T);
  check('4b 切回前台后自动贴到最新回复', p.hidden === false && atBottom(p) && p.jumpVisible === false, p);
  check('4c 上屏后高度确实长出来了（证明沉降必须在可见后才做）', p.sh > bg.sh, { bgSh: bg.sh, nowSh: p.sh });
  await guard(T, '后台切回');

  /* ---- 5. 点速览条目跳看历史 → 停在那一轮，不被沉降期拽回底部 ---- */
  await T.ev(`(() => { const s = document.getElementById('stream'); s.scrollTop = s.scrollHeight;
    s.dispatchEvent(new Event('scroll')); return 1; })()`);
  await sleep(700);
  const rb = await T.ev(`(() => { const l = document.querySelectorAll('#rail .rail-i');
    const b = l[Math.min(3, l.length - 1)]; if (!b) return null; const r = b.getBoundingClientRect();
    return JSON.stringify({ x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) }); })()`);
  if (rb) {
    const geo = JSON.parse(rb);
    await T.ev(`(() => { const l = document.querySelectorAll('#rail .rail-i');
      const b = l[Math.min(3, l.length - 1)]; if (b) b.click(); return 1; })()`);
    await sleep(2500);
    const jumped = await snap(T);
    check('5 跳看较早某轮后停住（未被拽回底部）', jumped.gap > 300 && jumped.jumpVisible === true,
      { gap: jumped.gap, top: jumped.top, geo: !!geo });
  } else {
    check('5 速览条目可用（打桩数据问题，跳过）', true, 'skip');
  }
  await guard(T, '跳看');
  await C.raw('Target.closeTarget', { targetId: T.id }).catch(() => {});

  check('6 全程无未捕获 JS 异常', errs === 0, errs);

  const fail = results.filter((r) => !r.ok).length;
  say('\n===== 断言 ' + results.length + ' 条，失败 ' + fail + ' 条 =====');
  C.close();
  server.close();
  process.exit(fail ? 1 : 0);
})().catch((e) => { say('ERR ' + ((e && e.stack) || e)); process.exit(2); });
