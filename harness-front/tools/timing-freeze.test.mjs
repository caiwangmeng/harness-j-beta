/* 计时"终态丢失即停表"回归测试（零依赖，node 直接跑）
 *
 * 守的是用户实报的现象：一条 bash 跑很久（尤其撞 120s 默认超时）之后，页面上那张卡的秒表
 * 一直累加、永不停。根因不在后端 —— ToolTiming 在超时路径上照常发出；问题在 SSE 会
 * **每 5 分钟主动断流**且推送队列满了直接丢（见 js/sse.js、EventBus），于是
 * ToolCallDone / ToolTiming 可能整对丢失，卡片的状态永远停在"在飞"，前端就一路加下去。
 *
 * 跑法：node tools/timing-freeze.test.mjs
 * 与 h5-check.js 的分工：那个查模块图（链接/求值/自由标识符），这个查计时状态机的时序行为。
 * timing.js 只碰 document/CSS/performance/setInterval，桩起来很薄，不需要浏览器。
 */
import fs from 'fs';
import os from 'os';
import path from 'path';
import { fileURLToPath } from 'url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const H5 = path.resolve(HERE, '..', 'harness-h5');
// 落点走 os.tmpdir()（可被 $HARNESS_TMP_DIR 覆盖）：写死 /tmp 在别的机器上未必可写，
// macOS 上它还是 /private/tmp 的软链，与后端脚本的目录对不上。
// 刻意内联而不 import 同目录的 CJS h5-env.js —— ESM 载入 CJS 的具名导出跨 node 版本不稳。
const TMP = (() => {
  const d = path.join(process.env.HARNESS_TMP_DIR || os.tmpdir(), 'harness', 'h5-tools', 'timing-freeze');
  fs.mkdirSync(d, { recursive: true });
  return d;
})();

let pass = 0, fail = 0;
const ok = (c, m) => { if (c) { pass++; console.log('  ok   ' + m); } else { fail++; console.log('  FAIL ' + m); } };

/* ---------------- 假时钟（整个测试由脚本推进，绝不真等 5 秒） ---------------- */
let NOW = 1000;
globalThis.performance = { now: () => NOW };

/* ---------------- 极简 DOM ----------------
 * 关键坑：timing.js 建节点写的是 `d.className = 'dur live'`（字符串），不是 classList.add，
 * 所以 className 的 setter 必须把词拆进同一个 Set，否则 querySelector('.dur') 永远找不到 —— 
 * 第一版桩就是这么静默测出"全绿"的假象的。 */
function mkEl(tag) {
  const cls = new Set();
  const e = {
    tag, children: [], dataset: {}, textContent: '', title: '', _html: '',
    classList: {
      add: (c) => cls.add(c), remove: (c) => cls.delete(c), contains: (c) => cls.has(c),
      toggle: (c, v) => { const on = v === undefined ? !cls.has(c) : !!v; on ? cls.add(c) : cls.delete(c); return on; },
    },
    appendChild(c) { this.children.push(c); return c; },
    insertBefore(c) { this.children.unshift(c); return c; },
    querySelector(s) { return this._q ? this._q(s) : null; },
    querySelectorAll() { return []; },
    get isConnected() { return true; },
  };
  Object.defineProperty(e, 'className', {
    get: () => [...cls].join(' '),
    set: (v) => { cls.clear(); String(v || '').split(/\s+/).filter(Boolean).forEach((c) => cls.add(c)); },
  });
  Object.defineProperty(e, 'innerHTML', { get: () => e._html, set: (v) => { e._html = v; } });
  e._cls = cls;
  return e;
}

const timingBox = mkEl('div');
const cards = new Map();
const turns = new Map();
function mkCard(callId) {
  const c = mkEl('div'); c.dataset.id = callId;
  const head = mkEl('div');
  c._q = (s) => {
    if (s === '.head') return head;
    if (s === '.dur') return c.children.find((x) => x._cls.has('dur')) || null;
    if (s === '.peek') return null;
    return null;
  };
  head.querySelector = () => null;
  head.insertBefore = (n) => { c.children.unshift(n); return n; };
  cards.set(callId, c);
  return c;
}
const streamEl = mkEl('div');
streamEl.querySelectorAll = (sel) => (String(sel).includes('.tool') ? [...cards.values()] : [...turns.values()]);

