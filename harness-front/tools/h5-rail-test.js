/* 速览栏「全量轮次索引」的行为验收（分页场景的核心回归）。
 *
 * 要验的病症：分页上线后首屏只渲染最新 8 轮，速览就只剩那 8 轮，且一轮里几百条
 * 工具回传（Role=USER + toolCallId）都不是"提问"，于是侧栏只剩几条 AI、一条「你」都没有
 * —— 用户报的现象是"刷新后历史问答全没了"。
 *
 * 因此本测试全部围绕 12 轮 × 每轮 1 提问 + 3 工具往返 的假会话（STUB_PAGE=1 的 h5-stub）：
 * 首屏只渲染第 5~12 轮，第 1~4 轮只在 /api/rail 索引里。
 * 跑法：node tools/h5-rail-test.js <devtoolsPort> <stubBase> [等待ms]
 *   例：STUB_PAGE=1 node tools/h5-stub.js 8792 &
 *       node tools/h5-rail-test.js 9333 http://127.0.0.1:8792 4000
 * 另跑老后端降级：   STUB_PAGE=1 STUB_NO_RAIL=1 node tools/h5-stub.js 8793 &
 *       node tools/h5-rail-test.js 9333 http://127.0.0.1:8793 4000 degraded
 * 再跑"字节闸门裁页"档（复现真实病症：首屏那一页 0 条真提问、页首是工具回传续块）：
 *       STUB_PAGE=1 STUB_MAXBYTES=6000 node tools/h5-stub.js 8795 &
 *       node tools/h5-rail-test.js 9333 http://127.0.0.1:8795 4000 trim */
const [, , portArg, BASE, waitArg, modeArg] = process.argv;
const PORT = portArg || 9333, WAIT = Number(waitArg || 4000);
const DEGRADED = modeArg === 'degraded', TRIM = modeArg === 'trim', INJECT = modeArg === 'inject';
const say = (m) => process.stderr.write(m + '\n');
const R = { url: BASE, mode: DEGRADED ? 'degraded' : (TRIM ? 'trim' : (INJECT ? 'inject' : 'paged')), steps: [], exceptions: [], consoleErrors: [], fail: 0 };

