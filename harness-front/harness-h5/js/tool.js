/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { scheduleCull } from './cull.js';
import { esc, fmtNum, hl, md, stripAnsi } from './md.js';
import { SUM, fetchRaw } from './pager.js';
import { autoScroll, el, goBottom } from './scroll.js';
import { $, api, state } from './state.js';
import { msgNode } from './turn.js';

/* ---------------- 工具卡（inline/block 两形态，参照 opencode ToolPart） ---------------- */
const TOOL_ICON = { bash: '$', read_file: '→', write_file: '←', edit_file: '✎', read_skill: '✦', task: '◆', todowrite: '□', question: '❓' };
const DOTS = ['⠋', '⠙', '⠹', '⠸', '⠼', '⠴', '⠦', '⠧', '⠇', '⠏'];
let spinTimer = 0, spinI = 0;
/* 当前在转的 spinner 节点。原先每 80ms 做一次 document.querySelectorAll('.spinner')
   —— 长任务里那是全树扫描，纯浪费（§1-8）。Set 只装真在转的几个，节点被摘掉后
   靠 isConnected 自愈，不需要调用方显式 unregister。 */
const spinners = new Set();
function spinPaint() {
  for (const n of spinners) {
    if (!n.isConnected) { spinners.delete(n); continue; }
    n.textContent = DOTS[spinI];
  }
}
function spinStart() {
  if (spinTimer) return;
  spinTimer = setInterval(() => { spinI = (spinI + 1) % DOTS.length; spinPaint(); }, 80);
}
function spinStop() {
  if (!spinTimer) return;
  clearInterval(spinTimer);
  spinTimer = 0;
  for (const n of spinners) if (n.isConnected) n.textContent = '⋯';
  spinners.clear();
}
const parseArgs = (a) => { try { return JSON.parse(a) || {}; } catch (e) { return {}; } };
const extLang = (p) => (p && p.includes('.') ? p.split('.').pop().toLowerCase() : '');
const kv = (a, n) => Object.keys(a).slice(0, n || 3).map((k) => `${k}=${typeof a[k] === 'string' ? a[k] : JSON.stringify(a[k])}`).join(', ');
const trunc = (s, n) => { s = String(s == null ? '' : s); return s.length > n ? s.slice(0, n) + '…' : s; };

/* edit_file：从 arguments 现算 unified 风格行级 diff（头尾各留 2 行上下文）。
 * maxRows 是本次修复最核心的一刀：原先这里完全无上限，改一次几千行的文件就生成几千个
 * <span class="dl"> 节点 —— 实测是浏览器渲染层崩溃的最大单点炸弹。[方案 §1-3 / §4.4]
 * 返回 hidden = 被折叠掉的行数，>0 时调用方挂「展开完整 diff」入口。 */
function diffOf(oldT, newT, maxRows) {
  const a = String(oldT || '').split('\n'), b = String(newT || '').split('\n');
  let p = 0;
  while (p < a.length && p < b.length && a[p] === b[p]) p++;
  let s = 0;
  while (s < a.length - p && s < b.length - p && a[a.length - 1 - s] === b[b.length - 1 - s]) s++;
  const cap = maxRows == null ? SUM.diff : maxRows;
  const rows = [];
  let hidden = 0;
  const push = (k, lines) => {
    for (const l of lines) {
      if (cap > 0 && rows.length >= cap) { hidden++; continue; }
      rows.push([k, l]);
    }
  };
  a.slice(Math.max(0, p - 2), p).forEach((l) => { if (cap <= 0 || rows.length < cap) rows.push(['ctx', l]); });
  const del = a.slice(p, a.length - s), add = b.slice(p, b.length - s);
  push('del', del);
  push('add', add);
  b.slice(b.length - s, b.length - s + 2).forEach((l) => { if (cap <= 0 || rows.length < cap) rows.push(['ctx', l]); else hidden++; });
  return { rows, del: del.length, add: add.length, hidden };
}
function diffBlock(oldT, newT, maxRows) {
  const d = diffOf(oldT, newT, maxRows);
  const body = d.rows.map(([k, l]) => `<span class="dl ${k}">${k === 'ctx' ? ' ' : k === 'add' ? '+' : '-'} ${esc(l) || '&nbsp;'}</span>`).join('');
  // +A/−B 徽标算的是**全量**增删行数，不是被折叠后剩下的那几条 —— 折叠只影响显示，不能骗人
  const badge = `<span class="badge add">+${d.add}</span> <span class="badge del">−${d.del}</span>`;
  return { html: `<div class="diff">${body}</div>`, badge, hidden: d.hidden };
}
/**
 * write_file 的代码面板。原先 400 行是**硬切且不吭声**（§1-4：全链路唯一覆盖 write_file 的上限，
 * 但用户看不到被切了）——现在照旧设上限，同时把 hidden 报给调用方去挂展开入口。
 * maxLines<=0 = 展开态，一行不切。
 */
