/* A/B 指纹：载入页面 → 点进会话 → 输出「类名直方图 + 关键计数」，
 * 选择器不靠猜：直方图自己给出真实 class 名，legacy 与 modular 同一套采集。
 * 跑法：node tools/h5-fp.js <devtoolsPort> <baseUrl> [等待毫秒] */
const [, , portArg, BASE, waitArg] = process.argv;
const PORT = portArg || 9333;
const WAIT = Number(waitArg || 8000);
const R = { url: BASE, exceptions: [], consoleErrors: [], steps: [], hist: null, counts: {} };
const say = (m) => process.stderr.write(m + '\n');

const FP = `(() => {
  const hist = {};
  document.querySelectorAll('#stream *').forEach(e => {
    const c = (typeof e.className === 'string' ? e.className : '').trim();
    if (!c) return;
    c.split(/\\s+/).forEach(k => { if (k) hist[k] = (hist[k] || 0) + 1; });
  });
  const txt = (s) => { const e = document.querySelector(s); return e ? (e.textContent || '').trim().slice(0, 70) : null; };
  const st = document.getElementById('stream');
  return JSON.stringify({
    hist,
    counts: {
      streamKids: st ? st.children.length : -1,
      streamTotal: document.querySelectorAll('#stream *').length,
      scrollHeight: st ? st.scrollHeight : -1,
      scrollTop: st ? st.scrollTop : -1,
      clientHeight: st ? st.clientHeight : -1,
      sessionItems: document.querySelectorAll('#sessions > *').length,
      sidebarHist: (() => { const h = {}; document.querySelectorAll('#sessions *').forEach(e => { const c = (e.className || '').trim(); if (c) c.split(/\\s+/).forEach(k => h[k] = (h[k] || 0) + 1); }); return h; })(),
      ctx: txt('#ctx'), stats: txt('#stats'), crumb: txt('#crumb'), wd: txt('#wdpath'), conn: txt('#conn'),
      pager: txt('#pager-hd'),
      firstBubble: (() => { const b = document.querySelector('#stream .bubble'); return b ? b.textContent.slice(0, 60) : null; })(),
      lastBubble: (() => { const b = [...document.querySelectorAll('#stream .bubble')]; return b.length ? b[b.length - 1].textContent.slice(0, 60) : null; })(),
      textLenTotal: [...document.querySelectorAll('#stream .bubble')].reduce((a, e) => a + (e.textContent || '').length, 0),
      preChars: [...document.querySelectorAll('#stream pre')].reduce((a, e) => a + (e.textContent || '').length, 0),
    },
  });
})()`;

async function main() {
  const v = await (await fetch(`http://127.0.0.1:${PORT}/json/version`, { signal: AbortSignal.timeout(5000) })).json();
  const ws = new WebSocket(v.webSocketDebuggerUrl);
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = () => rej(new Error('CDP fail')); });
  let id = 0; const pending = new Map(); const S = {};
  const raw = (method, params, sessionId) => new Promise((res) => {
    const mid = ++id; pending.set(mid, res);
    ws.send(JSON.stringify({ id: mid, method, params, ...(sessionId ? { sessionId } : {}) }));
  });
  ws.onmessage = (ev) => {
    const m = JSON.parse(ev.data);
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m.result); pending.delete(m.id); return; }
    if (S.id && m.sessionId !== S.id) return;
    if (m.method === 'Runtime.exceptionThrown') {
      const d = m.params.exceptionDetails;
      R.exceptions.push(String((d.exception && (d.exception.description || d.exception.value)) || d.text).split('\n')[0] + ' @' + (d.url || '').split('/').pop() + ':' + d.lineNumber);
    } else if (m.method === 'Log.entryAdded' && m.params.entry.level === 'error') {
      const e = m.params.entry;
      if (!/status of 404|Failed to load resource/.test(e.text)) R.consoleErrors.push(String(e.text).split('\n')[0].slice(0, 120));
    }
  };
  const t = await raw('Target.createTarget', { url: 'about:blank' });
  const a = await raw('Target.attachToTarget', { targetId: t.targetId, flatten: true });
  S.id = a.sessionId;
  const ev = async (expr) => {
    const r = await raw('Runtime.evaluate', { expression: expr, returnByValue: true }, S.id);
    if (r.exceptionDetails) return '__ERR__ ' + r.exceptionDetails.text;
    return r.result && r.result.value;
  };
  await raw('Runtime.enable', {}, S.id); await raw('Log.enable', {}, S.id); await raw('Page.enable', {}, S.id);
  await raw('Page.navigate', { url: BASE + '/' }, S.id);
  await new Promise((r) => setTimeout(r, WAIT));
  R.steps.push('载入完成');

  const n = await ev(`document.querySelectorAll('#sessions > *').length`);
  R.steps.push('会话数=' + n);
  const KW = process.argv[5] || '';   // 锁定静态会话，避免 sessions[0] 是 Agent 自己的对话而实时增长
  const clk = await ev(`(() => { const i=[...document.querySelectorAll('#sessions > *')];
    if(!i.length) return 'no-session';
    const kw=${JSON.stringify(KW)};
    const e=(kw?i.find(x=>x.textContent.includes(kw)):null)||i[0];
    (e.querySelector('.s-title')||e).click(); return 'clicked:'+(e.textContent||'').trim().slice(0,22); })()`);
  R.steps.push('点击会话=' + clk);
  await new Promise((r) => setTimeout(r, WAIT));

  const fp = await ev(FP);
  try { const o = JSON.parse(fp); R.hist = o.hist; R.counts = o.counts; } catch (e) { R.hist = { '__parse_fail__': String(fp).slice(0, 200) }; }
  R.steps.push('指纹采集完成');

  // 上滑，触发 IntersectionObserver 翻页
  await ev(`(() => { const s = document.getElementById('stream'); if (s) { s.scrollTop = 0; s.dispatchEvent(new Event('scroll')); } return 1; })()`, S.id);
  await new Promise((r) => setTimeout(r, WAIT));
  const fp2 = await ev(FP);
  try { const o = JSON.parse(fp2); R.afterScroll = { hist: o.hist, counts: o.counts }; } catch (e) { R.afterScroll = { parse: String(fp2).slice(0, 200) }; }
  R.steps.push('上滑后采集完成');

  await raw('Target.closeTarget', { targetId: t.targetId }).catch(() => {});
  ws.close();
  console.log(JSON.stringify(R, null, 1));
  process.exit(0);
}
setTimeout(() => { console.log(JSON.stringify(R, null, 1)); say('WATCHDOG'); process.exit(0); }, WAIT * 5 + 20000).unref?.();
main().catch((e) => { say('FAILED ' + e.message); console.log(JSON.stringify(R, null, 1)); process.exit(1); });
