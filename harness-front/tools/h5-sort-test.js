/* 会话「点击切换 + 拖拽排序」真浏览器回归（零依赖：自带打桩服务 + CDP 驱动）
 *
 * 为什么专门起一个服务而不用 h5-stub.js：
 *  · 侧栏只有一个会话 → 根本测不出"点了别的会话能不能切过去"（正是这次 P0 的现场）；
 *  · /api/sort 与"顺序持久化"要有服务端真值可查，否则前端排完就只是一次 DOM 抖动。
 *
 * 覆盖断言（按 2026-12-19 的实测故障写死，回归时逐条对）：
 *   1) 单击第 2 / 第 3 个会话能真切过去（crumb 变了）—— setPointerCapture 把 click 目标
 *      改写成容器导致全部点击落空，就是被这一条抓住的；
 *   2) 拖动一行改变顺序，并且 /api/sort 收到整表新序；
 *   3) 拖完不会被"顺手点开"那个会话（浏览器补发的 click 必须被吃掉）；
 *   4) 拖拽期间 SSE/轮询触发的 loadSessions 不得把列表重建（拖到一半不能飞）。
 *
 * 跑法（需 Chrome for Testing 或 Chrome，用临时 profile 起远程调试口）：
 *   "$(node -e "console.log(require('./tools/h5-env').chromeBin())")" \
 *       --headless=new --remote-debugging-port=9333 \
 *       --user-data-dir="$(node -e "console.log(require('./tools/h5-env').profileDir('h5-prof'))")" &
 *   # Chrome 位置交给 h5-env.chromeBin()（mac/Linux/Windows + CHROME_BIN 覆盖），
 *   # 不再写死 /Applications/...；profile 落点同理不用 /tmp。
 *   node tools/h5-sort-test.js [devtoolsPort=9333] [stubPort=8797] */
const http = require('http');
const fs = require('fs');
const path = require('path');

const PORT_DEV = Number(process.argv[2] || 9333);
const PORT = Number(process.argv[3] || 8797);
const ROOT = path.resolve(__dirname, '../harness-h5');
const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8' };
const say = (m) => process.stderr.write(m + '\n');

/* ---------------- 打桩后端：3 个会话 + 可写的顺序表 ---------------- */
// 顺序真源刻意放在服务端（与 harness-j 的 session.ord 同语义），
// 这样"前端提交了对不对"能被独立验证，而不是前端自己对自己打勾。
let ORDER = ['s-a', 's-b', 's-c'];
const META = {
  's-a': { title: '会话甲 · 复制自测' },
  's-b': { title: '会话乙 · 拖我' },
  's-c': { title: '会话丙 · 点我' },
};
let sortCalls = [];
let historyReqs = [];

function msgFor(sid) {
  // 每个会话一句不同的提问：断言"切过去了"就靠气泡文本对得上
  return {
    items: [
      { seq: 1, role: 'USER', createdAt: Date.now(),
        // 故意超 SUM.user(60 行)：页面只渲染前 60 行，复制必须拿到整 80 行原文
        parts: [{ k: 'text', text: '【' + sid + '】这条提问要能被复制\n'
          + Array.from({ length: 80 }, (_, i) => '第' + (i + 1) + '行内容').join('\n') }] },
      // 一轮里三段 assistant 输出：中间那段是过程叙述（夹着工具调用），
      // 只有最后一段算"模型这次最终的输出" → 复制按钮必须只挂在它上面
      { seq: 2, role: 'ASSISTANT', parts: [{ k: 'text', text: '我先看一下现有实现。（过程叙述，不该有复制按钮）' }] },
      { seq: 3, role: 'ASSISTANT', parts: [
        { k: 'tool', callId: 'c1', name: 'grep', arguments: JSON.stringify({ pattern: 'log.info' }), state: { s: 'completed', output: '3 处命中' } },
        { k: 'text', text: '【' + sid + '】最终结论：已改为 AtomicLong 并补了 3 个并发用例。' }],
        usage: { input: 10, output: 5 } },
    ],
    newest: 2, oldest: 1, hasMore: false, turns: 1, totalMsgs: 2, totalTurns: 1, maxChars: 20000,
  };
}
const api = (res, o) => {
  res.writeHead(200, { 'content-type': 'application/json', 'cache-control': 'no-store' });
  res.end(JSON.stringify(o));
};

