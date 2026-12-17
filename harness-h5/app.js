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
  pendingText: '',   // TextDelta 到下一帧之间的增量缓冲（配合 insertAdjacentText 单次落地）
  raf: 0,
  stats: { turns: 0, input: 0, cacheRead: 0, cacheWrite: 0, output: 0, prompt: 0, hit: -1 },
  ctx: null,           // 上下文窗口快照（后台 ContextMeter 出数，见 /api/stats 的 ctx 与 ContextWindow 事件）
  statsAt: 0,
  model: '',
  thinking: false,
  pinned: true,
  workdir: '',
  pagerTotalTurns: 0,
  pagerTotalMsgs: 0,
  loadedMsgs: 0,
  /* ---- 历史分页 / 渲染窗口（方案 §4.1）----
   * pager：游标与翻页状态。oldest 是下一次向上翻页的 before 游标，pages 防死循环，
   * capped 是熔断位（IO 反复命中却翻不动时置位，宁可停下也不能让页面自旋卡死）。
   * rawCache：seq -> 完整消息。展开原文命中缓存就不必再回源。 */
  pager: { newest: 0, oldest: 0, hasMore: true, loading: false, pages: 0, capped: false, maxChars: 4000 },
  rawCache: new Map(),
  turnEl: null,        // 当前轮的 .wrap.turn 宿主（DOM 组织单位 = 分页单位）
  loadedTurns: 0,      // 已渲染的轮数（服务端逐页回传 turns 累加，不用页数×页大小去估）
  tailAt: 0,           // 上次整屏渲染完成的时刻，用于压掉刚渲染完就被 IO 触发的连锁加载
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
function stick() { state.pinned = true; settleBottom(); }   // 用户主动发送/切会话/载入历史
function autoScroll() { if (state.pinned) goBottom(); } // 各处仍调它；未贴底则完全不动

/* ---------------- 贴底的「布局沉降期」(修：点会话/刷新后不停在最上面) ----------------
 * content-visibility: auto（§4.6 P1，.wrap.turn 上）让刚插入、尚在视口外的轮次
 * 先按 contain-intrinsic-size 估高（140px/轮），真实高度要等浏览器分帧铺开才长出来。
 * 于是整屏重建那一刻 goBottom() 读到的 scrollHeight 只有一屏高（实测 610），
 * scrollTop 被浏览器夹回 0；等高度长成 5620 之后，再没有任何人补这一刀 ——
 * 结果就是"点一个会话，画面停在最上面，且因为 pinned 仍为 true，连 ↓最新 按钮都不显示"。
 * 单个 requestAnimationFrame 兜不住：铺开要好几帧（实测 2500ms 后仍是 0）。
 * 所以这里给一个有终止条件的沉降定时器，而不是把 cv 关掉（那会退回首屏卡顿）。 */
const SETTLE_MS = 1500;      // 沉降期上限：超大页也够铺完，到点就收手
const SETTLE_STILL = 3;      // 连续 N 帧高度不再变化 = 布局已沉降
let settleRaf = 0, settleUntil = 0, settleH = -1, settleStill = 0, settleWrote = -1;
function settleBottom(ms) {
  if (!state.pinned) return;
  settleUntil = Math.max(settleUntil, performance.now() + (ms || SETTLE_MS));
  settleH = -1; settleStill = 0;
  if (settleRaf) { goBottom(); settleWrote = streamEl.scrollTop; return; }
  const step = () => {
    settleRaf = 0;
    // 用户上翻（scroll/wheel/touch 会把 pinned 置回 false）或沉降超时 → 交还控制权
    if (!state.pinned || performance.now() > settleUntil) { settleUntil = 0; return; }
    // 流式 pump 已经在逐帧贴底了，不必再叠一份（每帧两次 scrollHeight 读取 = 两次 reflow）
    if (pump) { settleUntil = 0; return; }
    goBottom();
    settleWrote = streamEl.scrollTop;    // 记下游标写入值，供 scroll 监听区分程序/用户
    const h = streamEl.scrollHeight;
    settleStill = h === settleH ? settleStill + 1 : 0;
    settleH = h;
    if (settleStill >= SETTLE_STILL && gapBottom() <= 1) return;   // 已贴稳，收工
    settleRaf = requestAnimationFrame(step);
  };
  goBottom();
  settleWrote = streamEl.scrollTop;
  settleRaf = requestAnimationFrame(step);
}
function stopSettle() {
  if (settleRaf) { cancelAnimationFrame(settleRaf); settleRaf = 0; }
  settleUntil = 0; settleH = -1; settleStill = 0; settleWrote = -1;
}
function syncJumpBtn() {
  const b = $('#bottom');
  // 兜底：原先只看 pinned，可 content-visibility 下"pinned=true 但根本没贴到底"是可能出现的
  // （见 settleBottom 注释），那样连 ↓最新 入口都被藏掉，用户只能硬滚。故再加一条距离判定。
  if (b) b.classList.toggle('hidden', (state.pinned && gapBottom() <= PIN_MARGIN) || gapBottom() <= 4);
}
/* scroll 是高频事件，而 nearBottom()/syncJumpBtn() 都要读 scrollHeight（每次触发 reflow）。
   合并到一帧一次：拖滚动条期间的 reflow 从几十次降到个位数（§1-8 / §4.6）。 */
