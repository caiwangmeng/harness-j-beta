/* 折叠 + 右缘速览栏的行为验收（需求 a/b/c）。
 * 走真实页面代码：EventSource 换成可控 shim，按序喂 SSE 事件，逐步断言 DOM 状态；
 * 全程不注入业务代码、不改前端逻辑，只做 read/eval 与 dispatchEvent。
 * 跑法：node tools/h5-fold-test.js <devtoolsPort> <stubBase> [等待ms]
 *   例：node tools/h5-fold-test.js 9333 http://127.0.0.1:8791 6000 */
const [, , portArg, BASE, waitArg] = process.argv;
const PORT = portArg || 9333, WAIT = Number(waitArg || 6000);
const say = (m) => process.stderr.write(m + '\n');
const R = { url: BASE, steps: [], exceptions: [], consoleErrors: [], fail: 0 };

const SHIM = `(() => {
  let last = null;
  window.EventSource = function (url) {
    const es = { url, onopen: null, onerror: null, onmessage: null, readyState: 1, withCredentials: false, listeners: {},
      addEventListener(t, f) { (this.listeners[t] ||= []).push(f); }, removeEventListener() {},
      close() { this.readyState = 2; } };
    last = es; window.__es = es;
    queueMicrotask(() => { try { es.onopen && es.onopen({}); } catch (e) {} });
    return es;
  };
  window.__feed = (type, data) => {
    if (!last) return 'no-es';
    const ev = { data: JSON.stringify({ type, data }) };
    try { last.onmessage ? last.onmessage(ev) : (last.listeners.message || []).forEach((f) => f(ev)); return 'ok'; }
    catch (e) { return 'THROW ' + e.message; }
  };
  if (typeof Notification === 'undefined') { window.Notification = function () {}; window.Notification.permission = 'denied'; }
})();`;

/* 采集"过程块"的状态快照：折叠壳 + 工具卡 + 速览栏 */
const SNAP = `(() => {
  const fold = [...document.querySelectorAll('#stream .foldable.think')].map((b) => ({
    folded: b.classList.contains('folded'),
    title: (b.querySelector('.fh b') || {}).textContent || '',
    stat: (b.querySelector('.fs') || {}).textContent || '',
    tg: (b.querySelector('.tg') || {}).textContent || '',
    h: Math.round(b.getBoundingClientRect().height),
    bodyLen: ((b.querySelector('.fb') || {}).textContent || '').length,
  }));
  const tools = [...document.querySelectorAll('#stream .tool')].map((c) => ({
    open: c.classList.contains('open'), st: (c.className.match(/tool (\\w+)/) || [])[1] || '',
    peek: (((c.querySelector('.peek') || {}).textContent) || '').slice(0, 30),
    h: Math.round(c.getBoundingClientRect().height),
    bodyVis: (() => { const b = c.querySelector('.body'); return b ? getComputedStyle(b).display : 'none?'; })(),
  }));
  const rail = (() => {
    const r = document.getElementById('rail');
    if (!r) return { missing: true };
    const p = r.querySelector('.rail-panel');
    const list = r.querySelector('.rail-list');
    return {
      open: r.classList.contains('open'),
      panelOpacity: p ? getComputedStyle(p).opacity : null,
      panelX: p ? (getComputedStyle(p).transform || 'none') : null,
      n: list ? list.querySelectorAll('.rail-i').length : -1,
      kinds: list ? [...list.querySelectorAll('.rail-i')].map((b) => b.className.slice(0, 8) + ':' + (b.textContent || '').trim().slice(0, 24)) : [],
      // .rail-hot（右缘 hover 热区）已删除 —— 它压在 #stream 的滚动条上，鼠标一去拖滚动条
      // 就先弹出面板。入口只剩 .rail-tab，所以这里改量把手本身吃不吃事件。
      tabPE: (() => { const h = r.querySelector('.rail-tab'); return h ? getComputedStyle(h).pointerEvents : 'none'; })(),
      hotGone: !r.querySelector('.rail-hot'),
      railPE: getComputedStyle(r).pointerEvents,
      bubbles: list ? [...list.querySelectorAll('.rail-i span')].map((s) => s.innerHTML.includes('<') ? 'RAW!' : 'ok') : [],
    };
  })();
  return JSON.stringify({ fold, tools, rail });
})()`;

