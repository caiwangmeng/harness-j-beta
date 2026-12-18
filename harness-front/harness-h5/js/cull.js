/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { buildTurns, loadHistory } from './history.js';
import { MAX_TURNS_DOM } from './pager.js';
import { queueRail } from './rail.js';
import { el, settleBottom } from './scroll.js';
import { $, api, state, streamEl } from './state.js';
import { toolCard } from './tool.js';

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
      state.lastSetTop = streamEl.scrollTop;
      ph.dataset.ci = '';
      rec.ph.remove();
      queueRail();   // 该轮重新回到文档里 → 速览栏要把它补回来（胶囊态刻意不列，见 rail.js）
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


export { collapsed, cullQueued, cullTurns, isTerminalTurn, refreshTail, scheduleCull };
