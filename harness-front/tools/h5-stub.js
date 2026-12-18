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
  if (p === '/api/stats') return api(res, { turns: 2, input: 3600, output: 920, cacheRead: 0, cacheWrite: 0, hit: 40, model: 'claude-x' });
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