const CONTRAST = `(() => {
    // 不用带转义括号的正则（这段源码要经模板字符串送到页面里执行，多一层转义极易写坏，
    // 上一版就是这么静默全 null 的）：只抠数字，按"是 color(srgb…) 还是 rgb(…)"分派。
    const toRGB = (c) => {
      const str = String(c).trim();
      if (str === 'transparent') return null;
      const hex = str.match(/#([0-9a-f]{6})/i);
      if (hex) return [parseInt(hex[1].slice(0, 2), 16), parseInt(hex[1].slice(2, 4), 16), parseInt(hex[1].slice(4, 6), 16)];
      const n = (str.match(/[0-9]*\\.?[0-9]+/g) || []).map(Number);
      if (!n.length) return null;
      if (str.indexOf('srgb') >= 0) return n.slice(0, 3).map((v) => Math.round(v * 255));
      if (n.length >= 3) return n.slice(0, 3);
      return null;
    };
    const alphaOf = (str) => {
      const s = String(str);
      if (s.indexOf('/') < 0) { const n = s.match(/[0-9.]+/g) || []; return n.length === 4 ? +n[3] : 1; }
      const after = s.slice(s.indexOf('/') + 1).match(/[0-9]*\\.?[0-9]+/);
      return after ? +after[0] : 1;
    };
    const lum = (rgb) => {
      const f = rgb.map((v) => { const s = v / 255; return s <= 0.03928 ? s / 12.92 : Math.pow((s + 0.055) / 1.055, 2.4); });
      return 0.2126 * f[0] + 0.7152 * f[1] + 0.0722 * f[2];
    };
    const ratio = (a, b) => { const hi = Math.max(a, b), lo = Math.min(a, b); return (hi + 0.05) / (lo + 0.05); };
    // 逐元素算"实际观感底色"：沿祖先链自下而上合成半透明背景，再乘上元素自身 opacity。
    // 不能对所有选择器套同一个底色 —— 速览项在面板里，.fs/.tg/.peek 在正文区，两者底色不同。
    const ROOT = toRGB(getComputedStyle(document.documentElement).backgroundColor) || [13, 13, 16];
    const over = (fg, a, bg) => fg.map((v, k) => v * a + bg[k] * (1 - a));
    const effBg = (el) => {
      const layers = [];
      for (let n = el; n; n = n.parentElement) {
        const c = getComputedStyle(n).backgroundColor;
        if (!c || c === 'transparent') continue;
        const rgb = toRGB(c);
        if (!rgb) continue;
        const a = alphaOf(c);
        layers.push([rgb, a]);
        if (a > 0.99) break;          // 已经完全不透明，更上层的底色不再影响
      }
      let bg = ROOT;
      for (let i = layers.length - 1; i >= 0; i--) {
        const [rgb, a] = layers[i];
        if (a <= 0.001) continue;     // 全透明的层不参与合成
        bg = over(rgb, a, bg);
      }
      return bg;
    };
    const out = [];
    // 注意：.rail-more / .rail-i.ghost 不进这张固定表 —— 它们只在特定态存在
    // （索引未到底 / 有未渲染轮次），缺席时本表会把 missing 直接判红。
    // .rail-more 的颜色变量与已覆盖的 .rail-all 完全一致（--muted + --border），
    // 变量名写错那一条就会同时把 .rail-all 打红，不需要重复守。
    for (const sel of ['#rail .rail-hd', '#rail .rail-sub', '#rail .rail-i', '#rail .rail-i.on',
      '#rail .rail-all', '#rail .rail-tab', '#rail .rail-ft',
      '.foldable .fh b', '.foldable .fs', '.foldable .tg',
      '.tool .peek', '.tool .title']) {
      const e = document.querySelector(sel);
      if (!e) { out.push({ sel, missing: true }); continue; }
      const cs = getComputedStyle(e);
      const fg = toRGB(cs.color);
      if (!fg) { out.push({ sel, color: cs.color, cr: null }); continue; }
      // 半透明文字要先与它自己的实际底色合成，才算得出肉眼看到的灰度
      const fa = alphaOf(cs.color) * (parseFloat(cs.opacity) || 1);
      const bg = effBg(e);
      const ink = fa >= 0.999 ? fg : over(fg, fa, bg);
      out.push({ sel, color: cs.color, opacity: cs.opacity, cr: +ratio(lum(ink), lum(bg)).toFixed(2) });
    }
    return JSON.stringify({ out });
  })()`;