/* 一次取回速览栏的完整现场（条目 / 影子条目 / 状态行 / 已渲染轮次） */
const SNAP = `(() => {
  const list = document.querySelector('#rail .rail-list');
  const ft = document.querySelector('#rail .rail-ft');
  const items = list ? [...list.querySelectorAll('.rail-i')] : [];
  return JSON.stringify({
    n: items.length,
    ghost: items.filter((b) => b.classList.contains('ghost')).length,
    u: items.filter((b) => b.classList.contains('u')).length,
    a: items.filter((b) => b.classList.contains('a')).length,
    seqs: items.map((b) => b.dataset.s || ''),
    texts: items.map((b) => (b.textContent || '').trim().replace(/^(你|AI)/, '$1:')),
    onCls: items.filter((b) => b.classList.contains('on')).length,
    ft: ft ? (ft.textContent || '') : '(missing)',
    ftHidden: ft ? ft.classList.contains('hidden') : null,
    domTurns: [...document.querySelectorAll('#stream .wrap.turn')].map((t) => t.dataset.seq || '?'),
    streamScrollTop: document.getElementById('stream').scrollTop,
    streamH: document.getElementById('stream').scrollHeight,
  });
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
      R.exceptions.push(String((d.exception && (d.exception.description || d.exception.value)) || d.text).split('\n')[0].slice(0, 200));
    } else if (m.method === 'Log.entryAdded' && m.params.entry.level === 'error') {
      const t = String(m.params.entry.text).split('\n')[0];
      if (!/Failed to load resource|status of 4\d\d|status of 5\d\d/.test(t)) R.consoleErrors.push(t.slice(0, 200));
    }
  };
  const t = await raw('Target.createTarget', { url: 'about:blank' });
  const a = await raw('Target.attachToTarget', { targetId: t.targetId, flatten: true });
  S.id = a.sessionId;
  const ev = async (expr) => {
    const r = await raw('Runtime.evaluate', { expression: expr, returnByValue: true, awaitPromise: true }, S.id);
    if (r.exceptionDetails) return 'EVAL_THROW ' + String(r.exceptionDetails.text || '').slice(0, 140);
    return r.result && r.result.value;
  };
  const snap = async () => JSON.parse(await ev(SNAP) || '{}');
  const ok = (label, cond, detail) => {
    R.steps.push({ label, pass: !!cond, detail });
    if (!cond) { R.fail++; say('  FAIL ' + label + '  ' + JSON.stringify(detail)); } else say('  PASS ' + label + (detail !== undefined ? '  ' + JSON.stringify(detail) : ''));
  };
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  /** 轮询直到条件成立（条目数、状态行这些异步落地的东西不能靠固定 sleep 猜）。 */
  const until = async (expr, ms) => {
    for (let i = 0; i < (ms || 8000); i += 250) {
      const r = await ev(`(() => { try { return !!(${expr}); } catch (e) { return false; } })()`);
      if (r === true) return true;
      await wait(250);
    }
    return false;
  };
  const hover = async (sel) => {
    const b = JSON.parse(await ev(`(() => { const e = document.querySelector(${JSON.stringify(sel)});
      if (!e) return '{}'; const r = e.getBoundingClientRect();
      return JSON.stringify({ x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) }); })()`));
    if (!b.x) return false;
    await raw('Input.dispatchMouseEvent', { type: 'mouseMoved', x: b.x, y: b.y }, S.id);
    return true;
  };

  await raw('Page.enable', {}, S.id);
  await raw('Log.enable', {}, S.id);
  await raw('Runtime.enable', {}, S.id);
  await raw('Emulation.setDeviceMetricsOverride', { width: 1440, height: 900, deviceScaleFactor: 1, mobile: false }, S.id);
  await raw('Page.navigate', { url: BASE + '/index.html' }, S.id);
  await wait(WAIT);

  /* ---------- 首屏：分页只渲染 8 轮 ---------- */
  let s = await snap();
  ok('P1 首屏确实只渲染了部分轮次（分页窗口生效，不是全量）',
    s.domTurns.length > 0 && s.domTurns.length < 12, { domTurns: s.domTurns });
  // 病症的直接反证：分页后速览条目仍覆盖全部轮次
  if (!DEGRADED) {
    ok('P2 速览条目覆盖全部 12 轮（不受渲染窗口封顶）', s.n === 24, { n: s.n, u: s.u, a: s.a });
    ok('P3 每轮都有「你」那一行（提问不再丢失，这是用户报的主症状）', s.u === 12, { u: s.u, a: s.a });
    if (TRIM) {
      // 病症本体：字节闸门把提问挤到上一页，首屏那一页整页都是工具回传（observation
      // 不进 DOM），于是 DOM 侧算不出任何「你」行 —— 用户看到的正是"人的提问都没了"。
      const domU = Number(await ev(`document.querySelectorAll('#stream .wrap.turn .msg.user').length`));
      const railU = Number(await ev(`document.querySelectorAll('#rail .rail-i.u').length`));
      ok('P3t 病症已复现：首屏 DOM 里一条提问气泡都没有', domU === 0, { domU });
      ok('P4t 但速览仍列出全部 12 个提问（由索引补齐，不是靠 DOM）', railU === 12, { railU, domU });
      ok('P5t 补齐的行是可点回源（带轮首 seq 的影子行）',
        Number(await ev(`document.querySelectorAll('#rail .rail-i.u[data-s]').length`)) >= 12,
        { backfilled: await ev(`document.querySelectorAll('#rail .rail-i.u[data-s]').length`) });
      ok('P6t 补齐不产生重复轮次', new Set(s.texts).size === s.n, { n: s.n, uniq: new Set(s.texts).size });
    }
    if (INJECT) {
      /* 病症（实测 web-1797933187331）：/api/rail 若按 UI 轨 turnStart 切轮，一条引擎注入
       * （doom 提醒 / 压缩 marker / 子任务报告）就会被切成独立索引行 —— 而前端 buildTurns
       * 靠 isEngineInject 让它就地留在上一轮、绝不开新 .wrap.turn。结果两个症状：
       *  ① 侧栏把引擎机制列成"你：[harness-j 防死循环提醒]…"（用户原话：那不是我的话语）；
       *  ② 点它时 reveal() 找不到 data-seq=该注入 的宿主，空翻到库底后报"已翻了 24 页仍未到"。
       * 修法是索引改用真人轮判据（ServeCommand.isRailTurnStart），此档把契约钉住。 */
      const leak = await ev(`(() => {
        const items = [...document.querySelectorAll('#rail .rail-i')];
        return JSON.stringify({
          engine: items.filter((b) => /防死循环|What did we do so far/.test(b.textContent || '')).length,
          n: items.length,
        });
      })()`);
      const gInj = JSON.parse(leak || '{}');
      ok('I1 引擎注入不进速览（侧栏不得出现非用户话语）', gInj.engine === 0, leak);
      ok('I2 注入那一轮仍只出两条（提问 + 最终答案，中途注入不切断该轮）',
        s.n === 24 && s.u === 12, { n: s.n, u: s.u, a: s.a });
    }
    // 未渲染轮次必须都以影子条目出现；已渲染轮数由裁页强度决定，故按差值算而不是硬编码。
    // （trim 档里 DOM 那一轮缺「你」行，提问仍由索引补成影子行 → 数量会多于差值，
    //  那条形态由 P4t 专门断言，这里只守"覆盖全部轮次"的下界。）
    ok('P4 未渲染的轮次以影子条目列出', s.ghost >= 2 * (12 - s.domTurns.length), { ghost: s.ghost, n: s.n, dom: s.domTurns.length });
    ok('P5 影子条目带轮首 seq（点击时靠它翻页定位）',
      s.seqs.filter((x) => x).length === s.ghost, s.seqs.filter((x) => x));
    ok('P6 状态行报出索引进度', /共|已索引|加载/.test(s.ft) && !s.ftHidden, s.ft);
    // 双轨合并最容易出的错：同一轮既出 DOM 条目又出影子条目 → 看着像重复轮次
    ok('P7 无重复轮次（12 轮恰好 24 行，DOM 与索引不重叠）',
      new Set(s.texts).size === s.n, { n: s.n, uniq: new Set(s.texts).size });
    // 顺序必须与文档顺序一致：影子的 seq 全部小于已渲染轮的 seq，故影子排在前面
    const nums = s.seqs.filter((x) => x).map(Number);
    ok('P8 条目顺序按轮次递增（点第 3 条不会跳到会话末尾）',
      nums.length > 1 && nums.every((x, i) => i === 0 || x >= nums[i - 1]), { ghostSeqs: nums, domTurns: s.domTurns });
  } else {
    // 老后端（STUB_PAGE=1 + STUB_NO_RAIL=1）：历史照旧分页只渲染 8 轮，但没有索引接口。
    // 必须优雅降级成"只列已渲染轮次"并如实说明，而不是静默装作一切正常。
    ok('P2d 后端无索引接口时速览仍可用（列出已渲染的 8 轮）', s.n >= 8 && s.domTurns.length < 12, { n: s.n, dom: s.domTurns.length });
    ok('P3d 降级态没有影子条目（不列出点不动的空行）', s.ghost === 0, { ghost: s.ghost });
    ok('P4d 降级态状态行点明\"后端过旧\"而非含糊的无响应（否则用户会去刷页面）',
      /后端版本过旧/.test(s.ft) && /api\/rail/.test(s.ft), s.ft);
    ok('P5d 降级不影响页面其它部分（无 JS 异常）', R.exceptions.length === 0, R.exceptions.slice(0, 3));
  }

  /* ---------- 展开面板（点右缘把手；hover 右缘已不再弹出，见 css/rail.css） ---------- */
  const click = async (sel) => {
    const b = JSON.parse(await ev(`(() => { const e = document.querySelector(${JSON.stringify(sel)});
      if (!e) return '{}'; const r = e.getBoundingClientRect();
      return JSON.stringify({ x: Math.round(r.left + r.width / 2), y: Math.round(r.top + r.height / 2) }); })()`));
    if (!b.x) return false;
    await raw('Input.dispatchMouseEvent', { type: 'mouseMoved', x: b.x, y: b.y }, S.id);
    await raw('Input.dispatchMouseEvent', { type: 'mousePressed', x: b.x, y: b.y, button: 'left', clickCount: 1, buttons: 1 }, S.id);
    await raw('Input.dispatchMouseEvent', { type: 'mouseReleased', x: b.x, y: b.y, button: 'left', clickCount: 1, buttons: 0 }, S.id);
    return true;
  };
  ok('X0 展开面板（真实点击把手，不吃 .click() 后门）', await click('#rail .rail-tab'), '');
  await wait(600);
  const open = await ev(`document.getElementById('rail').classList.contains('open')`);
  ok('X1 点击把手 → 面板展开', open === true, open);
  const notClamp = JSON.parse(await ev(`(() => { const p = document.querySelector('#rail .rail-panel').getBoundingClientRect();
    const w = document.querySelector('#stream .wrap'); return JSON.stringify({ pw: Math.round(p.width), wrapW: w ? Math.round(w.getBoundingClientRect().width) : 0 }); })()`));
  ok('X2 面板展开不挤正文（.wrap 宽度不变）', notClamp.pw > 100 && notClamp.wrapW === 820, notClamp);

  if (!DEGRADED) {
    /* ---------- 点影子条目 → 按需翻页把那轮接进文档并定位 ----------
     * 取"离已渲染窗口最近的那条影子行"：它只需翻 1~2 页。刻意不去点最老那条 ——
     * 相隔几十页时必然撞上 §4.2 的 MAX_PAGES 熔断，那是保护机制在正常工作，
     * 拿它当"定位失败"来断言只会测出一条假红。不可达时的诚实提示由 S10 单独验。 */
    const pick = await ev(`(() => { const b = [...document.querySelectorAll('#rail .rail-i.ghost.u')].pop();
      return b ? JSON.stringify({ s: b.dataset.s || '', t: b.textContent.trim() }) : ''; })()`);
    const tgt = JSON.parse(pick || '{}');
    const before = await snap();
    ok('S2 存在可点的影子条目', !!tgt.s, tgt);
    /* S10 新增样式的文字对比度（此时影子行必然还在，S3 之后就被翻成 DOM 行了）。
     * 变量名写错不会报错、只会 fallback 成 transparent，只有绝对对比度抓得出来。 */
    const cr = JSON.parse(await ev(`(() => {
  const toRGB = (c) => { const s = String(c).trim(); if (s === 'transparent') return null;
    const h = s.match(/#([0-9a-f]{6})/i);
    if (h) return [parseInt(h[1].slice(0,2),16), parseInt(h[1].slice(2,4),16), parseInt(h[1].slice(4,6),16)];
    const n = (s.match(/[0-9]*\\.?[0-9]+/g) || []).map(Number); if (!n.length) return null;
    if (s.indexOf('srgb') >= 0) return n.slice(0,3).map((v) => Math.round(v*255));
    return n.length >= 3 ? n.slice(0,3) : null; };
  const alpha = (s) => { const x = String(s);
    if (x.indexOf('/') < 0) { const n = x.match(/[0-9.]+/g) || []; return n.length === 4 ? +n[3] : 1; }
    const m = x.slice(x.indexOf('/') + 1).match(/[0-9]*\\.?[0-9]+/); return m ? +m[0] : 1; };
  const lum = (c) => { const f = c.map((v) => { const s = v/255; return s <= .03928 ? s/12.92 : Math.pow((s+.055)/1.055, 2.4); });
    return .2126*f[0] + .7152*f[1] + .0722*f[2]; };
  const ROOT = toRGB(getComputedStyle(document.documentElement).backgroundColor) || [13,13,16];
  const over = (fg,a,bg) => fg.map((v,k) => v*a + bg[k]*(1-a));
  const effBg = (el) => { const L = [];
    for (let n = el; n; n = n.parentElement) { const c = getComputedStyle(n).backgroundColor;
      if (!c || c === 'transparent') continue; const rgb = toRGB(c); if (!rgb) continue;
      const a = alpha(c); L.push([rgb,a]); if (a > .99) break; }
    let bg = ROOT;
    for (let i = L.length - 1; i >= 0; i--) { const rgb = L[i][0], a = L[i][1]; if (a <= .001) continue; bg = over(rgb,a,bg); }
    return bg; };
  const out = [];
  for (const sel of ['#rail .rail-i.ghost', '#rail .rail-i.ghost i', '#rail .rail-ft']) {
    const e = document.querySelector(sel); if (!e) { out.push({ sel, missing: true }); continue; }
    const cs = getComputedStyle(e), fg = toRGB(cs.color);
    if (!fg) { out.push({ sel, color: cs.color, cr: null }); continue; }
    const fa = alpha(cs.color) * (parseFloat(cs.opacity) || 1);
    const bg = effBg(e), ink = fa >= .999 ? fg : over(fg, fa, bg);
    out.push({ sel, cr: +((Math.max(lum(ink), lum(bg)) + .05) / (Math.min(lum(ink), lum(bg)) + .05)).toFixed(2) });
  }
  return JSON.stringify(out);
})()`));
    ok('S10 影子条目/状态行对比度达标（≥3.0，沿祖先链合成实际底色）',
      cr.every((x) => !x.missing && x.cr != null && x.cr >= 3), cr);
    await ev(`(() => { const b = [...document.querySelectorAll('#rail .rail-i.ghost.u')].pop(); b.click(); })()`);
    const landed = await until(`document.querySelector('#stream .wrap.turn[data-seq="${tgt.s}"]') !== null`, 12000);
    await wait(700);
    const after = await snap();
    ok('S3 点影子条目 → 自动翻更早页把该轮接进 DOM（seq=' + tgt.s + '）', landed, { target: tgt.s, domTurns: after.domTurns.length });
    ok('S4 接进来后滚动定位到该轮并描边',
      Number(await ev(`document.querySelectorAll('#stream .rail-hit').length`)) >= 1, { hit: await ev(`document.querySelectorAll('#stream .rail-hit').length`) });
    ok('S5 翻页后条目总数不变（该轮的影子行被 DOM 行替换，不重不漏）',
      after.n === before.n, { before: before.n, after: after.n, ghost: after.ghost });
    ok('S6 翻页后该轮不再是影子行',
      Number(await ev(`document.querySelectorAll('#rail .rail-i.ghost[data-s="${tgt.s}"]').length`)) === 0,
      { left: await ev(`document.querySelectorAll('#rail .rail-i.ghost[data-s="${tgt.s}"]').length`) });
    ok('S7 连续点击更早的影子条目仍能到位（游标不空转）',
      await until(`document.querySelectorAll('#stream .wrap.turn').length > ${before.domTurns.length}`, 12000),
      { from: before.domTurns.length, to: after.domTurns.length });
    /* S1 双轨摘要一致：同一轮接进 DOM 后，条目文案必须与刚才那行影子条目逐字相同。
     * 否则侧栏会在翻页前后各写一句话（前端 oneLine() 与后端 railLead() 口径漂移的现场）。
     * 压句子的规则直接 import 页面自己的 rail.js 来跑，绝不在测试里重抄一遍正则——
     * 重抄就等于测了个"两份实现互相一致"，真正的口径漂移正好测不出来。 */
    const domText = await ev(`(() => {
      const t = document.querySelector('#stream .wrap.turn[data-seq="${tgt.s}"]');
      if (!t) return '';
      const b = t.querySelector('.msg.user .bubble');
      return b ? b.textContent.trim() : '';
    })()`);
    const domOne = await ev(`(async () => { const m = await import('/js/rail.js');
      return m.oneLine(${JSON.stringify(domText)}.slice(0, m.LEAD)); })()`);
    ok('S1 翻页前后该轮摘要一字不差（DOM 与索引同一口径）',
      !!tgt.t && !!domText && tgt.t.replace(/^你/, '') === domOne,
      { ghost: tgt.t, dom: domText, domOne });
    /* S11 熔断位不得拦住"用户明确点击"：§4.2 的 MAX_PAGES 是防 IntersectionObserver 自旋的，
     * 拿它挡速览定位就会出现"点一条靠前的提问永远到不了"。
     * 必须先 reload：前面几条用例已经把影子行翻成 DOM 行了，不重灌就没有"远处的轮次"可点，
     * 那条断言会被短路成空过（假绿）。reload 后置成已熔断再点最远那行，必须仍能翻进去 ——
     * 以后谁把 p.capped 加回硬判断，这条就红。 */
    await raw('Page.navigate', { url: BASE + '/index.html' }, S.id);
    await until(`document.querySelectorAll('#rail .rail-i.ghost.u').length > 0`, 10000);
    const s11 = await ev(`(async () => {
      const st = (await import('/js/state.js')).state;
      const g = [...document.querySelectorAll('#rail .rail-i.ghost.u')];
      // 取「最近的」影子行：它只差 1~2 页，只可能因为 capped 才点不动，正好隔离出要测的语义。
      // 最远那行在"每页只剩 4 条"的极端裁页下要 20+ 页，会撞上 §4.2 防 IO 自旋的 MAX_PAGES，
      // 那是另一套熔断，混进来就测不干净（实测 trim 档点 seq=1 就是这种情形）。
      const b = g[g.length - 1];
      if (!b) return JSON.stringify({ skipped: 'no ghost after reload' });
      st.pager.capped = true; st.pager.pages = 99;
      const cap0 = st.pager.capped, n0 = document.querySelectorAll('#stream .wrap.turn').length;
      const r = await import('/js/rail.js');
      // reveal 现返回 {ok, pages, floor}（要把"翻了几页/是否到底"带出去给 jump 说明），取 .ok
      const rv = await r.reveal(b.dataset.s);
      return JSON.stringify({ ok: rv.ok === true, seq: b.dataset.s, cap0, cappedAfter: st.pager.capped,
        turns0: n0, turns1: document.querySelectorAll('#stream .wrap.turn').length });
    })()`);
    const g11 = JSON.parse(s11 || '{}');
    ok('S11 已熔断状态下点速览条目仍能定位（熔断只拦自动翻页）',
      g11.ok === true && g11.cap0 === true && g11.cappedAfter === false && g11.turns1 > g11.turns0, s11);

    // S11 里 reload 过，快照必须重取：拿旧 after 断言"翻页后的顺序"就是在一件已经不存在的事上盖章。
    // 顺序不靠"影子行的 data-s"验（全渲染完就没有影子行了，会退化成空断言），
    // 而是直接验"条目顺序 == 文档顺序"：把每条 DOM 条目解析回它的节点，两两比位置。
    const final = await snap();
    const order = await ev(`(() => {
      const items = [...document.querySelectorAll('#rail .rail-i')];
      const ghosts = items.filter((b) => b.classList.contains('ghost')).map((b) => +b.dataset.s);
      const nodes = items.filter((b) => !b.classList.contains('ghost'))
        // 条目上的属性叫 data-r，节点上的属性叫 data-rid（rid() 写的 dataset.rid）—— 别混
        .map((b) => document.querySelector('#stream [data-rid="' + b.dataset.r + '"]'))
        .filter((n) => n && n.isConnected);
      let inDoc = 0;
      for (let i = 1; i < nodes.length; i++) {
        const d = nodes[i - 1].compareDocumentPosition(nodes[i]);
        if (d & Node.DOCUMENT_POSITION_FOLLOWING) inDoc++;
      }
      return JSON.stringify({ ghostSeqs: ghosts, domItems: nodes.length,
        inDoc, pairs: Math.max(0, nodes.length - 1) });
    })()`);
    const g8 = JSON.parse(order || '{}');
    ok('S8 全程翻页后条目顺序仍与文档顺序一致（点第 N 条必落到第 N 处）',
      g8.ghostSeqs.every((x, i) => !i || x >= g8.ghostSeqs[i - 1])
      && g8.inDoc === g8.pairs && new Set(final.texts).size === final.n,
      { ghostSeqs: g8.ghostSeqs, inDoc: g8.inDoc + '/' + g8.pairs, uniq: new Set(final.texts).size, n: final.n });
    ok('S9 全程无 JS 异常 / console error', R.exceptions.length === 0 && R.consoleErrors.length === 0,
      { ex: R.exceptions.slice(0, 3), ce: R.consoleErrors.slice(0, 3) });
  }

  /* ---------- 高亮跟滚：有影子条目时也不能把高亮抹空 ---------- */
  await ev(`document.getElementById('stream').scrollTop = 0`);
  await wait(500);
  let top = await snap();
  ok('G1 滚到最顶仍有且只有一条高亮（不回退到影子行导致全空）',
    top.onCls === 1, { onCls: top.onCls });
  await ev(`const s = document.getElementById('stream'); s.scrollTop = s.scrollHeight`);
  await wait(500);
  const bot = await snap();
  ok('G2 滚到底部高亮仍唯一', bot.onCls === 1, { onCls: bot.onCls });
    ok('G3 索引已到底时状态行给出总轮数',
      DEGRADED ? true : /共 \d+ 轮/.test(bot.ft), bot.ft);

    /* G6 两处"总轮数"必须相等 —— 本次 2A 的核心不变式。
     * 速览状态行「共 N 轮」取的是索引行数，分页器「已加载 X / Y 轮」的 Y 取 /api/history 的
     * totalTurns（= store.turnCount）。修前两者是 17 与 18：索引已切渲染轨而 turnCount 仍走
     * UI 轨，差的那 1 就是 doom-loop 注入伪轮。当时没有任何断言把这两个数放在一起比，
     * 所以矛盾一路活到用户截图报上来。谁再把两个判据改回不同轨，这条立刻红。 */
    if (!DEGRADED) {
      const g6 = JSON.parse(await ev(`(() => {
        const ft = (document.querySelector('#rail .rail-ft') || {}).textContent || '';
        const pg = (document.querySelector('#pager-hd .pager-info') || {}).textContent || '';
        const railN = (ft.match(/共 (\\d+) 轮/) || [])[1];
        // 分页器那句形如「已加载 97 / 97 条 · 12 / 12 轮」：条与轮两组数字都在里面，
        // 只能按「N / M 轮」取轮那一组（早先写成 /已加载 (\\d+)/ 抓到的是条数 97，
        // 与总轮数 12 比必然假红 —— 断言自己的解析也要防错）。
        const turnPair = pg.match(/(\\d+) \\/ (\\d+) 轮/) || [];
        const pageLoaded = turnPair[1], pageTot = turnPair[2];
        return JSON.stringify({ railN, pageTot, pageLoaded, ft, pg });
      })()`));
      ok('G6 速览「共 N 轮」== 分页器「/ Y 轮」（两处总数同源，不得差注入条数）',
        g6.railN != null && g6.pageTot != null && g6.railN === g6.pageTot, g6);
      // 分子不得超过分母（渲染轨是 UI 轨的子集，countTurns 与 turnCount 同轨后的必然结论）
      ok('G7 已加载轮数不超过总轮数（分子分母同轨）',
        g6.pageLoaded == null || Number(g6.pageLoaded) <= Number(g6.pageTot), g6);
    }

    /* ---------- 每轮最多两条（页边界劈轮的回归位） ----------
     * 真实会话一轮常被切成两个宿主（前半 + 尾巴）。若合并时只是把两组 rows 串起来，
     * 一轮就会出 3~4 条，且条目数随翻页次数一路涨（端到端实测 8 → 11）。
     * 不变式：轮次上限 = 索引行数，条目数 ≤ 2×轮数，「你」行 ≤ 轮数。 */
    const inv = JSON.parse(await ev(`(() => {
      const items = [...document.querySelectorAll('#rail .rail-i')];
      const u = items.filter((b) => b.classList.contains('u')).length;
      return JSON.stringify({
        items: items.length, u,
        turns: (document.querySelector('#rail .rail-ft').textContent.match(/(\\d+) 轮/) || [])[1] || items.length,
      });
    })()`));
    ok('G4 每轮最多两条（劈开的一轮不得重复出条目）',
      inv.u <= inv.turns && inv.items <= 2 * inv.turns, inv);
    /* ---------- 翻到库底 ≠ 故障（不许再喊"请刷新页面"） ----------
     * 点最老一轮后哨兵仍在顶部，IO 会再命中一次 before=1 → 必然空页。
     * 那是正常收口，报「游标未前进/请刷新」就是把成功说成坏了。 */
    const pagerTxt = String(await ev(`(document.querySelector('#pager-hd .pager-info') || {}).textContent || ''`));
    const capped = JSON.parse(await ev(`(async () => { const st = (await import('/js/state.js')).state;
      return JSON.stringify({ capped: st.pager.capped, hasMore: st.pager.hasMore, oldest: st.pager.oldest }); })()`));
    ok('G5 已翻到库底时不得报熔断/让用户刷新',
      !/熔断|请刷新/.test(pagerTxt) || capped.oldest > 1,
      { pagerTxt: pagerTxt.slice(0, 40), capped });
  /* ---------- I3/I4：注入形态的收尾断言（放在最后，因为它们会把影子行全部翻进 DOM） ----------
   * 挪到 S/G 系列之后：先前写在首屏那一段里，I4 逐条 reveal 掉了所有影子条目，
   * 后面 S2「存在可点的影子条目」就必然空过（测的是脚本顺序，不是被测代码）。 */
  if (INJECT) {
    const reachable = await ev(`(async () => {
      const r = await import('/js/rail.js');
      const ghosts = [...document.querySelectorAll('#rail .rail-i.ghost')].map((b) => b.dataset.s).filter(Boolean);
      const miss = [];
      for (const g of ghosts) {
        // reveal 现返回 {ok,...}；索引里的每个未渲染轮都必须翻得进去，否则就是一条死条目
        if (!r.turnBySeq(g, true) && !(await r.reveal(g)).ok) miss.push(g);
      }
      return JSON.stringify({ ghosts: ghosts.length, miss });
    })()`);
    ok('I4 索引里的每个未渲染轮都翻得到（无死条目）',
      reachable && JSON.parse(reachable).miss.length === 0, reachable);
    // 全部翻完后注入必已在 DOM 里：它应渲染成提示条、归属第 2 轮（轮首 seq=9），且没冒充「你」气泡
    const inDom = await ev(`(() => {
      const note = [...document.querySelectorAll('#stream .msg.note')].filter((n) => /防死循环/.test(n.textContent || ''));
      const fakeUser = [...document.querySelectorAll('#stream .msg.user .bubble')]
        .filter((n) => /防死循环/.test(n.textContent || '')).length;
      const wrap = note.length ? note[0].closest('.wrap.turn') : null;
      return JSON.stringify({ note: note.length, fakeUser, wrapSeq: wrap && wrap.dataset.seq });
    })()`);
    const gDom = JSON.parse(inDom || '{}');
    ok('I3 注入只渲染成提示条、不开新轮也不冒充「你」气泡',
      gDom.fakeUser === 0 && gDom.note >= 1 && gDom.wrapSeq === '9', inDom);
    // I5：注入不得让 DOM 多出一个 .wrap.turn（真人轮 12 个，UI 轨判据会数成 13）
    const nWrap = Number(await ev(`document.querySelectorAll('#stream .wrap.turn').length`));
    ok('I5 渲染窗口按真人轮分组（12 轮，注入不占宿主）', nWrap === 12, { nWrap });
  }
  R.exceptions = [...new Set(R.exceptions)];
  R.consoleErrors = [...new Set(R.consoleErrors)];
  say('\nJS 异常 ' + R.exceptions.length + ' 条；console error ' + R.consoleErrors.length + ' 条');
  R.exceptions.slice(0, 6).forEach((e) => say('  EX ' + e));
  R.consoleErrors.slice(0, 6).forEach((e) => say('  CE ' + e));
  say('\n[' + R.mode + '] 断言 ' + R.steps.length + ' 条，失败 ' + R.fail + ' 条');
  console.log(JSON.stringify({ mode: R.mode, fail: R.fail, steps: R.steps.map((x) => (x.pass ? 'ok ' : 'FAIL ') + x.label) }));
  await raw('Target.closeTarget', { targetId: t.targetId }).catch(() => {});
  ws.close();
  process.exit(R.fail ? 1 : 0);
}
main().catch((e) => { say('FAILED ' + e.message); console.log(JSON.stringify(R, null, 1)); process.exit(2); });
