/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { $ } from './state.js';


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
const ALIAS = { ts: 'js', tsx: 'js', jsx: 'js', mjs: 'js', cjs: 'js', javascript: 'js', typescript: 'js', kt: 'java', kotlin: 'java', c: 'go', cpp: 'go', cs: 'java', python: 'py', bash: 'sh', zsh: 'sh', shell: 'sh', plaintext: '', text: '', md: '', markdown: '', yaml: '', yml: '' };
const COMMENT = { js: '\\/\\/[^\\n]*|\\/\\*[\\s\\S]*?\\*\\/', java: '\\/\\/[^\\n]*|\\/\\*[\\s\\S]*?\\*\\/', go: '\\/\\/[^\\n]*|\\/\\*[\\s\\S]*?\\*\\/', rs: '\\/\\/[^\\n]*|\\/\\*[\\s\\S]*?\\*\\/', py: '#[^\\n]*', sh: '#[^\\n]*', sql: '--[^\\n]*', json: '' };

function hl(code, lang) {
  const s = esc(code);
  const key = (lang || '').toLowerCase();
  const base = ALIAS[key] !== undefined ? ALIAS[key] : key;
  if (!base) return s;
  const kws = new Set((KW[base] || '').split(' ').filter(Boolean));
  // 无注释规则的语言（markdown/json/toml…）必须给一个永不匹配占位：
  // 若留空串，正则首组变成空捕获组 ()，会在每个位置零宽命中，把 undefined 逐字符注入正文。
  const cmt = COMMENT[base] || '(?!)';
  const re = new RegExp(
    '(' + cmt + ')|("(?:[^"\\\\\\n]|\\\\.)*"|\'(?:[^\'\\\\\\n]|\\\\.)*\'|`(?:[^`\\\\]|\\\\.)*`)'
    + '|\\b([A-Za-z_$][\\w$]*)\\b|(\\b\\d+(?:\\.\\d+)?\\b)', 'g');
  return s.replace(re, (m, c, str, id, num) => {
    if (c) return `<span class="t-com">${c}</span>`;
    if (str) return `<span class="t-str">${str}</span>`;
    if (num) return `<span class="t-num">${num}</span>`;
    if (id === undefined) return m; // 兜底：该组未参与匹配时原样返回，勿渲染出 'undefined'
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
    // 兜底推进：以 | 开头但下一行不是分隔行的行（上面表格分支要求 i+1 是分隔行）在这里既不进表格
    // 也不进其它分支，buf 会是空的 —— 不推进就是死循环（拆分前的既有 bug，流式渲染里表格首行先到时必现：
    // 页面直接卡死并爆内存）。当普通段落渲染，既终止循环也是合理降级。
    if (!buf.length) buf.push(lines[i++]);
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


export { ALIAS, COMMENT, KW, RE_FENCE, RE_ITEM, RE_OL, RE_UL, codeBlock, esc, fmtMs, fmtNum, hl, inline, isList, listBlock, md, safeUrl, stripAnsi, tableHtml };
