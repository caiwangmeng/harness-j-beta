/* 零依赖 CDP 客户端：抓页面 JS 异常 / 资源加载失败 / DOM 指纹。
 * 依赖 Node 24 内置 fetch + WebSocket。
 * 跑法：node tools/h5-cdp.js <devtoolsPort> <url> [等待毫秒]
 * 输出 JSON：{exceptions, consoleErr, failedReqs, fingerprint} */
const [, , portArg, url, waitArg] = process.argv;
const PORT = portArg || 9333;
const WAIT = Number(waitArg || 9000);
const out = { exceptions: [], consoleErr: [], failedReqs: [], info: [], fingerprint: null, url };
const say = (m) => process.stderr.write(m + '\n');

async function main() {
  const list = await (await fetch(`http://127.0.0.1:${PORT}/json/version`, { signal: AbortSignal.timeout(5000) })).json()
    .catch(() => null);
  if (!list) throw new Error('拿不到 DevTools /json/version，Chrome 可能没起或端口不对');
  const ws = new WebSocket(list.webSocketDebuggerUrl);
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = () => rej(new Error('CDP 连接失败')); });
  let id = 0;
  const pending = new Map();
  const send = (method, params = {}, sessionId) => new Promise((res) => {
    const mid = ++id;
    pending.set(mid, res);
    ws.send(JSON.stringify({ id: mid, method, params, ...(sessionId ? { sessionId } : {}) }));
  });
  const events = [];
  ws.onmessage = (ev) => {
    const m = JSON.parse(ev.data);
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m.result); pending.delete(m.id); return; }
    events.push(m);
  };

  const handle = (m) => {
    if (m.sessionId !== sessionId) return;
    if (m.method === 'Runtime.exceptionThrown') {
      const d = m.params.exceptionDetails;
      const t = (d.exception && (d.exception.description || d.exception.value)) || d.text || '?';
      const at = (d.url || '') + ':' + (d.lineNumber ?? '?');
      out.exceptions.push(String(t).split('\n')[0] + '  @ ' + at);
    } else if (m.method === 'Log.entryAdded') {
      const e = m.params.entry;
      if (e.level === 'error' || e.level === 'warning') {
        const s = `[${e.source}] ${String(e.text).split('\n')[0]}` + (e.url ? ' @' + e.url.split('/').slice(-2).join('/') + ':' + e.lineNumber : '');
        (e.source === 'network' ? out.failedReqs : out.consoleErr).push(s);
      }
    } else if (m.method === 'Network.loadingFailed') {
      out.failedReqs.push('loadingFailed ' + (m.params.errorText || '') + ' type=' + m.params.type);
    }
  };
  ws.onmessage = (ev) => {
    const m = JSON.parse(ev.data);
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m.result); pending.delete(m.id); return; }
    handle(m);
  };

  await send('Runtime.enable', {}, sessionId);
  await send('Log.enable', {}, sessionId);
  await send('Network.enable', {}, sessionId);
  await send('Page.enable', {}, sessionId);
  await send('Page.navigate', { url }, sessionId);

  await new Promise((r) => setTimeout(r, WAIT));

  const { result } = await send('Runtime.evaluate', {
    expression: `(() => {
      const q = (s) => !!document.querySelector(s);
      const txt = (s) => { const e = document.querySelector(s); return e ? (e.textContent||'').trim().slice(0,60) : null; };
      return JSON.stringify({
        bootRan: q('#ctx .ctx-lb'),
        ctxHtml: (document.querySelector('#ctx')||{}).innerHTML ? document.querySelector('#ctx').innerHTML.slice(0,120) : null,
        sessions: document.querySelectorAll('#sessions > *').length,
        sessionFirst: txt('#sessions .session-item') || txt('#sessions > *'),
        conn: txt('#conn'),
        stats: txt('#stats'),
        crumb: txt('#crumb'),
        wdpath: txt('#wdpath'),
        inputPH: (document.querySelector('#input')||{}).placeholder ? document.querySelector('#input').placeholder.slice(0,24) : null,
        emptyPresent: q('#empty'),
        streamKids: document.querySelectorAll('#stream > *').length,
        hasScrollListener: (() => { try { return typeof window.__h5 === 'undefined' ? 'n/a' : 'x'; } catch(e){ return 'n/a'; } })(),
        docTitle: document.title,
        jsModulesLoaded: performance.getEntriesByType('resource').filter(r => /\\.js($|\\?)/.test(r.name)).map(r => r.name.split('/').pop()).sort(),
      });
    })()`,
    returnByValue: true,
  }, sessionId);
  try { out.fingerprint = JSON.parse(result.value); } catch (e) { out.fingerprint = result.value; }
  await send('Target.closeTarget', { targetId }).catch(() => {});
  ws.close();
  console.log(JSON.stringify(out, null, 1));
  process.exit(0);
}
setTimeout(() => { console.log(JSON.stringify(out, null, 1)); say('TIMEOUT 强退'); process.exit(0); }, WAIT + 15000).unref?.();
main().catch((e) => { say('FAILED ' + e.message); console.log(JSON.stringify(out, null, 1)); process.exit(1); });