function codePanel(text, lang, maxLines) {
  const all = String(text || '').replace(/\n$/, '').split('\n');
  const cap = maxLines == null ? SUM.code : maxLines;
  const cut = cap > 0 && all.length > cap;
  const lines = cut ? all.slice(0, cap) : all;
  return {
    html: `<pre class="code" data-ln><button class="copy" title="复制">⧉</button><code>`
      + lines.map((l) => `<span class="pl">${hl(l, lang) || '&nbsp;'}</span>`).join('') + `</code></pre>`,
    hidden: cut ? all.length - cap : 0,
    total: all.length,
  };
}
function todoList(items) {
  const icon = { completed: '[✓]', in_progress: '[•]', pending: '[ ]' };
  const cls = { completed: 'done', in_progress: 'prog', pending: 'pend' };
  const norm = (s) => (s === 'completed' || s === 'complete' || s === 'done' ? 'completed'
    : s === 'in_progress' || s === 'progress' ? 'in_progress' : 'pending');
  return '<div class="todos">' + items.map((t) => {
    const st = norm(t.status);
    return `<div class="ti ${cls[st]}"><i>${icon[st]}</i><span>${esc(trunc(t.content, 160))}</span></div>`;
  }).join('') + '</div>';
}
function toolTitle(name, a) {
  const p = (s) => `<span class="path">${esc(s)}</span>`;
  switch (name) {
    case 'bash': return p('$ ' + trunc(a.command, 120));
    case 'read_file': return `Read ${p(a.path || a.file || '')}` + (a.offset || a.limit ? ` <span class="arg">[offset=${a.offset || 1}, limit=${a.limit || 2000}]</span>` : '');
    case 'write_file': return `Wrote ${p(a.path || '')}` + (a.content ? ` <span class="arg">${String(a.content).split('\n').length} 行</span>` : '');
    case 'edit_file': return `Edit ${p(a.path || '')}`;
    case 'read_skill': return `Skill ${p(a.name || '')}`;
    case 'task': return `Task ${p(trunc(a.description || a.prompt || '', 90))}`;
    case 'todowrite': return `Todos <span class="arg">(${(a.todos || []).length})</span>`;
    case 'question': return 'Question';
    default: return `${esc(name)} <span class="arg">${esc(trunc(kv(a, 2), 90))}</span>`;
  }
}
/**
 * 工具卡正文。opt 给的是「摘要态」口径（渲染窗口的一部分），SSE 实时渲染与历史回放共用一套骨架：
 *  · seq>0     —— 该消息的游标，>0 才可能回源 /api/raw 取完整原文（0 = 流式期间还没有落库行）
 *  · cut       —— 服务端把 arguments 切过（edit_file 的 old/new_text 是残缺的，diff 只是预览）
 *  · stateCut  —— 服务端把 output/error 切过
 *  · live      —— SSE 增量刷新中：outputPreview 只有 150 字符，不能当"完整输出"下结论
 */
