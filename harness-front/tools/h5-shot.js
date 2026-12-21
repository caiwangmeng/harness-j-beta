/* 顶栏/侧栏改动的视觉留档：按屏宽各出一张 PNG 到 <临时目录>/harness/h5-tools/shots/。
 * 跑法：node tools/h5-shot.js <devtoolsPort=9333> <stubBase=http://127.0.0.1:8791> [collapsed]
 * 落点由 h5-env.tmpDir 给（os.tmpdir() / $HARNESS_TMP_DIR），不再写死 /tmp —— 别的机器上
 * /tmp 未必可写，macOS 上它还是 /private/tmp 的软链，跨脚本对不上。 */
const [, , portArg, BASE, colArg] = process.argv;
const PORT = portArg || 9333;
const ROOT = BASE || 'http://127.0.0.1:8791';
const fs = require('fs');
const path = require('path');
const { tmpDir } = require('./h5-env');

(async () => {
  const v = await (await fetch(`http://127.0.0.1:${PORT}/json/version`, { signal: AbortSignal.timeout(5000) })).json();
  const ws = new WebSocket(v.webSocketDebuggerUrl);
  await new Promise((r, j) => { ws.onopen = r; ws.onerror = () => j(new Error('CDP fail')); });
  let id = 0; const pending = new Map(); let sid = undefined;
  const raw = (m, p, s) => new Promise((r) => { const i = ++id; pending.set(i, r); ws.send(JSON.stringify({ id: i, method: m, params: p, sessionId: s || sid })); });
  ws.onmessage = (ev) => { const m = JSON.parse(ev.data); if (m.id && pending.has(m.id)) { pending.get(m.id)(m.result); pending.delete(m.id); } };
  const t = await raw('Target.createTarget', { url: 'about:blank' });
  sid = (await raw('Target.attachToTarget', { targetId: t.targetId, flatten: true })).sessionId;
  await raw('Page.enable', {}); await raw('Runtime.enable', {});
  for (const w of [1280, 1112, 900]) {
    await raw('Emulation.setDeviceMetricsOverride', { width: w, height: 620, deviceScaleFactor: 1, mobile: false });
    await raw('Page.navigate', { url: ROOT + '/index.html' });
    await new Promise((r) => setTimeout(r, 2200));
    if (colArg === 'collapsed') { await raw('Runtime.evaluate', { expression: `document.querySelector('#sideToggle').click()` }); await new Promise((r) => setTimeout(r, 500)); }
    // 只截顶栏 + 侧栏这条带子，看得清就够，不必整屏
    const shot = await raw('Page.captureScreenshot', { format: 'png', clip: { x: 0, y: 0, width: w, height: 200, scale: 1 } });
    const f = path.join(tmpDir('shots'), `h5-shot-${w}${colArg === 'collapsed' ? '-collapsed' : ''}.png`);
    fs.writeFileSync(f, Buffer.from(shot.data, 'base64'));
    console.log(f);
  }
  await raw('Target.closeTarget', { targetId: t.targetId }).catch(() => {});
  ws.close(); process.exit(0);
})().catch((e) => { console.log('FAILED ' + e.message); process.exit(1); });
