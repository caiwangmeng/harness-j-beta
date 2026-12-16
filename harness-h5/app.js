/* harness-j 浏览器控制台 —— 零框架 vanilla JS，SSE 流式渲染 */
'use strict';

const $ = (s, el) => (el || document).querySelector(s);
const streamEl = $('#stream');

const state = {
  session: null,
  es: null,
  running: false,
  curBubble: null,     // 流式中的 assistant 文本节点
  curBuf: '',
  curThinking: null,
  raf: 0,
  stats: { turns: 0, input: 0, cacheRead: 0, cacheWrite: 0, output: 0, prompt: 0, hit: -1 },
  ctx: null,           // 上下文窗口快照（后台 ContextMeter 出数，见 /api/stats 的 ctx 与 ContextWindow 事件）
  statsAt: 0,
  model: '',
  thinking: false,
  pinned: true,
  workdir: '',
};

/* ---------------- api ---------------- */
async function api(path, body) {
  const opt = body ? { method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) } : {};
  const r = await fetch(path, opt);
  return r.json();
}

/* ---------------- 计量（后端持久化，页面只展示） ---------------- */
const ZERO = { turns: 0, input: 0, cacheRead: 0, cacheWrite: 0, output: 0, prompt: 0, hit: -1 };
const HIT_BAD = 70;                 // 命中率低于该值标红
const fmtTok = (n) => (n || 0).toLocaleString('en-US');
const promptOf = (s) => s.prompt != null ? s.prompt : ((s.input || 0) + (s.cacheRead || 0) + (s.cacheWrite || 0));

/* ---------------- 上下文窗口仪表 ----------------
 * 口径全在后台（harness-context/ContextMeter）：used = 最近一次实测 prompt 三桶（锚点）+ 锚点后新增文本
 * 按动态密度换算的增量；guarded 才是判定值（增量含 1.15 余量），水位线 watermark 也由后台给。
 * 页面只做两件"简单计算"：used/limit 的百分比、按阈值上色——不复制任何判定逻辑。
 * 两个来源同一套字段：SSE 的 ContextWindow 事件（实时）与 /api/stats 的 ctx（刷新后读回 event 表）。 */
const CTX_WARN = 70;                  // 占窗口 ≥70% 转黄
const CTX_BAD = 90;                   // ≥90% 转红
const ctxCls = (p) => (p >= CTX_BAD ? 'bad' : p >= CTX_WARN ? 'warn' : '');
const fmtK = (n) => {
  const v = Math.max(0, Math.round(n || 0));
  if (v >= 1e6) return (v / 1e6).toFixed(1).replace(/\.0$/, '') + 'M';
  if (v >= 1000) return (v / 1000).toFixed(1).replace(/\.0$/, '') + 'k';
  return String(v);
};
/* 百分比：-1 = 未知（模型没声明窗口 / 还没有快照）。未知绝不当 0% 显示。 */
const ctxPct = (c) => (c && c.known !== false && c.limit > 0) ? c.used * 100 / c.limit : -1;
const ctxChip = (c) => {
  const p = ctxPct(c);
  if (!c || p < 0) return '';
  return ` · 上下文 <span class="cx ${ctxCls(p)}">${c.estimated ? '~' : ''}${Math.round(p)}%</span>`;
};
function ctxTip(c) {
  const rows = [`上下文占用 ${fmtTok(c.used)} / ${fmtTok(c.limit)} tokens`];
  rows.push(`实测锚点 ${fmtTok(c.anchorTokens)} + 密度换算增量 ${fmtTok(c.delta)}`
    + `（新增 ${fmtTok(c.deltaChars)} 字符 × ${(c.ratio || 0).toFixed(4)} tk/char）`);
  if (c.watermark > 0) {
    rows.push(`压缩水位线 ${fmtTok(c.watermark)}（判定值 ${fmtTok(c.guarded)}，`
      + (c.guarded >= c.watermark ? '已触线，下一轮会压缩' : `余量 ${fmtTok(c.watermark - c.guarded)}`) + '）');
  }
  rows.push(`参与上下文 ${c.messages} 条 · 相位 ${c.phase === 'measured' ? '本轮实测回传' : '发请求前预测'}`);
  if (c.estimated) rows.push('整段按密度估算：还没有 provider 回传的 usage 基线');
  return rows.join('\n');
}
function renderCtx() {
  const box = $('#ctx');
  if (!box) return;
  const c = state.ctx;
  const bar = (w) => `<span class="ctx-bar"><i class="ctx-fill" style="width:${w}%"></i></span>`;
  if (!c) {
    box.className = 'ctx na';
    box.title = '本会话还没有上下文快照：跑一轮后显示真实占用';
    box.innerHTML = `<span class="ctx-lb">上下文</span><span class="ctx-pct">—</span>${bar(0)}`;
    return;
  }
  const p = ctxPct(c);
  if (p < 0) {
    // 未声明窗口：给绝对值，不猜百分比
    box.className = 'ctx na';
    box.title = ctxTip(c) + '\n模型未声明上下文窗口，只显示绝对 token 数';
    box.innerHTML = `<span class="ctx-lb">上下文</span><span class="ctx-pct">${fmtK(c.used)}</span>${bar(0)}`;
    return;
  }
  box.className = 'ctx' + (ctxCls(p) ? ' ' + ctxCls(p) : '');
  box.title = ctxTip(c);
  // 进度条夹到 100%，文字用真值——超线也得看得见（夹成 100% 会把"已超"和"刚好"混为一谈）
  box.innerHTML = `<span class="ctx-lb">上下文</span>`
    + `<span class="ctx-pct">${c.estimated ? '~' : ''}${Math.round(p)}%</span>`
    + `${bar(Math.min(100, p))}`
    + `<span class="ctx-tok">${fmtK(c.used)}/${fmtK(c.limit)}${c.estimated ? ' <span class="ctx-est">估</span>' : ''}</span>`;
}

async function loadStats(force) {
  if (!state.session) { $('#stats').textContent = ''; return state.stats; }
  if (!force && performance.now() - state.statsAt < 2000) return state.stats;
  state.statsAt = performance.now();
  try {
    const st = await api('/api/stats?session=' + encodeURIComponent(state.session));
    if (st && st.session === state.session) {
      state.stats = Object.assign({}, ZERO, st);
      if (st.model) state.model = st.model;
      state.ctx = st.ctx || null;
      renderCtx();
      if (typeof st.workdir === 'string') renderWorkdir(st.workdir);
      renderStats();
    }
  } catch (e) {}
  return state.stats;
}
const THINK_KEY = 'harness.thinking';function renderThink() {
  const b = $('#think');
  if (!b) return;
  b.classList.toggle('on', !!state.thinking);
  b.setAttribute('aria-pressed', state.thinking ? 'true' : 'false');
  b.title = state.thinking
    ? '慢思考已启用：每轮先跑一次无工具规划（小黑屋），再带工具执行'
    : '慢思考已关闭：直接带工具执行';
}
function setThinking(on) {
  state.thinking = !!on;
  try { localStorage.setItem(THINK_KEY, on ? '1' : '0'); } catch (e) {}
  renderThink();
}

function renderTodos(todosJson) {
  const box = $('#todos');
  if (!box) return;
  let items = [];
  try { items = JSON.parse(todosJson || '[]'); } catch (e) {}
  if (!items.length) { box.classList.add('hidden'); box.innerHTML = ''; return; }
  const done = items.filter((t) => t.status === 'completed' || t.status === 'complete').length;
  box.classList.remove('hidden');
  box.innerHTML = `<div class="hd">待办 <b>${done}/${items.length}</b></div>` + todoList(items);
}
function renderStats() {
  const s = state.stats;
  const hit = s.hit < 0
    ? '<span class="hit na">—</span>'
    : `<span class="hit ${s.hit < HIT_BAD ? 'bad' : 'good'}">${s.hit}%</span>`;
  $('#stats').innerHTML = `轮次 ${s.turns}`
    + ` · 输入 ${fmtTok(s.input)}`
    + ` · 缓存读 ${fmtTok(s.cacheRead)}`
    + ` · 缓存写 ${fmtTok(s.cacheWrite)}`
    + ` · 输出 ${fmtTok(s.output)}`
    + ` · 缓存命中率 ${hit}`;
}

/* ---------------- markdown（GFM 子集，零依赖；能力矩阵参照 opencode TUI） ---------------- */
function esc(s) {
  return String(s).replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;');
}
const stripAnsi = (s) => String(s).replace(/\x1b\[[0-9;?]*[A-Za-z]/g, '');
const RE_FENCE = /^ *```([\w+#.\-]*)\s*$/;
const RE_UL = /^( *)[-*+] +(.*)$/;
const RE_OL = /^( *)\d+[.)] +(.*)$/;
const RE_ITEM = /^( *)([-*+]|\d+[.)]) +(.*)$/;
const safeUrl = (u) => (/^(https?:|mailto:)/i.test(u) ? u : '#');

/* 行内：先摘出 code span 占位，避免其中的 ** 被当粗体 */
function inline(src) {
  const held = [];
  let s = src.replace(/`([^`\n]+)`/g, (m, c) => {
    held.push(`<code class="inline">${c}</code>`);
    return `\u0000${held.length - 1}\u0000`;
  });
  s = s.replace(/\*\*([^*]+)\*\*/g, '<strong>$1</strong>');
  s = s.replace(/(^|[\s(（])\*([^*\n]+)\*(?=[\s).,;:!?）]|$)/g, '$1<em>$2</em>');
  s = s.replace(/~~([^~]+)~~/g, '<del>$1</del>');
  s = s.replace(/\[([^\]]+)\]\(([^)\s]+)\)/g, (m, t, u) => `<a href="${safeUrl(u)}" target="_blank" rel="noopener">${t}</a>`);
  s = s.replace(/(^|[\s(（])((?:https?:\/\/|www\.)[^\s<)（]+)/g,
    (m, p, u) => `${p}<a href="${safeUrl(/^[a-z]/.test(u) ? u : 'https://' + u)}" target="_blank" rel="noopener">${u}</a>`);
  return s.replace(/\u0000(\d+)\u0000/g, (m, i) => held[+i]);
}

