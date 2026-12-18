/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { collapsed } from './cull.js';
import { loadPage } from './history.js';
import { fmtNum, md } from './md.js';
import { el, goBottom, stopSettle } from './scroll.js';
import { $, api, state, streamEl } from './state.js';
import { diffOf } from './tool.js';
import { addNote } from './turn.js';

/* ---------------- 历史分页 / 渲染窗口（方案 §4.2–§4.4） ----------------
 * 病根是"整条链路没有渲染窗口"：数据量、DOM 节点数、解析成本三者都随会话长度无界增长。
 * 这里立三道闸：① 首屏只渲染最新一页；② 上滑按需加载更早（哨兵 + IntersectionObserver）；
 * ③ 长内容一律摘要态、原文不进 HTML（点开展开时按 seq 回源 /api/raw）。 */
const PAGE_TURNS = 8;          // 首屏页大小；服务端同名默认值见 WebDefaults.DEF_HISTORY_TURNS
const MAX_PAGES = 20;          // 同会话连续翻页上限（防 IO 自旋）
const MAX_TURNS_DOM = 60;      // 运行期保留的轮数上限（§4.5），超出折叠成胶囊
const TAIL_GUARD_MS = 600;     // 刚整屏渲染完的一小段窗口内不让 IO 立刻再拉一页
const SUM = {                  // 摘要态阈值：与后端 maxChars（响应里回传）是两套东西——
  text: 40,                    // 后端按字符切"给浏览器的数据"，这里按行切"实际建多少 DOM 节点"
  reasoning: 30,
  output: 200,
  diff: 300,                   // 原先 diffOf 完全无上限：改一次几千行的文件就是几千个节点，最大单点炸弹
  code: 400,                   // write_file 面板（旧代码里是硬编码 400 且不吭声，这里挪进来统一口径）
  user: 60,
};

function resetPager() {
  state.pager = { newest: 0, oldest: 0, hasMore: true, loading: false, pages: 0, capped: false, maxChars: 4000 };
  stopSettle();   // 整屏要被换掉：上个会话遗留的沉降定时器若还在逐帧 goBottom，会把新画面甩乱
  state.pagerTotalTurns = 0;
  state.pagerTotalMsgs = 0;
  state.rawCache = new Map();
  state.turnEl = null;
  state.tailAt = 0;
  state.loadedTurns = 0;
  // 折叠胶囊里的节点已经随 streamEl.innerHTML='' 一起作废：不清这个数组，
  // 下次 cullTurns 会往同一批下标上追加，胶囊点击就会接回一屏**别的会话**的内容。
  collapsed.length = 0;
}

/* ---- 顶部常驻：哨兵（IO 观察目标）+ 手动「加载更早」胶囊（老浏览器/排障降级） ---- */
function ensureChrome() {
  if (!document.getElementById('top-sentinel')) {
    const s = document.createElement('div');
    s.id = 'top-sentinel';
    streamEl.appendChild(s);
  }
  let hd = document.getElementById('pager-hd');
  if (!hd) {
    hd = el('pager-hd');
    hd.id = 'pager-hd';
    hd.innerHTML = '<button class="earlier" type="button">⤒ 加载更早</button><span class="pager-info"></span>';
    streamEl.appendChild(hd);
  }
  const btn = hd.querySelector('.earlier');
  // 按钮可能来自 index.html（首屏就在，不用等 JS 造），所以 onclick 每次都要绑上；
  // 重复赋同一个语义的函数没有副作用，比"忘了绑导致降级入口是死的"划算。
  btn.onclick = () => loadPage('older');
  return hd;
}
function paintPager(msg) {
  const hd = ensureChrome();
  const info = hd.querySelector('.pager-info'), btn = hd.querySelector('.earlier');
  // 一条历史都没有（新会话）就别挂个空工具条在顶上占位
  hd.classList.toggle('hidden', !msg && !state.pager.hasMore && !state.pager.pages);
  const p = state.pager, totalT = state.pagerTotalTurns || 0, totalM = state.pagerTotalMsgs || 0;
  // 主口径用「条」（方案 §4.1）：单轮会话（一条提问 + 几百条工具往返）被字节闸门裁页后
  // turns 会是 0，只显示"已加载 0 / 1 轮"等于骗人；条数在裁页后依然诚实。轮数作辅助。
  const done = totalM ? Math.min(totalM, state.loadedMsgs) : state.loadedMsgs;
  const tTxt = totalT && state.loadedTurns ? ` · ${Math.min(totalT, state.loadedTurns)} / ${totalT} 轮` : '';
  info.textContent = msg || (p.capped ? '⚠ 翻页已熔断（游标不再前进），请刷新页面'
    : totalM ? (p.hasMore ? `已加载 ${done} / ${totalM} 条${tTxt}` : `已加载全部 ${totalM} 条 · ${totalT} 轮`) : '');
  btn.classList.toggle('hidden', !p.hasMore || p.loading || p.capped);
}

