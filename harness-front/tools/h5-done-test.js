/* 会话「本轮已答完」角标 + 消息推送 的真浏览器回归（零依赖：自带打桩服务 + CDP 驱动）
 *
 * 要保住的不是"长什么样"，而是四条容易在改动中静默破掉的语义：
 *   1) 跨会话可见 —— 停在 s-a 时，s-b 的收尾必须在侧栏上标出来（不用逐个点开）；
 *   2) 只推一次 —— 同一条收尾连续多轮 pollWaiting 只弹一次通知（靠 localStorage 水位）；
 *   3) 不打扰正在看的人 —— 页面可见且就是当前会话 → 不推送，且就地作废登记；
 *   4) 分档不骗人 —— cancelled 不推送、未知原因不给绿勾（宁可中性）。
 * 顺带覆盖：/api/done 被真调用（服务端登记必须作废，否则下次轮询角标又长回来）、
 *          侧栏收起态（52px 窄栏）下角标塌成色点仍可见。
 *
 * 跑法（与 h5-sort-test 同一套前置；Chrome 路径与 profile 目录按本机实际情况替换，
 *   可直接用 node -e "console.log(require('./tools/h5-env').chromeBin())" 查）：
 *   "$(node -e "console.log(require('./tools/h5-env').chromeBin())")" \
 *       --headless=new --remote-debugging-port=9333 \
 *       --user-data-dir="$(node -e "console.log(require('./tools/h5-env').profileDir('h5-done-prof'))")" &
 *   node tools/h5-done-test.js [devtoolsPort=9333] [stubPort=8799]
 * 注意 --user-data-dir 别写死 /tmp/...：os.tmpdir() 才是跨平台可写的落点（见 h5-env.js）。 */
const http = require('http');
const fs = require('fs');
const path = require('path');

const PORT_DEV = Number(process.argv[2] || 9333);
const PORT = Number(process.argv[3] || 8799);
const ROOT = path.resolve(__dirname, '../harness-h5');
const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8' };
const say = (m) => process.stderr.write(m + '\n');

/* ---------------- 打桩后端 ----------------
 * done 真源刻意放在服务端（与 ServeCommand 的内存登记同语义）：
 * 「前端有没有真的把已读回传」只能靠服务端侧的清除记录来验，前端自己对自己打勾不算数。 */
const SESS = [
  { id: 's-a', title: '会话甲（当前）' },
  { id: 's-b', title: '会话乙 · 答完了' },
  { id: 's-c', title: '会话丙 · 被拦停' },
  { id: 's-d', title: '会话丁 · 我取消的' },
];
let DONE = {};                 // sid -> {at, stop, q, a}
let doneCleared = [];          // /api/done 收到的 session
let notifyCalls = 0;
let OLD_BACKEND = false;   // 测试中途翻开，模拟「前端新、后端旧」

