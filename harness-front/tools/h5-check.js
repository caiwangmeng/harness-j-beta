/* harness-h5 模块图自检（不进 webDir，不参与运行时）
 * 验证三件事：
 *   1) 链接：每个 import 的名字都能在目标模块找到对应 export（含循环依赖）
 *   2) 求值：boot() 能跑完 —— 无 TDZ、无「对 import 绑定赋值」
 *   3) 零自由标识符：所有引用都来自「本模块声明 / 已 import / 浏览器全局」三者之一
 * 跑法：node --experimental-vm-modules tools/h5-check.js [js目录] */
const fs = require('fs'), vm = require('vm'), path = require('path');
const DIR = path.resolve(__dirname, '..', process.argv[2] || 'harness-h5/js');
const FILES = fs.readdirSync(DIR).filter((f) => f.endsWith('.js'));

const LOOKUPS = new Set();      // 上下文里查不到、于是落到全局的名字
const STACKS = new Map();       // 首次触发时的栈，用于定位是谁引的

const node = () => ({
  classList: { add() {}, remove() {}, toggle() {}, contains: () => false },
  style: {}, dataset: {}, children: [], appendChild(c) { this.children.push(c); return c; },
  insertAdjacentText() {}, insertAdjacentHTML() {},
  querySelector: () => node(), querySelectorAll: () => [], addEventListener() {}, focus() {}, blur() {},
  setAttribute() {}, getAttribute: () => null, remove() {}, closest: () => node(),
  textContent: '', innerHTML: '', value: '', title: '', scrollTop: 0, scrollHeight: 100, clientHeight: 80,
  getBoundingClientRect: () => ({ top: 0, bottom: 80, height: 80 }),
});
const doc = {
  querySelector: () => node(), querySelectorAll: () => [], createElement: (t) => node(t),
  getElementById: () => node(), addEventListener() {}, body: node(), documentElement: node(),
  title: 'x', visibilityState: 'visible', hidden: false,
};
const base = {
  console: { log() {}, warn() {}, error() {}, info() {} }, document: doc,
  localStorage: { getItem: () => null, setItem() {}, removeItem() {} },
  navigator: { clipboard: { writeText() {} }, userAgent: 'node', language: 'zh',
    mediaDevices: { getUserMedia: async () => ({ getTracks: () => [], getAudioTracks: () => [] }) } },
  fetch: async () => ({ json: async () => ({}) }),
  setTimeout: () => 0, setInterval: () => 0, clearInterval() {}, clearTimeout() {},
  requestAnimationFrame: () => 0, cancelAnimationFrame() {}, performance: { now: () => Date.now() },
  IntersectionObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
  MutationObserver: function () { this.observe = () => {}; this.disconnect = () => {}; },
  EventSource: function () { this.addEventListener = () => {}; this.close = () => {}; },
  AudioContext: function () {}, MediaRecorder: function () { this.start = () => {}; this.stop = () => {}; },
  Blob: function () {}, URL: { createObjectURL: () => 'blob:x', revokeObjectURL() {} },
  alert: () => {}, confirm: async () => true, location: { href: 'http://x/', origin: 'http://x', search: '' },
  CSS: { escape: (x) => String(x).replace(/["'\s\\]/g, '\\$&') },
  encodeURIComponent, decodeURIComponent, JSON, Math, Object, Array, String, Number, Boolean,
  Date, Map, Set, WeakMap, RegExp, Error, TypeError, RangeError, Promise, Symbol, Intl, ArrayBuffer,
  Uint8Array, Float32Array, FileReader: function () {}, AbortController: function () {},
  Node: function () {}, getComputedStyle: () => ({}), Event: function () {}, CustomEvent: function () {},
  isNaN, parseInt, parseFloat, NaN, Infinity, undefined: undefined,
};
const trap = new Proxy(base, {
  has() { return true; },                      // 强制自由变量都走 get，便于记录
  get(t, k, r) {
    if (typeof k === 'symbol') return Reflect.get(t, k, r);
    if (k in t) return t[k];
    if (!STACKS.has(String(k))) STACKS.set(String(k), new Error().stack || '(no stack)');
    LOOKUPS.add(String(k));
    return undefined;
  },
  set(t, k, v) { t[k] = v; return true; },
});
const ctx = vm.createContext(trap);
vm.runInContext('var window = globalThis;', ctx);

const cache = new Map();
function load(spec) {
  const f = spec.replace(/^\.\//, '');
  const p = path.join(DIR, f);
  if (!fs.existsSync(p)) throw new Error('no such module: ' + f);
  if (cache.has(f)) return cache.get(f);
  const m = new vm.SourceTextModule(fs.readFileSync(p, 'utf8'), { identifier: f, context: ctx });
  cache.set(f, m);
  return m;
}

/* 入口清单：index.html 与 im.html 各一个 <script type="module">，两个都要检。
 * 只查 main.js 时 im.js 完全不在自检范围内（表现为"改了管理台页面，自检全绿"——
 * 静默漏检比报错危险，这是本文件开头就写下的立场）。第 3 个参数可覆盖，逗号分隔。 */
const ROOTS = (process.argv[3] || 'main.js,im.js').split(',').map((f) => './' + f.trim());

(async () => {
  setTimeout(() => { console.log('WATCHDOG 45s 未完成'); process.exit(3); }, 45000).unref?.();
  for (const r of ROOTS) {
    const root = load(r);
    await root.link((spec) => Promise.resolve(load(spec)));
    console.log(`OK 链接 ${r}：累计 ${cache.size}/${FILES.length} 个模块已解析，每个 import 名都有对应 export`);
    await root.evaluate(ctx, { breakOnSigint: false });
    console.log(`OK 求值 ${r}：boot 执行完毕 —— 无 TDZ、无对 import 绑定赋值`);
  }
  // window/globalThis/Symbol/constructor 是宿主探测；timeout/breakOnSigint 是 Node 的
  // SourceTextModule.evaluate(options) 反查沙箱全局自身的选项名 —— 都是脚手架噪音，非模块代码引用
  const noise = new Set(['window', 'globalThis', 'Symbol', 'constructor', 'timeout', 'breakOnSigint', 'inspect', 'then']);
  const free = [...LOOKUPS].filter((n) => !noise.has(n));
  if (free.length) {
    console.log('⚠ 未声明就被引用的自由标识符（浏览器里会 ReferenceError）:');
    free.forEach((n) => {
      console.log('   ' + n);
      const st = STACKS.get(n);
      if (st) console.log('      栈: ' + st.split('\n').slice(1, 4).join(' | ').slice(0, 200));
    });
    process.exit(2);
  }
  console.log('OK 零自由标识符：所有引用都能在「本模块声明 / 已 import / 浏览器全局」三者之一找到');
  process.exit(0);
})().catch((e) => {
  console.log('FAILED:', (e && e.constructor && e.constructor.name) || 'Error', e && e.message);
  if (e && e.stack) console.log(e.stack.split('\n').slice(1, 8).join('\n'));
  process.exit(1);
});
