/* harness-j H5 · 外壳 chrome：侧栏收起 / 展开（与消息渲染无关，故独立成模块）
 *
 * 为什么"收成一条窄栏"而不是 display:none：
 *  · 收起后必须还留得住入口，否则再想展开只能去清 localStorage；
 *  · 窄栏只 52px，新会话入口与连接状态仍在原轨道上，肌肉记忆不变（宽度是唯一的变量）；
 *  · #main 是 flex:1，侧栏收窄就自动让宽 —— 顶栏因此多出 200px，缓存命中率不再被裁。
 *
 * 收起态刻意不用 .hidden(display:none)：那些节点靠 innerHTML 反复重写
 * （loadSessions / paintWaiting / renderTodos），一旦隐藏，重新展开时会停在
 * 上一次的旧内容上，直到下一次轮询才回填 —— 用 CSS 收窄则节点一直在被更新。 */

import { $, state } from './state.js';

const SIDE_KEY = 'harness.side';        // 侧栏展开态（'1' 展开 / '0' 收起）
const SIDE_NARROW = 1180;               // 首访默认收起的屏宽阈值（顶栏计量条挤不下的那档）

function paintSide() {
  const app = $('#app');
  if (app && app.classList) app.classList.toggle('side-off', !!state.sideCollapsed);
  const btn = $('#sideToggle');
  if (btn && btn.setAttribute) {
    btn.textContent = state.sideCollapsed ? '»' : '«';
    btn.title = state.sideCollapsed ? '展开会话栏' : '收起会话栏（仅保留侧边按钮）';
    btn.setAttribute('aria-expanded', state.sideCollapsed ? 'false' : 'true');
  }
}

function setSide(open) {
  state.sideCollapsed = !open;
  try { localStorage.setItem(SIDE_KEY, open ? '1' : '0'); } catch (e) {}
  paintSide();
}

/** 顶栏那颗 ⌘/Ctrl+B 快捷入口：键盘党不用去找 12px 的小箭头。 */
function bindSideKey() {
  document.addEventListener('keydown', (e) => {
    if (e.key !== 'b' || !(e.metaKey || e.ctrlKey)) return;
    e.preventDefault();
    setSide(!!state.sideCollapsed);
  });
}

function initSidebar() {
  let saved = null;
  try { saved = localStorage.getItem(SIDE_KEY); } catch (e) {}
  // 首访按屏宽给默认：窄屏顶栏本来就挤，先让位给计量条；用户点过一次之后就听他的。
  // 用 documentElement.clientWidth 而不是 window.innerWidth：前者在离线自检沙箱
  // （tools/h5-check.js 的自由标识符探针）里也拿得到节点，不会变成"未声明引用"。
  const w = (document.documentElement || {}).clientWidth || SIDE_NARROW;
  state.sideCollapsed = saved == null ? w < SIDE_NARROW : saved === '0';
  paintSide();
  const btn = $('#sideToggle');
  if (btn) btn.onclick = () => setSide(!!state.sideCollapsed);
  bindSideKey();
}

export { SIDE_KEY, bindSideKey, initSidebar, paintSide, setSide };