/* 代码块高亮：按语言注释符 + 关键字表做一遍分词（等价 opencode 的 syntax* token） */
const KW = {
  js: 'const let var function return if else for while do class extends new async await try catch finally throw import export from default null undefined this typeof instanceof in of void switch case break continue yield static get set delete',
  java: 'public private protected static final class interface enum record extends implements return new if else for while do try catch finally throws throw import package void null true false this super synchronized volatile abstract switch case break continue instanceof var assert',
  go: 'package import func return if else for range var const type struct interface map chan go defer nil true false string int int64 error make new switch case break continue fallthrough',
  py: 'def class return if elif else for while in not and or import from as try except finally raise with lambda yield pass global nonlocal None True False async await assert del',
  sh: 'if then else elif fi for while do done case esac function return export local set source echo exit trap readonly shift',
  sql: 'SELECT FROM WHERE INSERT INTO VALUES UPDATE SET DELETE CREATE TABLE ALTER DROP JOIN LEFT RIGHT ON GROUP BY ORDER HAVING LIMIT AS AND OR NOT NULL DISTINCT UNION CASE WHEN THEN END',
  json: 'true false null',
  rs: 'fn let mut const static struct enum impl trait pub use mod crate self super where for while loop if else match return break continue async await dyn ref move type as in',
};
const ALIAS = { ts: 'js', tsx: 'js', jsx: 'js', mjs: 'js', cjs: 'js', javascript: 'js', typescript: 'js', kt: 'java', kotlin: 'java', c: 'go', cpp: 'go', cs: 'java', python: 'py', bash: 'sh', zsh: 'sh', shell: 'sh', plaintext: '', text: '', md: '', yaml: '', yml: '' };
const COMMENT = { js: '\\/\\/[^\\n]*|\\/\\*[\\s\\S]*?\\*\\/', java: '\\/\\/[^\\n]*|\\/\\*[\\s\\S]*?\\*\\/', go: '\\/\\/[^\\n]*|\\/\\*[\\s\\S]*?\\*\\/', rs: '\\/\\/[^\\n]*|\\/\\*[\\s\\S]*?\\*\\/', py: '#[^\\n]*', sh: '#[^\\n]*', sql: '--[^\\n]*', json: '' };

function hl(code, lang) {
  const s = esc(code);
  const key = (lang || '').toLowerCase();
  const base = ALIAS[key] !== undefined ? ALIAS[key] : key;
  if (!base) return s;
  const kws = new Set((KW[base] || '').split(' ').filter(Boolean));
  const cmt = COMMENT[base] || '';
  const re = new RegExp(
    '(' + cmt + ')|("(?:[^"\\\\\\n]|\\\\.)*"|\'(?:[^\'\\\\\\n]|\\\\.)*\'|`(?:[^`\\\\]|\\\\.)*`)'
    + '|\\b([A-Za-z_$][\\w$]*)\\b|(\\b\\d+(?:\\.\\d+)?\\b)', 'g');
  return s.replace(re, (m, c, str, id, num) => {
    if (c) return `<span class="t-com">${c}</span>`;
    if (str) return `<span class="t-str">${str}</span>`;
    if (num) return `<span class="t-num">${num}</span>`;
    if (kws.has(id)) return `<span class="t-kw">${id}</span>`;
    if (/^[A-Z][\w]*$/.test(id)) return `<span class="t-type">${id}</span>`;
    return id;
  });
}

function codeBlock(code, lang) {
  const body = code.replace(/\n$/, '');
  return `<pre class="code"><span class="lang">${esc(lang || '')}</span>`
    + `<button class="copy" title="复制">⧉</button><code>${hl(body, lang)}</code></pre>`;
}

function tableHtml(rows) {
  const cells = (l) => l.trim().replace(/^\|/, '').replace(/\|$/, '').split('|').map((c) => c.trim());
  const head = cells(rows[0]);
  const al = cells(rows[1]).map((a) => (a.startsWith(':') && a.endsWith(':') ? 'center' : a.endsWith(':') ? 'right' : ''));
  const td = (t, tag, i) => `<${tag}${al[i] ? ` style="text-align:${al[i]}"` : ''}>${inline(esc(t))}</${tag}>`;
  let h = '<table><thead><tr>' + head.map((c, i) => td(c, 'th', i)).join('') + '</tr></thead><tbody>';
  for (const r of rows.slice(2)) h += '<tr>' + cells(r).map((c, i) => td(c, 'td', i)).join('') + '</tr>';
  return h + '</tbody></table>';
}

function listBlock(lines) {
  while (lines.length && !lines[0].trim()) lines.shift();
  if (!lines.length) return '';
  const base = (lines[0].match(/^ */)[0] || '').length;
  const items = [];
  let cur = null;
  let ordered = RE_OL.test(lines[0]);
  for (const l of lines) {
    const m = l.match(RE_ITEM);
    const ind = (l.match(/^ */)[0] || '').length;
    if (m && ind <= base + 1 && !(cur && ind > base && !m)) {
      cur = { text: m[3], sub: [] };
      items.push(cur);
      ordered = /\d/.test(m[2]);
    } else if (cur) {
      if (ind > base) cur.sub.push(l.slice(Math.min(ind, base + 2)));
      else cur.text += ' ' + l.trim();
    }
  }
  let out = ordered ? '<ol>' : '<ul>';
  for (const it of items) {
    const t = it.text.match(/^\[([ xX])\] ?(.*)$/);
    if (t) {
      out += `<li class="task ${t[1] === ' ' ? 'todo' : 'done'}">${inline(esc(t[2]))}</li>`;
    } else {
      let body = inline(esc(it.text));
      if (it.sub.length) {
        const subs = it.sub.filter((x) => x.trim());
        if (subs.length && subs[0].match(RE_ITEM)) body += listBlock(subs);
        else body += ' ' + inline(esc(subs.join(' ').trim()));
      }
      out += `<li>${body}</li>`;
    }
  }
  return out + (ordered ? '</ol>' : '</ul>');
}

function isList(l) { return RE_UL.test(l) || RE_OL.test(l); }

