/* SSE 实时事件重放 A/B：在文档创建前把 EventSource 换成可控 shim，
 * 然后按序喂入全部 17 类事件，采集 DOM 指纹 —— 走的是页面自身真实的 onmessage 分派，
 * 不注入任何页面代码、不改业务逻辑。
 * 跑法：node tools/h5-sse-replay.js <devtoolsPort> <base> [等待ms] */
const [, , portArg, BASE, waitArg] = process.argv;
const PORT = portArg || 9333, WAIT = Number(waitArg || 8000);
const R = { url: BASE, steps: [], exceptions: [], consoleErrors: [], hist: null, counts: {}, replay: null };
const say = (m) => process.stderr.write(m + '\n');

// 文档创建前注入：劫持 EventSource 构造，留出 window.__feed(type,data) 钩子
const SHIM = `(() => {
  const Native = window.EventSource;
  let last = null;
  window.__esReady = false;
  window.EventSource = function (url, opt) {
    const es = {
      url, onopen: null, onerror: null, onmessage: null, readyState: 1, withCredentials: false,
      listeners: {},
      addEventListener(t, f) { (this.listeners[t] ||= []).push(f); },
      removeEventListener() {},
      close() { window.__esClosed = true; this.readyState = 2; },
    };
    last = es; window.__es = es;
    // 真实实现仍是 EventSource，只是这里不让它连后端：稍后由 __feed 手工喂事件
    window.__esReady = true;
    queueMicrotask(() => { try { es.onopen && es.onopen({}); } catch (e) {} });
    return es;
  };
  window.__feed = (type, data) => {
    if (!last) return 'no-es';
    const ev = { data: JSON.stringify({ type, data }) };
    try { last.onmessage ? last.onmessage(ev) : (last.listeners.message || []).forEach((f) => f(ev)); return 'ok'; }
    catch (e) { return 'THROW ' + e.message; }
  };
  window.__feedRaw = (s) => { try { last.onmessage({ data: s }); return 'ok'; } catch (e) { return 'THROW ' + e.message; } };
})();
if (typeof Notification === 'undefined') { window.Notification = function () {}; window.Notification.permission = 'denied'; }`;

// 事件序列：覆盖 sse.js 的 17 个 case + 非法 JSON + 串会话过滤
const EVENTS = [
  ['TurnStarted', {}],
  ['ThinkingDelta', { phase: 'plan', text: '先看一下目录结构，' }],
  ['ThinkingDelta', { phase: 'plan', text: '再决定改哪个文件。' }],
  ['ContextWindow', { known: true, limit: 1000000, used: 123456, anchorTokens: 120000, delta: 3456, deltaChars: 900, ratio: 0.35, watermark: 800000, guarded: 141000, messages: 87, phase: 'measured', estimated: false }],
  ['TextDelta', { text: '# 结果\n\n含 **粗体**、`行内码` 与 | 表格 | 起始行。' }],
  ['TextDelta', { text: '\n\n| a | b |\n|---|---|\n| 1 | 2 |' }],
  ['ToolCallStarted', { callId: 'c1', name: 'bash', argsPreview: '{"command":"ls -la"}' }],
  ['ToolCallDone', { callId: 'c1', name: 'bash', outputPreview: 'a.java\nb.java', isError: false }],
  ['ToolCallStarted', { callId: 'c2', name: 'edit_file', argsPreview: '{"path":"/a/b.js","old_text":"const x=1;\\nconst y=2;\\n","new_text":"const x=1;\\nconst z=3;\\n"}' }],
  ['ToolCallDone', { callId: 'c2', name: 'edit_file', outputPreview: '编辑成功 (L1)', isError: false }],
  ['ToolCallStarted', { callId: 'c3', name: 'read_file', argsPreview: '{"path":"/big"}' }],
  ['ToolCallDone', { callId: 'c3', name: 'read_file', outputPreview: 'ERR: 文件不存在', isError: true }],
  ['TodosUpdated', { todosJson: JSON.stringify([{ content: 'A', status: 'completed' }, { content: 'B', status: 'in_progress' }, { content: 'C', status: 'pending' }]) }],
  ['PermissionAsked', { requestId: 'p1', tool: 'bash', resource: 'rm -rf /tmp/x', reason: '需要人工确认', deadlineAt: 0 }],
  ['PermissionReminder', { requestId: 'p1', tool: 'bash', remainingMs: 9000 }],
  ['PermissionResolved', { requestId: 'p1', allowed: true, mode: 'once' }],
  ['QuestionAsked', { requestId: 'q1', deadlineAt: 0, questionsJson: JSON.stringify([{ question: '选哪个方案', header: '方案', options: [{ label: 'A', description: '甲' }, { label: 'B', description: '乙' }], multiple: false }]) }],
  ['QuestionProgress', { requestId: 'q1', answered: 0, total: 1 }],
  ['QuestionReplied', { requestId: 'q1', rejected: false, mode: 'answered' }],
  ['ReminderInjected', { text: '已注入防死循环提醒' }],
  ['RetryScheduled', { attempt: 2, delayMs: 1500 }],
  ['ErrorOccurred', { message: '上游 5xx' }],
  ['__RAW__', '{"type":"TextDelta","data":{"text":"这条不该显示：非法JSON下面会测"}'],
  ['__BADJSON__', '{not json'],
  ['RunDone', { stopReason: 'max_turns' }],
];

