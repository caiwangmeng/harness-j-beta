/* 前端自测用的零依赖打桩服务：静态托管 harness-h5 + 把 /api/* 打成可控假数据。
 * 只用于无后端时验证页面行为（折叠/速览栏），不进生产路径。
 * 跑法：node tools/h5-stub.js [port]  默认 8791
 * 假数据取自真实落库形态：一条 USER + 一条 ASSISTANT(含 reasoning/tool/text parts)。 */
const http = require('http');
const fs = require('fs');
const path = require('path');
const PORT = Number(process.argv[2] || 8791);
/* WEB_ROOT 可覆盖托管目录：默认就是 harness-h5。加这个口子是为了「拆分前/后同一份假后端」
 * 的对拍（tools/h5-css-check.js 拿它比 style.css 单文件与 css/*.css 多文件的计算样式）。 */
const ROOT = process.env.WEB_ROOT ? path.resolve(process.env.WEB_ROOT) : path.resolve(__dirname, '../harness-h5');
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

/* ---- STUB_PAGE=1 用的"像真后端"的数据集与裁页 ----
 * 消息流由 STUB_TURNS（默认 12）轮合成：每轮 = 1 条真提问 + 若干条 observation
 * （Role=USER 且带 toolCallId，即工具回传）+ 收尾的 assistant 回答。
 * 这是线上最常见的形态，也是速览缺陷的触发条件：首屏只渲染最新 8 轮，
 * 一轮里几百条 observation 全都不是"提问"，侧栏就只剩两条 AI。
 * /api/history 与 /api/rail 都从这一份数据派生，两侧摘要必须一致（前端测试靠它做交叉断言）。 */
const STUB_TURNS = Number(process.env.STUB_TURNS || 12);
const MSGS = (() => {
  const out = [];
  let seq = 1;
  for (let t = 1; t <= STUB_TURNS; t++) {
    out.push({ seq: seq++, role: 'USER', parts: [{ k: 'text', text: `第 ${t} 个提问：请把模块 ${t} 的超时改成可配置` }] });
    // 一轮里的工具往返：observation 夹在 assistant 之间（真库里就是这个样子）
    for (let k = 0; k < 3; k++) {
      out.push({ seq: seq++, role: 'ASSISTANT', parts: [
        { k: 'reasoning', text: LONG, startMs: 1000, endMs: 4200 },
        { k: 'tool', callId: `t${t}_${k}`, name: 'bash', arguments: JSON.stringify({ command: `mvn -pl m${t} test -Dk=${k}` }), state: { s: 'completed', output: `模块 ${t} 第 ${k} 次执行完成` } },
      ], usage: { input: 900 + k, output: 120 } });
      out.push({ seq: seq++, role: 'USER', toolCallId: `t${t}_${k}`, parts: [{ k: 'text', text: `observation ${t}-${k}：BUILD SUCCESS，耗时 ${300 + k}ms，这是工具回传所以不算一次提问` }] });
    }
    /* STUB_INJECT=1：在第 2 轮的收尾回答**之前**塞一条引擎注入（doom 防死循环提醒），
     * 形态照真实落库：role=USER + 无 toolCallId + 唯一 text part 且 origin=ENGINE。
     * 它同时踩中两处判据：
     *  · 后端的 UI 轨 Seq.turnStart() 会把它算成轮首（真人轮判据 isHumanTurn 不会）；
     *  · 前端 buildTurns 靠 isEngineInject 让它就地留在本轮、绝不开新 .wrap.turn。
     * 于是"索引按 UI 轨切"就造出一条 DOM 里结构性不存在的行 —— 正是本次修的病症，
     * 也是 /api/rail 必须改用真人轮判据的原因。 */
    if (process.env.STUB_INJECT && t === 2) {
      out.push({ seq: seq++, role: 'USER', parts: [
        { k: 'text', text: '[harness-j 防死循环提醒] 你已连续 3 次针对同一目标调用同一工具且都失败，请立即改变策略。', origin: 'ENGINE' },
      ] });
    }
    out.push({ seq: seq++, role: 'ASSISTANT', parts: [
      { k: 'text', text: `模块 ${t} 的超时已改为读 config/timeouts.json，并补了回归用例。` },
    ], usage: { input: 2400, output: 380 } });
  }
  return out;
})();
const isTurnStart = (m) => m.role === 'USER' && !m.toolCallId;
/** 引擎注入（后端 Message.isEngineAuthored 的桩版）：整段文本都由 ENGINE/SUBAGENT 代笔。 */
const isInject = (m) => {
  if (!m || m.role !== 'USER' || m.toolCallId) return false;
  const ts = (m.parts || []).filter((p) => p.k === 'text');
  return ts.length > 0 && ts.every((p) => p.origin === 'ENGINE' || p.origin === 'SUBAGENT' || p.synthetic);
};
/** 真人轮：速览索引的轮边界（与修后的 ServeCommand.isRailTurnStart 同口径）。 */
const isHumanTurn = (m) => isTurnStart(m) && !isInject(m);

