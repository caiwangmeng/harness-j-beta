/* harness-j H5 · 入口（唯一 <script type="module">，boot 在此）
 *
 * 由原单文件 app.js（2254 行）按分区注释拆成 18 个 ES Module，零框架零构建：
 * 后端 ServeCommand.handleStatic 按 webDir 取任意路径、.js→text/javascript 且 no-cache，
 * 所以 import 直接生效，java -jar 起静态目录仍是完整前端。
 *
 * 模块地图（改哪类东西去哪个文件）：
 *   state.js    $ / streamEl / state 全局态 / api()          —— 无依赖叶子，加全局状态先改这里
 *   stats.js    计量条 renderStats / loadStats / 慢思考开关 / 待办面板
 *   timing.js   计时：本轮已等多久（当前会话项标题下方）+ 卡头 ms 秒表 + 耗时分解
 *   ctx.js      上下文窗口仪表（fmtK / ctxChip / renderCtx）
 *   md.js       markdown + 语法高亮（md / inline / hl / codeBlock / esc / fmtNum / fmtMs）
 *   scroll.js   dom helper el() + 贴底与「布局沉降期」（stick / goBottom / settleBottom）
 *   turn.js     一轮的宿主与气泡（beginTurn / msgNode / addUser / addNote / finalize*）
 *   copy.js     一键复制提问/回答的**完整原文**（addCopy / srcOf / writeClip 剪贴板兜底）
 *   tool.js     工具卡（toolCard / toolBodyHtml / diffOf / codePanel / spinner）
 *   card.js     审批卡与提问卡（approvalCard / questionCard / loadPending / drafts / notify）
 *   sse.js      EventSource 事件分派 + connect / setRunning
 *   pager.js    分页游标与阈值（resetPager / ensureChrome / paintPager / fetchRaw / putLong 前置）
 *   history.js  落库消息→DOM + loadPage + 上滑按需加载（renderMessage / buildTurns / observeTop）
 *   cull.js     运行期淘汰与尾轮刷新（cullTurns / scheduleCull / refreshTail）
 *   workdir.js  工作目录指定与会话改名
 *   session.js  会话列表 + 跨会话「在等你」角标 + 「已答完」角标与推送 + 标题闪烁
 *   revert.js   撤销改动 / 删除会话 / 切换会话
 *   ui.js       外壳 chrome：侧栏收起/展开（状态持久化 + 快捷键）
 *   mic.js      语音输入采集与回填
 *   input.js    输入框自增高 + send()
 *   main.js     事件绑定 + boot（本文件）
 *
 * 循环依赖是刻意允许的：跨模块引用全部发生在函数调用期，没有任何模块在顶层求值时
 * 读别的模块的活值（tools/h5-check.js 会守住这条）。三个原本跨区改写的顶层 let
 * （lastSetTop / topIO / titleTimer）已并入 state.js 的 state 对象——ESM 的 import
 * 绑定只读，直接跨模块赋值会 SyntaxError。
 */