globalThis.document = {
  querySelector: (s) => {
    if (s === '#timing') return timingBox;
    const m = /^\.tool\[data-id="(.+?)"\]$/.exec(s);      // timing.js 靠这个选择器定位卡片
    return m ? (cards.get(m[1]) || null) : null;
  },
  createElement: (t) => mkEl(t),
  getElementById: () => null,
  querySelectorAll: () => [],
};
globalThis.CSS = { escape: (s) => s };
globalThis.localStorage = { getItem: () => null, setItem() {} };
globalThis.setInterval = () => 1;      // 定时器一律手动驱动（tick 里还挂着 sync，真起表会让测试变成赛跑）
globalThis.clearInterval = () => {};

/* ---------------- 把 timing.js 的两个 import 改指到桩 ---------------- */
const src = fs.readFileSync(path.join(H5, 'js/timing.js'), 'utf8')
  .replace(`from './md.js'`, `from './stub-md.mjs'`)
  .replace(`from './state.js'`, `from './stub-state.mjs'`);
fs.writeFileSync(path.join(TMP, 'stub-md.mjs'),
  `export const fmtMs = (ms) => (ms == null || ms < 0 ? ''
    : ms < 1000 ? Math.round(ms) + 'ms' : (ms / 1000).toFixed(1) + 's');\n`);
// $ 必须委托到 document.querySelector：timing.js 的 render() 靠 $('#timing') 取节点，
// 桩里若写死 null，render() 会第一行就 return —— 场景 6 一开始就是这么假失败的。
fs.writeFileSync(path.join(TMP, 'stub-state.mjs'), `export const $ = (s) => globalThis.document.querySelector(s);
export const api = async () => { throw new Error('本测试不联网'); };
export const state = { session: 's1', running: true };
export const streamEl = globalThis.__stream;\n`);
globalThis.__stream = streamEl;
fs.writeFileSync(path.join(TMP, 'timing.mjs'), src);
const tm = await import(path.join(TMP, 'timing.mjs'));

const dur = (id) => cards.get(id).children.find((x) => x._cls.has('dur'));
const toMs = (txt) => {
  const t = String(txt).replace(/^~/, '');
  return t.endsWith('ms') ? parseFloat(t) : parseFloat(t) * 1000;
};

/* ============ 1. 终态事件丢失 → 停表并显式标为下限 ============ */
console.log('\n[1] ToolCallDone/ToolTiming 双双丢失 → 秒表必须停住（用户报的现象）');
tm.onRunStarted();
tm.onToolStart('c1', 'bash');
mkCard('c1');
for (const e of [3000, 4000, 5000]) { tm.onToolTick('c1', e); NOW += 1000; }
ok(dur('c1') && !dur('c1')._cls.has('lost'), '心跳正常时不误标：' + dur('c1').textContent);
NOW += 6000;                       // 静默 6s > TICK_SILENT_MS(5s)
tm.tick();
const frozen = dur('c1').textContent;
ok(dur('c1')._cls.has('lost'), '静默超阈值 → 标记为终态丢失');
ok(/^~/.test(frozen), '读数带 ~ 前缀（是下限，不是权威耗时）：' + frozen);
NOW += 60000; tm.tick(); tm.paintLive();
ok(dur('c1').textContent === frozen, '此后不再累加，仍为 ' + dur('c1').textContent + '（本会涨到 ~65s）');
ok(!dur('c1')._cls.has('live'), '在飞样式已撤掉');

/* ============ 2. 迟到的权威值以真值为准 ============ */
console.log('\n[2] 断流期结束后 ToolTiming 迟到');
tm.onToolTiming('c1', 'bash', 5043);
ok(!dur('c1')._cls.has('lost'), '拿到服务端真值后取消丢失标记');
ok(dur('c1').textContent === '5.0s', '定格为真值：' + dur('c1').textContent);

/* ============ 3. 心跳恢复 → 解冻并清掉样式（本次修出的真 bug） ============ */
console.log('\n[3] 冻结后心跳又来（说明只是重连窗口）→ 必须接回走秒');
tm.onToolStart('c2', 'bash'); mkCard('c2');
tm.onToolTick('c2', 4000); NOW += 1000;
tm.onToolTick('c2', 5000); NOW += 7000;
tm.paintLive();
ok(dur('c2')._cls.has('lost'), '先确认真的冻结了：' + dur('c2').textContent);
NOW += 1000; tm.onToolTick('c2', 9000);
ok(!dur('c2')._cls.has('lost'), '新心跳到达即解冻');
NOW += 2000; tm.paintLive();
ok(!/^~/.test(dur('c2').textContent) && dur('c2').textContent !== '', '恢复走秒：' + dur('c2').textContent);
ok(dur('c2')._cls.has('live') && !dur('c2')._cls.has('lost'), '走秒态：live 在、lost 已清');