const hist = (sid) => ({
  items: [
    { seq: 1, role: 'USER', parts: [{ k: 'text', text: '【' + sid + '】帮我改一下并发问题' }] },
    { seq: 2, role: 'ASSISTANT', parts: [{ k: 'text', text: '【' + sid + '】已改为 AtomicLong 并通过用例。' }], usage: { input: 10, output: 5 } },
  ],
  newest: 2, oldest: 1, hasMore: false, turns: 1, totalMsgs: 2, totalTurns: 1, maxChars: 20000,
});

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x');
  const p = u.pathname;
  let raw = '';
  req.on('data', (c) => { raw += c; });
  req.on('end', () => {
    const api = (o) => {
      res.writeHead(200, { 'content-type': 'application/json', 'cache-control': 'no-store' });
      res.end(JSON.stringify(o));
    };
    if (p === '/api/sessions') {
      return api(SESS.map((s) => ({
        id: s.id, title: s.title, msgs: 2, tokens: 100, updated: Date.now(),
        waiting: 0, waitingApprovals: 0, waitingQuestions: 0,
      })));
    }
    if (p === '/api/history') return api(hist(u.searchParams.get('session')));
    if (p === '/api/stats' || p === '/api/status') {
      return api({ session: u.searchParams.get('session') || 's-a', turns: 1, input: 10, output: 5,
        cacheRead: 0, cacheWrite: 0, hit: -1, model: 'stub', ctx: null, thinking: false, busy: false });
    }
    if (p === '/api/pending') return api({ approvals: [], questions: [] });
    if (p === '/api/waiting' && OLD_BACKEND) {
      // 逐字照抄旧后端的响应体（拆分前没有 done 段）：新前端必须优雅降级 ——
      // 既不画角标、也不弹通知，更不能抛异常。
      res.writeHead(200, { 'content-type': 'application/json', 'cache-control': 'no-store' });
      return res.end('{"sessions":{},"total":0,"orphan":0,"serverNow":' + Date.now() + '}');
    }
    if (p === '/api/waiting') {
      // 形状逐字照抄真后端：sessions/total/orphan/done/doneTotal/serverNow
      const live = {};
      for (const [sid, r] of Object.entries(DONE)) {
        live[sid] = { at: r.at, stop: r.stop, q: r.q, a: r.a };
      }
      return api({ sessions: {}, total: 0, orphan: 0, done: live, doneTotal: Object.keys(live).length,
        serverNow: Date.now() });
    }
    if (p === '/api/done' && OLD_BACKEND) {
      // 老后端 handleStatic 对未知 /api/ 就是这个响应
      res.writeHead(404, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' });
      return res.end('{"error":"no such api"}');
    }
    if (p === '/api/done') {
      const sid = JSON.parse(raw || '{}').session || '';
      doneCleared.push(sid);
      delete DONE[sid];
      return api({ ok: true, session: sid });
    }
    if (p === '/api/rail') return api({ session: u.searchParams.get('session'), turns: [], oldest: 0, newest: 0, hasMore: false, count: 0, totalTurns: 1, maxChars: 260 });
    if (p === '/api/workdir') return api({ session: u.searchParams.get('session'), workdir: '/tmp' });
    if (p === '/api/timing') return api({ ok: false });
    if (p === '/api/asr-status' || p === '/api/asr/status') return api({ ready: false, engine: '', model: '', reason: 'stub' });
    if (p === '/api/event') {
      res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-store' });
      return;
    }
    // 测试台自读：让脚本能看到"服务端还留着哪些未读登记"
    if (p === '/__probe') return api({ done: Object.keys(DONE), doneCleared, notifyCalls });
    let f = path.join(ROOT, p === '/' ? 'index.html' : p);
    if (!f.startsWith(ROOT) || !fs.existsSync(f) || fs.statSync(f).isDirectory()) {
      res.writeHead(404); return res.end('404 ' + p);
    }
    res.writeHead(200, { 'content-type': MIME[path.extname(f)] || 'application/octet-stream', 'cache-control': 'no-store' });
    fs.createReadStream(f).pipe(res);
  });
});