const server = http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x');
  const p = u.pathname;
  let raw = '';
  req.on('data', (c) => { raw += c; });
  req.on('end', () => {
    if (p === '/api/sessions') {
      return api(res, ORDER.map((id) => ({
        id, title: META[id].title, msgs: 2, tokens: 100, ts: Date.now(), waiting: 0,
        waitingApprovals: 0, waitingQuestions: 0, updated: Date.now(),
      })));
    }
    if (p === '/api/history') {
      const sid = u.searchParams.get('session');
      historyReqs.push(sid);
      return api(res, msgFor(sid));
    }
    if (p === '/api/sort' && process.env.STUB_NOSORT) {
      // 逐字照抄老后端 ServeCommand.handleStatic 对未知 /api/ 的响应（实测 48080 就是这个体）
      res.writeHead(404, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' });
      return res.end('{"error":"no such api"}');
    }
    if (p === '/api/sort') {
      // 记录整表提交（服务端只会收到"完整新序"），并真的落库
      const body = JSON.parse(raw || '{}');
      sortCalls.push(body.ids.slice());
      const rest = ORDER.filter((id) => !body.ids.includes(id));
      ORDER = body.ids.concat(rest);
      return api(res, { ok: true, count: body.ids.length });
    }
    if (p === '/api/raw') {
      // 照抄真后端 ServeCommand：{"seq":N,"bytes":B,"data":"<message JSON 字符串>"}
      // —— fetchRaw 是 JSON.parse(r.data)，形状错了就是在测一个不存在的接口。
      const sid = u.searchParams.get('session');
      const seq = Number(u.searchParams.get('seq') || 0);
      const m = msgFor(sid).items.find((x) => x.seq === seq) || msgFor(sid).items[0];
      const data = JSON.stringify(m);
      return api(res, { seq, bytes: data.length, data });
    }
    if (p === '/api/stats' || p === '/api/status') {
      return api(res, { session: u.searchParams.get('session') || 's-a', turns: 1, input: 10, output: 5,
        cacheRead: 0, cacheWrite: 0, hit: -1, model: 'stub', ctx: null, thinking: false, busy: false });
    }
    if (p === '/api/waiting' || p === '/api/pending') {
      return api(res, p === '/api/waiting' ? { sessions: {}, total: 0, orphan: 0 } : { approvals: [], questions: [] });
    }
    if (p === '/api/rail') return api(res, { session: u.searchParams.get('session'), rows: [], total: 1, truncated: false });
    if (p === '/api/workdir') return api(res, { session: u.searchParams.get('session'), workdir: '/tmp' });
    if (p === '/api/timing') return api(res, { ok: false });
    if (p === '/api/asr-status' || p === '/api/asr/status') return api(res, { ready: false, engine: '', model: '', reason: 'stub' });
    if (p === '/api/event') {
      res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-store' });
      return;   // 不主动推事件：测试靠手动触发
    }
    if (p === '/__probe') return api(res, { order: ORDER.slice(), sortCalls, historyReqs });
    let f = path.join(ROOT, p === '/' ? 'index.html' : p);
    if (!f.startsWith(ROOT) || !fs.existsSync(f) || fs.statSync(f).isDirectory()) {
      res.writeHead(404); return res.end('404');
    }
    res.writeHead(200, { 'content-type': MIME[path.extname(f)] || 'application/octet-stream', 'cache-control': 'no-store' });
    fs.createReadStream(f).pipe(res);
  });
});

