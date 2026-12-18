/* 前端自测用的零依赖打桩服务：静态托管 harness-h5 + 把 /api/* 打成可控假数据。
 * 只用于无后端时验证页面行为（折叠/速览栏），不进生产路径。
 * 跑法：node tools/h5-stub.js [port]  默认 8791
 * 假数据取自真实落库形态：一条 USER + 一条 ASSISTANT(含 reasoning/tool/text parts)。 */
const http = require('http');
const fs = require('fs');
const path = require('path');
const PORT = Number(process.argv[2] || 8791);
const ROOT = path.resolve(__dirname, '../harness-h5');
const MIME = { '.html': 'text/html; charset=utf-8', '.js': 'text/javascript; charset=utf-8', '.css': 'text/css; charset=utf-8', '.json': 'application/json' };

const LONG = Array.from({ length: 40 }, (_, i) => `这是模型推理的第 ${i + 1} 行，用来说明收起前后的高度差异。`).join('\n');
const TOOLS = [
  { k: 'tool', callId: 'c1', name: 'read_file', arguments: JSON.stringify({ path: 'a/b.java' }), state: { s: 'completed', output: '已读取 120 行\n第 3 行：public class B {' } },
  { k: 'tool', callId: 'c2', name: 'grep', arguments: JSON.stringify({ pattern: 'log.info' }), state: { s: 'failed', error: 'ERR_BASH_EXIT: exit=1\n命令失败' } },
  { k: 'tool', callId: 'c3', name: 'edit_file', arguments: JSON.stringify({ path: 'a/b.java', old_text: 'int a = 1;\nint b = 2;\nint c = 3;', new_text: 'int a = 2;\nint b = 2;\nint c = 3;\nint d = 4;' }), state: { s: 'completed', output: '编辑成功 (L10)' } },
];
const HISTORY = {
  items: [
    { seq: 1, role: 'USER', parts: [{ k: 'text', text: '把 B 类的计数器改成线程安全实现，并补上单测' }] },
    {
      seq: 2, role: 'ASSISTANT',
      parts: [{ k: 'reasoning', text: LONG, startMs: 1000, endMs: 5200 },
        { k: 'text', text: '我先看一下现有实现。' }],
      usage: { input: 1200, output: 300 },
    },
    { seq: 3, role: 'USER', parts: [{ k: 'text', text: 'observation', synthetic: true }] },
    {
      seq: 4, role: 'ASSISTANT',
      parts: TOOLS.map((t) => t).concat([{ k: 'text', text: '已把 counter 改为 AtomicLong，并在 BTest 中补了并发用例 3 个，本地 mvn test 通过。' }]),
      usage: { input: 2400, output: 620, reasoning: 0 },
    },
  ],
  newest: 4, oldest: 1, hasMore: false, turns: 2, totalMsgs: 4, maxChars: 20000,
};
const api = (res, o) => { res.writeHead(200, { 'content-type': 'application/json', 'cache-control': 'no-store' }); res.end(JSON.stringify(o)); };

http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x');
  const p = u.pathname;
  if (p === '/api/history') return api(res, HISTORY.items.map((m, i) => ({ ...m, turn: i })));
  if (p === '/api/page') return api(res, HISTORY);
  if (p === '/api/sessions') return api(res, [{ id: 's1', title: '折叠自测', msgs: 4, tokens: 3600, ts: Date.now(), waiting: false }]);
  // session 必须回显：stats.js 的 loadStats 按 `st.session === state.session` 才落地渲染，
  // 不回显就让顶栏计量条永远空着（真实后端 ServeCommand 也是这么做的）。
  // 数字刻意给大（输入 1.2M / 缓存读 38 万），否则测不出"千分位数字把命中率挤成 …"这一档。
  if (p === '/api/stats') return api(res, {
    session: u.searchParams.get('session') || 's1',
    turns: 12, input: 128640, output: 24980, cacheRead: 382140, cacheWrite: 41200,
    // STUB_HIT=-1 起一份：验"本会话还没有命中率"时顶栏也不能被裁（新会话首屏就是这个态）
    hit: Number(process.env.STUB_HIT != null ? process.env.STUB_HIT : 40), model: 'claude-x',
    // ctx 字段口径照后台 ContextMeter（见 js/ctx.js 顶部注释）：不带上它就只是 "—" 空态，
    // 顶栏上下文那一档分级（窄屏隐藏 used/limit 绝对值）就测不到。
    ctx: { known: true, used: 68240, limit: 200000, anchorTokens: 61000, delta: 7240,
      deltaChars: 21400, ratio: 0.338, watermark: 160000, guarded: 8320, messages: 42,
      phase: 'measured', estimated: false },
  });
  if (p === '/api/pending') return api(res, { approvals: [], questions: [] });
  if (p === '/api/waiting') return api(res, { waiting: [] });
  if (p === '/api/ctx') return api(res, { used: 30000, window: 200000 });
  if (p === '/api/asr/status') return api(res, { ok: false });
  if (p === '/api/raw') return api(res, HISTORY.items[1]);
  if (p === '/api/event') { res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-store' }); return; }
  if (p === '/api/health') return api(res, { ok: true });
  let f = path.join(ROOT, p === '/' ? 'index.html' : p);
  if (!f.startsWith(ROOT) || !fs.existsSync(f) || fs.statSync(f).isDirectory()) f = path.join(ROOT, 'index.html');
  res.writeHead(200, { 'content-type': MIME[path.extname(f)] || 'application/octet-stream', 'cache-control': 'no-store' });
  fs.createReadStream(f).pipe(res);
}).listen(PORT, () => process.stderr.write('stub on http://127.0.0.1:' + PORT + '\n'));
