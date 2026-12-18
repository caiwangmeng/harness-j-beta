/* 交互冒烟：折叠/展开原文/工具头点击，验证事件绑定在模块化后仍然生效
 * 跑法：node tools/h5-click.js <port> <base> [等待ms] */
const [, , portArg, BASE, waitArg] = process.argv;
const PORT = portArg || 9333, WAIT = Number(waitArg || 8000);
const R = { url: BASE, steps: [], exceptions: [], results: {} };
const say = (m) => process.stderr.write(m + '\n');

async function main() {
  const v = await (await fetch(`http://127.0.0.1:${PORT}/json/version`, { signal: AbortSignal.timeout(5000) })).json();
  const ws = new WebSocket(v.webSocketDebuggerUrl);
  await new Promise((res, rej) => { ws.onopen = res; ws.onerror = () => rej(new Error('CDP fail')); });
  let id = 0; const pending = new Map(); const S = {};
  const raw = (method, params) => new Promise((res) => { const mid = ++id; pending.set(mid, res); ws.send(JSON.stringify({ id: mid, method, params, sessionId: S.id })); });
  ws.onmessage = (ev) => {
    const m = JSON.parse(ev.data);
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m.result); pending.delete(m.id); return; }
    if (m.method === 'Runtime.exceptionThrown') {
      const d = m.params.exceptionDetails;
      R.exceptions.push(String((d.exception && (d.exception.description || d.exception.value)) || d.text).split('\n')[0].slice(0, 130));
    }
  };
  const t = await new Promise((res) => { const mid = ++id; pending.set(mid, res); ws.send(JSON.stringify({ id: mid, method: 'Target.createTarget', params: { url: 'about:blank' } })); });
  const a = await new Promise((res) => { const mid = ++id; pending.set(mid, res); ws.send(JSON.stringify({ id: mid, method: 'Target.attachToTarget', params: { targetId: t.targetId, flatten: true } })); });
  S.id = a.sessionId;
  const ev = async (expr) => { const r = await raw('Runtime.evaluate', { expression: expr, returnByValue: true }); return r.exceptionDetails ? '__ERR__ ' + r.exceptionDetails.text : r.result.value; };
  await raw('Runtime.enable', {}); await raw('Log.enable', {}); await raw('Page.enable', {});
  await raw('Page.navigate', { url: BASE + '/' });
  await new Promise((r) => setTimeout(r, WAIT));
  // 必须锁定静态会话：sessions[0] 往往是 Agent 自己的对话，轮数在实时增长，会让两轮对照对不上
  const KW = process.argv[5] || '';
  const sel = await ev(`(() => {
    const i = [...document.querySelectorAll('#sessions > *')];
    const kw = ${JSON.stringify(KW)};
    const e = (kw ? i.find((x) => x.textContent.includes(kw)) : null) || i[0];
    if (!e) return 'none';
    (e.querySelector('.s-title') || e).click();
    return e.textContent.trim().slice(0, 28);
  })()`);
  R.steps.push('选中=' + sel);
  await new Promise((r) => setTimeout(r, WAIT));
  R.steps.push('已进入会话');

  // 1) 点「展开原文」：走 fetchRaw + rawCache
  R.results.beforeMore = await ev(`document.querySelectorAll('#stream .more').length`);
  R.results.moreClick = await ev(`(()=>{const b=document.querySelector('#stream .more');if(!b)return 'no-more';const p=b.closest('[data-seq]')||b.parentElement;b.click();return 'clicked '+b.textContent.trim().slice(0,12)})()`);
  await new Promise((r) => setTimeout(r, 5000));
  R.results.afterMore = await ev(`document.querySelectorAll('#stream .more').length`);
  R.results.expandedLen = await ev(`(()=>{const ps=[...document.querySelectorAll('#stream .bubble')];return ps.reduce((a,e)=>a+(e.textContent||'').length,0)})()`);

  // 2) 点工具卡头：折叠/展开。先上滑几轮让历史里的工具卡进入 DOM（首屏只渲染尾轮，工具卡可能为 0）
  for (let k = 0; k < 3; k++) {
    await ev(`(()=>{const s=document.getElementById('stream');s.scrollTop=0;s.dispatchEvent(new Event('scroll'));return 1})()`);
    await new Promise((r) => setTimeout(r, 2500));
  }
  R.results.toolCount = await ev(`document.querySelectorAll('#stream .tool').length`);
  R.results.beforeFold = await ev(`(()=>{const t=document.querySelector('#stream .tool');return t?t.className:null})()`);
  R.results.foldClick = await ev(`(()=>{const h=document.querySelector('#stream .tool .head')||document.querySelector('#stream .tool');if(!h)return 'no-tool';h.click();return 'clicked'})()`);
  await new Promise((r) => setTimeout(r, 2000));
  R.results.afterFold = await ev(`(()=>{const t=document.querySelector('#stream .tool');return t?t.className:null})()`);

  // 3) 复制按钮（document 委托监听）
  R.results.copyBtn = await ev(`(()=>{const c=document.querySelector('#stream .copy');if(!c)return 'no-copy';c.click();return 'clicked'})()`);
  await new Promise((r) => setTimeout(r, 800));
  R.results.copyLabel = await ev(`(()=>{const c=document.querySelector('#stream .copy');return c?c.textContent:null})()`);

  // 4) 输入框自动增高 + 空态引导点击回填
  R.results.grow = await ev(`(()=>{const i=document.getElementById('input');i.value='x'.repeat(300);i.dispatchEvent(new Event('input'));return i.style.height||i.offsetHeight})()`);
  R.results.emptyGuide = await ev(`(()=>{const c=document.querySelector('#empty code');if(!c)return 'no-empty-guide(可能已有会话)';c.click();return 'clicked:'+document.getElementById('input').value.slice(0,20)})()`);

  ws.close();
  console.log(JSON.stringify(R, null, 1));
  process.exit(0);
}
setTimeout(() => { console.log(JSON.stringify(R, null, 1)); say('WATCHDOG'); process.exit(0); }, WAIT * 4 + 25000).unref?.();
main().catch((e) => { say('FAILED ' + e.message); console.log(JSON.stringify(R, null, 1)); process.exit(1); });