/* ---------------- CDP ---------------- */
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
  const a = await send('Target.attachToTarget', { targetId: t.targetId, flatten: true });
  session.id = a.sessionId;
  await send('Runtime.enable');
  const ev = async (expr) => {
    const r = await send('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true });
    if (r.exceptionDetails) return '__ERR__ ' + JSON.stringify(r.exceptionDetails).slice(0, 200);
    return r.result.value;
  };
  const bsend = (method, params = {}) => new Promise((res) => {
    const mid = ++id;
    pending.set(mid, res);
    ws.send(JSON.stringify({ id: mid, method, params }));      // 关键：不带 sessionId
  });
  const mouse = (type, x, y, button = 'left', clickCount = 0) =>
    send('Input.dispatchMouseEvent', { type, x, y, button, clickCount });
  return { ev, mouse, send, browser: bsend, close: () => ws.close() };
}

const sleep = (ms) => new Promise((r) => setTimeout(r, ms));
const results = [];
function check(name, ok, detail) {
  results.push({ name, ok: !!ok, detail });
  say((ok ? '  ✓ ' : '  ✗ ') + name + (detail ? '  → ' + detail : ''));
}

(async () => {
  await new Promise((r) => server.listen(PORT, r));
  say('stub on http://127.0.0.1:' + PORT);
  const C = await cdp();
  // 同 h5-diag：不给视口就会命中窄屏 media query，侧栏 display:none → rect 全 0，断言全假
  await C.send('Emulation.setDeviceMetricsOverride', { width: 1440, height: 950, deviceScaleFactor: 1, mobile: false });
  await C.send('Page.navigate', { url: `http://127.0.0.1:${PORT}/` });
  await sleep(2500);
  // 收集页面未捕获异常：拖拽/复制这类纯前端交互出错时不能只靠断言间接发现
  await C.ev(`window.__errs = []; window.addEventListener('error', (e) => window.__errs.push(String(e.message)));`);

  /* ---- 1) 点击切换会话（P0 回归点）---- */
  const n = await C.ev(`document.querySelectorAll('#sessions .sess').length`);
  check('侧栏渲染出 3 个会话', n === 3, '实际 ' + n);

  /* 前置守卫：侧栏必须真的可见（rect 非 0）。命中 @media(max-width:760px) 时
     #sidebar{display:none} 但节点仍在 DOM —— 那时所有坐标点击都会打在 header 上，
     断言会「全绿」或「全红」但完全不是被测代码的行为。这一条挡住整类假结论。 */
  const vis = await C.ev(`(() => { const r = document.querySelector('#sessions .sess').getBoundingClientRect();
    return { w: Math.round(r.width), h: Math.round(r.height) }; })()`);
  check('会话行真的可见（rect 非 0，否则整个测试无效）', vis.w > 50 && vis.h > 10, JSON.stringify(vis));
  if (!(vis.w > 50 && vis.h > 10)) { say('侧栏不可见，终止'); C.close(); server.close(); process.exit(2); }

  const clickIdx = async (i) => {
    const geo = await C.ev(`(() => { const e = document.querySelectorAll('#sessions .sess')[${i}];
      if (!e) return null; const r = e.getBoundingClientRect();
      return { x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2), sid: e.dataset.sid }; })()`);
    if (!geo) return { err: 'no such item' };
    // 真实鼠标序列（pointerdown→up→click 由浏览器合成）：CDP 的 mousePressed/mouseReleased
    // 会产生带 detail=1 的兼容 click，正是出问题的链路
    await C.mouse('mouseMoved', geo.x, geo.y);
    await C.mouse('mousePressed', geo.x, geo.y, 'left', 1);
    await C.mouse('mouseReleased', geo.x, geo.y, 'left', 1);
    await sleep(1200);
    const after = await C.ev(`({crumb: document.querySelector('#crumb').textContent,
      bubble: (document.querySelector('.msg.user .bubble') || {}).textContent || '',
      active: (document.querySelector('#sessions .sess.active') || {}).dataset?.sid || ''})`);
    return { geo, after };
  };

  const c1 = await clickIdx(2);
  check('单击第 3 个会话能切过去（crumb 变了）',
    !c1.err && String(c1.after.crumb).includes(c1.geo.sid),
    'crumb=' + c1.after.crumb + ' 期望含 ' + (c1.geo && c1.geo.sid));
  check('切换后渲染的是该会话的消息', String(c1.after.bubble || '').includes(c1.geo.sid),
    '气泡=' + String(c1.after.bubble).slice(0, 24) + ' 高亮=' + c1.after.active);

  const c2 = await clickIdx(0);
  check('再单击第 1 个会话也能切过去', !c2.err && String(c2.after.crumb).includes(c2.geo.sid),
    'crumb=' + c2.after.crumb);

  /* ---- 2) 拖拽排序 ---- */
  const probe = async () => (await fetch(`http://127.0.0.1:${PORT}/__probe`)).json();
  const before = await probe();
  const g = await C.ev(`(() => { const es = document.querySelectorAll('#sessions .sess');
    const a = es[0].getBoundingClientRect(), b = es[2].getBoundingClientRect();
    return { x: Math.round(a.left + a.width / 2), y0: Math.round(a.top + a.height / 2),
             y1: Math.round(b.top + b.height * 0.9), order: [...es].map(e => e.dataset.sid) }; })()`);
  check('起始顺序 = 服务端顺序', g.order.join(',') === before.order.join(','), g.order.join(',') + ' vs ' + before.order.join(','));

  await C.mouse('mouseMoved', g.x, g.y0);
  await C.mouse('mousePressed', g.x, g.y0, 'left', 1);
  // 分多步移动：一次跳到底会绕过 THRESHOLD 判定，测不出真实手感
  for (let i = 1; i <= 6; i++) {
    await C.mouse('mouseMoved', g.x, g.y0 + Math.round((g.y1 - g.y0) * i / 6));
    await sleep(60);
  }
  const during = await C.ev(`({dragging: !!document.querySelector('.sess.dragging'),
    ph: !!document.querySelector('.sess-drop'),
    dom: [...document.querySelectorAll('#sessions .sess')].map(e => e.dataset.sid).join(',')})`);
  check('拖拽中：浮层与落点占位都在', during.dragging && during.ph, JSON.stringify(during));
  await C.mouse('mouseReleased', g.x, g.y1, 'left', 1);
  await sleep(1500);

  const afterDrag = await C.ev(`([...document.querySelectorAll('#sessions .sess')].map(e => e.dataset.sid).join(','))`);
  const pr = await probe();
  const lastSort = pr.sortCalls[pr.sortCalls.length - 1] || [];
  // 这两条是"后端有 /api/sort"的成功路径断言，STUB_NOSORT 那轮里必然不成立
  // （接口 404），所以按场景跳过 —— 那个场景改由第 8 节验"提示 + 回滚"。
  if (!process.env.STUB_NOSORT) {
    check('拖拽提交了整表新序（首行被拖到末尾）', lastSort.join(',') === 's-b,s-c,s-a',
      '提交=' + lastSort.join(',') + ' DOM=' + afterDrag);
    check('服务端顺序已更新且前端一致', pr.order.join(',') === 's-b,s-c,s-a' && afterDrag === 's-b,s-c,s-a',
      'server=' + pr.order.join(',') + ' dom=' + afterDrag);
  }
  // 注意判据：el.style.cssText='' 会留下一个**空属性** style=""（实测 attrExists 仍为 true），
  // 所以不能用 `!querySelector('.sess[style]')` —— 那会把干净的状态误判成残留。
  // 真正要防的是拖拽用的内联定位没清掉（position:fixed 会让这一行永远飘在屏幕上）。
  const leftover = await C.ev(`[...document.querySelectorAll('#sessions .sess')]
    .map(e => String(e.getAttribute('style') || '').replace(/\\s/g, ''))
    .filter(v => v && v !== ';').join('|')`);
  check('拖拽结束后内联定位已清（允许空 style 属性）', leftover === '', '残留=' + leftover);

  /* ---- 3) 拖完不得顺手切会话 ---- */
  const crumbNow = await C.ev(`document.querySelector('#crumb').textContent`);
  check('拖拽没有把会话切走（crumb 仍是拖前那个）', String(crumbNow).includes(c2.geo.sid), 'crumb=' + crumbNow);

  /* ---- 4) 拖拽期间的重建抑制 ---- */
  const g2 = await C.ev(`(() => { const e = document.querySelectorAll('#sessions .sess')[0];
    const r = e.getBoundingClientRect();
    return { x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2),
             node: document.querySelectorAll('#sessions .sess')[0] }; })()`);
  await C.mouse('mousePressed', g2.x, g2.y, 'left', 1);
  await C.mouse('mouseMoved', g2.x, g2.y + 40);
  await sleep(80);
  const stamp = await C.ev(`(() => { const e = document.querySelectorAll('#sessions .sess')[0];
    window.__kept = e; return e.dataset.sid; })()`);
  await C.ev(`(async () => { const m = await import('/js/session.js'); await m.loadSessions(); })()`);
  await sleep(400);
  const same = await C.ev(`document.querySelectorAll('#sessions .sess')[0] === window.__kept`);
  check('拖拽期间 loadSessions 不重建列表（节点身份保持）', same === true, '拖拽中的行=' + stamp);
  await C.mouse('mouseReleased', g2.x, g2.y + 40, 'left', 1);
  await sleep(900);
  const cleaned = await C.ev(`!document.querySelector('.sess.dragging') && !document.querySelector('.sess-drop')`);
  check('第二次拖拽收尾干净', cleaned === true);

  /* ---- 5) 提问复制按钮 ---- */
  const cp = await C.ev(`(() => { const b = document.querySelector('.msg.user .copymsg');
    if (!b) return { none: true };
    b.click(); return { title: b.title }; })()`);
  await sleep(600);
  const cpState = await C.ev(`(() => { const b = document.querySelector('.msg.user .copymsg');
    return { txt: b.textContent, cls: b.className }; })()`);
  check('提问行有复制按钮', !cp.none, JSON.stringify(cp));
  check('点复制后给出成功反馈（✓ 或已进入 done）',
    cpState.txt === '✓' || /done/.test(cpState.cls), JSON.stringify(cpState));
  /* ---- 最终输出的复制入口（需求修正后的口径）----
   * 要同时成立三件事：过程叙述没有、最终输出有、且一轮只有一颗。 */
  const fin = await C.ev(`(() => {
    const asst = [...document.querySelectorAll('.msg.assistant')].filter((m) => m.querySelector('.bubble'));
    const withBtn = asst.filter((m) => m.querySelector('.copymsg'));
    const last = asst[asst.length - 1];
    return { asstN: asst.length, btnN: withBtn.length,
      lastIsMarked: !!(last && last.classList.contains('hasfinal')),
      lastText: last ? String(last.querySelector('.bubble').textContent).slice(0, 14) : '',
      markedTexts: withBtn.map((m) => String(m.querySelector('.bubble').textContent).slice(0, 16)),
      turnN: document.querySelectorAll('.wrap.turn').length,
      finalTurns: document.querySelectorAll('.wrap.turn').length
        ? [...document.querySelectorAll('.wrap.turn')].filter((w) => w.querySelector('.msg.hasfinal')).length : 0 };
  })()`);
  check('每轮的「模型最终输出」有复制按钮', fin.lastIsMarked && fin.btnN >= 1, JSON.stringify(fin));
  check('按钮落在最后那段（文本对得上最终结论）', /最终结论/.test(fin.markedTexts.join('')), JSON.stringify(fin.markedTexts));
  check('中间的过程叙述不挂按钮（一轮只有一颗）',
    fin.btnN === fin.finalTurns && fin.btnN === fin.turnN - (fin.turnN - fin.finalTurns),
    'btn=' + fin.btnN + ' 有按钮的轮=' + fin.finalTurns + ' 轮数=' + fin.turnN);
  check('过程叙述那条确实没有按钮', fin.asstN > fin.btnN, 'assistant 段=' + fin.asstN + ' 按钮=' + fin.btnN);

  /* ---- 6) 复制的内容必须是**完整原文**（本需求唯一有意义的验收口径）----
   * 页面上折叠着、DOM 里只有前 60 行；若按钮读 innerText，拷出来就是半截 + 一句
   * 「展开全文（另有 N 行未显示）」的按钮文案 —— 必须回源取全文。
   * 断言方式刻意**不是** readText()：headless 的剪贴板权限时序不稳（实测 NotAllowedError），
   * 而我们要验的是"本模块提交了什么字符串"，直接拦 writeText 才对准被测代码。 */
  await C.ev(`window.__clip = null;
    const real = navigator.clipboard && navigator.clipboard.writeText;
    Object.defineProperty(navigator, 'clipboard', { configurable: true,
      value: { writeText: (t) => { window.__clip = String(t); return Promise.resolve(); } },
      writable: true });
    window.__restoreClip = () => Object.defineProperty(navigator, 'clipboard', { configurable: true, value: real });`);
  await C.ev(`(() => { document.querySelector('.msg.user .copymsg').click(); })()`);
  await sleep(1200);
  const clip = await C.ev(`(() => { const t = window.__clip || '';
    const shown = (document.querySelector('.msg.user .bubble') || {}).innerText || '';
    return { len: t.length, head: t.slice(0, 10), tail: t.slice(-9),
             hasBtnText: /展开全文|另有多?少?行未显示/.test(t), shownLen: shown.length }; })()`);
  check('复制得到完整原文（80 行全在，末行是真内容）',
    clip.len > 500 && /第80行内容$/.test(clip.tail) && !clip.hasBtnText, JSON.stringify(clip));
  check('页面确实只渲染了部分内容（证明回源这步在起作用）',
    clip.shownLen > 0 && clip.shownLen < clip.len, 'DOM ' + clip.shownLen + ' < 提交 ' + clip.len);
  // （按钮 ✓ 反馈已由上面第 5 节断言过，这里不再重复：FLASH_MS=1200 与回源耗时同量级，
  //   再查一次会撞上复位窗口，测出的是时序而不是行为）
  await C.ev(`window.__restoreClip()`);

  /* ---- 6b) 最终输出那颗按钮：拷的是完整结论，且同样走"完整原文"链路 ---- */
  // 先确认真拿到了那颗按钮再点：之前直接 b.click()，选择器落空时抛的异常被
  // awaitPromise 吞成返回值，__clip 停在上一节的旧值，测出来的是"假失败"。
  // 这一节必须自己重装假剪贴板：第 6 节末尾会 __restoreClip() 还原真剪贴板，
  // 沿用旧探针就会把内容写进真剪贴板、__clip 永远是 null（实测踩过，误判成"按钮没生效"）。
  await C.ev(`window.__clip = null;
    Object.defineProperty(navigator, 'clipboard', { configurable: true,
      value: { writeText: (t) => { window.__clip = String(t); return Promise.resolve(); } } });`);
  const clkA = await C.ev(`(() => { const b = document.querySelector('.msg.assistant.hasfinal .copymsg');
    if (!b) return 'NO_BTN'; window.__clip = null; b.click(); return 'clicked'; })()`);
  check('最终输出那颗按钮存在且可点', clkA === 'clicked', String(clkA));
  await sleep(1400);
  const clipA = await C.ev(`(() => { const t = window.__clip || '';
    const b = document.querySelector('.msg.assistant.hasfinal .copymsg');
    return { len: t.length, head: t.slice(0, 8), tail: t.slice(-10), hasBtnText: /展开全文/.test(t),
      btn: b ? b.textContent : 'gone' }; })()`);
  check('最终输出可复制完整内容', clipA.len > 20 && /并发用例。$/.test(clipA.tail) && !clipA.hasBtnText, JSON.stringify(clipA));
  // 必须在这之后才还原真 clipboard：上面几次断言都靠 window.__clip 这个探针取值，
  // 提前还原就会写到真剪贴板上，__clip 停在上一节的旧值（实测就是这样误判成"按钮没生效"）。
  await C.ev(`window.__restoreClip()`);

  /* ---- 6c) 流式路径（promote）：与回放路径是两套代码，必须单独验 ----
   * markFinalCopy 走"扫整轮找最后一条"，promote 走"新定稿的这段顶掉上一条"。
   * 只测回放的话，"跑完一轮当场想拷结论"这条最高频路径就没被覆盖。
   * 这里直接驱动生产函数（ensureBubble/写 state.curBuf/finalizeBubble），不 mock 它们。 */
  const stream = await C.ev(`(async () => {
    const st = await import('/js/state.js');
    const T = await import('/js/turn.js');
    T.beginTurn();
    const seen = [];
    // 第一轮里模型连说两段，中间夹一次"发起工具调用"（finalizeBubble 被 ToolCallStarted 触发）
    let b1 = T.ensureBubble(); b1.textContent = '我先看看目录结构。'; st.state.curBuf = '我先看看目录结构。';
    T.finalizeBubble();
    let m1 = b1.closest('.msg');
    seen.push({ seg: 1, hasBtn: !!m1.querySelector('.copymsg'), final: m1.classList.contains('hasfinal') });
    // 第二段 = 最终结论
    let b2 = T.ensureBubble(); b2.textContent = '结论：已完成 A 与 B。'; st.state.curBuf = '结论：已完成 A 与 B。';
    T.finalizeBubble();
    let m2 = b2.closest('.msg');
    seen.push({ seg: 2, hasBtn: !!m2.querySelector('.copymsg'), final: m2.classList.contains('hasfinal') });
    const turn = m2.closest('.wrap.turn');
    return { seen,
      btnsInTurn: turn ? turn.querySelectorAll('.msg.hasfinal').length : -1,
      firstLostBtn: !(m1.querySelector('.copymsg')) };
  })()`);
  check('流式中：每定稿一段，按钮就迁到最新那段', stream.seen[1].hasBtn && stream.seen[1].final, JSON.stringify(stream.seen));
  check('旧的过程叙述被降回无按钮（不残留两颗）', stream.firstLostBtn, JSON.stringify(stream.seen));
  check('一轮内最终答案唯一（hasfinal 只有一颗）', stream.btnsInTurn === 1, '实际 ' + stream.btnsInTurn);
  // 点它：内容应是"结论：…"，证明登记的是那段全文而非第一段
  await C.ev(`window.__clip = null;
    Object.defineProperty(navigator, 'clipboard', { configurable: true,
      value: { writeText: (t) => { window.__clip = String(t); return Promise.resolve(); } } });`);
  // 必须限定在**刚流式建出来的那一轮**里找：前面几节已在文档里留下历史轮的 .hasfinal，
  // 裸 querySelector 会抓到文档第一个（历史那条），拷出来就是旧内容（实测误判过一次）。
  const clkS = await C.ev(`(() => {
    const ws = document.querySelectorAll('.wrap.turn');
    const live = ws[ws.length - 1];
    const b = live && live.querySelector('.msg.assistant.hasfinal .copymsg');
    if (!b) return 'NO_BTN'; b.click(); return 'clicked'; })()`);
  await sleep(900);
  const clipS = await C.ev(`window.__clip || ''`);
  check('流式定稿那段可直接拷走（无需回源）', clkS === 'clicked' && /^结论：/.test(String(clipS)),
    JSON.stringify({ clkS, clip: String(clipS).slice(0, 24) }));

  /* ---- 7) 非安全上下文兜底：navigator.clipboard 是 undefined 时按钮不能是死的 ----
   * 真实场景 = 通过 http://192.168.x.x 远程开页面（非 secure context）。
   * 旧实现裸调 navigator.clipboard.writeText → 一点就抛，表现为"按钮没反应"。 */
  const fb = await C.ev(`(async () => {
    const saved = navigator.clipboard;
    try { Object.defineProperty(navigator, 'clipboard', { value: undefined, configurable: true }); } catch (e) { return 'NO_PATCH'; }
    let thrown = '';
    const b = document.querySelector('.msg.user .copymsg');
    try { b.click(); await new Promise(r => setTimeout(r, 900)); } catch (e) { thrown = String(e && e.message); }
    const cls = b.className, txt = b.textContent;
    try { Object.defineProperty(navigator, 'clipboard', { value: saved, configurable: true }); } catch (e) {}
    return { thrown, txt, cls };
  })()`);
  check('clipboard 不可用时不抛异常（走 execCommand 兜底）',
    fb && !fb.thrown, JSON.stringify(fb));
  check('兜底路径仍给出可视反馈', fb && /[✓✕]/.test(fb.txt), JSON.stringify(fb));

  /* ---- 8) 老后端（无 /api/sort）必须说清楚，而不是静默回滚 ----
   * 用户线上跑的 48080 就是旧 jar：拖完只看到"弹回原位"，会以为是 bug 而不是版本问题。
   * 只在 STUB_NOSORT=1 这种场景下断言 —— 默认那轮 /api/sort 是通的，
   * 拿"应当报旧后端"去要求它属于断言写错，不是代码错。 */
  if (process.env.STUB_NOSORT) {
    const oldNote = await C.ev(`(() => { const n = [...document.querySelectorAll('.msg.note')];
      return n.map((x) => x.textContent).filter((t) => /后端版本过旧/.test(t)).join(' | '); })()`);
    check('缺 /api/sort 时页面给出明确说明（不是静默回滚）', /后端版本过旧/.test(oldNote), oldNote.slice(0, 70) || '未找到提示');
    const back = await C.ev(`[...document.querySelectorAll('#sessions .sess')].map((e) => e.dataset.sid).join(',')`);
    check('失败后按服务端真值回滚，不停在假顺序', back === g.order.join(','), '现在=' + back + ' 真值=' + g.order.join(','));
  }

  /* ---- 8) 几何：复制按钮与轮次角标 / 正文 / .wrap 边界不打架 ----
   * 复刻 timing.js 的挂法（tag 追加到 .msg.user 上），量真实 rect。
   * 判据来自 CSS 意图：按钮占 .wrap 那条 24px 常驻空档，既不能压到正文，
   * 也不能与 .turn-ms（right:24px）重叠，还不能顶出 .wrap 造出横向滚动。 */
  const geo = await C.ev(`(() => {
    const m = document.querySelector('.msg.user'); if (!m) return { none: 'no user msg' };
    const tag = document.createElement('span'); tag.className = 'turn-ms'; tag.textContent = '⏱ 1m 20s ⟲2';
    m.appendChild(tag);
    const b = m.querySelector('.copymsg'); if (!b) return { none: 'no copy btn' };
    const br = b.getBoundingClientRect(), bt = tag.getBoundingClientRect();
    const wr = m.closest('.wrap').getBoundingClientRect(), bub = m.querySelector('.bubble').getBoundingClientRect();
    const sr = document.querySelector('#stream').getBoundingClientRect();
    tag.remove();
    return { overlapBadge: !(br.right <= bt.left || br.left >= bt.right),
      overText: br.left < bub.right, outsideWrap: br.right > wr.right + 1,
      outsideStream: br.right > sr.right + 1, visible: getComputedStyle(b).position === 'absolute' };
  })()`);
  check('复制按钮不与轮次角标重叠', geo.overlapBadge === false, JSON.stringify(geo));
  check('复制按钮不压到提问正文', geo.overText === false, JSON.stringify(geo));
  check('复制按钮不顶出 .wrap/#stream（不造横向滚动）',
    geo.outsideWrap === false && geo.outsideStream === false, JSON.stringify(geo));

  const bad = await C.ev(`window.__errs ? window.__errs.length : -1`);
  say('\n' + results.filter((r) => r.ok).length + '/' + results.length + ' 通过'
    + (bad >= 0 ? '（页面异常计数 ' + bad + '）' : ''));
  C.close();
  server.close();
  const failed = results.filter((r) => !r.ok);
  if (failed.length) { say('失败项: ' + failed.map((f) => f.name).join(' | ')); process.exit(1); }
  process.exit(0);
})().catch((e) => { say('FAILED: ' + (e && e.stack || e)); process.exit(1); });