function toolBodyHtml(name, a, output, isError, opt) {
  const o = opt || {};
  // o.full=true = 展开态：一行都不折（用于点击后重建完整正文）。上限置 0 即关闭折叠。
  const capDiff = o.full ? 0 : SUM.diff;
  const capOut = o.full ? 0 : SUM.output;
  let h = '';
  if (name === 'bash' && a.command) h += `<div class="cmd">${esc(a.command)}</div>`;
  if (name === 'edit_file') {
    const d = diffBlock(a.old_text, a.new_text, capDiff);
    h += d.html;
    // d.hidden>0 只覆盖"前端按行折叠"这一种看不全；**o.cut 才是权威信号**：
    // 入参本身不是合法 JSON（如含裸换行的旧数据）时 parseArgs 返回 {}，diff 是空的、
    // hidden=0，若只看 hidden 就永远不给入口，用户再也没机会看到完整 diff（实测 seq=5999）。
    if (d.hidden > 0 || o.cut) {
      // 上限生效必须说清楚"还有多少没显示"，否则用户以为改动就只有这些（比不折叠更坏）。
      h += `<button type="button" class="fold">⤓ 展开完整 diff（`
        + (d.hidden > 0 ? `另有 ${fmtNum(d.hidden)} 行未显示` : '入参已被服务端截断')
        + (o.cut ? ' · arguments 不完整' : '') + '）</button>';
    }
  }
  if (name === 'write_file' && a.content) {
    const c = codePanel(a.content, extLang(a.path), o.full ? 0 : SUM.code);
    h += c.html;
    if (c.hidden > 0 || o.cut) {
      h += `<button type="button" class="fold">⤓ 展开完整内容${c.hidden > 0
        ? `（另有 ${fmtNum(c.hidden)} 行，共 ${fmtNum(c.total)} 行）` : '（入参已被服务端截断）'}</button>`;
    }
  }
  if (name === 'todowrite' && Array.isArray(a.todos)) h += todoList(a.todos);
  if (output != null && String(output).length) {
    const lines = stripAnsi(String(output)).split('\n');
    const capped = capOut > 0 && lines.length > capOut;
    const shown = capped ? lines.slice(0, capOut).join('\n') : lines.join('\n');
    h += `<div class="out${isError ? ' err' : ''}">${esc(shown)}`
      + (capped ? `\n… 另有 ${fmtNum(lines.length - capOut)} 行未显示（共 ${fmtNum(lines.length)} 行）` : '')
      + `</div>`;
    if (capped || o.stateCut) {
      // 两种"看不全"要分开说：行数被前端折叠 vs 服务端按 maxChars 切过字符
      const why = capped
        ? `另有 ${fmtNum(lines.length - capOut)} 行未显示（共 ${fmtNum(lines.length)} 行）`
        : `服务端已按 ${fmtNum(state.pager.maxChars || 4000)} 字符截断，展开取完整原文`;
      h += `<button type="button" class="fold">⤓ 展开完整输出（${why}）</button>`;
    }
  }
  return h;
}
function toolCard(callId, name, args, status, output, opt) {
  const o = opt || {};
  let card = document.querySelector(`.tool[data-id="${CSS.escape(callId)}"]`);
  if (!card) {
    const host = o.host || ensureBubbleHost();
    card = el('tool ' + (status || 'pending'));
    card.dataset.id = callId;
    card.dataset.name = name || '';
    if (o.seq) card.dataset.seq = o.seq;         // 回源原文靠它
    card.innerHTML = `<div class="head"><span class="st"></span>`
      + `<span class="ic">${TOOL_ICON[name] || '⚙'}</span><span class="title"></span><span class="bg"></span>`
      + `<span class="peek"></span><span class="hint"></span></div><div class="body"></div>`;
    host.appendChild(card);
    card.querySelector('.head').onclick = () => toggleTool(card);
  }
  if (args) card.dataset.args = args;            // Done 事件不再带 args，复用 Started 的
  const raw = card.dataset.args || '';
  const a = parseArgs(raw);
  card.querySelector('.title').innerHTML = Object.keys(a).length ? toolTitle(name, a) : esc(trunc(raw || name, 140));
  // 徽标要自己算 +A/−B：原先写 diffOf(...).badge，而 diffOf 根本不返回 badge
  // → 每张 edit_file 卡的徽标位都是字符串 "undefined"（既有 bug，顺手修）。
  if (name === 'edit_file' && Object.keys(a).length) {
    const d = diffOf(a.old_text, a.new_text, 1);   // 只为拿 add/del 计数，不需要行内容
    card.querySelector('.bg').innerHTML = `<span class="badge add">+${d.add}</span> <span class="badge del">−${d.del}</span>`;
  }
  if (status) {
    const wasOpen = card.classList.contains('open');
    card.className = 'tool ' + status + (wasOpen ? ' open' : '');
    if (status === 'err' && /拒绝|reject|abort/i.test(output || '')) card.classList.add('rej');
    const st = card.querySelector('.st');
    st.className = 'st ' + (status === 'err' ? 'err' : status === 'stale' ? 'mut' : 'ok');
    st.textContent = status === 'ok' ? '✓' : status === 'stale' ? '–' : '✗';
    card.querySelector('.hint').textContent = status === 'stale' ? '' : 'click';
    if (status !== 'running') spinMaybeStop();
  } else {
    const st = card.querySelector('.st');
    st.className = 'st run';
    st.innerHTML = '<span class="spinner">' + DOTS[spinI] + '</span>';
    spinners.add(st.firstChild);   // 注册进模块级集合，替掉每 80ms 一次的全树 querySelectorAll
  }
  const body = card.querySelector('.body');
  const html = toolBodyHtml(name, Object.keys(a).length ? a : {}, output, status === 'err', o);
  // body.innerHTML 每次状态刷新都会重写一遍，所以折叠入口的点击必须在赋值后重新绑定
  if (html) { body.innerHTML = html; bindFold(card, body, name, o, status === 'err'); }
  // 需求 b：工具卡收起时也要说清"这一步得到了什么"，否则一行标题等于把信息藏起来。
  // 只取首行、只截 90 字符 —— 展开态由 CSS 隐藏 .peek，两份内容不会同时占版面。
  const peek = card.querySelector('.peek');
  if (peek) {
    if (status === 'err') {
      peek.textContent = '✗ ' + trunc(firstLine(output) || name || '', 90);
      peek.className = 'peek err';
    } else if (status === 'ok' || status === 'stale') {
      peek.textContent = trunc(firstLine(output) || '（无输出）', 90);
      peek.className = 'peek';
    } else {
      peek.textContent = '';
    }
  }
  // 出错仍然自动摊开：失败原因属于"必须看见"的信息，收起只会逼用户每张都点一遍。
  if (status === 'err') card.classList.add('open');
  autoScroll();
  scheduleCull();   // 运行期节点封顶：SSE 每来一张工具卡都可能越界（§4.5）
  return card;
}
/** 输出的第一行非空文本（先剥 ANSI，再切超长行）——给收起态的一行预览用。 */
function firstLine(s) {
  const raw = stripAnsi(String(s == null ? '' : s));
  for (const l of raw.split('\n')) {
    const t = l.trim();
    if (t) return t.length > 200 ? t.slice(0, 200) + '…' : t;
  }
  return '';
}
/**
 * 「展开完整 diff / 完整输出」：首屏只建摘要节点，原文按 seq 回源 /api/raw 后**只在该节点**
 * 跑一次 diffOf()/渲染（§4.4）。展开新增的节点仍在这一个 .msg 里，§4.5 的按轮计数照旧成立。
 */