/* ============ 4. run 收尾冻结一切残留 ============ */
console.log('\n[4] RunDone 时仍在飞的卡片必须定格');
tm.onToolStart('c3', 'task'); mkCard('c3');
tm.onToolTick('c3', 4000);
const v3 = (() => { tm.onRunDone(); return dur('c3').textContent; })();
ok(/^~/.test(v3), '停在定格值并标下限：' + v3);
NOW += 30000; tm.paintLive();
ok(dur('c3').textContent === v3, 'run 结束后不再增长：' + dur('c3').textContent);

/* ============ 5. 短命令丢 Done：不得报出虚高耗时 ============ */
console.log('\n[5] 从未发过心跳的卡（几十毫秒的 read_file 丢了 Done）');
tm.onRunStarted();
tm.onToolStart('c4', 'read_file'); mkCard('c4');
NOW += 6000; tm.tick();
ok(dur('c4')._cls.has('lost'), '标为终态丢失');
ok(toMs(dur('c4').textContent) <= 5001, '封顶到静默阈值而非报 6s：' + dur('c4').textContent);

/* ============ 6. 空态不占位（计时条从顶栏搬进侧栏后新增的约束） ============ */
console.log('\n[6] 无计时数据时那一行必须整段不占位');
tm.onRunDone();
const box0 = timingBox;
tm.render();
ok(box0._cls.has('off') && !box0._html, '空态加 .off（.timing.off{display:none}）而非留空 div');
tm.onRunStarted(); tm.render();
ok(!box0._cls.has('off') && /tm-r/.test(box0._html), '有读数时撤掉 .off 并渲染内容');

/* ============ 7. 累计耗时的色阶与"不显示工具数"（本次需求） ============ */
console.log('\n[7] 侧栏累计时长：>1h 黄、>3h 红，且不显示工具调用数');
const box7 = timingBox;
const HOUR = 3600000;
// T 是导出的状态对象，直接改字段即可（ESM 命名空间本身封闭，挂不了辅助函数）
const setSum = (o) => { tm.T.run = null; tm.T.sum = o; };
// 45 分钟：未过 1h，不得上色
setSum({ totalMs: 45 * 60000, modelMs: 0, toolMs: 0, waitMs: 0, runs: 3, toolCalls: 12 });
tm.render();
ok(!/warn|crit/.test(box7.className), '45 分钟不上色：' + box7.className);
ok(!/工具|toolCalls|12 次/.test(box7.innerHTML.replace(/本会话累计/g, '')), '累计行不含工具调用数');
// 2 小时：黄
setSum({ totalMs: 2 * HOUR, modelMs: 0, toolMs: 0, waitMs: 0, runs: 3, toolCalls: 12 });
tm.render();
ok(/idle warn/.test(box7.className), '2 小时转黄：' + box7.className);
// 4 小时：红
setSum({ totalMs: 4 * HOUR, modelMs: 0, toolMs: 0, waitMs: 0, runs: 3, toolCalls: 12 });
tm.render();
ok(/idle crit/.test(box7.className), '4 小时转红：' + box7.className);
ok(/累计已超 3 小时/.test(box7.title), '红档给出可行动的提示');
// 运行中那一行：不出现"N/M 工具"计数，但保留正在跑的命令名（那才是停止依据）
tm.T.sum = null;
tm.onRunStarted();
tm.onToolStart('c9', 'bash'); mkCard('c9'); tm.onToolTick('c9', 8000);
tm.render();
ok(!/\d+\/\d+ 工具/.test(box7.innerHTML), '运行中不显示工具调用数：' + box7.innerHTML.replace(/<[^>]+>/g, ' '));
ok(/bash 8\.0s/.test(box7.innerHTML), '仍显示正在跑的那条命令及其时长');
ok(/8 个工具调用/.test(box7.title) || /\d+ 个工具/.test(box7.title), '次数退到悬停 title 里');
// 次要段都为空时整段 .tm-s 不许输出：容器是 flex+gap，空 span 会在数字右边挂出一截空白
tm.T.run.waitMs = 0; tm.T.tools.clear();       // 无在飞命令、无等待 → 只剩纯时长
tm.render();
ok(!/class="tm-s"/.test(box7.innerHTML), '无次要信息时不输出空 .tm-s（否则右缘多一段空白）：' + box7.innerHTML);
ok(/tm-r/.test(box7.innerHTML), '主读数仍在');

console.log(`\n结果: ${pass} 通过 / ${fail} 失败`);
process.exit(fail ? 1 : 0);