/* ---- 原文回源：命中 rawCache 就不重复请求 ---- */
async function fetchRaw(seq) {
  const hit = state.rawCache.get(seq);
  if (hit) return hit;
  let r = null;
  try {
    r = await api('/api/raw?session=' + encodeURIComponent(state.session) + '&seq=' + seq);
  } catch (e) {
    addNote('取原文失败：' + ((e && e.message) || e), true);
    return null;
  }
  if (!r || r.error) {   // 过大拒绝是 200 + error：走这条提示分支，不给巨型响应
    addNote('无法展开原文：' + ((r && r.error) || '接口无响应'), true);
    return null;
  }
  let m = null;
  try { m = JSON.parse(r.data); } catch (e) { return addNote('原文解析失败', true), null; }
  state.rawCache.set(seq, m);
  return m;
}

/**
 * 「展开全文/完整 diff」按钮。展开动作只在该节点跑一次 md()/diffOf()——
 * 首屏那几百个节点里，长文本一律只占一个摘要块。
 */
function addMore(host, label, seq, idx, field, raw) {
  const b = document.createElement('button');
  b.type = 'button';
  b.className = 'more';
  b.textContent = label;
  b.onclick = async () => {
    b.disabled = true;
    b.textContent = '取原文…';
    const m = await fetchRaw(seq);
    if (!m) { b.textContent = '展开失败，点此重试'; b.disabled = false; return; }
    // run 会整块重写 host（含把这个按钮一起冲掉），b.remove() 只是兜个空引用，无害
    const p = (m.parts || [])[idx] || {};
    const v = String(p[field] || '');
    if (raw) host.textContent = v; else host.innerHTML = md(v);
    b.remove();
    if (state.pinned) goBottom();
  };
  host.appendChild(b);
  return b;
}

/** 摘要态富文本：超行/被服务端截断 → 只渲染前 N 行 + 展开入口。 */
function putLong(host, part, field, seq, idx, opt) {
  const v = String(part[field] || '');
  const lines = v.split('\n');
  const capped = lines.length > opt.lines || part.cut;
  // 展开是"整块重写 host"，所以标题一类的常驻元素必须待在 host 之外
  // （.thinking 的 <b>「◌ 模型推理」就靠这个才不会被冲掉）。
  const body = document.createElement('div');
  body.className = 'lt';
  host.appendChild(body);
  if (opt.raw) body.textContent = capped ? lines.slice(0, opt.lines).join('\n') : v;
  else body.innerHTML = md(capped ? lines.slice(0, opt.lines).join('\n') : v);
  if (!capped) return;
  const left = Math.max(1, lines.length - opt.lines);
  // 字符数优先用服务端回传的 rawLen（那才是"原文一共多长"的真值）；
  // 没被服务端截断、只是本地按行折叠时，就只能老实说"约 N 行未显示"。
  const label = part.rawLen
    ? `展开全文（原文 ${fmtNum(part.rawLen)} 字符，另有约 ${left} 行未显示）`
    : `展开全文（另有约 ${left} 行未显示）`;
  addMore(body, label, seq, idx, field, !!opt.raw);
}


export { MAX_PAGES, MAX_TURNS_DOM, PAGE_TURNS, SUM, TAIL_GUARD_MS, addMore, ensureChrome, fetchRaw, paintPager, putLong, resetPager };
