/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { renderCtx } from './ctx.js';
import { $, api, state } from './state.js';
import { todoList } from './tool.js';
import { renderWorkdir } from './workdir.js';

/* ---------------- 计量（后端持久化，页面只展示） ---------------- */
const ZERO = { turns: 0, input: 0, cacheRead: 0, cacheWrite: 0, output: 0, prompt: 0, hit: -1 };
const HIT_BAD = 70;                 // 命中率低于该值标红
const fmtTok = (n) => (n || 0).toLocaleString('en-US');
const promptOf = (s) => s.prompt != null ? s.prompt : ((s.input || 0) + (s.cacheRead || 0) + (s.cacheWrite || 0));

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
const THINK_KEY = 'harness.thinking';
function renderThink() {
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


export { HIT_BAD, THINK_KEY, ZERO, fmtTok, loadStats, promptOf, renderStats, renderThink, renderTodos, setThinking };
