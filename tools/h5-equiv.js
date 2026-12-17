/* legacy(单文件) vs modular(js/ 模块) 纯函数输出对照。
 * 同步写 fd1，进度不丢；崩溃用例只验 modular 侧。
 * 跑法：node --experimental-vm-modules tools/h5-equiv.js
 * 退出码 0=完全等价，1=有差异，3=看门狗超时 */
const fs = require('fs'), vm = require('vm'), path = require('path');
const log = (m) => fs.writeSync(1, m + '\n');
const ROOT = path.resolve(__dirname, '..');
const D = path.join(ROOT, 'harness-h5', 'js');
const LEGACY = path.join(ROOT, '.legacy-app.js.tmp');   // 由下方从 git tag 导出，跑完即删
const { execFileSync } = require('child_process');
try {
  execFileSync('git', ['show', 'h5-pre-split:harness-h5/app.js'], { cwd: ROOT })
    && fs.writeFileSync(LEGACY, execFileSync('git', ['show', 'h5-pre-split:harness-h5/app.js'], { cwd: ROOT, maxBuffer: 1 << 24 }));
} catch (e) { console.error('取 h5-pre-split:harness-h5/app.js 失败：', e.message); process.exit(1); }
const DEADLOCK = ['| 表格无分隔行 |', '|a|b|', '| 只有表头 | 第二列 |'];  // legacy 死循环，只验 modular 不崩

const node = () => ({
  classList: { add() {}, remove() {}, toggle() {}, contains: () => false },
  style: {}, dataset: {}, children: [], appendChild(c) { this.children.push(c); return c; },
  insertAdjacentText(_, t) { this._t = (this._t || '') + t; }, insertAdjacentHTML(_, h) { this.innerHTML += h; },
  querySelector: () => node(), querySelectorAll: () => [], addEventListener() {}, focus() {}, blur() {},
  setAttribute(k, v) { this[k] = v; }, getAttribute(k) { return this[k] ?? null; }, remove() {},
  closest: () => node(), textContent: '', _html: '', value: '', title: '',
  scrollTop: 0, scrollHeight: 100, clientHeight: 80, offsetTop: 0,
  get innerHTML() { return this._html; }, set innerHTML(v) { this._html = String(v); },
  get className() { return [...this._c].join(' '); }, set className(v) { this._c = new Set(String(v).split(/\s+/).filter(Boolean)); },
  _c: new Set(),
});
const doc = { querySelector: () => node(), querySelectorAll: () => [], createElement: () => node(),
  getElementById: () => node(), addEventListener() {}, body: node(), documentElement: node(),
  title: 'x', visibilityState: 'visible', hidden: false };
