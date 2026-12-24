/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { renderCtx } from './ctx.js';
import { $, api, state } from './state.js';
import { todoList } from './tool.js';
import { renderWorkdir } from './workdir.js';

/* ---------------- 计量（后端持久化，页面只展示） ---------------- */
const ZERO = { turns: 0, input: 0, cacheRead: 0, cacheWrite: 0, output: 0, prompt: 0, hit: -1 };
const HIT_BAD = 70;                 // 命中率低于该值标红
const fmtTok = (n) => (n || 0).toLocaleString('en-US');
/* 顶栏计量一律缩写成 k/M：千分位全量数字（1,234,567）比 1.2M 宽一倍还多，
 * 正是顶栏被挤成 "…" 的主要成因。精确值放 title 里悬停可查。
 * （原 ctx.js 的 fmtK 移到这里 —— 计量格式化归 stats.js 一处，ctx.js 引用它。） */
const fmtK = (n) => {
  const v = Math.max(0, Math.round(n || 0));
  if (v >= 1e6) return (v / 1e6).toFixed(1).replace(/\.0$/, '') + 'M';
  if (v >= 1000) return (v / 1000).toFixed(1).replace(/\.0$/, '') + 'k';
  return String(v);
};
const promptOf = (s) => s.prompt != null ? s.prompt : ((s.input || 0) + (s.cacheRead || 0) + (s.cacheWrite || 0));

async function loadStats(force) {
  if (!state.session) {
    /* 没选会话也渲染一套零值 + 「命中 —」，而不是把整块清空：
       顶栏少一坨会让左侧的上下文/撤销跟着跳位，用户以为布局坏了。 */
    state.stats = Object.assign({}, ZERO);
    renderStats();
    return state.stats;
  }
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
  const box = $('#stats');
  if (!box) return;
  /* 命中率永远可见 → 它与「缓存命中」标签独立于计量数字之外，flex:none 不参与抢宽；
     数字段 .st-tok 自己 overflow:hidden，挤不动时按 CSS 分级把次要指标整段摘掉
     （缓存写 → 步数 → 缓存读），而不是像旧版那样把行尾的命中率裁成 "…"。
     完整精确值（千分位）在 .st-tok 的 title 里，悬停即得。 */
  const m = (cls, full, short, val) => `<span class="m ${cls}"><span class="lf">${full}</span>`
    + `<span class="lm">${short}</span> ${fmtK(val)}</span>`;
  const hit = s.hit < 0
    ? '<span class="hit na" title="缓存命中率：暂无数据（本会话还没有 prompt token）">—</span>'
    : `<span class="hit ${s.hit < HIT_BAD ? 'bad' : 'good'}" title="缓存命中率 ${s.hit}%`
      // 口径照后端 Session.cacheHitRate()：cacheRead / 本会话累计 prompt，不是单轮
      + `（缓存读 ${fmtTok(s.cacheRead)} / 累计 prompt ${fmtTok(promptOf(s))}）">${s.hit}%</span>`;
  /* s.turns 是「模型步数」不是「轮次」：后端 Session.turns 由 AgentEngine 在 ReAct 内层循环里
     每发生一次真实 LLM 调用 +1（一次提问可以让模型跑几十步，实测某会话 234 步 / 真人轮只有 17）。
     旧文案写「轮次」，与分页器「已加载 N / M 轮」、速览「共 K 轮」并列时就像三个数在打架 ——
     字段名 turns 保留（改 JSON 契约要前后端同发版），只把<b>展示</b>改对。
     真正的会话轮数在 stats 里没有（要它得让 /api/stats 去调 turnCount），这里不虚报。 */
  box.innerHTML = `<span class="st-tok" title="模型步数 ${s.turns}（一次提问可跑多步）· 输入 ${fmtTok(s.input)}`
    + ` · 缓存读 ${fmtTok(s.cacheRead)} · 缓存写 ${fmtTok(s.cacheWrite)} · 输出 ${fmtTok(s.output)}">`
    + m('st-n', '步数', '步', s.turns)
    + m('st-i', '输入', '入', s.input)
    + m('st-cr', '缓存读', '读', s.cacheRead)
    + m('st-cw', '缓存写', '写', s.cacheWrite)
    + m('st-o', '输出', '出', s.output)
    + '</span><span class="st-lb"><span class="lf">缓存命中</span><span class="lm">命中</span></span>' + hit;
}


export { HIT_BAD, THINK_KEY, ZERO, fmtK, fmtTok, loadStats, promptOf, renderStats, renderThink, renderTodos, setThinking };