const FP = `(() => {
  const hist = {};
  document.querySelectorAll('#stream *').forEach(e => {
    const c = (typeof e.className === 'string' ? e.className : '').trim();
    if (c) c.split(/\\s+/).forEach(k => { if (k) hist[k] = (hist[k] || 0) + 1; });
  });
  const txt = (s) => { const e = document.querySelector(s); return e ? (e.textContent || '').trim().slice(0, 90) : null; };
  const norm = (x) => typeof x === 'string'
    ? x.replace(/\\d[\\d,]{2,}/g, '<N>').replace(/\\d+\\s*(秒|分)/g, '<T>$1').replace(/[\\d.]+k\\//g, '<N>/').replace(/\\d+%/g, '<P>%').replace(/\\d+轮/g,'<N>轮').slice(0, 90)
    : x;
  const st = document.getElementById('stream');
  return JSON.stringify({
    hist,
    counts: {
      streamKids: st ? st.children.length : -1,
      total: document.querySelectorAll('#stream *').length,
      tools: document.querySelectorAll('#stream .tool').length,
      cards: document.querySelectorAll('#stream .card').length,
      notes: document.querySelectorAll('#stream .note').length,
      banner: document.querySelectorAll('#stream .banner').length,
      turn: document.querySelectorAll('#stream .turn').length,
      bubble: document.querySelectorAll('#stream .bubble').length,
      mdTables: document.querySelectorAll('#stream table').length,
      doneChip: !!document.querySelector('#done-chip'),
      todosPanel: (() => { const t = document.querySelector('#todos'); return t ? (t.className + ' :: ' + norm(t.textContent.slice(0, 60))) : null; })(),
      preText: norm([...document.querySelectorAll('#stream pre')].map(e => (e.textContent || '').slice(0, 30)).join('||')),
      bubbleTexts: [...document.querySelectorAll('#stream .bubble')].map(e => norm((e.textContent || '').slice(0, 60))).join('||'),
      conn: norm(txt('#conn')), stats: norm(txt('#stats')), ctx: norm(txt('#ctx')),
      injectHint: norm(txt('#inject-hint')),
      sendHidden: (() => { const e = document.querySelector('#send'); return e ? e.className : null; })(),
      stopHidden: (() => { const e = document.querySelector('#stop'); return e ? e.className : null; })(),
      revertDisabled: (() => { const e = document.querySelector('#revert'); return e ? e.disabled : null; })(),
      // 合成事件专属文本探针：确认事件确实进了 DOM（而非只渲染了历史），从而证明本测试非空跑
      markers: {
        todos: norm((document.querySelector('#todos') || {}).textContent),
        injected: document.body.textContent.includes('已注入防死循环提醒'),
        retrying: document.body.textContent.includes('LLM 重试中'),
        upstreamErr: document.body.textContent.includes('上游 5xx'),
        maxTurnsBanner: document.body.textContent.includes('轮数上限'),
        mdH1: document.querySelectorAll('#stream h1').length,
        myTable: [...document.querySelectorAll('#stream table')].length,
        cardTexts: [...document.querySelectorAll('#stream .card')].map((e) => norm((e.textContent || '').replace(/\\s+/g, ' ').slice(0, 46))).join('||'),
        lastTools: [...document.querySelectorAll('#stream .tool .title')].slice(-5).map((e) => e.textContent).join('||'),
      },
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
    ws.send(JSON.stringify({ id: mid, method, params, sessionId: sessionId || S.id }));
  });
  ws.onmessage = (ev) => {
    const m = JSON.parse(ev.data);
    if (m.id && pending.has(m.id)) { pending.get(m.id)(m.result); pending.delete(m.id); return; }
    if (m.method === 'Runtime.exceptionThrown') {
      const d = m.params.exceptionDetails;
      R.exceptions.push(String((d.exception && (d.exception.description || d.exception.value)) || d.text).split('\n')[0].slice(0, 140));
    } else if (m.method === 'Log.entryAdded' && m.params.entry.level === 'error') {
      const t = String(m.params.entry.text).split('\n')[0];
      if (!/Failed to load resource|status of 404|status of 405/.test(t)) R.consoleErrors.push(t.slice(0, 140));
    }
  };
  const t = await raw('Target.createTarget', { url: 'about:blank' }, undefined);
  const a = await raw('Target.attachToTarget', { targetId: t.targetId, flatten: true });
  S.id = a.sessionId;
  const ev = async (expr) => {
    const r = await raw('Runtime.evaluate', { expression: expr, returnByValue: true });
    return r.exceptionDetails ? '__ERR__ ' + r.exceptionDetails.text : r.result.value;
  };
  await raw('Runtime.enable', {}); await raw('Log.enable', {}); await raw('Page.enable', {});
  await raw('Page.addScriptToEvaluateOnNewDocument', { source: SHIM });
  await raw('Page.navigate', { url: BASE + '/' });
  await new Promise((r) => setTimeout(r, WAIT));
  R.steps.push('shim=' + await ev(`typeof window.__feed`));

  // 必须先锁定静态会话：boot() 里 loadSessions() 会自动选 sessions[0]，而那通常是 Agent
  // 自己正在进行的对话（轮数实时增长），RunDone→refreshTail() 拉到的历史两次运行不同，
  // A/B 就失去意义。"暂停原因分析111" 是 25 轮的静态会话。
  const pick = process.argv[5] || '暂停原因分析111';
  const SKIP_RUNDONE = process.argv[6] === 'no-run-done';   // 不喂 RunDone：否则 refreshTail() 会用落库真值重建尾轮，把合成的 note/banner 覆盖掉，只验到"不抛异常"而看不到渲染内容
  R.steps.push('选中=' + await ev(`(() => {
    const i = [...document.querySelectorAll('#sessions > *')];
    const e = i.find((x) => x.textContent.includes(${JSON.stringify(pick)})) || i[0];
    if (!e) return 'none';
    (e.querySelector('.s-title') || e).click();
    return (e.textContent || '').trim().slice(0, 22);
  })()`));
  await new Promise((r) => setTimeout(r, WAIT));

  // 喂事件（保留 sessionId 让页面自身的会话过滤生效）
  const results = [];
  for (const [type, data] of EVENTS) {
    if (SKIP_RUNDONE && type === 'RunDone') continue;
    if (type === '__BADJSON__') { results.push('badJson:' + await ev(`window.__feedRaw(${JSON.stringify(data)})`)); continue; }
    if (type === '__RAW__') { results.push('rawTrunc:' + await ev(`window.__feedRaw(${JSON.stringify(data)})`)); continue; }
    const d = { ...data };
    const r = await ev(`window.__feed(${JSON.stringify(type)}, ${JSON.stringify(d)})`);
    results.push(type + ':' + r);
    await new Promise((x) => setTimeout(x, 260));   // 给 rAF / pump 一点时间
  }
  R.replay = results;
  await new Promise((r) => setTimeout(r, 4000));

  const fp = await ev(FP);
  try { const o = JSON.parse(fp); R.hist = o.hist; R.counts = o.counts; } catch (e) { R.hist = { parse_fail: String(fp).slice(0, 200) }; }
  R.steps.push('采集完成');
  await raw('Target.closeTarget', { targetId: t.targetId }).catch(() => {});
  ws.close();
  console.log(JSON.stringify(R, null, 1));
  process.exit(0);
}
setTimeout(() => { console.log(JSON.stringify(R, null, 1)); say('WATCHDOG'); process.exit(0); }, WAIT * 4 + EVENTS.length * 400 + 30000).unref?.();
main().catch((e) => { say('FAILED ' + e.message); console.log(JSON.stringify(R, null, 1)); process.exit(1); });