function mkCtx() {
  const g = { console: { log() {}, warn() {}, error() {}, info() {} }, document: doc,
    localStorage: { getItem: () => null, setItem() {}, removeItem() {} },
    navigator: { clipboard: { writeText() {} }, userAgent: 'node', mediaDevices: { getUserMedia: async () => ({ getTracks: () => [], getAudioTracks: () => [] }) } },
    fetch: async () => ({ json: async () => ({}) }),
    setTimeout: () => 0, setInterval: () => 0, clearInterval() {}, clearTimeout() {},
    requestAnimationFrame: () => 0, cancelAnimationFrame() {}, performance: { now: () => Date.now() },
    IntersectionObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
    MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
    EventSource: function () { this.addEventListener = () => {}; this.close = () => {}; },
    AudioContext: function () {}, MediaRecorder: function () { this.start = () => {}; this.stop = () => {}; },
    Blob: function () {}, URL: { createObjectURL: () => 'blob:x' }, alert: () => {}, confirm: async () => true,
    location: { href: 'http://x/', origin: 'http://x', search: '' },
    encodeURIComponent, decodeURIComponent, JSON, Math, Object, Array, String, Number, Boolean, Date, Map, Set,
    WeakMap, RegExp, Error, TypeError, RangeError, Promise, Symbol, Intl, ArrayBuffer, Uint8Array, Float32Array,
    FileReader: function () {}, AbortController: function () {}, isNaN, parseInt, parseFloat, NaN, Infinity, undefined: undefined,
    CSS: { escape: (x) => String(x).replace(/["'\s\\]/g, '\\$&') }, Node: function () {}, getComputedStyle: () => ({}),
    Event: function () {}, CustomEvent: function () {}, DOMParser: function () { this.parseFromString = () => doc; },
  };
  g.window = g; g.self = g; g.globalThis = g;
  return vm.createContext(g);
}

const MD = [
  '# 标题\n\n普通段落，含 **粗体**、*斜体*、`行内码`。',
  '- 项目一\n- 项目二\n  - 嵌套\n- [ ] 待办\n- [x] 已完成',
  '1. 有序\n2. 列表\n\n3. 断开',
  '```js\nconst a = 1; // 注释\nfunction f(){ return "s"; }\n```',
  '```python\ndef hi():\n    # c\n    return 1\n```',
  '```java\npublic class A { // x\n  void m() {}\n}\n```',
  '无语言代码块\n```\nplain <text> & "q"\n```',
  '| a | b |\n|---|---|\n| 1 | 2 |\n| 3 | **4** |',
  '| a | b |\n| --- | :-: |\n| x | y |\n| z |',
  '> 引用第一行\n> 第二行\n\n收尾段落',
  '链接 [docs](https://example.com/a?b=1) 与危险 [x](javascript:alert(1))',
  '图片 ![alt](https://img/a.png) 与 <script>alert(1)</script> 转义',
  '多行\n无空行换行\n第三行', '---\n\n分割线以上以下', '', '\n\n   ', '```',
  '```java\n未闭合', '- 列表未结束\n继续同一段', '# 一级 ## 二级 ### 四级 #### 五级',
  '混合 `a` **b** _c_ ~~d~~ [e](http://x) ![f](g.png)', '制表\t对齐\n行二',
  '中文 **粗** 混排 🎉 emoji 与 <>&"', '1) 旧式有序\n2) 第二条', '* 星号\n- 减号\n+ 加号',
  '嵌套 > 两层\n>> 更深', '行内码里有 `x` 与 a|b 竖线', 'a<br>b <b>c</b>',
  '**未闭合粗体', '[未闭合链接', '`未闭合行内码', '![未闭合图片',
];
const HL = [
  ['java', 'class A{ void m(){ // c\n return "x"+1; } }'],
  ['js', 'const re = /a\\/b/g; let s = `${1+2}`;'],
  ['go', 'func main() { fmt.Println("hi") // note\n}'],
  ['py', 'def f():\n    # c\n    return {"k": 1}'],
  ['sh', '# c\nfor i in 1 2; do echo "$i"; done'],
  ['sql', 'SELECT a,b FROM t WHERE x=1 -- c'],
  ['json', '{"a":1,"b":"c"}'],
  ['', 'plain <>&" text'], ['tsx', 'const X = () => <div className="a">hi</div>;'],
  ['kt', 'fun main() { // c\n println("k") }'], ['yaml', 'a: 1\nb: "x" # c'],
  ['md', '# t\n- x'], ['unknownlang', 'foo bar /* c */'],
];
const TOOLS = [
  ['bash', { command: 'ls -la /tmp && echo "x"', timeout: 30 }, 'out\nline2', false],
  ['read_file', { path: '/a/b.java', offset: 1 }, 'x'.repeat(200), false],
  ['write_file', { path: '/a/b.txt' }, 'created', false],
  ['edit_file', { path: '/a/b.js', old_text: 'const x=1;\nconst y=2;\n', new_text: 'const x=1;\nconst z=3;\n' }, 'ok', false],
  ['edit_file', { path: '/a/b.js' }, 'ERR_STALE_CONTENT: 内容已变', true],
  ['glob', { pattern: '**/*.java' }, 'a.java\nb.java', false],
  ['grep', { pattern: 'log\\.info', path: 'src' }, 'src/A.java:10:  log.info("x")', false],
  ['task', { description: '探索', prompt: '找文件' }, 'report…', false],
  ['todowrite', { todos: [{ content: 'a', status: 'pending' }, { content: 'b', status: 'completed' }] }, '', false],
  ['question', { questions: [{ question: '选哪个', header: 'h', options: [{ label: 'A' }, { label: 'B' }] }] }, '', false],
  ['read_skill', { name: 'harness-package' }, 'SKILL 正文', false],
  ['unknown_tool', { a: 1, b: { c: [1, 2, 3] }, d: null }, '出'.repeat(9000), false],
  ['bash', { command: 'rm -rf ' + 'x'.repeat(300) }, '\x1b[31m红色 ANSI\x1b[0m 收尾', true],
  ['edit_file', {}, '', false],
  ['bash', { command: '' }, Array.from({ length: 400 }, (_, i) => 'row ' + i).join('\n'), false],
];
const VALS = [0, 1, 999, 1000, 1023, 999999, 1e6, 1234567, -5, null, undefined, 0.4, NaN, 'abc', '', 'x'.repeat(50), true, {}, [], '1e10'];
const ARGS = [undefined, null, '', '{}', 'not json', '{"a":1}', '[1,2]', '{"old_text":"x"}'];
const FN_MOD = {
  esc: 'md', stripAnsi: 'md', fmtNum: 'md', fmtMs: 'md', safeUrl: 'md', inline: 'md', md: 'md',
  codeBlock: 'md', tableHtml: 'md', listBlock: 'md', isList: 'md', hl: 'md',
      fmtK: 'ctx', fmtTok: 'stats', promptOf: 'stats',
  ctxCls: 'ctx', ctxPct: 'ctx',
  trunc: 'tool', kv: 'tool', parseArgs: 'tool', extLang: 'tool', toolTitle: 'tool', toolBodyHtml: 'tool', diffOf: 'tool',
  att: 'card', shortSid: 'card',
  thinkMs: 'turn', metaHtml: 'turn',
};

(async () => {
  const realTimeout = setTimeout;
  realTimeout(() => { log('WATCHDOG 60s 超时 -> 退出'); process.exit(3); }, 60000);

  const lctx = mkCtx();
  vm.runInContext(fs.readFileSync(LEGACY, 'utf8'), lctx, { filename: 'app.js' });
  log('legacy 载入完成');

  const mctx = mkCtx();
  const cache = new Map();
  const load = (spec) => {
    const f = spec.replace(/^\.\//, '');
    if (cache.has(f)) return cache.get(f);
    const m = new vm.SourceTextModule(fs.readFileSync(path.join(D, f), 'utf8'), { identifier: f, context: mctx });
    cache.set(f, m); return m;
  };
  const root = load('./main.js');
  await root.link((s) => Promise.resolve(load(s)));
  await root.evaluate(mctx, { breakOnSigint: false });
  log('modular 载入完成 modules=' + cache.size);

  const L = (n) => vm.runInContext(n, lctx);
  const M = (mod, n) => load('./' + mod + '.js').namespace[n];
  const call = (f, args) => { try { return 'V:' + f(...args); } catch (e) { return 'E:' + e.constructor.name; } };

  let n = 0, diff = 0;
  const cmp = (label, a, b) => {
    n++;
    if (String(a) !== String(b)) { diff++; if (diff <= 10) log(`\n✗ ${label}\n  legacy : ${String(a).slice(0, 200)}\n  modular: ${String(b).slice(0, 200)}`); }
  };

  for (const [fn, mod] of Object.entries(FN_MOD)) {
    const lf = L(fn), mf = M(mod, fn);
    if (typeof lf !== 'function' || typeof mf !== 'function') { log(`⚠ 函数缺失 ${fn} (legacy=${typeof lf} ${mod}=${typeof mf})`); diff++; continue; }
    let cnt = 0;
    for (const v of VALS) { cmp(`${fn}(v)`, call(lf, [v, 3]), call(mf, [v, 3])); cnt++; }
    for (const [a, b] of HL) { cmp(`${fn}(hl)`, call(lf, [b, a]), call(mf, [b, a])); cnt++; }
    log(`  ${fn} → ${mod}: ${cnt} 组`);
  }
  MD.forEach((s, i) => {
    cmp('md[' + i + ']', call(L('md'), [s]), call(M('md', 'md'), [s]));
    cmp('inline[' + i + ']', call(L('inline'), [s, []]), call(M('md', 'inline'), [s, []]));
  });
  log('  md/inline 语料: ' + MD.length * 2 + ' 组');
  for (const a of ARGS) {
    cmp('parseArgs', call(L('parseArgs'), [a]), call(M('tool', 'parseArgs'), [a]));
    cmp('kv', call(L('kv'), [a, 3]), call(M('tool', 'kv'), [a, 3]));
  }
  TOOLS.forEach(([name, arg, out, err], i) => {
    cmp('toolTitle[' + i + ']', call(L('toolTitle'), [name, arg]), call(M('tool', 'toolTitle'), [name, arg]));
    cmp('toolBody[' + i + ']', call(L('toolBodyHtml'), [name, arg, out, err, {}]), call(M('tool', 'toolBodyHtml'), [name, arg, out, err, {}]));
    const x = L('toolCard')('c' + i, name, JSON.stringify(arg), 'done', out, { err });
    const y = M('tool', 'toolCard')('c' + i, name, JSON.stringify(arg), 'done', out, { err });
    cmp('toolCard.html[' + i + ']', x.innerHTML + '@' + x.className, y.innerHTML + '@' + y.className);
  });
  log('  工具卡: ' + TOOLS.length * 3 + ' 组');

  log('\n--- 死循环用例（legacy 必崩，只验 modular 有界返回）---');
  for (const s of DEADLOCK) {
    const r = String(call(M('md', 'md'), [s]));
    const ok = !r.startsWith('E:') && r.length < 500;
    log(`  modular md(${JSON.stringify(s)}) → ${ok ? 'OK' : 'BAD'} len=${r.length}`);
    if (!ok) diff++;
    n++;
  }

  log(`\n===== 对照 ${n} 组，不一致 ${diff} =====`);
  try { fs.unlinkSync(LEGACY); } catch (e) {}     // 临时副本不留盘（git tag 里随时可再导出）
  process.exit(diff ? 1 : 0);
})().catch((e) => { log('FAILED ' + (e && e.message) + '\n' + (e.stack || '').split('\n').slice(1, 6).join('\n')); process.exit(1); });