import { loadPending } from './card.js';
import { writeClip } from './copy.js';
import { renderCtx } from './ctx.js';
import { growInput, send } from './input.js';
import { asrStatus, mic, micToggle, paintMic } from './mic.js';
import { revertChanges, selectSession } from './revert.js';
import { collapseProcess } from './fold.js';
import { initRail, queueRail } from './rail.js';
import { stick, resumeBottom } from './scroll.js';
import { baseTitle, flushSessions, loadSessions, paintTitle, pollWaiting, startWaitPoll } from './session.js';
import { connect, setRunning } from './sse.js';
import { initSort } from './sort.js';
import { $, api, state, streamEl } from './state.js';
import { THINK_KEY, renderStats, renderThink, setThinking } from './stats.js';
import { addNote, finalizeBubble, finalizeThinking } from './turn.js';
import { initTiming, onRunDone } from './timing.js';
import { initSidebar } from './ui.js';
import { setWorkdir } from './workdir.js';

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
  // 需求 b 的中断路径：手动停止也算"这一轮到此为止"，把过程收起来，
  // 画面只剩最后的回答 + 停止提示，不必让用户自己一条条点收。
  collapseProcess(state.turnEl);
  queueRail();
  onRunDone();           // 手动停止也要收掉计时，否则顶栏秒表一直走，看着像还在跑
  state.running = false;
  setRunning(false);
  addNote('已停止当前任务（历史与注入消息保留，可继续对话）', false);
};
$('#newSession').onclick = async () => {
  const r = await api('/api/sessions', {});
  selectSession(r.id);
};
document.addEventListener('click', async (e) => {
  // 代码块/工具输出上的 .copy（md.js、tool.js 建的）：节点里就是全文，直接 innerText。
  // 消息级复制走 js/copy.js 自己绑的 onclick（.copymsg），不经过这个委托。
  if (e.target.classList.contains('copy')) {
    const pre = e.target.closest('pre');
    const src = pre ? (pre.querySelector('code') || pre) : null;
    if (!src) return;
    const ok = await writeClip(src.innerText);
    e.target.textContent = ok ? '✓' : '✕';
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
  renderStats();          // 计量条同样先落一套零值：首帧就定宽，真值回来时不会把顶栏挤得跳位
  initSidebar();          // 侧栏收起态要在首帧就定下来，否则窄屏先闪一下完整侧栏
  initRail();             // 右缘速览栏：绑事件 + 首帧建条目（loadSessions 之后会自动补）
  // 会话列表拖拽排序（真源在服务端 session.ord）；第三个参数让"老后端没有 /api/sort"
  // 这类失败能在页面上说清楚，而不是悄悄回滚让人以为拖不动。
  initSort(loadSessions, flushSessions, (t, isErr) => addNote(t, isErr));
  asrStatus().then(paintMic);
  connect();
  initTiming();          // 计时：先拉一次 /api/timing，刷新后也能接上"这句话已经等了多久"
  await loadSessions();
  startWaitPoll();        // 跨会话"在等你"角标：SSE 按会话过滤，别的会话只能靠拉
})();

/* 切回标签页：停掉标题闪烁、恢复静态标题并按服务端态刷新；
   切走：让标题开始闪烁（后台标签页看不到侧栏角标，只能靠标题把人拉回来） */
document.addEventListener('visibilitychange', () => {
  if (document.hidden) { paintTitle(); return; }
  if (state.titleTimer) { clearInterval(state.titleTimer); state.titleTimer = 0; }
  document.title = baseTitle;
  /* 补一次贴底：隐藏期间 rAF 一帧都不跑（实测 800ms 内 0 次），所以"点开会跑在后台建好的
   * 会话"（飞书侧边栏/新开标签都是这个时序）沉降期等于没发生；content-visibility 的轮次
   * 也要等真上屏才铺开高度。此刻按"未贴底 + 仍想贴底"补一整个沉降期 —— 只服务停在第一条
   * 提问上的那种场景，用户已上翻（pinned=false）时绝不动他的位置（见 scroll.js resumeBottom）。 */
  resumeBottom();
  pollWaiting();
  loadPending();          // 离开期间可能有人替我批了/答了，回来按服务端态重建
});
/* 补挂两个入口，覆盖「不派发 visibilitychange 却把页面重新显示出来」的宿主：
 *  · bfcache（Safari 前进后退恢复）只报 pagesheet/pageshow；
 *  · 部分 webview 从隐藏直接切可见时只报 focus。
 * resumeBottom 内部按 gap 判重，重复调用没有副作用，所以多挂几个入口是安全的。
 * 事件源选择：pageshow 的 target 本就是 Document（规范如此），挂 document 最稳，
 * 也和本页其余监听一致；focus 是 Window 事件、不经过 document，故单独挂 window ——
 * 但要加 typeof 守卫，tools/h5-check.js 的 DOM stub 里没有 window 全局，
 * 裸写会让那条自检在求值阶段直接崩（它是这个仓库唯一的静态链路闸门）。 */
document.addEventListener('pageshow', resumeBottom);
if (typeof window !== 'undefined' && window.addEventListener) window.addEventListener('focus', resumeBottom);