function md(src) {
  const lines = stripAnsi(String(src)).replace(/\r\n?/g, '\n').split('\n');
  let out = '';
  let i = 0;
  while (i < lines.length) {
    const l = lines[i];
    let m;
    if ((m = l.match(RE_FENCE))) {
      const lang = m[1];
      const buf = [];
      i++;
      while (i < lines.length && !/^ *```/.test(lines[i])) buf.push(lines[i++]);
      i++;
      out += codeBlock(buf.join('\n'), lang);
      continue;
    }
    if (!l.trim()) { i++; continue; }
    if (/^ *\|/.test(l) && i + 1 < lines.length && /^ *\|?[\s:|-]*-[\s:|-]*\|[\s:|-]*$/.test(lines[i + 1])) {
      const rows = [];
      while (i < lines.length && /^ *\|/.test(lines[i])) rows.push(lines[i++]);
      out += tableHtml(rows);
      continue;
    }
    if ((m = l.match(/^(#{1,6}) +(.*)$/))) {
      const n = Math.min(m[1].length, 4);
      out += `<h${n}>${inline(esc(m[2]))}</h${n}>`;
      i++;
      continue;
    }
    if (/^\s*(-{3,}|\*{3,}|_{3,})\s*$/.test(l)) { out += '<hr>'; i++; continue; }
    if (/^ *>/.test(l)) {
      const buf = [];
      while (i < lines.length && /^ *>/.test(lines[i])) buf.push(lines[i++].replace(/^ *>? ?/, ''));
      out += `<blockquote>${md(buf.join('\n'))}</blockquote>`;
      continue;
    }
    if (isList(l)) {
      const block = [];
      const ind0 = (l.match(/^ */)[0] || '').length;
      while (i < lines.length) {
        const c = lines[i];
        if (!c.trim()) {
          const nx = lines[i + 1];
          if (nx && (isList(nx) || /^ {2,}\S/.test(nx))) { block.push(c); i++; continue; }
          break;
        }
        if (isList(c) || /^ {2,}\S/.test(c) || (ind0 && /^ /.test(c) && block.length)) { block.push(c); i++; continue; }
        break;
      }
      out += listBlock(block.map((x) => x));
      continue;
    }
    const buf = [];
    while (i < lines.length && lines[i].trim() && !RE_FENCE.test(lines[i]) && !/^#{1,6} +/.test(lines[i])
      && !/^ *>/.test(lines[i]) && !/^ *\|/.test(lines[i]) && !isList(lines[i])) buf.push(lines[i++]);
    out += `<p>${buf.map((x) => inline(esc(x))).join('<br>')}</p>`;
  }
  return out;
}

/* 数字/耗时格式（抄 opencode util/locale.ts） */
function fmtNum(n) {
  n = n || 0;
  if (n >= 1e6) return (n / 1e6).toFixed(1) + 'M';
  if (n >= 1000) return (n / 1000).toFixed(1) + 'K';
  return String(n);
}
function fmtMs(ms) {
  if (ms == null || ms < 0) return '';
  if (ms < 1000) return Math.round(ms) + 'ms';
  if (ms < 60000) return (ms / 1000).toFixed(1) + 's';
  const s = Math.round(ms / 1000);
  if (s < 3600) return Math.floor(s / 60) + 'm ' + (s % 60) + 's';
  return Math.floor(s / 3600) + 'h ' + Math.floor((s % 3600) / 60) + 'm';
}

/* ---------------- dom helpers ---------------- */
function el(cls, html) {
  const d = document.createElement('div');
  d.className = cls;
  if (html != null) d.innerHTML = html;
  return d;
}
const PIN_MARGIN = 80;      // 距底 ≤80px 视为「贴在最新回复」
function gapBottom() {
  return streamEl.scrollHeight - streamEl.scrollTop - streamEl.clientHeight;
}
function nearBottom() { return gapBottom() <= PIN_MARGIN; }
let lastSetTop = -1;        // 我们自己写 scrollTop 的回声，用它区分「程序滚动」与「用户滚动」
function goBottom() {       // 只滚，不改 pinned 意图
  const t = streamEl.scrollHeight;
  if (Math.abs(streamEl.scrollTop - t) <= 1) return;
  streamEl.scrollTop = t;
  lastSetTop = streamEl.scrollTop;   // 取回写值（内容不足时会被浏览器夹到最大值）
  syncJumpBtn();
}
function stick() { state.pinned = true; goBottom(); }   // 用户主动发送/切会话/载入历史
function autoScroll() { if (state.pinned) goBottom(); } // 各处仍调它；未贴底则完全不动
function syncJumpBtn() {
  const b = $('#bottom');
  if (b) b.classList.toggle('hidden', state.pinned || gapBottom() <= 4);
}
streamEl.addEventListener('scroll', () => {
  if (lastSetTop >= 0 && Math.abs(streamEl.scrollTop - lastSetTop) <= 2) {
    lastSetTop = -1;                 // 程序自己滚的，忽略
  } else {
    state.pinned = nearBottom();     // 用户上翻 → 立刻停止跟随；翻回底部 → 恢复
    syncJumpBtn();
  }
}, { passive: true });
streamEl.addEventListener('wheel', (e) => {
  if (e.deltaY < 0) { state.pinned = false; syncJumpBtn(); }   // 上滚即刻交还控制权
  else if (nearBottom()) { state.pinned = true; syncJumpBtn(); }
}, { passive: true });
/* 流式期间逐帧补一次贴底（代码块/表格撑高会不断抬高 scrollHeight）。
   是否需要跟随完全由 state.pinned 决定：wheel/touch/scroll 三个入口都会同步更新它，
   不再加时间窗防抖，否则用户刚滚轮子的几十毫秒内会被误伤。 */
let pump = 0;
streamEl.addEventListener('touchstart', () => { state.pinned = nearBottom(); syncJumpBtn(); }, { passive: true });
function startPump() {
  if (pump) return;
  const step = () => {
    if (!state.running) { pump = 0; return; }
    if (state.pinned) goBottom();
    pump = requestAnimationFrame(step);
  };
  pump = requestAnimationFrame(step);
}
function stopPump() {
  if (pump) { cancelAnimationFrame(pump); pump = 0; }
}

function msgNode(role, label) {
  const w = el('wrap');
  const m = el('msg ' + role);
  m.appendChild(el('role', label || role));
  w.appendChild(m);
  streamEl.appendChild(w);
  return m;
}
function addUser(text) {
  if (text.startsWith('[SYSTEM REMINDER')) return addNote(text, false);
  const m = msgNode('user');
  const b = el('bubble');
  b.textContent = text;
  m.appendChild(b);
  autoScroll();
}
function addNote(text, isErr) {
  const m = msgNode('note' + (isErr ? ' e' : ''));
  m.classList.add('msg');
  m.innerHTML = (isErr ? '⚠ ' : '◈ ') + esc(text).slice(0, 400);
  autoScroll();
}
function ensureBubble() {
  finalizeThinking();
  if (state.curBubble) return state.curBubble;
  const m = msgNode('assistant', 'assistant' + (state.running ? ' · 生成中' : ''));
  const b = el('bubble md');
  m.appendChild(b);
  state.curBubble = b;
  state.curBuf = '';
  return b;
}
function ensureThinking(phase) {
  if (state.curThinking) return state.curThinking;
  const plan = phase === 'plan';
  const m = msgNode('assistant', plan ? '慢思考 · 规划轮' : '模型推理');
  const t = el('thinking ' + (plan ? 'plan' : 'model'),
    '<b>' + (plan ? '⚐ 无工具规划轮（开关启用）' : '◌ 模型自带 thinking（开关管不到）') + '</b>');
  m.appendChild(t);
  state.curThinking = t;
  return t;
}
function finalizeBubble() {
  if (state.curBubble) state.curBubble.innerHTML = md(state.curBuf) || '<span style="color:#6a6a74">…</span>';
  state.curBubble = null;
  state.curBuf = '';
  autoScroll();
}
function finalizeThinking() {
  state.curThinking = null;
}

/* 消息尾行：▣ model · in/out/think/cache · 思考耗时（数据全来自落库的 usage） */
function thinkMs(m) {
  let t = 0;
  for (const p of (m.parts || [])) if (p.k === 'reasoning' && p.endMs && p.startMs) t += p.endMs - p.startMs;
  return t;
}
function metaHtml(m) {
  const u = m.usage;
  if (!u) return '';
  const bits = [`<span class="in">in ${fmtNum(u.input)}</span>`, `<span class="out">out ${fmtNum(u.output)}</span>`];
  if (u.reasoning) bits.push(`<span class="k">think ${fmtNum(u.reasoning)}</span>`);
  if (u.cacheRead || u.cacheWrite) bits.push(`<span class="cache">cache ${fmtNum(u.cacheRead)}/${fmtNum(u.cacheWrite)}</span>`);
  const ms = thinkMs(m);
  if (ms) bits.push(`<span class="ms">${fmtMs(ms)}</span>`);
  return `<div class="meta">▣ ${esc(state.model || 'model')} · ${bits.join(' · ')}</div>`;
}

/* ---------------- 工具卡（inline/block 两形态，参照 opencode ToolPart） ---------------- */
const TOOL_ICON = { bash: '$', read_file: '→', write_file: '←', edit_file: '✎', read_skill: '✦', task: '◆', todowrite: '□', question: '❓' };
const DOTS = ['⠋', '⠙', '⠹', '⠸', '⠼', '⠴', '⠦', '⠧', '⠇', '⠏'];
let spinTimer = 0, spinI = 0;
function spinStart() {
  if (spinTimer) return;
  spinTimer = setInterval(() => {
    spinI = (spinI + 1) % DOTS.length;
    document.querySelectorAll('.spinner').forEach((n) => { n.textContent = DOTS[spinI]; });
  }, 80);
}
function spinStop() {
  if (!spinTimer) return;
  clearInterval(spinTimer);
  spinTimer = 0;
  document.querySelectorAll('.spinner').forEach((n) => { n.textContent = '⋯'; });
}
const parseArgs = (a) => { try { return JSON.parse(a) || {}; } catch (e) { return {}; } };
const extLang = (p) => (p && p.includes('.') ? p.split('.').pop().toLowerCase() : '');
const kv = (a, n) => Object.keys(a).slice(0, n || 3).map((k) => `${k}=${typeof a[k] === 'string' ? a[k] : JSON.stringify(a[k])}`).join(', ');
const trunc = (s, n) => { s = String(s == null ? '' : s); return s.length > n ? s.slice(0, n) + '…' : s; };

/* edit_file：从 arguments 现算 unified 风格行级 diff（头尾各留 2 行上下文） */
function diffOf(oldT, newT) {
  const a = String(oldT || '').split('\n'), b = String(newT || '').split('\n');
  let p = 0;
  while (p < a.length && p < b.length && a[p] === b[p]) p++;
  let s = 0;
  while (s < a.length - p && s < b.length - p && a[a.length - 1 - s] === b[b.length - 1 - s]) s++;
  const rows = [];
  a.slice(Math.max(0, p - 2), p).forEach((l) => rows.push(['ctx', l]));
  const del = a.slice(p, a.length - s), add = b.slice(p, b.length - s);
  del.forEach((l) => rows.push(['del', l]));
  add.forEach((l) => rows.push(['add', l]));
  b.slice(b.length - s, b.length - s + 2).forEach((l) => rows.push(['ctx', l]));
  return { rows, del: del.length, add: add.length };
}
function diffBlock(oldT, newT) {
  const d = diffOf(oldT, newT);
  const body = d.rows.map(([k, l]) => `<span class="dl ${k}">${k === 'ctx' ? ' ' : k === 'add' ? '+' : '-'} ${esc(l) || '&nbsp;'}</span>`).join('');
  const badge = `<span class="badge add">+${d.add}</span> <span class="badge del">−${d.del}</span>`;
  return { html: `<div class="diff">${body}</div>`, badge };
}
function codePanel(text, lang) {
  const lines = String(text || '').replace(/\n$/, '').split('\n').slice(0, 400);
  return `<pre class="code" data-ln><button class="copy" title="复制">⧉</button><code>`
    + lines.map((l) => `<span class="pl">${hl(l, lang) || '&nbsp;'}</span>`).join('') + `</code></pre>`;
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
function toolBodyHtml(name, a, output, isError) {
  let h = '';
  if (name === 'bash' && a.command) h += `<div class="cmd">${esc(a.command)}</div>`;
  if (name === 'edit_file') {
    const d = diffBlock(a.old_text, a.new_text);
    h += d.html;
  }
  if (name === 'write_file' && a.content) h += codePanel(a.content, extLang(a.path));
  if (name === 'todowrite' && Array.isArray(a.todos)) h += todoList(a.todos);
  if (output != null && String(output).length) {
    h += `<div class="out${isError ? ' err' : ''}">${esc(stripAnsi(output))}</div>`;
  }
  return h;
}
function toolCard(callId, name, args, status, output) {
  let card = document.querySelector(`.tool[data-id="${CSS.escape(callId)}"]`);
  if (!card) {
    const host = ensureBubbleHost();
    card = el('tool ' + (status || 'pending'));
    card.dataset.id = callId;
    card.dataset.name = name || '';
    card.innerHTML = `<div class="head"><span class="st"></span>`
      + `<span class="ic">${TOOL_ICON[name] || '⚙'}</span><span class="title"></span><span class="bg"></span>`
      + `<span class="hint"></span></div><div class="body"></div>`;
    host.appendChild(card);
    card.querySelector('.head').onclick = () => toggleTool(card);
  }
  if (args) card.dataset.args = args;            // Done 事件不再带 args，复用 Started 的
  const raw = card.dataset.args || '';
  const a = parseArgs(raw);
  card.querySelector('.title').innerHTML = Object.keys(a).length ? toolTitle(name, a) : esc(trunc(raw || name, 140));
  if (name === 'edit_file' && Object.keys(a).length) card.querySelector('.bg').innerHTML = diffOf(a.old_text, a.new_text).badge;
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
  }
  const body = card.querySelector('.body');
  const html = toolBodyHtml(name, Object.keys(a).length ? a : {}, output, status === 'err');
  if (html) body.innerHTML = html;
  if (status === 'err') card.classList.add('open');
  autoScroll();
  return card;
}
/* 没有仍在跑的工具卡就停掉帧定时器 */
function spinMaybeStop() {
  if (!document.querySelector('.tool.pending .spinner, .tool.running .spinner')) spinStop();
}
function toggleTool(card) {
  card.classList.toggle('open');
  const body = card.querySelector('.body');
  if (body.innerHTML) return;
  body.innerHTML = '<div class="out">（无输出）</div>';
}
function ensureBubbleHost() {
  // 工具卡片挂在最近一个 assistant 消息块里；没有则新开一个
  if (state.curBubble) return state.curBubble.closest('.msg');
  const m = msgNode('assistant');
  const b = el('bubble md');
  m.appendChild(b);
  state.curBubble = b;
  state.curBuf = state.curBuf || '';
  return m;
}

/* approval / question 卡片 */
/*
 * 审批必须「可查、可重放」：SSE 按 session 过滤且服务端每 5 分钟主动断流，
 * 页面切到别的会话就收不到本会话的 PermissionAsked。过去错过只能干等超时
 * （实测 120s 一到就 blocked，一次扔掉 33 轮 / 53 轮工作）。
 * 现在：卡片自带倒计时，并由 /api/pending 在 boot / SSE 重连 / 切回会话时重建。
 */
const approvals = new Map();   // requestId -> {node, deadlineAt, timer}
const drafts = new Map();      // sessionId -> 未发送的输入内容（各会话独立，互不覆盖）
function approvalCard(d) {
  const id = d.requestId;
  if (approvals.has(id)) return;   // 事件推送与 /api/pending 拉取会重复到达
  const m = msgNode('card', '需要人工审批');
  m.innerHTML = `<div class="t">🔒 ${esc(d.tool)} <span class="cd"></span></div>
    <div class="res">${esc((d.resource || '').slice(0, 300))}</div>
    <div class="reason">${esc(d.reason || '')}</div>
    <div class="btns">
      <button class="btn p" data-a="once">允许一次</button>
      <button class="btn" data-a="always">始终允许</button>
      <button class="btn d" data-a="reject">拒绝</button>
    </div>`;
  const rec = { node: m, deadlineAt: d.deadlineAt || 0, timer: 0 };
  approvals.set(id, rec);
  m.querySelectorAll('.btn').forEach(btn => {
    btn.onclick = () => {
      // 带 session：服务端据此校验归属，杜绝跨会话越权批准。
      api('/api/approve', { id: id, decision: btn.dataset.a, tool: d.tool, session: state.session })
        .then(r => {
          if (r && r.resolved === false) { addNote('审批未生效：' + (r.error || '未知'), true); return; }
          settleApproval(id, btn.dataset.a === 'reject' ? '已拒绝' : '已批准 ✓');
        });
    };
  });
  tickApproval(id);
  rec.timer = setInterval(() => tickApproval(id), 1000);
  state.pendingApproval = id;
  notify('会话 ' + shortSid(state.session) + ' 等你审批：' + d.tool, (d.resource || '').slice(0, 120));
  autoScroll();
}
function tickApproval(id) {
  const rec = approvals.get(id);
  if (!rec) return;
  const cd = rec.node.querySelector('.cd');
  if (!cd) return;
  if (!rec.deadlineAt) { cd.textContent = ''; return; }
  const left = rec.deadlineAt - Date.now();
  if (left <= 0) {
    settleApproval(id, '⏱ 已过期（超时视为拒绝）');
    notify('审批已过期，该命令被拒绝', '回到该会话让 Agent 重新发起');
    return;
  }
  const s = Math.ceil(left / 1000);
  cd.textContent = '· 剩 ' + (s >= 60 ? Math.floor(s / 60) + '分' + (s % 60) + '秒' : s + '秒');
  cd.classList.toggle('urgent', s <= 60);
}
function settleApproval(id, label) {
  const rec = approvals.get(id);
  if (!rec) return;
  clearInterval(rec.timer);
  approvals.delete(id);
  const b = rec.node.querySelector('.btns');
  if (b) b.innerHTML = `<span class="done">${esc(label)}</span>`;
  if (state.pendingApproval === id) state.pendingApproval = null;
  pollWaiting();   // 同 settleQuestion：批完立刻熄角标
}
function remindApproval(d) {
  const rec = approvals.get(d.requestId);
  if (rec) { const cd = rec.node.querySelector('.cd'); if (cd) cd.classList.add('urgent'); }
  notify('审批即将超时：' + (d.tool || ''), '还剩 ' + Math.max(1, Math.round((d.remainingMs || 0) / 1000)) + ' 秒');
}
/**
 * 拉取本会话挂起的审批并重建卡片。boot / SSE onopen（含自动重连）/ 切回会话三处调用。
 */
async function loadPending() {
  if (!state.session) return;
  let r = null;
  try { r = await api('/api/pending?session=' + encodeURIComponent(state.session)); } catch (e) { return; }
  if (!r) return;
  // 历史重建后旧节点已游离：按钮点了也改不到画面，timer 还在空跑。先注销再按服务端态重建。
  for (const [id, rec] of approvals) {
    if (!rec.node.isConnected) { clearInterval(rec.timer); approvals.delete(id); }
  }
  for (const [id, rec] of questions) {
    if (!rec.node.isConnected) { clearInterval(rec.timer); questions.delete(id); }
  }
  const skew = r.serverNow ? r.serverNow - Date.now() : 0;
  if (Array.isArray(r.pending)) {
    for (const p of r.pending) {
      if (approvals.has(p.id)) continue;
      approvalCard({
        requestId: p.id, tool: p.tool, resource: p.resource, reason: p.reason,
        // 按服务端时钟折算剩余量，避免客户端时钟偏差把倒计时算成负数直接作废
        deadlineAt: p.deadlineAt ? (p.deadlineAt - skew) : 0
      });
    }
  }
  // 挂起提问同样可重放：刷新页面/切走再回来，未答完的问题必须还在，且保留已答进度
  if (Array.isArray(r.questions)) {
    for (const q of r.questions) {
      if (questions.has(q.id)) continue;
      questionCard({
        requestId: q.id, questionsJson: q.questionsJson,
        deadlineAt: q.deadlineAt ? (q.deadlineAt - skew) : 0, answered: q.answered, answers: q.answers
      });
    }
  }
}
function shortSid(s) { return (s || '').replace(/^.*[-_]/, '').slice(0, 8) || s || ''; }
function notify(title, body) {
  try {
    if (!('Notification' in window) || Notification.permission === 'denied') return;
    if (Notification.permission !== 'granted') Notification.requestPermission();
    new Notification(title, { body: body || '' });
  } catch (e) {}
}
/*
 * 提问卡片必须「一次问完、答完才走」。
 * 旧实现是每题一组按钮、点任意一个就立刻 POST /api/answer，后台一收到答案就把引擎线程唤醒，
 * 于是用户刚点第 1 题，Agent 已经带着「其余题 = (无回答)」开始跑了——这就是
 * 「页面没等用户全部答完就开始」的直接成因。现在：
 *   1) 所有问题渲染在同一张卡片，逐题只写本地 state，不发请求；
 *   2) 底部一个「提交全部回答」，未答齐一直禁用并提示还差几题；
 *   3) 提交时按题序组装 answers[] 一次性发出（后台同样会校验收齐才唤醒，双保险）；
 *   4) 卡片可被 /api/pending 重放（刷新/SSE 断流不再丢提问），并有倒计时与「跳过」出口。
 */
const questions = new Map();   // requestId -> {node, picked:[], qs:[], deadlineAt, timer}
/* 属性值转义：esc() 不动引号，label 里带 " 会把 data-v/title 撑破 */
const att = (s) => esc(s).replace(/"/g, '&quot;');
function questionCard(d) {
  const id = d.requestId;
  if (questions.has(id)) return;   // 事件推送与 /api/pending 拉取会重复到达
  let qs = [];
  try {
    qs = JSON.parse(d.questionsJson || '[]');
    if (!Array.isArray(qs)) qs = [];
  } catch (e) {}
  if (!qs.length) qs = [{ question: '需要你确认', options: [] }];
  const m = msgNode('card q', 'Agent 提问');
  const rec = { node: m, picked: qs.map(() => ''), qs, deadlineAt: d.deadlineAt || 0, timer: 0 };
  // 重放回填：/api/pending 会带上已记录的作答，刷新页面不必从头再点一遍
  if (Array.isArray(d.answers)) {
    d.answers.forEach((a, i) => { if (i < rec.picked.length && a) rec.picked[i] = String(a); });
  }
  questions.set(id, rec);
  let html = `<div class="t">❓ 需要你确认（共 ${qs.length} 项，全部作答后点提交）<span class="cd"></span></div>`;
  qs.forEach((q, qi) => {
    const opts = Array.isArray(q.options) ? q.options : [];
    html += `<div class="qi" data-q="${qi}">`
      + `<div class="qq"><b>${qi + 1}/${qs.length}</b>${q.header ? ` <span class="qh">${esc(q.header)}</span>` : ''}`
      + `<div class="qt">${esc(q.question)}</div></div>`;
    if (opts.length) {
      html += `<div class="btns">`;
      opts.forEach((op) => {
        const label = (op && op.label) ? op.label : String(op);
        html += `<button class="btn" data-v="${esc(label)}" title="${esc(op && op.description ? op.description : label)}">${esc(label)}</button>`;
      });
      html += `</div>`;
    }
    html += `<input class="qin" placeholder="${opts.length ? '或自行输入…' : '请输入回答…'}" data-custom="1"></div>`;
  });
  html += `<div class="btns qfoot">
      <button class="btn p" data-act="submit" disabled>提交全部回答</button>
      <button class="btn d" data-act="skip">跳过（按无回答继续）</button>
      <span class="qhint"></span></div>`;
  m.innerHTML = html;

  const foot = m.querySelector('[data-act="submit"]');
  const hint = m.querySelector('.qhint');
  const paint = () => {
    if (!foot.isConnected) return;   // 卡片已落终态（被别处答完/超时/RunDone 收卡）：别再改游离节点
    const left = rec.picked.filter((v) => !String(v || '').trim()).length;
    foot.disabled = left > 0;
    foot.textContent = left > 0 ? `还差 ${left} 项未作答` : `提交全部回答（${qs.length} 项）`;
    hint.classList.toggle('ok', left === 0);
    hint.textContent = left === 0 ? '已答齐，可以提交' : `已答 ${qs.length - left}/${qs.length}`;
  };
  rec.paint = paint;

  m.querySelectorAll('.qi').forEach((grp) => {
    const qi = +grp.dataset.q;
    const inp = grp.querySelector('[data-custom]');
    // 回填视觉：选项命中就高亮，否则把已记录的自由文本写回输入框
    const pre = rec.picked[qi];
    if (pre) {
      let hit = false;
      grp.querySelectorAll('button[data-v]').forEach((b) => {
        const on = b.dataset.v === pre;
        b.classList.toggle('sel', on);
        if (on) hit = true;
      });
      if (!hit) inp.value = pre;
      grp.classList.add('answered');
    }
    const multi = !!qs[qi].multiple;   // 多选题：可勾若干项，逗号合并回灌
    grp.querySelectorAll('button[data-v]').forEach((btn) => {
      btn.onclick = () => {
        if (multi) {
          const cur = rec.picked[qi] ? rec.picked[qi].split(', ') : [];
          const at = cur.indexOf(btn.dataset.v);
          if (at >= 0) cur.splice(at, 1); else cur.push(btn.dataset.v);
          rec.picked[qi] = cur.join(', ');
        } else {
          rec.picked[qi] = btn.dataset.v;
          inp.value = '';
        }
        grp.querySelectorAll('button[data-v]').forEach((b) => b.classList.toggle('sel',
          multi ? rec.picked[qi].split(', ').includes(b.dataset.v) : b === btn));
        grp.classList.toggle('answered', !!rec.picked[qi]);
        paint();
        autoScroll();
      };
    });
    inp.oninput = () => {
      rec.picked[qi] = inp.value.trim();
      if (!multi) grp.querySelectorAll('button[data-v]').forEach((b) => b.classList.remove('sel'));
      grp.classList.toggle('answered', !!rec.picked[qi]);
      paint();
    };
    inp.onkeydown = (e) => {
      // 同主输入框：IME 上屏不算提交；回车只跳到下一题，绝不提前发送
      if (e.key !== 'Enter' || e.isComposing || e.keyCode === 229) return;
      e.preventDefault();
      const next = m.querySelectorAll('.qi')[qi + 1];
      if (next) next.querySelector('[data-custom]').focus(); else foot.focus();
    };
  });

  foot.onclick = () => {
    if (rec.picked.some((v) => !String(v || '').trim())) return;
    foot.disabled = true;
    api('/api/answer', { id: id, answers: rec.picked.slice(), session: state.session })
      .then((r) => {
        if (r && r.answered === false) return settleQuestion(id, '该提问已结束（超时或任务已停止）');
        // 后台坚持「收齐才唤醒」；complete=false 说明服务端仍缺题 → 恢复按钮让用户补答
        if (r && r.complete === false && r.remaining > 0) {
          addNote(`后台仍缺 ${r.remaining} 项答案，请补答后再提交`, true);
          paint();
          return;
        }
        settleQuestion(id, '已提交全部回答 ✓');
      })
      .catch(() => { addNote('提交失败，答案未送达，请重试', true); paint(); });
  };
  m.querySelector('[data-act="skip"]').onclick = () => {
    const blanks = rec.picked.map((v) => (String(v || '').trim() ? v : '（用户跳过了该问题）'));
    m.querySelectorAll('.qfoot button').forEach((x) => { x.disabled = true; });
    api('/api/answer', { id: id, answers: blanks, session: state.session })
      .then(() => settleQuestion(id, '已跳过未答项，任务继续'))
      .catch(() => { addNote('提交失败，请重试', true); paint(); });
  };

  tickQuestion(id);
  rec.timer = setInterval(() => tickQuestion(id), 1000);
  notify('会话 ' + shortSid(state.session) + ' 在等你回答 ' + qs.length + ' 个问题', '全部答完并提交后任务才继续');
  paint();
  autoScroll();
}
function tickQuestion(id) {
  const rec = questions.get(id);
  if (!rec) return;
  const cd = rec.node.querySelector('.cd');
  if (!cd) return;
  if (!rec.deadlineAt) { cd.textContent = ''; return; }
  const left = rec.deadlineAt - Date.now();
  if (left <= 0) {
    settleQuestion(id, '⏱ 已超时未答齐（未答项按“无回答”处理）');
    notify('提问已超时', '未答完的问题按无回答处理，任务已按现状继续');
    return;
  }
  const s = Math.ceil(left / 1000);
  cd.textContent = '· 剩 ' + (s >= 60 ? Math.floor(s / 60) + '分' + (s % 60) + '秒' : s + '秒');
  cd.classList.toggle('urgent', s <= 60);
}
function settleQuestion(id, label) {
  const rec = questions.get(id);
  if (!rec) return;
  clearInterval(rec.timer);
  questions.delete(id);
  const b = rec.node.querySelector('.qfoot');
  if (b) b.innerHTML = `<span class="done">${esc(label)}</span>`;
  rec.node.querySelectorAll('button').forEach((x) => { x.disabled = true; });
  rec.node.querySelectorAll('.qi [data-custom]').forEach((x) => { x.disabled = true; });
  pollWaiting();   // 角标立刻回落，别等下一个轮询周期还亮着"在等你"
}
/**
 * 提问进度回推（服务端对账用）：前端已提交但后台说没收齐时给出提示。
 */
function questionProgress(d) {
  const rec = questions.get(d.requestId);
  if (!rec) return;
  const hint = rec.node.querySelector('.qhint');
  if (hint) hint.textContent = `后台已收到 ${d.answered}/${d.total} 项`;
}

/* ---------------- SSE ---------------- */
function connect() {
  if (state.es) state.es.close();
  state.es = new EventSource('/api/event?session=' + encodeURIComponent(state.session || ''));
  state.es.onopen = () => { $('#conn').className = 'conn on'; loadPending(); pollWaiting(); };  // 重连即补拉：断开窗口内错过的事件服务端不会重送
  state.es.onerror = () => $('#conn').className = 'conn off';
  state.es.onmessage = (ev) => {
    let e;
    try { e = JSON.parse(ev.data); } catch { return; }
    const d = e.data || {};
    if (d.sessionId && state.session && d.sessionId !== state.session) return;
    switch (e.type) {
      case 'TurnStarted':
        finalizeBubble();
        state.running = true;
        setRunning(true);
        loadStats(false);
        break;
      case 'ContextWindow':
        // 后台每步两帧（pre_request 预测 / measured 实测），实时刷新顶部仪表
        state.ctx = d;
        renderCtx();
        break;
      case 'ThinkingDelta':
        ensureThinking(d.phase).appendChild(document.createTextNode(d.text || ''));
        autoScroll();
        break;
      case 'TextDelta':
        ensureBubble();
        state.curBuf += d.text || '';
        if (!state.raf) state.raf = requestAnimationFrame(() => {
          state.raf = 0;
          if (state.curBubble) { state.curBubble.textContent = state.curBuf; autoScroll(); }
        });
        break;
      case 'ToolCallStarted':
        finalizeBubble();
        spinStart();
        toolCard(d.callId, d.name, d.argsPreview, 'running', null);
        break;
      case 'ToolCallDone':
        toolCard(d.callId, d.name, null, d.isError ? 'err' : 'ok', d.outputPreview);
        break;
      case 'PermissionAsked':
        approvalCard(d);
        break;
      case 'PermissionResolved':
        // 已在别处处理/已超时/被级联取消 → 卡片落终态，绝不留"待选择"僵尸按钮
        settleApproval(d.requestId, d.allowed ? '已处理 ✓' : ('已失效（' + (d.mode || '') + '）'));
        break;
      case 'PermissionReminder':
        remindApproval(d);
        break;
      case 'QuestionAsked':
        questionCard(d);
        break;
      case 'QuestionProgress':
        questionProgress(d);
        break;
      case 'QuestionReplied':
        // 已在别处答完/超时/被停止 → 卡片落终态，绝不留还能点的僵尸按钮
        settleQuestion(d.requestId, d.rejected
          ? (d.mode === 'timeout' ? '⏱ 超时未答齐，任务已按现状继续' : '已结束（' + (d.mode || '已取消') + '）')
          : '已收齐全部回答 ✓');
        break;
      case 'TodosUpdated':
        renderTodos(d.todosJson);
        break;
      case 'ReminderInjected':
        addNote(d.text || '已注入防死循环提醒', false);
        break;
      case 'RetryScheduled':
        addNote(`LLM 重试中(第 ${d.attempt} 次, ${d.delayMs}ms)`, false);
        break;
      case 'ErrorOccurred':
        addNote(d.message || '运行错误', true);
        break;
      case 'RunDone':
        finalizeBubble();
        finalizeThinking();
        spinStop();
        state.running = false;
        setRunning(false);
        // 兜底收卡：本轮已结束（含 llm_error 等异常路径），还挂着的问题点了也没人接，
        // 正常路径由 QuestionReplied 收，这里只清残留。
        for (const [qid] of questions) settleQuestion(qid, '任务已结束，该提问失效');
        for (const [aid] of approvals) settleApproval(aid, '任务已结束，该审批失效');
        pollWaiting();   // 整轮结束 = 挂起项清零；无挂起项时上面两个 settle 不会触发刷新
        addStopBanner(d.stopReason);
        loadStats(true).then(async (s) => {
          const chip = el('wrap');
          chip.appendChild(el('done', `■ ${s.turns} 轮 · 输入 ${fmtTok(promptOf(s))} / 输出 ${fmtTok(s.output)}`
            + (s.hit < 0 ? '' : ` · 命中 ${s.hit}%`) + ctxChip(state.ctx)));
          streamEl.appendChild(chip);
          await loadHistory();          // 用落库真值重建：每轮 usage、edit diff、待办清单
          streamEl.appendChild(chip);
          autoScroll();
        });
        loadSessions();
        break;
    }
  };
}
function setRunning(on) {
  $('#stop').classList.toggle('hidden', !on);
  $('#send').classList.toggle('hidden', on);
  $('#inject-hint').textContent = on ? '● 任务运行中 —— 直接输入即可注入新指令' : '';
  if (on) startPump(); else { stopPump(); syncJumpBtn(); }   // 回答结束立刻交还滚动控制权
}

/* 中止原因要说人话（blocked = 审批被拒/超时/doom 拦停，模型就此没有后续动作） */
const STOP_TXT = {
  blocked: ['⛔ 本轮被拦停', '工具调用被拒绝、审批超时或命中 doom_loop，循环已中止 —— 所以模型说完那句就没有下文的。批准该操作或重新下达指令即可继续。'],
  max_turns: ['⏹ 轮数上限', '已到达 maxTurns，最后一轮强制无工具收尾。'],
  safety_cap: ['⏹ 安全阀触发', '单次运行超过 5000 轮，被强制停止。'],
};
function addStopBanner(r) {
  if (!r || r === 'natural') return;
  if (r.startsWith('cancelled')) return addNote('已取消：' + r.slice(9), false);
  if (r.startsWith('llm_error')) return addNote('模型错误：' + r.slice(10), true);
  const t = STOP_TXT[r] || ['■ 结束：' + r, ''];
  const w = el('wrap');
  w.appendChild(el('banner', '<b>' + esc(t[0]) + '</b>' + esc(t[1])));
  streamEl.appendChild(w);
}

/* ---------------- 历史加载 ---------------- */
async function loadHistory() {
  if (!state.session) return;
  let msgs;
  // 先取数据再重建：拉取失败时保留当前视图，绝不留下白屏
  try {
    msgs = await api('/api/history?session=' + encodeURIComponent(state.session));
  } catch (e) {
    addNote('历史重载失败，已保留当前画面：' + ((e && e.message) || e), true);
    return;
  }
  if (!Array.isArray(msgs)) { addNote('历史重载返回异常，已保留当前画面', true); return; }
  const pinned = state.pinned;
  streamEl.innerHTML = '';
  state.curBubble = null;
  state.curBuf = '';
  for (const m of msgs) {
    if (m.role === 'SYSTEM') continue;
    if (m.toolCallId) continue;   // observation 由工具卡片呈现
    if (m.role === 'USER') {
      for (const p of (m.parts || [])) {
        if (p.k === 'compaction') addDivider('上下文压缩');
        else if (p.k === 'text' && p.text) (p.synthetic ? addNote : addUser)(p.text, false);
      }
      continue;
    }
    if (m.role !== 'ASSISTANT') continue;
    let host = null;
    for (const p of (m.parts || [])) {
      if (p.k === 'reasoning' && p.text) {
        const mm = msgNode('assistant', '推理' + (p.endMs && p.startMs ? ' · ' + fmtMs(p.endMs - p.startMs) : ''));
        mm.appendChild(el('thinking model', '<b>◌ 模型推理</b>' + md(p.text)));
        host = mm;
      } else if (p.k === 'tool') {
        const s = (p.state && p.state.s) || 'pending';
        let st = s === 'completed' ? 'ok' : s === 'failed' ? 'err' : s === 'running' ? 'running' : 'pending';
        let out = String((p.state && (p.state.output || p.state.error)) || '').slice(0, 6000);
        // 会话早已结束却还挂着 running/pending：那是被中止的残骸，不能一直转圈
        if ((st === 'running' || st === 'pending') && !state.running) {
          st = 'stale';
          out = out || '（本轮已中止，该调用没有回传结果）';
        }
        toolCard(p.callId || ('tmp' + Math.random()), p.name, p.arguments, st, out);
        if (st === 'running') spinStart();
      } else if (p.k === 'text' && p.text) {
        const mm = msgNode('assistant', p.synthetic ? 'system note' : ('assistant' + (m.summary ? ' · 压缩摘要' : '')));
        mm.appendChild(el('bubble md', md(p.text)));
        host = mm;
      }
    }
    const meta = metaHtml(m);
    if (meta && host) host.insertAdjacentHTML('beforeend', meta);
  }
  state.pinned = pinned;              // 清空重建期间的事件不得改写用户意图
  if (state.pinned) goBottom();       // 用户若在翻历史，重建后不打扰
  requestAnimationFrame(() => { if (state.pinned) goBottom(); });  // 布局完成后再贴一次底
}
function addDivider(label) {
  const w = el('wrap');
  w.appendChild(el('divider', esc(label)));
  streamEl.appendChild(w);
}

/* ---------------- 工作目录（当前会话，可反复指定） ---------------- */
function renderWorkdir(wd) {
  state.workdir = wd || '';
  const el = $('#wd');
  const path = $('#wdpath');
  if (!path) return;
  path.textContent = state.workdir || '未设置';
  path.title = state.workdir || '未设置工作目录';
  if (el) el.classList.toggle('set', !!state.workdir);
  const btn = $('#wdset');
  if (btn) btn.disabled = !state.session;   // 运行中的拒绝交给后端 409 + setWorkdir 提示
}
async function loadWorkdir() {
  if (!state.session) { renderWorkdir(''); return; }
  try {
    const r = await api('/api/workdir?session=' + encodeURIComponent(state.session));
    if (r && r.session === state.session) renderWorkdir(r.workdir);
  } catch (e) {}
}
async function setWorkdir() {
  if (!state.session) return addNote('请先选择或新建会话', true);
  if (state.running) return addNote('任务运行中，请先停止再切换工作目录', true);
  const input = window.prompt('指定该会话的工作目录（绝对路径，可反复修改，对后续运行生效）', state.workdir || '');
  if (input === null) return;
  let r = null;
  try { r = await api('/api/workdir', { session: state.session, workdir: input.trim() }); } catch (e) {}
  if (!r || !r.ok) {
    addNote('切换工作目录失败：' + ((r && r.error) || '接口无响应'), true);
    return;
  }
  renderWorkdir(r.workdir);
  addNote('已设置工作目录：' + r.workdir, false);
  loadSessions();
}

/* ---------------- 会话改名（可反复修改，用户指定为准） ---------------- */
async function renameSession(id, current) {
  const input = window.prompt('修改会话名称', current || '');
  if (input === null) return;
  const title = input.trim();
  if (!title) return addNote('名称不能为空', true);
  let r = null;
  try { r = await api('/api/rename', { session: id, title }); } catch (e) {}
  if (!r || !r.ok) {
    addNote('改名失败：' + ((r && r.error) || '接口无响应'), true);
    return;
  }
  if (id === state.session) $('#crumb').textContent = 'session: ' + id;
  loadSessions();
}

/* ---------------- 会话列表 ---------------- */
/*
 * "在等你"角标。缺了它会漏掉整类任务：SSE 的订阅过滤是按 sessionId 匹配事件文本，
 * 页面停在会话 A 就永远收不到会话 B 的 PermissionAsked / QuestionAsked（服务端也不重送），
 * 于是 B 挂在那儿等人，侧栏看起来一切正常，直到超时整轮作废。
 * 计数走 /api/waiting 轮询（一次遍历 pending 表，极轻）而不是 SSE，就是这个原因。
 */
const WAIT_POLL_MS = 8000;
const waiting = { sessions: {}, total: 0, orphan: 0 };
let waitTimer = 0;
let titleTimer = 0;
let baseTitle = document.title;

const waitOf = (sid) => waiting.sessions[sid] || null;
function waitLabel(w) {
  if (!w || !w.total) return '';
  const parts = [];
  if (w.questions) parts.push(w.questions + ' 问');
  if (w.approvals) parts.push(w.approvals + ' 批');
  return parts.join('·');
}
async function pollWaiting() {
  let r = null;
  try { r = await api('/api/waiting'); } catch (e) { return; }   // 后端重启/网络抖：保留旧角标，别清空
  if (!r || !r.sessions) return;
  const prev = waiting.sessions;
  // 只对"新增"的待办弹通知，别每 8 秒骚扰一次
  for (const sid of Object.keys(r.sessions)) {
    const cur = r.sessions[sid];
    const was = prev[sid] ? prev[sid].total : 0;
    if (cur.total > was && sid !== state.session) {
      notify('会话 ' + shortSid(sid) + ' 在等你：' + waitLabel(cur), '切过去处理，任务正挂起等待');
    }
  }
  waiting.sessions = r.sessions;
  waiting.total = r.total || 0;
  waiting.orphan = r.orphan || 0;
  paintWaiting();
}
/** 只改角标节点，不重建列表 DOM（重建会丢滚动位置并打断 hover）。 */
function paintWaiting() {
  document.querySelectorAll('#sessions .sess').forEach((d) => {
    const w = waitOf(d.dataset.sid);
    const slot = d.querySelector('.wait');
    const txt = waitLabel(w);
    if (!txt) { if (slot) slot.remove(); return; }
    if (!slot) {
      const b = document.createElement('span');
      b.className = 'wait' + (w.questions ? ' q' : '');
      d.querySelector('.ttl').appendChild(b);
    }
    const n = d.querySelector('.wait');
    n.textContent = txt;
    n.className = 'wait' + (w.questions ? ' q' : '') + (d.dataset.sid === state.session ? '' : ' alerting');
    n.title = '该会话有任务挂起等你处理：提问 ' + (w.questions || 0) + ' 项 / 审批 ' + (w.approvals || 0) + ' 项';
  });
  const hint = $('#waiting-hint');
  if (hint) {
    // orphan = 子智能体（sub-*）会话的挂起审批：Session 里没有 parentSessionId 可回溯，
    // 既进不了列表也无法折算到父会话，只能如实报数并说明去哪儿批，免得静默烂到超时。
    hint.className = 'waiting-hint' + (waiting.orphan ? ' orphan' : '');
    hint.textContent = waiting.orphan
      ? `另有 ${waiting.orphan} 项子智能体审批无归属会话，需在命令行 /approve <id>`
      : '';
  }
  paintTitle();
}
/** 后台标签页看不到侧栏，靠标题闪烁把人拉回来。 */
function paintTitle() {
  const on = waiting.total > 0;
  if (titleTimer) { clearInterval(titleTimer); titleTimer = 0; }
  if (!on) { document.title = baseTitle; return; }
  if (!document.hidden) { document.title = baseTitle; return; }
  let flip = false;
  titleTimer = setInterval(() => {
    flip = !flip;
    document.title = (flip ? '⚠ 等你处理 ' + waiting.total + ' 项 · ' : '· ') + baseTitle;
  }, 1500);
}
function startWaitPoll() {
  if (waitTimer) return;
  pollWaiting();
  waitTimer = setInterval(pollWaiting, WAIT_POLL_MS);
}

async function loadSessions() {
  const list = await api('/api/sessions');
  const box = $('#sessions');
  box.innerHTML = '';
  (list || []).forEach(s => {
    const shown = s.title === 'new session' ? s.id : s.title;
    const d = el('sess' + (s.id === state.session ? ' active' : ''));
    d.dataset.sid = s.id;
    d.innerHTML = `<div class="ttl"><span class="nm">${esc(shown)}</span></div>
      <div class="stat">${s.turns || 0} 轮 · 输入 ${fmtTok(promptOf(s))} / 输出 ${fmtTok(s.output)}${s.hit < 0 ? '' : ` · 命中 ${s.hit}%`}${ctxChip(s.ctx)}</div>
      <button class="ren" title="重命名会话（可反复修改）">✎</button>
      <button class="del" title="删除会话（不可恢复）">✕</button>`;
    d.onclick = () => selectSession(s.id);
    d.querySelector('.ren').onclick = (ev) => { ev.stopPropagation(); renameSession(s.id, shown); };
    d.querySelector('.del').onclick = (ev) => { ev.stopPropagation(); delSession(s.id); };
    box.appendChild(d);
    // 首轮先用 /api/sessions 自带的计数落角标，之后由 pollWaiting 覆盖
    const w = waitOf(s.id) || (s.waiting ? { total: s.waiting, approvals: s.waitingApprovals, questions: s.waitingQuestions } : null);
    if (w) { waiting.sessions[s.id] = w; }
  });
  paintWaiting();
  if (!state.session && list && list.length) selectSession(list[0].id);
}
async function delSession(id) {
  if (!window.confirm('删除会话 ' + id + ' ？消息、待办与计量记录一并清除，不可恢复。')) return;
  let r = null;
  try { r = await api('/api/delete', { session: id }); } catch (e) {}
  if (!r || !r.deleted) {
    addNote('删除失败：' + ((r && r.error) || '接口无响应'), true);
    return;
  }
  if (state.session === id) {
    if (state.es) { state.es.close(); state.es = null; }
    state.session = null;
    state.running = false;
    setRunning(false);
    streamEl.innerHTML = '';
    $('#crumb').textContent = '选择或新建会话';
    $('#stats').textContent = '';
    state.ctx = null;
    renderCtx();
  }
  delete waiting.sessions[id];   // 本地缓存先清，否则角标会挂到下一次轮询才消失
  await loadSessions();   // 刷新列表；无选中时自动打开第一条
  pollWaiting();
}
async function selectSession(id) {
  const inp = $('#input');   // 集中取一次：原先用了裸标识符 inp，strict 模式下 ReferenceError 会让切会话直接失败
  // 输入框按会话隔离：先存下当前会话未发送的内容，再载入目标会话自己的草稿
  if (state.session) drafts.set(state.session, inp.value);
  state.session = id;
  inp.value = drafts.get(id) || '';
  growInput();
  state.stats = Object.assign({}, ZERO);
  state.statsAt = 0;
  state.ctx = null;         // 快照随会话走：先清空，loadStats(true) 立刻读回该会话的真值
  renderCtx();
  state.pinned = true;
  state.running = false;
  setRunning(false);
  renderWorkdir('');
  $('#crumb').textContent = 'session: ' + id;
  loadSessions();
  // 切会话要重算"当前会话"：角标高亮只对非当前会话脉动（本页已能看到卡片，别再闪）
  pollWaiting();
  connect();
  loadStats(true);
  loadWorkdir();
  await loadHistory();
  // 必须在 loadHistory 之后：它会 streamEl.innerHTML='' 整体重建，
  // 先建卡片会被连带清掉（实测「服务端有 pending、页面却不弹」就是这个竞态）。
  loadPending();
  try {
    const st = await api('/api/status?session=' + encodeURIComponent(id));
    if (st && typeof st.thinking === 'boolean') { state.thinking = st.thinking; renderThink(); }
    if (st && st.busy) { state.running = true; setRunning(true); }
  } catch (e) {}
}

/* ---------------- 语音输入（ASR 后端在 harness-multi-input，页面只负责采集与回填） ---------------- */
const MIC_MAX_MS = 60000;
const mic = { on: false, rec: null, chunks: [], stream: null, actx: null, an: null, raf: 0, t0: 0, peak: 0, timer: 0 };
async function asrStatus() {
  try { return await api('/api/asr-status'); } catch (e) { return null; }
}
function paintMic(st) {
  const b = $('#mic');
  if (!b) return;
  b.classList.toggle('off', !!(st && !st.ready));
  if (!mic.on) b.title = !st ? '语音输入：ASR 状态未知'
    : st.ready ? `语音输入（${st.engine} · ${st.model}）——点击开始/结束`
      : '语音不可用：' + st.reason;
}
async function micToggle() {
  if (mic.on) return micStop();
  const st = await asrStatus();
  paintMic(st);
  if (!st || !st.ready) {
    return addNote('语音输入不可用：' + (st ? st.reason : 'ASR 服务无响应')
      + '（在 config/harness.conf 里配 HARNESS_ASR=qwen 或 whisper）', true);
  }
  if (!navigator.mediaDevices || !navigator.mediaDevices.getUserMedia) {
    return addNote('该浏览器不支持 getUserMedia（需 https 或 localhost）', true);
  }
  try {
    mic.stream = await navigator.mediaDevices.getUserMedia({
      audio: { echoCancellation: true, noiseSuppression: true, autoGainControl: true },
    });
  } catch (e) {
    return addNote('麦克风打开失败：' + (e.name || e)
      + '（系统设置→隐私与安全性→麦克风，给浏览器授权后重试）', true);
  }
  const MimeType = ['audio/webm;codecs=opus', 'audio/webm', 'audio/mp4', 'audio/ogg;codecs=opus']
    .find((m) => window.MediaRecorder && MediaRecorder.isTypeSupported(m)) || '';
  try {
    mic.rec = MimeType ? new MediaRecorder(mic.stream, { mimeType: MimeType }) : new MediaRecorder(mic.stream);
  } catch (e) {
    micRelease();
    return addNote('录音器创建失败：' + e.message, true);
  }
  mic.chunks = [];
  mic.peak = 0;
  mic.t0 = Date.now();
  try {                                    // 电平表：顺带暴露「有权限但全是静音」这个坑
    mic.actx = new (window.AudioContext || window.webkitAudioContext)();
    const src = mic.actx.createMediaStreamSource(mic.stream);
    mic.an = mic.actx.createAnalyser();
    mic.an.fftSize = 512;
    src.connect(mic.an);
    const buf = new Uint8Array(mic.an.fftSize);
    const tick = () => {
      if (!mic.on) return;
      mic.an.getByteTimeDomainData(buf);
      let p = 0;
      for (let i = 0; i < buf.length; i++) p = Math.max(p, Math.abs(buf[i] - 128));
      mic.peak = Math.max(mic.peak, p);
      const bar = $('#miclvl');
      if (bar) bar.style.width = Math.min(100, Math.round(p / 96 * 100)) + '%';
      mic.raf = requestAnimationFrame(tick);
    };
    mic.raf = requestAnimationFrame(tick);
  } catch (e) { /* 电平表拿不到就算了，不影响录音 */ }

  mic.rec.ondataavailable = (ev) => { if (ev.data && ev.data.size) mic.chunks.push(ev.data); };
  mic.rec.onstop = micFinish;
  mic.rec.start(250);                      // 分片回传，长录音不至于一次性堆满
  mic.on = true;
  paintMic({ ready: true, engine: '', model: '' });
  const b = $('#mic');
  b.classList.add('rec');
  $('#miclbl').textContent = '●';
  b.title = '正在录音，点击结束';
  $('#inject-hint').textContent = '● 录音中 0s（最长 60s）';
  mic.timer = setInterval(() => {
    const sec = Math.round((Date.now() - mic.t0) / 1000);
    $('#inject-hint').textContent = `● 录音中 ${sec}s（最长 60s）`;
    if (Date.now() - mic.t0 > MIC_MAX_MS) micStop();
  }, 500);
}
function micStop() {
  if (!mic.on) return;
  mic.on = false;
  clearInterval(mic.timer);
  mic.timer = 0;
  $('#inject-hint').textContent = state.running ? '● 任务运行中 —— 直接输入即可注入新指令' : '';
  try { if (mic.rec && mic.rec.state !== 'inactive') mic.rec.stop(); } catch (e) { micRelease(); }
}
function micRelease() {
  if (mic.raf) cancelAnimationFrame(mic.raf);
  mic.raf = 0;
  const bar = $('#miclvl');
  if (bar) bar.style.width = '0';
  const b = $('#mic'), lbl = $('#miclbl');
  if (lbl) lbl.textContent = '🎤';
  if (b) b.classList.remove('rec', 'busy');
  if (mic.stream) mic.stream.getTracks().forEach((t) => t.stop());
  mic.stream = null;
  if (mic.actx) { try { mic.actx.close(); } catch (e) {} }
  mic.actx = null;
}
async function micFinish() {
  const mime = (mic.rec && mic.rec.mimeType) || 'audio/webm';
  const dur = (Date.now() - mic.t0) / 1000;
  const peak = mic.peak;
  const blob = new Blob(mic.chunks, { type: mime.split(';')[0] });
  const rec = mic.rec;
  micRelease();
  if (!blob.size || dur < 0.5) return addNote('录音太短（' + dur.toFixed(1) + 's），没送识别', false);
  if (peak < 2) return addNote('采到的是静音：麦克风可能被系统静音，或该站点未拿到录音权限', true);
  const b = $('#mic'), lbl = $('#miclbl');
  if (b) b.classList.add('busy');
  if (lbl) lbl.textContent = '⋯';
  try {
    const r = await fetch('/api/asr', {
      method: 'POST', headers: { 'Content-Type': mime }, body: blob,
    });
    const j = await r.json();
    if (!r.ok || j.error) addNote('识别失败：' + (j.error || ('HTTP ' + r.status)), true);
    else if (!j.text) addNote('没听清（返回空文本）', false);
    else {
      appendToInput(j.text);
      addNote(`已识别 ${j.text.length} 字 · ${j.engine} · ${j.ms}ms（${dur.toFixed(1)}s 录音）`, false);
    }
  } catch (e) {
    addNote('识别请求失败：' + ((e && e.message) || e), true);
  } finally {
    if (b) b.classList.remove('busy');
  }
  if (rec) rec.stream && rec.stream.getTracks && rec.stream.getTracks().forEach((t) => t.stop());
}
function appendToInput(text) {
  const inp = $('#input');
  const cur = inp.value;
  inp.value = (cur && !/\s$/.test(cur) ? cur + ' ' : cur) + text;
  growInput();
  inp.focus();
}

/* ---------------- 多行输入辅助 ----------------
 * textarea 高度完全由 JS 接管（style.css 里不再写 max-height，避免两套上限打架），
 * 因此"增高"与"还有几行没露出"的提示必须同一来源，否则撑到上限后末尾被静默裁掉。 */
const INPUT_LINE = 21;                    // 单行行高（14px × 1.5，与 #input font 对齐），仅用于换算"藏了几行"
const INPUT_MAX = 220;                    // 高度上限（约 10 行），超出转为框内滚动；下限交给 CSS min-height
function inputMore() {
  let d = document.getElementById('input-more');
  if (!d) {
    d = document.createElement('span');
    d.id = 'input-more';
    d.className = 'input-more';
    const wrap = document.querySelector('#composer .inputwrap');
    const mic = document.getElementById('mic');
    wrap.insertBefore(d, mic || null);   // 紧跟输入框，而不是排到发送按钮后面
  }
  return d;
}
function growInput() {
  const inp = $('#input');
  if (!inp) return;
  inp.style.height = 'auto';
  const need = inp.scrollHeight;
  const h = Math.min(need, INPUT_MAX);
  inp.style.height = h + 'px';
  const hidden = need - h;
  const d = document.getElementById('input-more');
  if (hidden > 2) {
    const el = inputMore();
    const lines = Math.max(1, Math.round(hidden / INPUT_LINE));
    el.textContent = `+${lines} 行`;
    el.title = `已撑到高度上限，末尾还有约 ${lines} 行未显示——框内滚动可看，发送内容不受影响`;
    el.classList.remove('hidden');
  } else {
    if (d) d.classList.add('hidden');
  }
}

/* ---------------- 发送 ---------------- */
async function send() {
  const inp = $('#input');
  const text = inp.value.trim();
  if (!text || !state.session) return;
  inp.value = '';
  growInput();             // 清值不会触发 input 事件，主动收回自动增高留下的高度与溢出角标
  $('#empty') && $('#empty').remove();
  addUser(text);
  stick();
  const resp = await api('/api/run', { session: state.session, prompt: text, thinking: state.thinking });
  if (resp && typeof resp.thinking === 'boolean' && resp.thinking !== state.thinking) {
    state.thinking = resp.thinking;
    renderThink();
  }
  if (resp.injected) {
    addNote('已注入 —— Agent 下一轮立即看到你的指令'
      + (state.thinking ? '（本轮起启用慢思考）' : ''), false);
  } else {
    state.running = true;
    setRunning(true);
    setTimeout(loadSessions, 800);   // 首句自动命名后刷新左侧标题
  }
}

/* ---------------- 绑定 ---------------- */
$('#think').onclick = () => setThinking(!state.thinking);
$('#wdset').onclick = () => setWorkdir();
$('#mic').onclick = () => micToggle();
$('#bottom').onclick = () => { stick(); streamEl.focus?.(); };
$('#input').addEventListener('keydown', (e) => {
  if (e.key !== 'Enter' || e.shiftKey) return;
  // 中文/日文等 IME 组合态下，Enter 是"上屏候选词"而非"发送"：此时不拦，否则半截输入被发出
  if (e.isComposing || e.keyCode === 229) return;
  e.preventDefault();
  send();
});
$('#input').addEventListener('input', () => growInput());
$('#send').onclick = send;
$('#stop').onclick = async () => {
  await api('/api/stop', { session: state.session });
  finalizeBubble(); finalizeThinking();
  state.running = false;
  setRunning(false);
  addNote('已停止当前任务（历史与注入消息保留，可继续对话）', false);
};
$('#newSession').onclick = async () => {
  const r = await api('/api/sessions', {});
  selectSession(r.id);
};
document.addEventListener('click', (e) => {
  if (e.target.classList.contains('copy')) {
    const pre = e.target.closest('pre');
    const src = pre.querySelector('code') || pre;
    navigator.clipboard.writeText(src.innerText);
    e.target.textContent = '✓';
    setTimeout(() => (e.target.textContent = '⧉'), 1200);
  }
  if (e.target.closest('.empty code')) {
    $('#input').value = e.target.closest('code').textContent;
    growInput();           // 程序性赋值不触发 input 事件，需手动同步高度
    $('#input').focus();
  }
});

/* ---------------- 启动 ---------------- */
(async function boot() {
  try { state.thinking = localStorage.getItem(THINK_KEY) === '1'; } catch (e) {}
  renderThink();
  renderCtx();            // 先占位（"—"），loadStats/loadSessions 再填真值
  asrStatus().then(paintMic);
  connect();
  await loadSessions();
  startWaitPoll();        // 跨会话"在等你"角标：SSE 按会话过滤，别的会话只能靠拉
})();

/* 切回标签页：停掉标题闪烁、恢复静态标题并按服务端态刷新；
   切走：让标题开始闪烁（后台标签页看不到侧栏角标，只能靠标题把人拉回来） */
document.addEventListener('visibilitychange', () => {
  if (document.hidden) { paintTitle(); return; }
  if (titleTimer) { clearInterval(titleTimer); titleTimer = 0; }
  document.title = baseTitle;
  pollWaiting();
  loadPending();          // 离开期间可能有人替我批了/答了，回来按服务端态重建
});