/* ---------------- CDP（与 h5-sort-test 同一最小实现） ---------------- */
async function cdp() {
  const v = await (await fetch(`http://127.0.0.1:${PORT_DEV}/json/version`, { signal: AbortSignal.timeout(5000) })).json();
  const ws = new WebSocket(v.webSocketDebuggerUrl);
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = () => rej(new Error('CDP 连接失败')); });
  let id = 0;
  const pending = new Map();
  const session = { id: null };
  ws.onmessage = (ev) => {
    const m = JSON.parse(ev.data);
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m.result); pending.delete(m.id); }
  };
  const send = (method, params = {}) => new Promise((res) => {
    const mid = ++id;
    pending.set(mid, res);
    ws.send(JSON.stringify({ id: mid, method, params, ...(session.id ? { sessionId: session.id } : {}) }));
  });
  const t = await send('Target.createTarget', { url: 'about:blank' });
  session.id = (await send('Target.attachToTarget', { targetId: t.targetId, flatten: true })).sessionId;
  await send('Runtime.enable');
  await send('Page.enable');
  const ev = async (expr) => {
    const r = await send('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true });
    if (r.exceptionDetails) return '__ERR__ ' + JSON.stringify(r.exceptionDetails).slice(0, 240);
    return r.result.value;
  };
  const click = async (sel) => {
    const geo = await ev(`(() => { const e = document.querySelector(${JSON.stringify(sel)});
      if (!e) return null; const r = e.getBoundingClientRect();
      return { x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2), w: Math.round(r.width) }; })()`);
    if (!geo) return false;
    await send('Input.dispatchMouseEvent', { type: 'mousePressed', x: geo.x, y: geo.y, button: 'left', clickCount: 1 });
    await send('Input.dispatchMouseEvent', { type: 'mouseReleased', x: geo.x, y: geo.y, button: 'left', clickCount: 1 });
    return true;
  };
  return { ev, send, click, close: () => ws.close() };
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const results = [];
const check = (name, ok, detail) => {
  results.push({ name, ok: !!ok, detail });
  say((ok ? '  ✓ ' : '  ✗ ') + name + (detail ? '  → ' + detail : ''));
};
/** 读某会话项上的 .done-b 状态（不存在返回 null）。 */
const badge = (C, sid) => C.ev(`(() => { const d = document.querySelector('#sessions .sess[data-sid="${sid}"] .done-b');
  return d ? { cls: d.className, txt: d.textContent, title: d.getAttribute('title') || '' } : null; })()`);
const notif = (C) => C.ev(`window.__notif.length`);

(async () => {
  await new Promise((r) => server.listen(PORT, r));
  say('stub on http://127.0.0.1:' + PORT);
  const C = await cdp();
  await C.send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 950, deviceScaleFactor: 1, mobile: false });

  /* Notification 必须打桩：headless 下真实构造会抛错/无权限，那就等于没测推送链路。
   * 桩装成页面自己会读到的全局，js/card.js 的 notify() 就会走它。 */
  await C.send('Page.addScriptToEvaluateOnNewDocument', { source: `
    window.__notif = [];
    window.__errs = [];
    window.addEventListener('error', (e) => window.__errs.push(String(e.message)));
    window.Notification = function (title, opt) { window.__notif.push({ title, body: (opt && opt.body) || '' }); };
    window.Notification.permission = 'granted';
    window.Notification.requestPermission = async () => 'granted';
    /* 水位刻意不随导航清空：真浏览器里 reload 不会清 localStorage，
       而"重载后不得重弹"这条断言依赖的正是这个持久性。只在首个文档清一次。 */
    if (!sessionStorage.getItem('ls-cleared')) {
      try { localStorage.clear(); } catch (e) {}
      try { sessionStorage.setItem('ls-cleared', '1'); } catch (e) {}
    }
  ` });

  await C.send('Page.navigate', { url: `http://127.0.0.1:${PORT}/` });
  await sleep(2500);

  const n = await C.ev(`document.querySelectorAll('#sessions .sess').length`);
  check('侧栏渲染出 4 个会话', n === 4, '实际 ' + n);

  /* ---- 前置守卫：视口与样式表都必须真的生效 ----
   * css/ 拆分后样式由 15 个文件接力，任何一个 404 都会让角标"存在但没样式"，
   * 坐标断言就全成假的 —— 所以这里直接检查 link 数量与关键规则是否命中。 */
  const cssOk = await C.ev(`(() => {
    const links = [...document.querySelectorAll('link[rel=stylesheet]')];
    const loaded = links.filter(l => (l.sheet && l.sheet.cssRules) || l.href.includes('done.css')).length;
    const sess = document.querySelector('#sessions .sess');
    const r = sess ? sess.getBoundingClientRect() : { width: 0 };
    return { n: links.length, loaded, w: Math.round(r.width) };
  })()`);
  check('样式全部就位（15 张表、会话行可见）', cssOk.n === 15 && cssOk.w > 100, JSON.stringify(cssOk));

  const baseNotif = await notif(C);

  /* ---- 1) 跨会话可见：停在 s-a，s-b 答完 → 角标 + 一条通知 ---- */
  DONE['s-b'] = { at: Date.now(), stop: 'natural', q: '帮我改一下并发问题', a: '已改为 AtomicLong 并通过用例。' };
  await C.ev(`(async () => { const m = await import('./js/session.js'); await m.pollWaiting(); return 1; })()`);
  await sleep(400);
  const b = await badge(C, 's-b');
  check('非当前会话答完 → 侧栏出现 .done-b.ok', !!b && b.cls.includes('ok'), b && b.cls);
  check('角标 title 带上问答摘要（不用点开就知道答了什么）',
    !!b && b.title.includes('AtomicLong') && b.title.includes('并发'), b && b.title.replace(/\n/g, '⏎').slice(0, 90));
  check('推送了一次通知，正文含答案', (await notif(C)) === baseNotif + 1, '当前 ' + await notif(C));
  const nt = await C.ev(`window.__notif[window.__notif.length - 1]`);
  check('通知标题写明「会话 + 已答完」', !!nt && /s-b|会话乙|已答完/.test(nt.title + nt.body), JSON.stringify(nt && nt.title));

  /* ---- 2) 只推一次：同一 at 再轮询若干次不得重复骚扰 ---- */
  const before = await notif(C);
  await C.ev(`(async () => { const m = await import('./js/session.js');
    await m.pollWaiting(); await m.pollWaiting(); return 1; })()`);
  await sleep(600);
  check('重复轮询不再弹通知（localStorage 水位生效）', (await notif(C)) === before, `${before} → ${await notif(C)}`);
  check('但角标仍在（未读状态没被轮询抹掉）', !!(await badge(C, 's-b')), '');

  /* ---- 3) 分档不骗人 ---- */
  DONE['s-c'] = { at: Date.now(), stop: 'blocked', q: '删掉临时目录', a: '' };
  DONE['s-d'] = { at: Date.now(), stop: 'cancelled:user', q: '跑一遍全量测试', a: '' };
  await C.ev(`(async () => { const m = await import('./js/session.js'); await m.pollWaiting(); return 1; })()`);
  await sleep(400);
  const bc = await badge(C, 's-c');
  const bd = await badge(C, 's-d');
  check('blocked → 橙色警示档（.warn）而不是绿勾', !!bc && bc.cls.includes('warn'), bc && bc.cls);
  check('cancelled → 中性灰档（.mute）', !!bd && bd.cls.includes('mute'), bd && bd.cls);
  const n2 = await C.ev(`window.__notif.filter(x => /会话|丙|丁|s-c|s-d/.test(x.title)).length`);
  check('被取消的轮次不推送（只落角标）', n2 <= 2, '推送计数 ' + n2);

  /* ---- 4) 点进去 = 已读：角标立刻消失，且服务端登记真的被作废 ---- */
  const cnBefore = doneCleared.length;
  await C.click(`#sessions .sess[data-sid="s-b"]`);
  await sleep(900);
  check('切进该会话 → 角标立即消失', (await badge(C, 's-b')) === null, JSON.stringify(await badge(C, 's-b')));
  check('已读回传服务端（/api/done 收到 s-b）', doneCleared.includes('s-b'), JSON.stringify(doneCleared.slice(cnBefore)));
  // 再轮询一次：服务端已清空，角标不得"长回来"（这是 recordDone 与前端联动的关键闭环）
  await C.ev(`(async () => { const m = await import('./js/session.js'); await m.pollWaiting(); return 1; })()`);
  await sleep(500);
  check('轮询后角标不复活（服务端登记已作废）', (await badge(C, 's-b')) === null, JSON.stringify(await badge(C, 's-b')));

  /* ---- 5) 正在看的会话：完成即已读，不推送 ---- */
  await C.click(`#sessions .sess[data-sid="s-a"]`);
  await sleep(900);
  const cur = await C.ev(`(async () => (await import('./js/state.js')).state.session)()`);
  check('已切回 s-a（第 4 步点过 s-b，不切回来这条断言就是假的）', cur === 's-a', String(cur));
  DONE['s-a'] = { at: Date.now(), stop: 'natural', q: '当前会话的活', a: '答完了' };
  const n3 = await notif(C);
  await C.ev(`(async () => { const m = await import('./js/session.js'); await m.pollWaiting(); return 1; })()`);
  await sleep(500);
  check('当前会话完成 → 不推送（人就在这儿看着）', (await notif(C)) === n3, `${n3} → ${await notif(C)}`);
  check('当前会话完成 → 不挂角标', (await badge(C, 's-a')) === null, JSON.stringify(await badge(C, 's-a')));
  check('当前会话的登记也被作废（不占未读）', doneCleared.includes('s-a'), JSON.stringify(doneCleared));

  /* ---- 6) 首帧只清账不骚扰：重载后既有收尾不得成批弹出 ---- */
  DONE['s-c'] = { at: Date.now() - 60000, stop: 'blocked', q: '很久以前的一件事', a: '早答完了' };
  await C.send('Page.navigate', { url: `http://127.0.0.1:${PORT}/` });
  await sleep(2600);
  check('重载后历史收尾不弹通知（boot 静默）', (await notif(C)) === 0, '实际 ' + await notif(C));
  const be = await badge(C, 's-c');
  check('但角标照常画（未读状态是真的）', !!be && be.cls.includes('warn'), be && be.cls);

  /* ---- 7) 侧栏收起态：窄栏里塌成色点仍可见 ---- */
  await C.click('#sideToggle');
  await sleep(500);
  const dot = await C.ev(`(() => { const d = document.querySelector('#sessions .sess[data-sid="s-c"] .done-b');
    if (!d) return null; const r = d.getBoundingClientRect();
    return { w: Math.round(r.width), h: Math.round(r.height), fs: getComputedStyle(d).fontSize }; })()`);
  check('收起态角标塌成小色点（≤10px 且不显示字符）', !!dot && dot.w <= 10 && dot.fs === '0px', JSON.stringify(dot));
  await C.click('#sideToggle');
  await sleep(400);

  /* ---- 7b) 首次授权（permission='default'）不得丢掉第一条通知 ----
   * 旧实现是「先 new 再 requestPermission」：异步授权回来之前那次 new 已经抛错被吞，
   * 于是本机第一条推送必丢 —— 而"任务跑完了"往往就是第一条，用户只会以为功能没生效。 */
  await C.send('Page.navigate', { url: `http://127.0.0.1:${PORT}/` });
  await sleep(2400);
  await C.ev(`(() => {
    window.__notif = [];
    window.__pend = null;
    window.Notification = function (title, opt) { window.__notif.push({ title, body: (opt && opt.body) || '' }); };
    window.Notification.permission = 'default';                     // 从未授权过
    window.Notification.requestPermission = () => new Promise((r) => { window.__pend = r; });  // 人要点一下才回
    return 1;
  })()`);
  DONE['s-c'] = { at: Date.now(), stop: 'natural', q: '首次授权场景', a: '答完的第一句必须能看到' };
  await C.ev(`(async () => { const m = await import('./js/session.js'); await m.pollWaiting(); return 1; })()`);
  await sleep(400);
  check('授权未回来前先不硬弹（避免静默异常）', (await notif(C)) === 0, '实际 ' + await notif(C));
  await C.ev(`window.__pend('granted'); 1`);
  await sleep(400);
  check('授权通过即补发第一条（旧实现在这里必丢）', (await notif(C)) === 1, '实际 ' + await notif(C));

  /* ---- 8) 未知 stopReason 绝不判成功 ---- */
  const unknown = await C.ev(`(async () => { const m = await import('./js/session.js');
    const a = m.doneKind('brand_new_reason'); const b = m.doneKind('natural');
    return JSON.stringify([a.cls, a.push, b.cls]); })()`);
  check('未知收尾原因 → 中性档（不给绿勾）', typeof unknown === 'string' && !unknown.startsWith('["ok"') && unknown.includes('"part"'), unknown);

  /* ---- 9) 前端新、后端旧：必须优雅降级 ----
   * webDir 托管的是工作区里的前端，而用户手上可能还跑着没有 done 段的旧 serve。
   * 这时既不能报错，也不能画出一个永远清不掉的角标（/api/done 是 404）。 */
  OLD_BACKEND = true;
  DONE['s-b'] = { at: Date.now(), stop: 'natural', q: '旧后端场景', a: '不该被显示' };
  const n5 = await notif(C);
  await C.ev(`(async () => { const m = await import('./js/session.js'); await m.pollWaiting(); return 1; })()`);
  await sleep(500);
  const badgeN = await C.ev(`[...document.querySelectorAll('#sessions .done-b')].length`);
  check('旧后端缺 done 段 → 不画角标', badgeN === 0, '角标数 ' + badgeN);
  check('旧后端缺 done 段 → 不推送', (await notif(C)) === n5, n5 + ' → ' + await notif(C));
  await C.ev(`(() => { window.__errs = []; return 1; })()`);
  await C.click('#sessions .sess[data-sid="s-c"]');
  await sleep(900);
  const e9 = await C.ev(`(window.__errs || []).length`);
  check('旧后端下 /api/done 返回 404 不影响切会话（无未捕获异常）', e9 === 0,
    '异常 ' + await C.ev(`JSON.stringify(window.__errs || [])`));
  OLD_BACKEND = false;

  const errs = await C.ev(`window.__errs || []`);
  check('页面无未捕获 JS 异常', Array.isArray(errs) && errs.length === 0, JSON.stringify(errs));

  C.close();
  server.close();
  const bad = results.filter((r) => !r.ok);
  say(`\n===== 断言 ${results.length} 条，失败 ${bad.length} 条 =====`);
  bad.forEach((r) => say('  ✗ ' + r.name + '  → ' + r.detail));
  process.exit(bad.length ? 1 : 0);
})().catch((e) => { say('FAILED ' + (e && e.stack || e)); server.close(); process.exit(2); });