/** 照后端 pageOf/cutTurns/trimToBytes 的口径切一页：轮边界切、游标严格小于、保尾部。 */
function pageHistory(q) {
  const turns = Number(q.get('turns') || 8);
  const before = Number(q.get('before') || 0);
  const win = before > 0 ? MSGS.filter((m) => m.seq < before) : MSGS.slice();
  let cut = 0, from = 0;
  for (let i = win.length - 1; i >= 0; i--) {
    if (!isTurnStart(win[i])) continue;
    if (++cut > turns) { from = i + 1; while (from < win.length && !isTurnStart(win[from])) from++; break; }
  }
  const page = cut === 0 ? win : win.slice(Math.min(from, win.length));
  // STUB_MAXBYTES：照后端 trimToBytes 的口径从页首（最老）丢起，直到总量回到预算内。
  // 必须能造出"页首是工具回传"的形态 —— 真实会话就是这么触发病症的（字节闸门把提问
  // 挤到上一页，首屏那一页整页都是 observation，DOM 侧于是算不出任何「你」行）。
  let out = page;
  const budget = Number(process.env.STUB_MAXBYTES || 0);
  if (budget > 0) {
    let total = 0;
    for (const m of out) total += Buffer.byteLength(JSON.stringify(m), 'utf8') + 1;
    let i = 0;
    while (i < out.length - 1 && total > budget) {
      total += -Buffer.byteLength(JSON.stringify(out[i]), 'utf8') - 1;
      i++;
    }
    out = out.slice(i);
  }
  return {
    session: q.get('session') || 's1', items: out,
    newest: out.length ? out[out.length - 1].seq : 0,
    oldest: out.length ? out[0].seq : 0,
    hasMore: (win.length > out.length) || (out.length && out[0].seq > 1),
    // 计数走「渲染轨」（与修后 ServeCommand.countTurns / turnCount 同口径）：引擎注入不占名额。
    // 注意上面的**切页循环**仍用 isTurnStart（UI 轨）—— 那是游标推进语义，后端 cutTurns 也留着，
    // 两侧必须各自对齐，否则速览总数与分页器总数会打架（就是用户报的 17 vs 18）。
    turns: out.filter(isHumanTurn).length,
    totalMsgs: MSGS.length, totalTurns: MSGS.filter(isHumanTurn).length, maxChars: 4000,
  };
}