function bindFold(card, body, name, o, isError) {
  if (!o || !o.seq) return;           // 流式期间还没有落库游标：不给回源入口（RunDone 后尾轮刷新会补上）
  card.querySelectorAll('.fold').forEach((f) => {
    if (f.dataset.bound) return;
    f.dataset.bound = '1';
    f.onclick = async () => {
      f.disabled = true;
      const tip = f.textContent;
      f.textContent = '取原文…';
      const m = await fetchRaw(o.seq);
      if (!m) { f.textContent = '展开失败，点此重试'; f.disabled = false; return; }
      const p = (m.parts || []).find((x) => x && x.k === 'tool' && (!o.callId || x.callId === o.callId))
        || (m.parts || []).find((x) => x && x.k === 'tool');
      if (!p) { f.textContent = tip; f.disabled = false; return; }
      const st = p.state || {};
      const out = st.output != null ? st.output : st.error;
      const full = { seq: o.seq, callId: p.callId, full: true };   // full=true → 不设行数上限
      const args = parseArgs(p.arguments || '');
      const html = toolBodyHtml(name, args, out, st.s === 'failed', full);
      if (html) body.innerHTML = html;
      card.classList.add('open');
      // 展开态本身不再产生 .fold（因为没东西被折叠），所以"收起"入口要显式补一个。
      // 旧写法是 body.querySelector('.fold') 然后改文案 —— 展开态里根本没有 .fold，
      // 那个分支永远走不到（且 document.querySelector 版本还会误伤别轮）。
      const back = document.createElement('button');
      back.type = 'button';
      back.className = 'fold';
      back.textContent = '⤒ 收起，回到摘要态';
      back.onclick = () => {
        body.innerHTML = toolBodyHtml(name, args, out, isError, o);
        bindFold(card, body, name, o, isError);
        if (state.pinned) goBottom();
      };
      body.appendChild(back);
      if (state.pinned) goBottom();
    };
  });
}
/* 没有仍在跑的工具卡就停掉帧定时器 */
function spinMaybeStop() {
  for (const n of spinners) if (n.isConnected) return;   // 还有在转的就别停定时器
  spinners.clear();
  spinStop();
}
function toggleTool(card) {
  card.classList.toggle('open');
  const body = card.querySelector('.body');
  if (body.innerHTML) return;
  body.innerHTML = '<div class="out">（无输出）</div>';
}
function ensureBubbleHost() {
  // 工具卡片挂在最近一个 assistant 消息块里；没有则在本轮内新开一个
  if (state.curBubble && state.curBubble.isConnected) return state.curBubble.closest('.msg');
  const m = msgNode('assistant');
  const b = el('bubble md');
  m.appendChild(b);
  state.curBubble = b;
  state.curBuf = state.curBuf || '';
  return m;
}


export { DOTS, TOOL_ICON, bindFold, codePanel, diffBlock, diffOf, ensureBubbleHost, extLang, firstLine, kv, parseArgs, spinMaybeStop, spinPaint, spinStart, spinStop, spinTimer, spinners, todoList, toggleTool, toolBodyHtml, toolCard, toolTitle, trunc };
