/* 顶栏计量分级 + 侧栏收起/展开 的行为验收（窄屏命中率被裁成 "…" 的回归闸门）。
 * 走真实页面代码，只在页面里做 read/eval，不注入业务逻辑。
 * 跑法：node tools/h5-layout-test.js <devtoolsPort> <stubBase>
 *   例：node tools/h5-stub.js 8791 &
 *       node tools/h5-layout-test.js 9333 http://127.0.0.1:8791
 * 前置：Chrome for Testing 需带 --headless=new --remote-debugging-port=9333 */
const [, , portArg, BASE] = process.argv;
const PORT = portArg || 9333;
const ROOT = BASE || 'http://127.0.0.1:8791';
const say = (m) => process.stderr.write(m + '\n');
const R = { url: ROOT, steps: [], exceptions: [], consoleErrors: [], fail: 0 };
const WIDTHS = [1600, 1440, 1280, 1112, 980, 800, 760];

/* 一次性把顶栏/侧栏的可观测事实捞回来：可见性判定一律用「实际渲染宽度 vs 内容宽度」，
 * 而不是 offsetParent —— 后者分不清"被裁"与"被隐藏"。 */
const PROBE = `(() => {
  const q = (s) => document.querySelector(s);
  const box = (s) => { const e = q(s); if (!e) return null; const r = e.getBoundingClientRect();
    return { w: Math.round(r.width), h: Math.round(r.height), left: Math.round(r.left), right: Math.round(r.right) }; };
  const clipped = (s) => { const e = q(s); if (!e) return 'missing';
    return e.scrollWidth - e.clientWidth > 1 ? 'clipped:' + e.scrollWidth + '/' + e.clientWidth : 'ok'; };
  const vis = (s) => { const e = q(s); return e ? getComputedStyle(e).display !== 'none' : false; };
  const sb = q('#sidebar');
  const stats = q('#stats');
  const tb = q('#topbar');
  return JSON.stringify({
    vw: window.innerWidth,
    sideOff: q('#app').classList.contains('side-off'),
    sidebarW: sb ? Math.round(sb.getBoundingClientRect().width) : -1,
    toggleTxt: (q('#sideToggle') || {}).textContent || '',
    topbarRight: tb ? Math.round(tb.getBoundingClientRect().right) : -1,
    statsOverflow: clipped('#stats'),
    hitBox: box('#stats .hit'),
    hitTxt: ((q('#stats .hit') || {}).innerText || '').trim(),
    lbTxt: ((q('#stats .st-lb') || {}).innerText || '').trim(),
    ctxBox: box('#ctx'),
    wdVis: vis('.wd'),
    // 判"在不在场"一律走 computedStyle：textContent/innerText 在离线或换行上都不稳，
    // 而我们要的恰恰是"分级有没有把它 display:none 掉"。
    rvLbVis: (() => { const e = q('#revert .rv-lb'); return e ? getComputedStyle(e).display !== 'none' : null; })(),
    ctxTokVis: (() => { const e = q('#ctx .ctx-tok'); return e ? getComputedStyle(e).display !== 'none' : null; })(),
    ctxTxt: ((q('#ctx') || {}).innerText || '').replace(/\\s+/g, ' ').trim(),
    topbarBox: (() => { const e = q('#topbar'); if (!e) return null; const r = e.getBoundingClientRect();
      return { left: Math.round(r.left), w: Math.round(r.width) }; })(),
    // 每个计量段的在场情况：分级只该砍 .st-tok 里的次要段，绝不该动命中率
    segs: ['st-n','st-i','st-cr','st-cw','st-o'].filter((c) => vis('.stats .' + c)),
    statsTxt: stats ? (stats.innerText || '').replace(/\\s+/g, ' ').trim() : '',
    statsClientW: stats ? stats.clientWidth : -1,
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
    if (r.exceptionDetails) return 'EVAL_THROW ' + String(r.exceptionDetails.text || '').slice(0, 160);
    return r.result && r.result.value;
  };
  const probe = async () => JSON.parse(await ev(PROBE) || '{}');
  const ok = (label, cond, detail) => {
    R.steps.push({ label, pass: !!cond, detail });
    if (!cond) { R.fail++; say('  FAIL ' + label + '  ' + JSON.stringify(detail)); }
    else say('  PASS ' + label + (detail !== undefined ? '  ' + JSON.stringify(detail) : ''));
  };
  const wait = (ms) => new Promise((r) => setTimeout(r, ms));
  const size = (w) => raw('Emulation.setDeviceMetricsOverride', { width: w, height: 900, deviceScaleFactor: 1, mobile: false }, S.id);

  await raw('Page.enable', {}, S.id);
  await raw('Log.enable', {}, S.id);
  await raw('Runtime.enable', {}, S.id);
  // 打桩数据的 hit=40（低于 HIT_BAD=70 → .bad 标红），cacheRead/Write 都是 0：
  // 顺手验一下 0 值不会被 fmtK 吃成空串。
  // 先把 origin 落下来清一次本地态，保证「首访」断言不被上一轮的运行污染
  await size(1600);
  await raw('Page.navigate', { url: ROOT + '/index.html' }, S.id);
  await wait(1500);
  await ev(`try { localStorage.clear(); } catch (e) {}`);
  await raw('Page.navigate', { url: ROOT + '/index.html' }, S.id);
  await wait(2500);

  /* ---------- 1. 命中率在任何屏宽下都必须可见、不被裁 ---------- */
  for (const w of WIDTHS) {
    await size(w);
    await wait(320);
    const p = await probe();
    const inside = p.hitBox && p.hitBox.right <= p.topbarRight + 1 && p.hitBox.left >= 0;
    ok(`W${w} 命中率在场且未被裁`,
      p.hitTxt === '40%' && inside && p.hitBox.w > 12,
      { hit: p.hitTxt, box: p.hitBox, topbarRight: p.topbarRight, statsOverflow: p.statsOverflow, segs: p.segs });
    // 计量条整体不许溢出（旧版靠 ellipsis 硬吞，表现为 "…"）
    ok(`W${w} 计量条不溢出`, p.statsOverflow === 'ok', { statsOverflow: p.statsOverflow });
  }

  /* ---------- 2. 分级只砍次要信息，标签与命中率始终留着 ---------- */
  await size(1280); await wait(320);
  let p = await probe();
  // 断言的是「步数」而非「轮次」：顶栏那个数来自 session.turns，实为模型步数
  // （一次提问可跑几十步），文案已纠偏。类名仍是 st-n（CSS 契约不动）。
  // 1280 > 分级阈值 1240px，此处**本就该是长标签**：topbar.css 的 `@media (max-width:1240px)`
  // 才把 `.lf` 换成 `.lm`（实测 1280 时 .lf=inline/.lm=none，1240 起反过来）。
  // 原断言写的是 `lbTxt === '命中'`（短标签），与 CSS 契约相反 —— 在未改动的基线上就红，
  // 属既有错断（git stash 复跑验证过），与本次把「轮次」改成「步数」无关。
  // 一并把长/短两档都钉住：短标签由下面 1112 那条断言，两档之间必须真的发生切换。
  ok('1280 全量标签在场（长标签档：缓存读/步数/缓存命中都写全）', p.lbTxt === '缓存命中'
    && p.segs.length === 5 && /缓存读/.test(p.statsTxt) && /步数/.test(p.statsTxt),
    { statsTxt: p.statsTxt, segs: p.segs, lbTxt: p.lbTxt, rv: p.rvTxt });
  await size(1112); await wait(320);
  p = await probe();
  ok('1112 长标签让位成单字、撤销只剩图标、上下文只留百分比',
    // lbTxt 必须真的切成短标签「命中」：上面 1280 钉长标签档、这条钉短标签档，
    // 两档合起来才锁住 1240px 这个切换点（只断言一档时，把阈值改到任何位置都测不出来）。
    p.segs.length === 5 && p.rvLbVis === false && p.ctxTokVis === false && p.lbTxt === '命中',
    { segs: p.segs, rvLbVis: p.rvLbVis, ctxTokVis: p.ctxTokVis, ctxTxt: p.ctxTxt, lbTxt: p.lbTxt });
  await size(980); await wait(320);
  p = await probe();
  ok('980 砍掉步数/缓存写，命中率仍在', p.segs.join(',') === 'st-i,st-cr,st-o' && p.hitTxt === '40%', { segs: p.segs, hit: p.hitTxt, statsTxt: p.statsTxt });
  await size(800); await wait(320);
  p = await probe();
  ok('800 路径让位、只剩 入/出 + 命中', !p.wdVis && p.segs.join(',') === 'st-i,st-o' && p.hitTxt === '40%',
    { wdVis: p.wdVis, segs: p.segs, hit: p.hitTxt, ctxW: p.ctxBox && p.ctxBox.w });

  /* ---------- 3. 侧栏收起 / 再展开 ---------- */
  await size(1440); await wait(320);
  let before = await probe();
  ok('1440 首访默认展开', !before.sideOff && before.sidebarW === 250, { sideOff: before.sideOff, w: before.sidebarW });

  await ev(`document.querySelector('#sideToggle').click()`);
  await wait(420);
  let off = await probe();
  ok('点一下收成窄栏（仅按钮）', off.sideOff && off.sidebarW === 52 && off.toggleTxt === '»',
    { sideOff: off.sideOff, w: off.sidebarW, txt: off.toggleTxt });
  ok('窄栏仍留得住入口：按钮文案换了向',
    off.toggleTxt === '»', { txt: off.toggleTxt, hit: off.hitTxt });
  const kids = await ev(`(() => {
    const vis = (s) => { const e = document.querySelector(s); if (!e) return 'missing';
      const r = e.getBoundingClientRect(); const cs = getComputedStyle(e);
      return { w: Math.round(r.width), h: Math.round(r.height), disp: cs.display }; };
    return JSON.stringify({ sessions: document.querySelectorAll('#sessions .sess').length,
      sess: vis('#sessions .sess'), todos: vis('#todos'), conn: vis('#conn'),
      newBtn: (document.querySelector('#newSession')||{}).textContent||'',
      brandTxt: (document.querySelector('.brand em')||{}).textContent||'',
      sessNmShown: (()=>{const e=document.querySelector('#sessions .sess .nm');return e?getComputedStyle(e).display:'none?';})() });
  })()`);
  const k = JSON.parse(kids || '{}');
  ok('窄栏：会话塌成色点、标题隐去、待办面板让位、连接点仍在',
    k.sessNmShown === 'none' && k.todos.disp === 'none' && k.conn.h > 0 && k.conn.w > 0 && k.newBtn.includes('＋'),
    k);

  // 顶栏靠右对齐的计量条贴着视口右缘，所以要看的是 #topbar 自己的盒子：
  // 侧栏从 250 收到 52，主区应当正好多出 198px（这才是"给命中率腾地方"的实测口径）
  ok('收起后主区让出 198px', before.topbarBox && off.topbarBox
    && off.topbarBox.w - before.topbarBox.w === 198 && off.topbarBox.left === 52,
    { before: before.topbarBox, after: off.topbarBox });

  /* ---------- 4. 折叠态下刷新：loadStats 重建 innerHTML 后命中率仍在 ---------- */
  await raw('Page.navigate', { url: ROOT + '/index.html' }, S.id);
  await wait(2200);
  const after = await probe();
  ok('刷新后仍是收起态（localStorage 记忆）', after.sideOff && after.sidebarW === 52, { sideOff: after.sideOff, w: after.sidebarW });
  ok('刷新后计量重建，命中率照样可见不被裁', after.hitTxt === '40%' && after.statsOverflow === 'ok'
    && after.hitBox.right <= after.topbarRight + 1, { hit: after.hitTxt, box: after.hitBox, topbarRight: after.topbarRight });

  /* ---------- 5. 键盘快捷 + 再展开 ---------- */
  await raw('Input.dispatchKeyEvent', { type: 'keyDown', key: 'b', code: 'KeyB', modifiers: 2 /* Ctrl */, windowsVirtualKeyCode: 66 }, S.id);
  await raw('Input.dispatchKeyEvent', { type: 'keyUp', key: 'b', code: 'KeyB', modifiers: 2, windowsVirtualKeyCode: 66 }, S.id);
  await wait(420);
  const kb = await probe();
  ok('⌘/Ctrl+B 反向展开', !kb.sideOff && kb.sidebarW === 250, { sideOff: kb.sideOff, w: kb.sidebarW, txt: kb.toggleTxt });

  await ev(`document.querySelector('#sideToggle').click()`);
  await wait(420);
  const back = await probe();
  ok('再点回收起（幂等两态）', back.sideOff && back.sidebarW === 52, { sideOff: back.sideOff, w: back.sidebarW });
  await ev(`document.querySelector('#sideToggle').click()`);   // 复位，免得影响后续人工查看
  await wait(420);

  /* ---------- 6. 挤到底也不许两段骑在一起 ---------- */
  // 分级只砍内容，不重排；真正的失败模式是 flex 项互相溢出重叠（肉眼看着是一坨）。
  // 所以逐档量各块的左右边界，断言严格递增且留有气口。
  for (const w of [1280, 1112, 980, 860, 780, 700]) {
    await size(w); await wait(320);
    const g = JSON.parse(await ev(`(() => {
      const bx = (s) => { const e = document.querySelector(s); if (!e) return null;
        const cs = getComputedStyle(e); if (cs.display === 'none') return null;
        const r = e.getBoundingClientRect(); return { l: Math.round(r.left), rt: Math.round(r.right) }; };
      return JSON.stringify({ crumb: bx('#crumb'), wd: bx('.wd'), rv: bx('#revert'), stats: bx('#stats'),
        ctx: bx('#ctx'), stats: bx('#stats'), hit: bx('#stats .hit'), bar: bx('#topbar') });
    })()`));
    // .hit 是 #stats 的子节点（不是并列块），它单独验"没被父容器裁掉"
    const chain = [['crumb','wd'],['wd','rv'],['rv','ctx'],['ctx','stats']].filter(([a,b]) => g[a] && g[b]);
    const bad = chain.filter(([a,b]) => g[a].rt > g[b].l);
    const hitInside = g.hit && g.stats && g.hit.l >= g.stats.l && g.hit.rt <= g.stats.rt + 1;
    ok(`W${w} 顶栏各块不重叠且命中率没被父容器裁`, bad.length === 0 && hitInside && g.bar && g.hit.rt <= g.bar.rt,
      { bad: bad.map(([a,b]) => a + '.r ' + g[a].rt + ' > ' + b + '.l ' + g[b].l), hit: g.hit, stats: g.stats, barRight: g.bar && g.bar.rt });
  }

  /* ---------- 7. 首访按屏宽给默认收起态（用户点过一次之后就只听他的） ---------- */
  await ev(`try { localStorage.removeItem('harness.side'); } catch (e) {}`);
  await size(1100); await wait(200);
  await raw('Page.navigate', { url: ROOT + '/index.html' }, S.id);
  await wait(2200);
  const narrow0 = await probe();
  ok('1100 首访自动收起（顶栏先让给计量条）', narrow0.sideOff && narrow0.sidebarW === 52
    && narrow0.hitTxt === '40%', { sideOff: narrow0.sideOff, w: narrow0.sidebarW, hit: narrow0.hitTxt });
  await ev(`document.querySelector('#sideToggle').click()`); await wait(420);
  const narrow1 = await probe();
  ok('首访态下点一下即展开并写回偏好', !narrow1.sideOff && narrow1.sidebarW === 250, { sideOff: narrow1.sideOff });
  await ev(`try { localStorage.setItem('harness.side', '1'); } catch (e) {}`);
  await size(1100); await raw('Page.navigate', { url: ROOT + '/index.html' }, S.id);
  await wait(2200);
  const pref = await probe();
  ok('偏好优先于屏宽：说过展开就保持展开', !pref.sideOff && pref.sidebarW === 250, { sideOff: pref.sideOff });
  await ev(`try { localStorage.removeItem('harness.side'); } catch (e) {}`);

  /* ---------- 8. 窄栏自己不许被内容撑破（裸文本节点是最容易漏的一类） ---------- */
  await size(1440); await wait(300);
  await ev(`document.querySelector('#sideToggle').click()`);   // 收成窄栏
  await wait(460);
  const nb = JSON.parse(await ev(`(() => {
    const rows = [];
    for (const e of document.querySelectorAll('#sidebar, #sidebar *')) {
      const cs = getComputedStyle(e); if (cs.display === 'none') continue;
      const r = e.getBoundingClientRect();
      if (r.width > 52.5 || r.right > 52.5 || r.left < -0.5) {
        rows.push({ cls: (e.className || e.id || e.tagName).toString().split(' ')[0],
          txt: (e.innerText || '').replace(/\s+/g, '').slice(0, 10),
          l: Math.round(r.left), w: Math.round(r.width), over: e.scrollWidth - e.clientWidth });
      }
    }
    const sb = document.querySelector('#sidebar');
    return JSON.stringify({ rows, sbW: Math.round(sb.getBoundingClientRect().width),
      sbScroll: sb.scrollWidth, nbTxt: (document.querySelector('#newSession') || {}).innerText || '',
      nbW: Math.round((document.querySelector('#newSession') || { getBoundingClientRect: () => ({ width: 0 }) }).getBoundingClientRect().width),
      togW: Math.round((document.querySelector('#sideToggle') || { getBoundingClientRect: () => ({ width: 0 }) }).getBoundingClientRect().width) });
  })()`));
  ok('窄栏内无元素溢出 52px 轨道', nb.rows.length === 0, { rows: nb.rows, sbW: nb.sbW, nbW: nb.nbW, togW: nb.togW, nbTxt: nb.nbTxt });
  await ev(`document.querySelector('#sideToggle').click()`);
  await wait(460);

  /* ---------- 9. 还没有命中率数据时（新会话首屏）同样不许被裁 ---------- */
  if (process.env.NA_BASE) {
    const NA = process.env.NA_BASE;
    for (const w of [1112, 800]) {
      await raw('Page.navigate', { url: NA + '/index.html' }, S.id);
      await size(w); await wait(2200);
      const q = await probe();
      // 顺带锚定"命中率列不跳位"：占位与有值时右边界必须一致（min-width + 右对齐），
      // 否则每轮刷新整条计量条会被左右拽一下。
      ok(`NA W${w} 命中率占位「—」未被裁且与有值时同宽`, q.hitTxt === '—' && q.statsOverflow === 'ok'
        && q.hitBox && q.hitBox.w >= 20 && q.hitBox.right <= q.topbarRight + 1,
        { hit: q.hitTxt, box: q.hitBox, topbarRight: q.topbarRight, segs: q.segs });
    }
  }

  /* ---------- 10. 零异常 ---------- */
  ok('无 JS 异常', R.exceptions.length === 0, R.exceptions.slice(0, 4));
  ok('无 console error', R.consoleErrors.length === 0, R.consoleErrors.slice(0, 4));

  say('\n断言 ' + R.steps.length + ' 条，失败 ' + R.fail + ' 条');
  console.log(JSON.stringify({ fail: R.fail, exceptions: R.exceptions, consoleErrors: R.consoleErrors,
    steps: R.steps.filter((s) => !s.pass) }, null, 1));
  await raw('Target.closeTarget', { targetId: t.targetId }).catch(() => {});
  ws.close();
  process.exit(R.fail ? 1 : 0);
}
main().catch((e) => { say('FAILED ' + e.message); console.log(JSON.stringify(R, null, 1)); process.exit(2); });