/** 照后端 railTurns/railLead 的口径压成"一轮一行"（前端测试用它做摘要一致性断言）。 */
function railLead(s, lead) {
  const t = String(s || '').trim().replace(/\s+/g, ' ');
  return t.length <= lead ? t : t.slice(0, lead).replace(/\s+$/, '') + '…';
}
function railIndex(q, src) {
  const list = src || MSGS;
  const turns = Number(q.get('turns') || 100);
  const before = Number(q.get('before') || 0);
  const win = before > 0 ? list.filter((m) => m.seq < before) : list.slice();
  const rows = [];
  let cur = null, started = win.length > 0 && isHumanTurn(win[0]);
  // 线上字段名是 t（后端 railTurnJson），这里也用它，避免测试只验形状不验契约
  for (const m of win) {
    // 轮边界用「真人轮」（与修后的 ServeCommand.railTurns 一致）：引擎注入不得另起一行，
    // 前端 buildTurns 也不会为它开 .wrap.turn —— 两侧同一口径，索引行才点点得动。
    if (isHumanTurn(m)) {
      if (cur && (cur.q || cur.a || cur.t)) rows.push(cur);
      cur = { seq: m.seq, q: '', a: '', t: 0 };
      started = true;
    } else if (!cur) {
      cur = { seq: m.seq, cont: 1, q: '', a: '', t: 0 };
    } else if (!started) cur.cont = 1;
    if (!cur) continue;
    for (const p of (m.parts || [])) {
      if (p.k !== 'text' || p.synthetic) continue;
      const v = railLead(p.text, 260);
      if (!v) continue;
      // 提问行只认真人说的话：注入渲染成 .msg.note（无气泡），后端 rowsOf 取不到它
      if (isHumanTurn(m) && !cur.q) cur.q = v;
      if (m.role === 'ASSISTANT') cur.a = v;
    }
    cur.t += (m.parts || []).filter((p) => p.k === 'tool').length;
  }
  if (cur && (cur.q || cur.a || cur.t)) rows.push(cur);
  const page = rows.slice(Math.max(0, rows.length - turns));
  return {
    session: q.get('session') || 's1', turns: page,
    oldest: page.length ? page[0].seq : (rows.length ? rows[0].seq : 0),
    newest: rows.length ? rows[rows.length - 1].seq : 0,
    hasMore: page.length > 0 && page[0].seq > 1,
    // 与 /api/history 的 totalTurns 同轨（渲染轨）：两个接口报不同总数，页面就会自相矛盾
    count: page.length, totalTurns: list.filter(isHumanTurn).length, maxChars: 260,
  };
}

http.createServer((req, res) => {
  const u = new URL(req.url, 'http://x');
  const p = u.pathname;
  // STUB_PAGE=1 走「分页对象」形态（与真后端一致：items + 游标 + hasMore），默认仍是裸数组
  // —— 既有的 h5-fold-test 等自测是按裸数组（legacy 路径）写的断言，不改它们的行为。
  if (p === '/api/history') {
    if (!process.env.STUB_PAGE) return api(res, HISTORY.items.map((m, i) => ({ ...m, turn: i })));
    return api(res, pageHistory(u.searchParams));
  }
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
  // 轮次索引（右缘速览栏）：字段与后端 /api/rail 一致 {seq,cont,q,a,t}，由同一份 MSGS 派生，
  // 这样"索引摘要 vs DOM 摘要"的一致性断言才有意义（各造一套假数据就只能测个形状）。
  if (p === '/api/rail') {
    // STUB_NO_RAIL=1 模拟"老后端没有这个接口"：必须 404，让前端走降级分支
    if (process.env.STUB_NO_RAIL) {
      // 逐字照抄真老后端：ServeCommand.handleStatic 对 /api/ 前缀就回这一句
      res.writeHead(404, { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' });
      return res.end('{\"error\":\"no such api\"}');
    }
    // 与 /api/history 同形态：裸数组模式下索引必须来自 HISTORY.items（全部轮次都已渲染，
    // 不该冒出影子条目），分页模式下才用合成的多轮 MSGS。
    const src = process.env.STUB_PAGE ? null : HISTORY.items;
    return api(res, railIndex(u.searchParams, src));
  }
  if (p === '/api/event') { res.writeHead(200, { 'content-type': 'text/event-stream', 'cache-control': 'no-store' }); return; }
  if (p === '/api/health') return api(res, { ok: true });
  let f = path.join(ROOT, p === '/' ? 'index.html' : p);
  if (!f.startsWith(ROOT) || !fs.existsSync(f) || fs.statSync(f).isDirectory()) f = path.join(ROOT, 'index.html');
  res.writeHead(200, { 'content-type': MIME[path.extname(f)] || 'application/octet-stream', 'cache-control': 'no-store' });
  fs.createReadStream(f).pipe(res);
}).listen(PORT, () => process.stderr.write('stub on http://127.0.0.1:' + PORT + '\n'));
