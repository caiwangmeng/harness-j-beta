/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { drafts, loadPending } from './card.js';
import { renderCtx } from './ctx.js';
import { loadHistory } from './history.js';
import { growInput } from './input.js';
import { resetPager } from './pager.js';
import { loadRailIndex, resetIndex, resetRail } from './rail.js';
import { loadSessions, markDoneRead, pollWaiting, waiting } from './session.js';
import { connect, setRunning } from './sse.js';
import { $, api, state, streamEl } from './state.js';
import { resetTiming, sync as syncTiming } from './timing.js';
import { ZERO, loadStats, renderStats, renderThink } from './stats.js';
import { addNote } from './turn.js';
import { loadWorkdir, renderWorkdir } from './workdir.js';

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
    resetRail();   // 速览条目同理：不清就会指着已删会话的游离气泡，点了没反应
    resetIndex();  // 索引也作废：否则状态行还写着"共 N 轮"，条目却指向已删的消息
    if (state.topIO) { state.topIO.disconnect(); state.topIO = 0; }
    $('#crumb').textContent = '选择或新建会话';
    state.stats = Object.assign({}, ZERO);
    renderStats();   // 零值 + 「命中 —」占位，别把整块抹掉让顶栏跳位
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
  // 点进会话 = 这一轮的"已完成"提醒已经看到了：本地立刻熄标记，并让服务端登记作废。
  // 不这么做的话，切回来还要等下一次 8s 轮询才掉，人正在读答案、侧栏却催着"未读"。
  markDoneRead(id);
  inp.value = drafts.get(id) || '';
  growInput();
  state.stats = Object.assign({}, ZERO);
  renderStats();       // 先把计量条归零：否则切会话期间显示的还是上一个会话的数字
  state.statsAt = 0;
  state.ctx = null;         // 快照随会话走：先清空，loadStats(true) 立刻读回该会话的真值
  renderCtx();
  resetTiming();            // 计时同样随会话走：不清就会在新会话那一行接着显示上一个会话的秒数
  // 分页游标与原文缓存必须随会话一起重置：留着旧会话的 oldest，新会话第一页就会从
  // 一个毫不相干的游标开始翻（表现为"历史少一截"或反复请求同一页）。
  resetPager();
  resetRail();       // 上一个会话的速览条目/索引立刻作废，不等新会话的历史回来
  resetIndex();      // 索引按会话整组换掉：留着旧会话的轮次就会串台
  if (state.topIO) { state.topIO.disconnect(); state.topIO = 0; }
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
  loadRailIndex();   // 与历史渲染并发：速览列的是全部轮次，不该等首屏 DOM 建完
  await loadHistory();
  // 历史建完再对齐计时：贴读数要往这些节点上找，早于渲染就是白跑
  syncTiming();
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


export { delSession, revertChanges, selectSession };