let scrollEval = 0;
streamEl.addEventListener('scroll', () => {
  if (lastSetTop >= 0 && Math.abs(streamEl.scrollTop - lastSetTop) <= 2) {
    lastSetTop = -1;                 // 程序自己滚的，忽略
    return;
  }
  // 沉降期内的 scroll 多数是我们逐帧写 scrollTop 的副产物，此时 lastSetTop 很可能已被
  // 下一帧的更大目标值覆盖（回声匹配不上），照常重算会把"程序滚动"误判成"用户上翻"，
  // 于是自己把 settleBottom 取消掉 —— 表现就是仍然停在上面。
  // 但也不能无条件吞：拖滚动条只发 scroll 不发 wheel/touch，所以拿"我们最后写入的游标"
  // 比对，对不上就是用户介入 → 正常走 pinned 重算并终止沉降。
  if (settleRaf) {
    if (Math.abs(streamEl.scrollTop - settleWrote) <= 2) { syncJumpBtn(); return; }
    stopSettle();
  }
  if (scrollEval) return;
  scrollEval = requestAnimationFrame(() => {
    scrollEval = 0;
    state.pinned = nearBottom();     // 用户上翻 → 立刻停止跟随；翻回底部 → 恢复
    syncJumpBtn();
    scheduleCull();                  // 上翻途中节点数越界就顺手折叠（只在 !pinned 时动手）
  });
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

/* ---------------- 轮（turn）宿主 ----------------
 * DOM 组织单位 = 分页单位 = 一轮（一条 USER + 其后所有 ASSISTANT）。[方案 §4.1]
 * 这是 §4.2 首屏一页 / §4.3 上滑加载 / §4.5 运行期淘汰三项机制能成立的前提：
 * 都按整轮插入、移动、折叠，不会出现"半轮悬空的工具卡"。 */
function turnNode() {
  const w = el('wrap turn');
  w.dataset.turn = '1';
  return w;
}
/** 当前轮的宿主；没有就新建一个挂到尾部（SSE 实时写入全走这里）。 */
function ensureTurn() {
  if (state.turnEl && state.turnEl.isConnected) return state.turnEl;
  const w = turnNode();
  streamEl.appendChild(w);
  state.turnEl = w;
  scheduleCull();   // 新轮开出来 = 轮数 +1，越界就地折叠（rAF 合并，不额外花帧）
  return w;
}
/** 下一条消息开新轮（用户发指令 / 注入指令时调）。 */
function beginTurn() {
  state.turnEl = null;
}
function msgNode(role, label, host) {
  const w = host || ensureTurn();
  const m = el('msg ' + role);
  m.appendChild(el('role', label || role));
  w.appendChild(m);
  return m;
}
function addUser(text, host) {
  if (text.startsWith('[SYSTEM REMINDER')) return addNote(text, false, host);
  const m = msgNode('user', null, host);
  const b = el('bubble');
  b.textContent = text;
  m.appendChild(b);
  autoScroll();
}
function addNote(text, isErr, host) {
  const m = msgNode('note' + (isErr ? ' e' : ''), null, host);
  m.innerHTML = (isErr ? '⚠ ' : '◈ ') + esc(text).slice(0, 400);
  autoScroll();
}
function ensureBubble() {
  finalizeThinking();
  // isConnected 必须查：refreshTail()/上滑加载会整体替换节点，指针若还指着游离节点，
  // 后续 SSE 就全写进一个不在画面上的孤儿里（表现为"回答不见了"）。
  if (state.curBubble && state.curBubble.isConnected) return state.curBubble;
  const m = msgNode('assistant', 'assistant' + (state.running ? ' · 生成中' : ''));
  const b = el('bubble md');
  m.appendChild(b);
  state.curBubble = b;
  state.curBuf = '';
  state.pendingText = '';
  return b;
}
function ensureThinking(phase) {
  if (state.curThinking && state.curThinking.isConnected) return state.curThinking;
  const plan = phase === 'plan';
  const m = msgNode('assistant', plan ? '慢思考 · 规划轮' : '模型推理');
  const t = el('thinking ' + (plan ? 'plan' : 'model'),
    '<b>' + (plan ? '⚐ 无工具规划轮（开关启用）' : '◌ 模型自带 thinking（开关管不到）') + '</b>');
  m.appendChild(t);
  state.curThinking = t;
  return t;
}
/**
 * 流式收尾：整篇 md() 只在这里跑一次（§1-7），并按 §4.4 的摘要态给行数上限。
 * 超长时保留「展开全文」入口，正文留在 curBuf 里就地切，不必回源。
 */
function finalizeBubble() {
  const b = state.curBubble;
  if (b && b.isConnected) {
    const buf = String(state.curBuf || '');   // 快照：下面就把 curBuf 清空了，闭包不能引用活状态
    const lines = buf.split('\n');
    if (lines.length > SUM.text) {
      b.innerHTML = md(lines.slice(0, SUM.text).join('\n'))
        + `<button type="button" class="fold">⤓ 展开全文（另有 ${fmtNum(lines.length - SUM.text)} 行，流式期间未整篇解析）</button>`;
      const fold = b.querySelector('.fold');
      fold.onclick = () => { b.innerHTML = md(buf); fold.remove(); };
    } else {
      b.innerHTML = md(buf) || '<span style="color:#6a6a74">…</span>';
    }
  }
  state.curBubble = null;
  state.curBuf = '';
  state.pendingText = '';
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
      + `<span class="hint"></span></div><div class="body"></div>`;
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
  if (status === 'err') card.classList.add('open');
  autoScroll();
  scheduleCull();   // 运行期节点封顶：SSE 每来一张工具卡都可能越界（§4.5）
  return card;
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
  const m = msgNode('card live', '需要人工审批');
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
  const m = msgNode('card q live', 'Agent 提问');   // live: 倒计时挂在 JS 里，刷新/淘汰时不得被静默替换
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
      case 'TextDelta': {
        ensureBubble();
        state.curBuf += d.text || '';
        // 只追加增量，不再每帧把整篇重写成 textContent —— 旧写法第 n 帧要重排 n 个字符，
        // 一段长回答就是 O(n²)（§1-7）。markdown 解析留到 finalizeBubble() 一次做完，
        // 并且走 §4.4 的摘要态。
        if (d.text) {
          state.pendingText = (state.pendingText || '') + d.text;
          if (!state.raf) state.raf = requestAnimationFrame(() => {
            state.raf = 0;
            const t = state.pendingText;
            if (!t) return;
            state.pendingText = '';
            if (state.curBubble && state.curBubble.isConnected) {
              state.curBubble.insertAdjacentText('beforeend', t);
              autoScroll();
            }
          });
        }
        break;
      }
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
          const txt = `■ ${s.turns} 轮 · 输入 ${fmtTok(promptOf(s))} / 输出 ${fmtTok(s.output)}`
            + (s.hit < 0 ? '' : ` · 命中 ${s.hit}%`) + ctxChip(state.ctx);
          // 尾轮刷新（§4.4 必做）：落库真值带完整 output/usage/diff，SSE 预览只有 150 字符。
          // 只重建最后一轮，不再全树 innerHTML='' 重建 —— 那正是旧版每轮跑完都卡一下的成因。
          await refreshTail();
          // chip 放在尾轮之后（不在 .wrap.turn 内）：refreshTail() 替换尾轮节点时不会被连带清掉，
          // 也就不需要旧版"append → 重建 → 再 append 一次"的补丁写法。
          const old = $('#done-chip');
          if (old) old.remove();
          const chip = el('wrap done-wrap');
          chip.id = 'done-chip';
          chip.appendChild(el('done', txt));
          streamEl.appendChild(chip);
          beginTurn();   // chip 之后另起一轮：下一条注入/新指令不得再挤进刚结束的这轮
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
  // 运行中禁点撤销：与后端 /api/revert 的 409 同语义，别让用户在引擎正写文件时触发回滚
  const rv = $('#revert');
  if (rv) rv.disabled = on || !state.session;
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
  ensureTurn().appendChild(el('banner', '<b>' + esc(t[0]) + '</b>' + esc(t[1])));
}

/* ---------------- 历史分页 / 渲染窗口（方案 §4.2–§4.4） ----------------
 * 病根是"整条链路没有渲染窗口"：数据量、DOM 节点数、解析成本三者都随会话长度无界增长。
 * 这里立三道闸：① 首屏只渲染最新一页；② 上滑按需加载更早（哨兵 + IntersectionObserver）；
 * ③ 长内容一律摘要态、原文不进 HTML（点开展开时按 seq 回源 /api/raw）。 */
const PAGE_TURNS = 8;          // 首屏页大小；服务端同名默认值见 WebDefaults.DEF_HISTORY_TURNS
const MAX_PAGES = 20;          // 同会话连续翻页上限（防 IO 自旋）
const MAX_TURNS_DOM = 60;      // 运行期保留的轮数上限（§4.5），超出折叠成胶囊
const TAIL_GUARD_MS = 600;     // 刚整屏渲染完的一小段窗口内不让 IO 立刻再拉一页
const SUM = {                  // 摘要态阈值：与后端 maxChars（响应里回传）是两套东西——
  text: 40,                    // 后端按字符切"给浏览器的数据"，这里按行切"实际建多少 DOM 节点"
  reasoning: 30,
  output: 200,
  diff: 300,                   // 原先 diffOf 完全无上限：改一次几千行的文件就是几千个节点，最大单点炸弹
  code: 400,                   // write_file 面板（旧代码里是硬编码 400 且不吭声，这里挪进来统一口径）
  user: 60,
};

function resetPager() {
  state.pager = { newest: 0, oldest: 0, hasMore: true, loading: false, pages: 0, capped: false, maxChars: 4000 };
  stopSettle();   // 整屏要被换掉：上个会话遗留的沉降定时器若还在逐帧 goBottom，会把新画面甩乱
  state.pagerTotalTurns = 0;
  state.pagerTotalMsgs = 0;
  state.rawCache = new Map();
  state.turnEl = null;
  state.tailAt = 0;
  state.loadedTurns = 0;
  // 折叠胶囊里的节点已经随 streamEl.innerHTML='' 一起作废：不清这个数组，
  // 下次 cullTurns 会往同一批下标上追加，胶囊点击就会接回一屏**别的会话**的内容。
  collapsed.length = 0;
}

/* ---- 顶部常驻：哨兵（IO 观察目标）+ 手动「加载更早」胶囊（老浏览器/排障降级） ---- */
function ensureChrome() {
  if (!document.getElementById('top-sentinel')) {
    const s = document.createElement('div');
    s.id = 'top-sentinel';
    streamEl.appendChild(s);
  }
  let hd = document.getElementById('pager-hd');
  if (!hd) {
    hd = el('pager-hd');
    hd.id = 'pager-hd';
    hd.innerHTML = '<button class="earlier" type="button">⤒ 加载更早</button><span class="pager-info"></span>';
    streamEl.appendChild(hd);
  }
  const btn = hd.querySelector('.earlier');
  // 按钮可能来自 index.html（首屏就在，不用等 JS 造），所以 onclick 每次都要绑上；
  // 重复赋同一个语义的函数没有副作用，比"忘了绑导致降级入口是死的"划算。
  btn.onclick = () => loadPage('older');
  return hd;
}
function paintPager(msg) {
  const hd = ensureChrome();
  const info = hd.querySelector('.pager-info'), btn = hd.querySelector('.earlier');
  // 一条历史都没有（新会话）就别挂个空工具条在顶上占位
  hd.classList.toggle('hidden', !msg && !state.pager.hasMore && !state.pager.pages);
  const p = state.pager, totalT = state.pagerTotalTurns || 0, totalM = state.pagerTotalMsgs || 0;
  // 主口径用「条」（方案 §4.1）：单轮会话（一条提问 + 几百条工具往返）被字节闸门裁页后
  // turns 会是 0，只显示"已加载 0 / 1 轮"等于骗人；条数在裁页后依然诚实。轮数作辅助。
  const done = totalM ? Math.min(totalM, state.loadedMsgs) : state.loadedMsgs;
  const tTxt = totalT && state.loadedTurns ? ` · ${Math.min(totalT, state.loadedTurns)} / ${totalT} 轮` : '';
  info.textContent = msg || (p.capped ? '⚠ 翻页已熔断（游标不再前进），请刷新页面'
    : totalM ? (p.hasMore ? `已加载 ${done} / ${totalM} 条${tTxt}` : `已加载全部 ${totalM} 条 · ${totalT} 轮`) : '');
  btn.classList.toggle('hidden', !p.hasMore || p.loading || p.capped);
}

/* ---- 原文回源：命中 rawCache 就不重复请求 ---- */
async function fetchRaw(seq) {
  const hit = state.rawCache.get(seq);
  if (hit) return hit;
  let r = null;
  try {
    r = await api('/api/raw?session=' + encodeURIComponent(state.session) + '&seq=' + seq);
  } catch (e) {
    addNote('取原文失败：' + ((e && e.message) || e), true);
    return null;
  }
  if (!r || r.error) {   // 过大拒绝是 200 + error：走这条提示分支，不给巨型响应
    addNote('无法展开原文：' + ((r && r.error) || '接口无响应'), true);
    return null;
  }
  let m = null;
  try { m = JSON.parse(r.data); } catch (e) { return addNote('原文解析失败', true), null; }
  state.rawCache.set(seq, m);
  return m;
}

/**
 * 「展开全文/完整 diff」按钮。展开动作只在该节点跑一次 md()/diffOf()——
 * 首屏那几百个节点里，长文本一律只占一个摘要块。
 */
function addMore(host, label, seq, idx, field, raw) {
  const b = document.createElement('button');
  b.type = 'button';
  b.className = 'more';
  b.textContent = label;
  b.onclick = async () => {
    b.disabled = true;
    b.textContent = '取原文…';
    const m = await fetchRaw(seq);
    if (!m) { b.textContent = '展开失败，点此重试'; b.disabled = false; return; }
    // run 会整块重写 host（含把这个按钮一起冲掉），b.remove() 只是兜个空引用，无害
    const p = (m.parts || [])[idx] || {};
    const v = String(p[field] || '');
    if (raw) host.textContent = v; else host.innerHTML = md(v);
    b.remove();
    if (state.pinned) goBottom();
  };
  host.appendChild(b);
  return b;
}

/** 摘要态富文本：超行/被服务端截断 → 只渲染前 N 行 + 展开入口。 */
function putLong(host, part, field, seq, idx, opt) {
  const v = String(part[field] || '');
  const lines = v.split('\n');
  const capped = lines.length > opt.lines || part.cut;
  // 展开是"整块重写 host"，所以标题一类的常驻元素必须待在 host 之外
  // （.thinking 的 <b>「◌ 模型推理」就靠这个才不会被冲掉）。
  const body = document.createElement('div');
  body.className = 'lt';
  host.appendChild(body);
  if (opt.raw) body.textContent = capped ? lines.slice(0, opt.lines).join('\n') : v;
  else body.innerHTML = md(capped ? lines.slice(0, opt.lines).join('\n') : v);
  if (!capped) return;
  const left = Math.max(1, lines.length - opt.lines);
  // 字符数优先用服务端回传的 rawLen（那才是"原文一共多长"的真值）；
  // 没被服务端截断、只是本地按行折叠时，就只能老实说"约 N 行未显示"。
  const label = part.rawLen
    ? `展开全文（原文 ${fmtNum(part.rawLen)} 字符，另有约 ${left} 行未显示）`
    : `展开全文（另有约 ${left} 行未显示）`;
  addMore(body, label, seq, idx, field, !!opt.raw);
}

/* ---- 一条落库消息 → DOM（全部塞进给定轮宿主，绝不直接碰 streamEl） ---- */
function renderMessage(m, host) {
  const seq = m.seq || 0;
  if (m.role === 'SYSTEM') return;                 // 系统提示词不进回放视图
  if (m.role === 'USER') {
    if (m.toolCallId) return;                      // observation 由工具卡片呈现，避免同一份输出建两遍节点
    (m.parts || []).forEach((p, i) => {
      if (p.k === 'compaction') { host.appendChild(el('divider', '上下文压缩')); return; }
      if (p.k !== 'text' || !p.text) return;
      if (p.synthetic) return void addNote(p.text, false, host);
      const mm = msgNode('user', null, host);
      const b = el('bubble');
      mm.appendChild(b);
      putLong(b, p, 'text', seq, i, { lines: SUM.user, raw: true });
    });
    return;
  }
  if (m.role !== 'ASSISTANT') return;
  let last = null;
  (m.parts || []).forEach((p, i) => {
    if (p.k === 'reasoning' && p.text) {
      const mm = msgNode('assistant', '推理' + (p.endMs && p.startMs ? ' · ' + fmtMs(p.endMs - p.startMs) : ''), host);
      const t = el('thinking model', '<b>◌ 模型推理</b>');
      mm.appendChild(t);
      putLong(t, p, 'text', seq, i, { lines: SUM.reasoning });
      last = mm;
    } else if (p.k === 'tool') {
      last = renderHistoryTool(p, i, seq, host);
    } else if (p.k === 'text' && p.text) {
      const mm = msgNode('assistant', p.synthetic ? 'system note' : ('assistant' + (m.summary ? ' · 压缩摘要' : '')), host);
      const b = el('bubble md');
      mm.appendChild(b);
      putLong(b, p, 'text', seq, i, { lines: SUM.text });
      last = mm;
    }
  });
  const meta = metaHtml(m);
  if (meta && last) last.insertAdjacentHTML('beforeend', meta);
}

/** 历史里的工具卡：与 SSE 共用 toolCard 骨架，但摘要态与回源入口由这里给。 */
function renderHistoryTool(p, idx, seq, host) {
  const s = (p.state && p.state.s) || 'pending';
  let st = s === 'completed' ? 'ok' : s === 'failed' ? 'err' : s === 'running' ? 'running' : 'pending';
  let out = String((p.state && (p.state.output || p.state.error)) || '');
  if ((st === 'running' || st === 'pending') && !state.running) {
    st = 'stale';
    out = out || '（本轮已中止，该调用没有回传结果）';
  }
  return toolCard(p.callId || ('tmp' + seq + '_' + idx), p.name, p.arguments, st, out,
    // callId 必带：一条 assistant 消息里可能有多个工具卡，展开时靠它挑回自己那一部分
    { host, seq, callId: p.callId, cut: !!p.cut, stateCut: !!(p.state && p.state.cut) });
}

/* ---- 一轮 = 一个 .wrap.turn ---- */
function buildTurns(items) {
  const frag = document.createDocumentFragment();
  let host = null, turns = 0, cont = false;
  for (const m of (items || [])) {
    const start = m.role === 'USER' && !m.toolCallId;   // 与后端 Seq.turnStart() 同判据
    if (start || !host) {
      host = turnNode();
      if (!start) { host.classList.add('cont'); host.appendChild(el('cont-hd', '⤒ 上文续（这一轮更早的内容在上一页）')); }
      else turns++;
      frag.appendChild(host);
      if (!start) cont = true;
    }
    renderMessage(m, host);
  }
  return { frag, turns, cont };
}

/** 关掉进场动画：几百个 .msg 同时跑 fadein 是首屏卡顿的组成部分。 */
function withAnimOff(fn) {
  streamEl.classList.add('no-anim');
  try { fn(); } finally {
    requestAnimationFrame(() => streamEl.classList.remove('no-anim'));
  }
}

async function loadPage(mode) {
  if (!state.session) return;
  const p = state.pager;
  if (mode === 'older') {
    if (p.loading || !p.hasMore || p.capped) return;
    // 还没有任何游标（首屏未落地 / 刚 resetPager 又被 IO 命中）时，before=0 等价于
    // "从最新一条取"，会把最新一页当成"更早一页"再插一遍 —— 画面直接出现重复轮次。
    // 此时正确动作是补一次整屏，而不是翻页。
    if (!p.oldest) return loadPage('tail');
    if (p.pages >= MAX_PAGES) {
      p.capped = true;
      paintPager(`⚠ 已连续加载 ${MAX_PAGES} 页，暂停自动翻页（点上方按钮继续）`);
      return;
    }
  }
  p.loading = true;
  paintPager();
  const sid = state.session;
  const q = mode === 'older' ? `&before=${p.oldest}` : '';
  let r = null;
  try {
    r = await api(`/api/history?session=${encodeURIComponent(sid)}&turns=${PAGE_TURNS}${q}`);
  } catch (e) {
    p.loading = false;
    addNote('历史加载失败，已保留当前画面：' + ((e && e.message) || e), true);
    return;
  }
  if (sid !== state.session) return;   // 请求期间切了会话：这批数据已经无主，直接丢
  p.loading = false;
  // 兼容老后端（裸数组）：退回旧的全量渲染并如实告知，绝不白屏
  if (Array.isArray(r)) {
    legacyRenderAll(r);
    addNote('后端版本过旧，历史未分页（升级 harness-j 后重开页面）', true);
    return;
  }
  if (!r || !Array.isArray(r.items)) {
    addNote('历史接口返回异常，已保留当前画面', true);
    return;
  }
  state.pagerTotalTurns = r.totalTurns || 0;
  state.pagerTotalMsgs = r.totalMsgs || 0;
  if (r.maxChars) p.maxChars = r.maxChars;
  const { frag } = buildTurns(r.items);   // 「⤒ 上文续」接缝说明在 buildTurns 内部已给出
  if (mode === 'older') {
    const prevH = streamEl.scrollHeight, prevT = streamEl.scrollTop;
    const anchor = firstTurnEl();
    if (anchor) streamEl.insertBefore(frag, anchor); else streamEl.appendChild(frag);
    // 滚动锚定用「高度差法」：刻意不记首个可见节点再对齐 —— .no-anim 的进场位移与
    // 代码块/表格撑高会让偏移算不准；配合"一次性 insert"，高度差才是稳定的。
    const next = streamEl.scrollHeight - prevH + prevT;
    streamEl.scrollTop = next;
    lastSetTop = next;                    // 复用回声机制，别被 scroll 监听误判成"用户上翻"
    // 用户在往上翻，贴底沉降到此为止：否则下一帧的 goBottom 会把刚锚好的位置甩回底部
    stopSettle();
    // 页边界接缝的说明在 buildTurns 里已随 .turn.cont 一起给出，这里不再补标记
    // 熔断：游标没前进 = 翻页原地打转（IO 会反复命中，表现为页面直接卡死）
    if (!r.items.length || r.oldest >= p.oldest) {
      p.capped = true;
      p.hasMore = false;
      paintPager('⚠ 翻页游标未前进，已停止自动加载（避免死循环请求）');
    } else {
      p.oldest = r.oldest;
      p.pages++;
      // 条数逐页累加即可；轮数只在"整轮齐了"时计（后端 countTurns 数的是页内 USER，
      // 页首那条上一轮的尾巴不算，等下一页把它的 USER 带回来才计一次 → 不重不漏）。
      state.loadedTurns += r.turns || 0;
      state.loadedMsgs += r.items.length;
    }
  } else {
    state.curBubble = null;
    state.curBuf = '';
    const pinned = state.pinned;
    withAnimOff(() => {
      streamEl.innerHTML = '';
      ensureChrome();
      // 引导页原先被 innerHTML='' 一起清掉后再也不回来（切到一个空会话就变纯白）。
      // 这里显式重建，且只在真的没有任何历史时给。
      if (!r.items.length) streamEl.appendChild(emptyGuide());
      streamEl.appendChild(frag);
    });
    p.newest = r.newest;
    p.oldest = r.oldest;
    p.hasMore = !!r.hasMore;
    p.capped = false;
    p.pages = r.hasMore ? 1 : 0;
    state.loadedTurns = r.turns || 0;
    state.loadedMsgs = r.items.length;
    state.tailAt = performance.now();
    state.pinned = pinned;                // 重建期间的事件不得改写用户意图
    // 必须走 settleBottom 而不是裸 goBottom：见上方「布局沉降期」注释——
    // content-visibility 下刚插入的轮次高度还没铺开，一次 scrollTop 会被夹回 0。
    settleBottom();
  }
  paintPager();
  observeTop();
  return r;
}
function emptyGuide() {
  const d = el('empty');
  d.id = 'empty';
  d.innerHTML = `<div class="empty-logo">⌁</div><h2>给 Agent 一个任务</h2>`
    + `<p>例如：<code>分析当前目录结构并生成 README</code> · <code>找到最近的 Bug 并修复</code></p>`
    + `<p class="hint">运行中可继续输入 —— 会即时注入给模型转向；支持工具审批与流式输出</p>`;
  return d;
}
/**
 * 首个"内容"节点：轮本身，或被折叠成的胶囊。
 * 只查 .wrap.turn 会跳过胶囊 —— 那会把新拉到的**更早**内容插到"该轮已折叠"胶囊之后
 * （胶囊代表的是较老的轮），顺序直接错乱，看起来就像历史跳着缺。
 */
function firstTurnEl() {
  return streamEl.querySelector('.wrap.turn, .turn-fold');
}
/** loadHistory 保留为「整屏重画最新一页」的入口（selectSession / 撤销等既有调用点不变）。 */
function loadHistory() { return loadPage('tail'); }

/* 老后端（/api/history 返回裸数组）降级：旧的全量渲染路径，只在新前端遇旧后端时走一次。 */
function legacyRenderAll(msgs) {
  const pinned = state.pinned;
  withAnimOff(() => {
    streamEl.innerHTML = '';
    ensureChrome();
    const { frag } = buildTurns(msgs.map((m, i) => Object.assign({ seq: i + 1 }, m)));
    streamEl.appendChild(frag);
  });
  state.pager.hasMore = false;   // 没有游标可用：hasMore=false 就让 IO 与按钮双双收口
  state.loadedMsgs = msgs.length;
  state.pagerTotalMsgs = msgs.length;
  state.pinned = pinned;
  settleBottom();
}
function addDivider(label) {
  ensureTurn().appendChild(el('divider', esc(label)));
}

/* ---------------- 上滑按需加载（方案 §4.3） ----------------
 * 用 IntersectionObserver 而不是 scroll 计算：scroll 里读 scrollHeight 每次触发 reflow
 * （§1-8 的既有病灶），而哨兵可见与否由浏览器在合成阶段给出，零 reflow。 */
let topIO = 0;
function observeTop() {
  const s = document.getElementById('top-sentinel');
  if (!s) return;
  if (!('IntersectionObserver' in window)) return;   // 老浏览器：顶部手动胶囊兜底
  if (topIO) topIO.disconnect();
  topIO = new IntersectionObserver((entries) => {
    if (!entries.some((e) => e.isIntersecting)) return;
    if (performance.now() - state.tailAt < TAIL_GUARD_MS) return;   // 刚整屏渲染完，别连锁拉页
    loadPage('older');
  }, { root: streamEl, rootMargin: '240px 0px 0px 0px' });
  topIO.observe(s);
}

/* ---------------- 运行期淘汰（方案 §4.5） ----------------
 * SSE 期间 toolCard 一路 append，§4.3 的翻页机制管不到它，必须单独设节点上限。
 * 折叠成定高胶囊 + 数据留在本地（下面 collapsed 里挂的是**脱离文档的原节点**），
 * 点击直接接回来：不重新请求、不重新解析 markdown —— 重建成本为零，
 * 且刻意不用「等高占位 div」：摘要态与展开态高度本就不同，.md 里的代码块/表格
 * 还会在字体度量完成后二次撑高，固定像素占位一定算不准（表现为滚动条乱跳）。 */
const collapsed = [];      // [{ph, node, count}] 与 DOM 中的顺序一致
function isTerminalTurn(w) {
  if (!w.querySelector('.msg')) return false;
  if (w.querySelector('.tool.pending, .tool.running')) return false;      // toolCard 靠 querySelector 复用节点，
  if (w.querySelector('.msg.card')) return false;                        // 摘掉后 ToolCallDone 会在底部新建错位卡
  if (w === state.turnEl) return false;
  const bubble = state.curBubble && state.curBubble.closest('.wrap.turn');
  const thinking = state.curThinking && state.curThinking.closest('.wrap.turn');
  return w !== bubble && w !== thinking;
}
function cullTurns() {
  if (state.pinned) return;    // 贴底时不动头部，免得改坏 goBottom() 的 scrollHeight 语义
  const turns = Array.from(streamEl.querySelectorAll('.wrap.turn'));
  let excess = turns.length - MAX_TURNS_DOM;
  if (excess <= 0) return;
  for (const w of turns) {
    if (excess <= 0) break;
    if (!isTerminalTurn(w)) continue;
    const n = w.querySelectorAll('.msg').length;
    // 胶囊本身要跟着 .wrap 一起居中（它是 .wrap.turn 的替身，直接挂在 #stream 下）
    const ph = el('wrap turn-fold', `<div class="tf">⤒ 该轮已折叠（${n} 条消息），点击展开</div>`);
    ph.title = '折叠只为省下 layout/paint；内容仍在内存里，展开不请求后端';
    collapsed.push({ ph, node: w, count: n });
    ph.dataset.ci = String(collapsed.length - 1);   // 下标即身份：数组只增不删，索引稳定
    ph.onclick = () => {
      const rec = collapsed[+ph.dataset.ci];
      if (!rec || rec.node.isConnected) { ph.remove(); return; }
      const h0 = streamEl.scrollHeight;
      ph.replaceWith(rec.node);
      streamEl.scrollTop += streamEl.scrollHeight - h0;   // 就地补回增量，不把视口甩走
      lastSetTop = streamEl.scrollTop;
      ph.dataset.ci = '';
      rec.ph.remove();
    };
    w.replaceWith(ph);
    excess--;
  }
  // 折叠的节点仍在 DOM 里占位（胶囊），游标刻意**不**上移：pager.oldest 一旦前移，
  // 下一次 before= 取数就会与已折叠内容重叠（前端插重复卡片）。数据没丢，就不该动游标。
}
/* 折叠胶囊与运行期计数挂在渲染主链上：SSE 每来一个工具卡都可能越界。 */
let cullQueued = 0;
function scheduleCull() {
  if (cullQueued) return;
  cullQueued = requestAnimationFrame(() => { cullQueued = 0; cullTurns(); });
}

/* ---------------- 尾轮刷新（方案 §4.4「连带必做」） ----------------
 * SSE 的 outputPreview 只有 EngineDefaults.DEF_PREVIEW_CHARS=150 字符，原先靠
 * RunDone → 全量 loadHistory() 补齐完整 output/usage/diff。改成分页后必须只重建尾部那一轮，
 * 否则工具卡永远只有 150 字符、.meta 的 token 行缺失。整棵树的 innerHTML='' 重建（§1-5）
 * 恰恰是每轮跑完都卡一下的元凶，这里换成"单个节点替换"。 */
async function refreshTail() {
  const sid = state.session;
  let r = null;
  try { r = await api(`/api/history?session=${encodeURIComponent(sid)}&turns=1`); } catch (e) { return; }
  if (sid !== state.session || !r || Array.isArray(r) || !Array.isArray(r.items) || !r.items.length) return;
  const { frag } = buildTurns(r.items);
  const fresh = frag.querySelector('.wrap.turn');
  if (!fresh) return;
  const all = streamEl.querySelectorAll('.wrap.turn');
  const last = all.length ? all[all.length - 1] : null;
  // 仍在等待中的审批/提问卡片是"活的"（挂在 approvals/questions 里跑倒计时），
  // 落库历史里没有它们 —— 替换尾轮前必须先搬走，否则卡片会凭空消失（§7-4 回归项）。
  const live = last ? Array.from(last.querySelectorAll('.msg.live')).filter((n) => n.isConnected) : [];
  if (last) last.replaceWith(fresh); else streamEl.appendChild(fresh);
  live.forEach((n) => fresh.appendChild(n));
  // 正在流式写入的那一轮被换掉了：宿主指针必须跟到新节点，否则下一条 SSE
  // 会因为 isConnected=false 而另起一轮，把同一轮劈成两半。
  if (state.turnEl === last || !state.turnEl) state.turnEl = fresh;
  state.pager.newest = r.newest || state.pager.newest;
  state.tailAt = performance.now();
  // 尾轮是 replaceWith 换进去的新节点，同样吃 content-visibility 的延迟铺开
  // （长回答里 diff/代码块撑高也在事后），一次 goBottom 会夹回旧位置。
  settleBottom();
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
/* ---------------- 撤销改动（影子 git 快照回滚）----------------
 * 后端 /api/revert 已经做了三重收敛，这里只负责入口与确认，不复制任何判定：
 *   · 白名单=本会话 edit/write 过的文件，用户自己的文件与别的会话不受牵连（实测）
 *   · 运行中后端返 409，这里也先挡一层（省一次无谓请求，也避免用户在跑的时候误点）
 *   · bash 产物不在识别范围，需要整仓回滚走「高级」分支（all=true）
 */
async function revertChanges(all) {
  if (!state.session) return addNote('请先选择或新建会话', true);
  if (state.running) return addNote('任务运行中，请先停止再撤销改动', true);
  const scope = all
    ? '整仓回滚：会按快照差异还原/删除文件（含 bash 产物），范围可能大于本会话改动。'
    : '只撤销本会话通过 edit_file / write_file 改过的文件；你自己改的与别的会话不受影响。';
  if (!window.confirm('撤销最近一轮的文件改动？\n' + scope + '\n这会改动磁盘文件'
          + '（回滚前状态已另存快照，再点一次可来回切换）。')) return;
  let r = null;
  try { r = await api('/api/revert', { session: state.session, steps: 1, all: !!all }); } catch (e) {}
  if (!r) return addNote('撤销失败：接口无响应', true);
  if (!r.ok) return addNote('未撤销：' + (r.error || '回滚未产生任何文件变化'), true);
  addNote('已撤销到 ' + (r.to || '?') + '（还原 ' + r.restored + ' 个、删除 ' + r.deleted + ' 个'
          + (r.skipped ? '，另有 ' + r.skipped + ' 个非本会话文件未动' : '')
          + '）。注意：对话历史里模型仍认为自己改过这些文件，必要时重新说明现状。', false);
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
    // 删掉的会话不能把游标/原文缓存/折叠节点留在内存里：残留的 rawCache 会把已删消息
    // 继续显示在页面上，collapsed 里的游离节点更是永远点不回来。
    resetPager();
    if (topIO) { topIO.disconnect(); topIO = 0; }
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
  // 分页游标与原文缓存必须随会话一起重置：留着旧会话的 oldest，新会话第一页就会从
  // 一个毫不相干的游标开始翻（表现为"历史少一截"或反复请求同一页）。
  resetPager();
  if (topIO) { topIO.disconnect(); topIO = 0; }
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
  // 必须在历史渲染之后：loadPage('tail') 仍会 streamEl.innerHTML='' 整屏重画，
  // 先建卡片会被连带清掉（实测「服务端有 pending、页面却不弹」就是这个竞态）。
  // 新增的上滑加载只往首部 insert，不碰这条时序。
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
  beginTurn();           // 一条用户指令开启一轮：后续 assistant/工具/审批全进同一个 .wrap.turn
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
// Shift+点击 = 整仓回滚（含 bash 产物，范围更大）。刻意不做成第二个按钮：
// 页面顶栏已经很挤，而这是少数场景，鼠标悬停 title 里有说明。
$('#revert').onclick = (e) => revertChanges(e.shiftKey);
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