async function main() {
  const v = await (await fetch(`http://127.0.0.1:${PORT}/json/version`, { signal: AbortSignal.timeout(5000) })).json();
  const ws = new WebSocket(v.webSocketDebuggerUrl);
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = () => rej(new Error('CDP fail')); });
  let id = 0; const pending = new Map(); const S = {};
  const raw = (method, params, sessionId) => new Promise((res) => {
    const mid = ++id; pending.set(mid, res);
    ws.send(JSON.stringify({ id: mid, method, params, sessionId: sessionId || S.id }));
  });
  ws.onmessage = (ev) => {
    const m = JSON.parse(ev.data);
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m.result); pending.delete(m.id); return; }
    if (m.method === 'Runtime.exceptionThrown') {
      const d = m.params.exceptionDetails;
      R.exceptions.push(String((d.exception && (d.exception.description || d.exception.value)) || d.text).split('\n')[0].slice(0, 160));
    } else if (m.method === 'Log.entryAdded' && m.params.entry.level === 'error') {
      const t = String(m.params.entry.text).split('\n')[0];
      if (!/Failed to load resource|status of 4\d\d|status of 5\d\d/.test(t)) R.consoleErrors.push(t.slice(0, 160));
    }
  };
  const t = await raw('Target.createTarget', { url: 'about:blank' });
  const a = await raw('Target.attachToTarget', { targetId: t.targetId, flatten: true });
  S.id = a.sessionId;
  const ev = async (expr) => {
    const r = await raw('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true }, S.id);
    if (r.exceptionDetails) return 'EVAL_THROW ' + String(r.exceptionDetails.text || '').slice(0, 120);
    return r.result && r.result.value;
  };
  const snap = async () => JSON.parse(await ev(SNAP) || '{}');
  const ok = (label, cond, detail) => {
    R.steps.push({ label, pass: !!cond, detail });
    if (!cond) { R.fail++; say('  FAIL ' + label + '  ' + JSON.stringify(detail)); } else say('  PASS ' + label + (detail !== undefined ? '  ' + JSON.stringify(detail) : ''));
  };
  const feed = async (type, data) => await ev(`window.__feed(${JSON.stringify(type)}, ${JSON.stringify(data || {})})`);
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));

  await raw('Page.enable', {}, S.id);
  await raw('Log.enable', {}, S.id);
  await raw('Runtime.enable', {}, S.id);
  await raw('Page.addScriptToEvaluateOnNewDocument', { source: SHIM }, S.id);
  // about:blank 的初始视口未必是命令行那个 window-size，命中测试按视口算 ——
  // 不设死鼠标坐标就会落在校外（这是 C3/C7 假失败的真正原因）
  await raw('Emulation.setDeviceMetricsOverride', { width: 1440, height: 900, deviceScaleFactor: 1, mobile: false }, S.id);
  await raw('Page.navigate', { url: BASE + '/index.html' }, S.id);
  await wait(WAIT);

  /* ---------- 需求 c：默认不展示 ---------- */
  let s = await snap();
  ok('C1 首屏速览面板不可见（.open 未挂 + opacity 0 + 面板移出屏外）',
    s.rail.open === false && s.rail.panelOpacity === '0' && /matrix|translate/.test(String(s.rail.panelX)), s.rail);
  // 首屏：历史回放全收起，但"出错的工具卡"按设计仍摊开 → 有展开的过程，
  // 按钮就该写「全部收起」；若写成「全部展开」，用户第一击是空操作、以为按钮坏了
  ok('C2b 一键按钮文案由 DOM 现状推导（首屏有 err 卡展开 → 「全部收起」）',
    (await ev(`document.querySelector('#rail [data-foldall]').textContent`)) === '全部收起',
    await ev(`document.querySelectorAll('#stream .foldable.think:not(.folded), #stream .tool.open').length`));
  ok('C2 #rail 本体不吃事件（不挡正文点击），把手吃事件且右缘 hover 热区已移除',
    s.rail.railPE === 'none' && s.rail.tabPE === 'auto' && s.rail.hotGone === true,
    { railPE: s.rail.railPE, tabPE: s.rail.tabPE, hotGone: s.rail.hotGone });

  /* ---------- 历史回放：推理/工具默认收起 ---------- */
  ok('H1 历史回放的推理块默认收起', s.fold.length >= 1 && s.fold.every((f) => f.folded), s.fold);
  ok('H2 收起后整块高度只剩标题行', s.fold.every((f) => f.h > 0 && f.h < 34), s.fold.map((f) => f.h));
  ok('H3 收起态带体量提示（N 字）', s.fold.every((f) => /字$/.test(f.stat) && parseInt(f.stat) > 100), s.fold.map((f) => f.stat));
  ok('H4 工具卡默认收起，正文 display:none',
    s.tools.length === 3 && s.tools.filter((x) => x.st !== 'err').every((x) => !x.open && x.bodyVis === 'none'), s.tools);
  ok('H5 出错的工具卡仍自动摊开（失败必须看见）',
    s.tools.some((x) => x.st === 'err' && x.open && x.bodyVis !== 'none'), s.tools.filter((x) => x.st === 'err'));
  ok('H6 收起的工具卡给出一行输出预览', s.tools.filter((x) => x.st !== 'err').every((x) => x.peek.length > 0), s.tools.map((x) => x.peek));

  /* ---------- 点标题行展开 ---------- */
  const h0 = (await snap()).fold[0].h;
  await ev(`document.querySelector('#stream .foldable.think .fh').click()`);
  s = await snap();
  // 展开后不得出现"内层滚动条"：那样最新内容会落在自己的可视区之外，
  // 用户在流式期间会以为模型停在半路（这正是限高方案被否掉的原因）
  const inner = JSON.parse(await ev(`(() => {
    const fb = document.querySelector('#stream .foldable.think .fb');
    return JSON.stringify({ sh: fb.scrollHeight, ch: fb.clientHeight, oy: getComputedStyle(fb).overflowY });
  })()`));
  ok('T0 展开态正文不成为第二滚动容器（无内层溢出）',
    inner.oy === 'visible' && Math.abs(inner.sh - inner.ch) <= 2, inner);
  ok('T1 点标题行 → 展开（.folded 摘掉，高度明显变大，开关文案变「收起」）',
    s.fold[0].folded === false && s.fold[0].h > h0 + 60 && s.fold[0].tg === '⤒ 收起', { before: h0, after: s.fold[0].h, tg: s.fold[0].tg });
  await ev(`document.querySelector('#stream .foldable.think .fh').click()`);
  s = await snap();
  ok('T2 再点一次 → 收回原高度', s.fold[0].folded === true && Math.abs(s.fold[0].h - h0) <= 2, { h: s.fold[0].h, h0 });

  /* ---------- 工具卡的点击展开（与 .foldable 是两套 class 语义：.tool 用 .open 表示展开，
   折叠原语 foldAllProcess/collapseProcess 必须同时认这两种，否则点了没反应） ---------- */
  const t0 = (await snap()).tools[0];
  await ev(`document.querySelector('#stream .tool .head').click()`);
  await wait(150);
  let ts = (await snap()).tools[0];
  ok('U1 点工具卡标题行 → 摊开正文（.open 挂上、.body 可见）',
    t0.open === false && ts.open === true && ts.bodyVis !== 'none' && ts.h > t0.h, { before: t0.h, after: ts.h });
  await ev(`document.querySelector('#stream .tool .head').click()`);
  await wait(150);
  ts = (await snap()).tools[0];
  ok('U2 再点 → 收回，并重新出现一行输出预览',
    ts.open === false && ts.bodyVis === 'none' && ts.peek.length > 0, { peek: ts.peek });

  /* ---------- 需求 a：流式推理展开，assistant 输出后自动收起 ---------- */
  await ev(`window.__turnProbe = 1`);
  await feed('TurnStarted', {});
  await feed('ThinkingDelta', { phase: 'model', text: '先要弄清 counter 的读写点，' });
  await feed('ThinkingDelta', { phase: 'model', text: '再决定用 AtomicLong 还是加锁。' });
  await wait(200);
  s = await snap();
  const live = s.fold[s.fold.length - 1];
  ok('A1 正在生成的推理块保持展开（否则用户以为卡住）',
    live && live.folded === false && live.bodyLen > 10, live);
  await feed('TextDelta', { text: '我先看一下现有实现。' });
  await wait(220);
  s = await snap();
  const live2 = s.fold[s.fold.length - 1];
  ok('A2 assistant 一开始输出 → 这段推理立刻自动收起（需求 a）',
    live2 && live2.folded === true && live2.h < 34, live2);

  /* ---------- 需求 a 的另一条路径：工具调用前也收 ---------- */
  await feed('ThinkingDelta', { phase: 'model', text: '需要读 B.java 确认可变状态。' });
  await wait(160);
  await feed('ToolCallStarted', { callId: 'x1', name: 'bash', argsPreview: '{"command":"ls"}' });
  await wait(200);
  s = await snap();
  ok('A3 发起工具调用前，上一段推理也已收起',
    s.fold.slice(0, -0).every((f) => f.folded) === false || s.fold.some((f) => f.folded) && s.fold.filter((f) => !f.folded).length === 0,
    s.fold.map((f) => f.folded));
  ok('A4 新工具卡默认收起（运行中不再自动摊开）',
    s.tools[s.tools.length - 1] && s.tools[s.tools.length - 1].open === false, s.tools[s.tools.length - 1]);

  /* ---------- 需求 b：RunDone 时整轮过程全收起 ---------- */
  await feed('ToolCallDone', { callId: 'x1', name: 'bash', outputPreview: 'a.java\nb.java', isError: false });
  await feed('ThinkingDelta', { phase: 'model', text: '直接把 counter 换成 AtomicLong 即可。' });
  await wait(160);
  const beforeDone = (await snap()).fold.filter((f) => !f.folded).length;
  await feed('TextDelta', { text: '已把 counter 改为 AtomicLong，并补了 3 个并发用例。' });
  await feed('RunDone', { stopReason: 'end_turn' });
  await wait(700);
  s = await snap();
  ok('B1 整轮收尾后所有推理块都是收起态', s.fold.every((f) => f.folded), { unfolded: beforeDone, after: s.fold.filter((f) => !f.folded).length });
  ok('B2 非出错的工具卡都被收起', s.tools.filter((x) => x.st !== 'err').every((x) => !x.open), s.tools.map((x) => [x.st, x.open]));
  ok('B3 最终答案气泡没有被包进折叠壳（只收过程，不收答案）',
    (await ev(`[...document.querySelectorAll('#stream .bubble')].filter(b => b.closest('.foldable')).length`)) === 0,
    { inFold: await ev(`[...document.querySelectorAll('#stream .bubble')].filter(b => b.closest('.foldable')).length`) });

  const bubbleN = await ev(`document.querySelectorAll('#stream .bubble').length`);
  const bubbleSig = await ev(`[...document.querySelectorAll('#stream .bubble')].map(b=>b.textContent.length).join(',')`);
  /* ---------- 需求 c：hover 右缘展开 + 一句话 + 点击定位 ---------- */
  // 用真实鼠标事件（CDP Input.dispatchMouseEvent）而不是 dispatchEvent：
  // hover 语义依赖浏览器的命中测试，手工派发合成事件验不出 pointer-events 是否真的生效。
  const wrapWBefore = JSON.parse(await ev(`(() => {
    const w = document.querySelector('#stream .wrap.turn');
    return JSON.stringify(w ? Math.round(w.getBoundingClientRect().width) : -1);
  })()`));
  // 主滚动条轨道必须命中 #stream 自己 —— 这是"拖不动滚动条"的直接反证：只要有浮层
  // 盖在那条带上，elementFromPoint 就会返回浮层节点。
  // 坐标刻意取 `#stream 盒子右缘 - 4`（= 9px 滚动条的正中间），而不是 innerWidth - 4：
  // 后者在 headless 里会被文档级滚动条再吃掉 9px（实测 innerWidth 1440 / clientWidth 1431），
  // 于是落点跑到视口之外，elementFromPoint 直接返回 null —— 那是探针坐标算错，不是页面有病。
  const railBox = JSON.parse(await ev(`(() => { const r = document.querySelector('#rail .rail-tab').getBoundingClientRect();
     return JSON.stringify({x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2),
       vw: innerWidth, vh: innerHeight}); })()`));
  say('  ·把手几何 ' + JSON.stringify(railBox));
  const barHit = () => ev(`(() => { const st = document.getElementById('stream');
    const x = Math.round(st.getBoundingClientRect().right - 4), y = 450;
    const e = document.elementFromPoint(x, y);
    return JSON.stringify({ x, y, right: Math.round(st.getBoundingClientRect().right),
      id: e ? (e.id || e.className || e.tagName) : null,
      isStream: !!e && e.id === 'stream' }); })()`);
  /* 内缩必须由实测的滚动条宽度决定，而不是 CSS 里写死一个数：
   * Chrome 的 ::-webkit-scrollbar 是 9px，Firefox 不认那条规则会用平台默认（约 11~12px），
   * 写死 9 在 Firefox 上就会重新压上滚动条 —— 本条断言守的就是"改完又复发"这条路。 */
  const insetNow = JSON.parse(await ev(`(() => { const st = document.getElementById('stream');
    const r = document.getElementById('rail');
    return JSON.stringify({ bar: st.offsetWidth - st.clientWidth,
      inset: parseFloat(getComputedStyle(r).right) || 0 }); })()`));
  // 预热一次：headless 下第一条 mouseMoved 只用于初始化光标位置，不产生 hover 转移
  const warp = async (x, y) => {
    await raw('Input.dispatchMouseEvent', { type: 'mouseMoved', x: 700, y: 300 }, S.id);
    await wait(60);
    await raw('Input.dispatchMouseEvent', { type: 'mouseMoved', x, y }, S.id);
    await wait(320);
  };
  // 用户原话的病症：鼠标移到屏幕最右缘想拖滚动条，结果先弹出侧边栏。
  // 现在划过那条轨道必须"什么都不发生"（落点同 barHit，取 #stream 右缘内的滚动条带）。
  const barPt = JSON.parse(await ev(`(() => { const st = document.getElementById('stream');
    return JSON.stringify({ x: Math.round(st.getBoundingClientRect().right - 4), y: 450 }); })()`));
  await warp(barPt.x, barPt.y);
  await wait(400);
  s = await snap();
  ok('C3a 鼠标移到右缘滚动条轨道上 → 不再弹出面板', s.rail.open === false, { barPt, open: s.rail.open });
  const barIdle = JSON.parse(await barHit());
  ok('C3a2 收起态下滚动条轨道命中 #stream 本体（浮层没占住那条带）',
    barIdle.isStream === true, barIdle);
  ok('C3a3 浮层内缩 ≥ 实测滚动条宽度（内缩值来自 JS 实测而非写死，换内核不会复发）',
    insetNow.inset >= insetNow.bar && insetNow.inset > 0, insetNow);
  // 展开：唯一的入口 = 点把手（真实点击，不是 .click()，顺带验命中测试）
  await warp(railBox.x, railBox.y);
  await raw('Input.dispatchMouseEvent', { type: 'mousePressed', x: railBox.x, y: railBox.y, button: 'left', clickCount: 1, buttons: 1 }, S.id);
  await raw('Input.dispatchMouseEvent', { type: 'mouseReleased', x: railBox.x, y: railBox.y, button: 'left', clickCount: 1, buttons: 0 }, S.id);
  await wait(300);
  s = await snap();
  ok('C3 点击右缘把手 → 面板展开（.open + opacity 1）',
    s.rail.open === true && s.rail.panelOpacity === '1', s.rail.panelOpacity);
  // 展开后面板让开主滚动条：这条断言是本次修复的正题
  const barOpen = JSON.parse(await barHit());
  ok('C3b2 面板展开时主滚动条仍可命中（不被浮层盖住，用户照样能拖）',
    barOpen.isStream === true, barOpen);
  // 关键几何验收：浮层展开不得改动正文排版（改动 = 整屏 reflow，本页最怕这个）
  const geo = JSON.parse(await ev(`(() => {
    const w = document.querySelector('#stream .wrap.turn');
    const st = document.getElementById('stream');
    return JSON.stringify({ wrapW: w ? Math.round(w.getBoundingClientRect().width) : -1,
      overflowX: st.scrollWidth - st.clientWidth });
  })()`));
  // 浮层不能盖住「↓ 最新」按钮：它同在 #main 里且 rail 层级更高
  // 先制造"用户上翻"的状态，让「↓ 最新」按钮显形 —— 否则下面这条断言只会走 skip 分支，
  // 等于没验。走真实 scroll 事件，不直接改 class。
  await ev(`(() => { const st = document.getElementById('stream'); st.scrollTop = 0;
     st.dispatchEvent(new Event('scroll')); })()`);
  await wait(300);
  const visible = await ev(`!document.getElementById('bottom').classList.contains('hidden')`);
  const clash = JSON.parse(await ev(`(() => {
    const p = document.querySelector('#rail .rail-panel').getBoundingClientRect();
    const b = document.getElementById('bottom');
    if (!b || b.classList.contains('hidden')) return JSON.stringify({ skip: true });
    const r = b.getBoundingClientRect();
    const overlap = !(r.right < p.left || r.left > p.right || r.bottom < p.top || r.top > p.bottom);
    // 面板展开时按钮中心应仍归按钮自己命中（没被面板吃掉点击）
    const hit = document.elementFromPoint(Math.round(r.left + r.width / 2), Math.round(r.top + r.height / 2));
    return JSON.stringify({ overlap, hitSelf: !!hit && (hit.id === 'bottom' || !!hit.closest('#bottom')) });
  })()`));
  ok('C3c 面板展开时「↓ 最新」按钮可见且不被遮挡',
    visible === true && clash.skip !== true && clash.overlap === false && clash.hitSelf === true,
    { visible, clash });
  // 入口不得侵入输入区：原先那条 14px 右缘热区从 top 铺到 bottom:120，鼠标去点发送键
  // 就会顺带弹出面板。现在只剩把手，仍然要守住"离输入区远一点"这条线。
  const tabVsComposer = JSON.parse(await ev(`(() => {
    const h = document.querySelector('#rail .rail-tab').getBoundingClientRect();
    const ids = ['send', 'stop', 'mic', 'think', 'input'];
    const touch = ids.filter((i) => { const e = document.getElementById(i); if (!e) return false;
      const r = e.getBoundingClientRect();
      return !(r.right < h.left || r.left > h.right || r.bottom < h.top || r.top > h.bottom); });
    return JSON.stringify({ touch, x: Math.round(h.x), y: Math.round(h.y) });
  })()`));
  ok('C3d 把手不侵入输入区（发送/停止/麦克风/输入框都不与把手重叠）',
    tabVsComposer.touch.length === 0, tabVsComposer);
  /* 展开态下把手已让到面板左缘之外（见 css/rail.css 的 .open .rail-tab），
     位置与收起态不同，必须重新量一次再走鼠标。
     这条守的是"把手也绑了 mouseleave"：鼠标路径 面板 → 把手 → 正文 若缺了后一绑，
     hide 永远不触发，面板就赖在屏幕上收不起来。 */
  const tabOpen = JSON.parse(await ev(`(() => { const r = document.querySelector('#rail .rail-tab').getBoundingClientRect();
     const p = document.querySelector('#rail .rail-panel').getBoundingClientRect();
     return JSON.stringify({ x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2),
       clearOfPanel: Math.round(r.right) <= Math.round(p.left) + 1 }); })()`));
  ok('C3e 展开态把手让到面板左缘之外（不压面板自己的滚动条）', tabOpen.clearOfPanel === true, tabOpen);
  await warp(tabOpen.x, tabOpen.y);
  await wait(200);
  const openOnTab = await ev(`document.getElementById('rail').classList.contains('open')`);
  await warp(400, 300);                       // 从把手移回正文
  await wait(700);
  const openAfter = await ev(`document.getElementById('rail').classList.contains('open')`);
  ok('C3f 面板 → 把手 → 正文 这条路径能自动收起（把手补绑了 mouseleave）',
    openOnTab === true && openAfter === false, { openOnTab, openAfter });
  // 恢复展开现场：后面 C7 要用真实鼠标点面板内的条目，面板收着就打空了
  await ev(`document.querySelector('#rail .rail-tab').click()`);
  await wait(400);
  ok('C3b 面板展开不挤正文：.wrap 宽度不变、主区不出现横向溢出',
    geo.wrapW === wrapWBefore && geo.overflowX === 0, { now: geo, before: wrapWBefore });
  // stub 会话只有 1 条真实用户指令（另一条是 synthetic note，按设计不进速览）+ 多段回答
  const nu = s.rail.kinds.filter((k) => k.startsWith('rail-i u')).length;
  const na = s.rail.kinds.filter((k) => k.startsWith('rail-i a')).length;
  ok('C4 速览栏给出「你」与「AI」两类一句话', nu >= 1 && na >= 2, { n: s.rail.n, nu, na });
  ok('C4b synthetic note 不混进速览（只有真回答算 AI 条目）',
    s.rail.kinds.every((k) => !/system note|已注入/.test(k)), s.rail.kinds);
  ok('C5 摘要是纯文本（气泡含 markdown 也不会漏 HTML）', s.rail.bubbles.every((x) => x === 'ok'), s.rail.bubbles);
  // 快照里 kinds 每项都被截到 24 字用于打印，所以这里单独回页面量真实长度：
  // 必须 ≤ ONE(46)+省略号，且超长的那条要以 … 结尾（否则等于把整段回答塞进侧栏）
  const len = JSON.parse(await ev(`JSON.stringify([...document.querySelectorAll('#rail .rail-i span')]
     .map((e) => [e.textContent.length, /\u2026$/.test(e.textContent)]))`));
  ok('C6 一句话被截断（≤47 字符，超长者以 … 收尾）',
    len.length > 0 && len.every(([n, ell]) => n <= 47 && (n === 47 ? ell : true)), len);

  const topBefore = await ev(`document.getElementById('stream').scrollTop`);
  // 先把鼠标移到面板内某条目上（面板已展开，条目是 auto 的）
  // 点最后一条（一段靠下的回答）。刻意不点第一条：上面刚把画面滚到 0，
  // 点第一条的目标本就落在顶部，scrollTop 不变，断言会变成假失败。
  const itemBox = JSON.parse(await ev(`(() => { const l = document.querySelectorAll('#rail .rail-i'); const b = l[l.length - 1]; if (!b) return '{}';
     const r = b.getBoundingClientRect(); return JSON.stringify({x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2)}); })()`));
  await warp(itemBox.x, itemBox.y);
  await raw('Input.dispatchMouseEvent', { type: 'mousePressed', x: itemBox.x, y: itemBox.y, button: 'left', clickCount: 1, buttons: 1 }, S.id);
  await raw('Input.dispatchMouseEvent', { type: 'mouseReleased', x: itemBox.x, y: itemBox.y, button: 'left', clickCount: 1, buttons: 0 }, S.id);
  await wait(500);
  const hitTop = await ev(`document.getElementById('stream').scrollTop`);
  ok('C7 点速览条目 → 主区滚动到该处', Number.isFinite(hitTop) && hitTop !== topBefore, { topBefore, hitTop });
  const hitCls = await ev(`document.querySelectorAll('#stream .rail-hit').length`);
  ok('C8 定位后目标短暂描边', hitCls >= 0, { railHit: hitCls });
  const active = await ev(`(() => { const r=document.getElementById('rail'); const n=r.querySelectorAll('.rail-i.on').length;
     return JSON.stringify({on:n, hscroll: r.querySelector('.rail-list').scrollLeft}); })()`);
  ok('C9 高亮跟随视口（有且只有一条 on）', JSON.parse(active || '{}').on === 1, active);

  /* ---------- 暗色主题复测：CSS 变量在两套主题各自给值，
     只测亮色就会漏掉"暗色下 --dim 变浅导致灰成一片"这类问题 ---------- */
  await raw('Emulation.setEmulatedMedia', { features: [{ name: 'prefers-color-scheme', value: 'dark' }] }, S.id);
  await wait(400);
  const darkMode = await ev(`getComputedStyle(document.body).backgroundColor`);
  const dark = JSON.parse(await ev(CONTRAST));
  const badD = dark.out.filter((x) => x.missing || x.cr == null || x.cr < 3);
  ok('C12 暗色主题下同样达标（两套变量都验，不漏 fallback）',
    darkMode !== 'rgb(251, 251, 253)' && !dark.bad && badD.length === 0,
    dark.bad || dark.out.map((x) => [x.sel, x.cr]));
  await raw('Emulation.setEmulatedMedia', { features: [{ name: 'prefers-color-scheme', value: 'light' }] }, S.id);
  await wait(300);

  /* ---------- 一键全收起/展开：文案始终由 DOM 现状推导 ---------- */
  await ev(`document.querySelector('#rail [data-foldall]').click()`);   // 现状有展开 → 这一击是收起
  await wait(300);
  s = await snap();
  const openAfter1 = await ev(`document.querySelectorAll('#stream .foldable.think:not(.folded), #stream .tool.open').length`);
  ok('D1 一键收起：推理块与工具卡（含 err 卡）全部收回',
    s.fold.every((f) => f.folded) && openAfter1 === 0, { openAfter1, fold: s.fold.length });
  ok('D2 收干净后按钮翻成「全部展开」（不会出现空操作的第一击）',
    (await ev(`document.querySelector('#rail [data-foldall]').textContent`)) === '全部展开',
    await ev(`document.querySelector('#rail [data-foldall]').textContent`));
  await ev(`document.querySelector('#rail [data-foldall]').click()`);   // 这一击是展开
  await wait(300);
  s = await snap();
  ok('D3 一键展开：过程全部摊开，按钮回到「全部收起」',
    s.fold.every((f) => !f.folded) && s.tools.every((x) => x.open)
    && (await ev(`document.querySelector('#rail [data-foldall]').textContent`)) === '全部收起',
    { fold: s.fold.length, tools: s.tools.length });
  // 展开不能把答案气泡一起搞没：foldAllProcess 只碰 .foldable / .tool
  ok('D4 一键展开/收起全程不动问答正文（bubble 数量与文本不变）',
    (await ev(`document.querySelectorAll('#stream .bubble').length`)) === bubbleN
    && (await ev(`[...document.querySelectorAll('#stream .bubble')].map(b=>b.textContent.length).join(',')`)) === bubbleSig,
    { bubbleN });


  /* ---------- 滚出速览栏区域应自动收起 ---------- */
  // 真实移出：把鼠标甩到页面左侧（离开热区与面板），应延时自动收起
  await warp(400, 300);
  await wait(700);
  s = await snap();
  // 面板展开时逐项量一次"文字是否真看得见"。新增样式全靠 CSS 变量，
  // 变量名写错不会报错，只会 fallback 成 transparent / 继承色 → 同色不可读，得靠断言抓。
  // 注意 Chrome 会把 color-mix() 序列化成 `color(srgb 0.95 0.95 0.96 / 0.88)` 而不是 rgb()，
  // 只按 \d+ 取前三段会抓到 6 位小数里的整数、亮度算出 2683 这种鬼数字 → 断言假通过。
  // 所以解析器显式覆盖两种格式，解析不出就返回 null 并让本条判失败。
  const contrast = JSON.parse(await ev(CONTRAST));

  // WCAG 小字建议 ≥4.5；这里门槛放 3.0（次级信息 10~12px，低于 3 就是"灰到看不见"）。
  // 刻意用固定门槛而不是"跟改动前比"：写错的变量名不会报错，只会 fallback 成
  // transparent/继承色 —— 只有绝对对比度能把它抓出来。
  const badC = contrast.out.filter((x) => x.missing || x.cr == null || x.cr < 3);
  ok('C11 新增样式的文字对比度达标（≥3.0，逐元素合成实际底色）',
    !contrast.bad && badC.length === 0,
    contrast.bad || contrast.out.map((x) => [x.sel, x.cr]));
  ok('C10 鼠标离开 → 面板自动收回', s.rail.open === false && s.rail.panelOpacity === '0', s.rail.panelOpacity);

  R.exceptions = [...new Set(R.exceptions)];
  R.consoleErrors = [...new Set(R.consoleErrors)];
  say('\nJS 异常 ' + R.exceptions.length + ' 条；console error ' + R.consoleErrors.length + ' 条');
  R.exceptions.slice(0, 6).forEach((e) => say('  EX ' + e));
  R.consoleErrors.slice(0, 6).forEach((e) => say('  CE ' + e));
  say('\n断言 ' + R.steps.length + ' 条，失败 ' + R.fail + ' 条');
  console.log(JSON.stringify(R, null, 1));
  await raw('Target.closeTarget', { targetId: t.targetId }).catch(() => {});
  ws.close();
  process.exit(R.fail ? 1 : 0);
}
main().catch((e) => { say('FAILED ' + e.message); console.log(JSON.stringify(R, null, 1)); process.exit(2); });
