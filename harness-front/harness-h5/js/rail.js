/* harness-j H5 · 右缘速览栏（需求 c）
 *
 * 每一轮压成两条一句话索引：用户说了什么 / 模型最终答了什么。默认不可见，
 * 点右缘那个 ☰ 把手才滑出（划过右缘不弹，见 css/rail.css）；点一条就把对应内容滚到视口上方 1/4 处并短暂描边。
 *
 * 为什么浮在右缘而不是往左侧 #sidebar 里塞一节：
 *  · 左栏是「会话级」（会话列表 / 待办），速览是「轮次级」，混在一起两边都不能各自折叠；
 *  · 浮层不占布局宽度 —— 收起时 .wrap 排版完全不变，展开也不会把正文挤窄导致整屏 reflow 跳动；
 *  · 只有 #stream 一个滚动根（贴底跟随 pump/settleBottom 都建立在这之上）。面板内部的
 *    overflow:auto 仅在展开时存在，不影响主滚动区，也不会与滚轮打架；#rail 整体从右缘
 *    内缩一条带（宽度按实测滚动条算，见 syncRailInset），正是把 #stream 那条 9px 的滚动条
 *    留在可点范围内（原先贴着 right:0 铺过去，面板一展开就把主滚动条盖住，
 *    用户"想拖滚动条"反而拖不动）。
 *
 * 为什么摘要缓存在 WeakMap 而不是 DOM dataset：
 * refreshTail()/上滑加载会整块替换 .wrap.turn 节点（见 cull.js §4.4），挂在节点上的派生
 * 数据会跟着变陈旧；WeakMap 随节点回收，不拖住已卸载的轮次。
 *
 * ---- 条目从哪儿来：DOM 与索引「双轨合并」 ----
 * 只靠 DOM 有个必然的缺陷：§4.2 分页上线后首屏只渲染最新 8 轮，速览就只剩那 8 轮；而一轮
 * 长任务里绝大多数 USER 是工具回传（observation，不算提问），于是速览常常只剩两条 AI、
 * 连一条「你」都没有 —— 用户看到的就是"刷新后历史问答全没了"。
 * 解法不是让前端把历史页全翻完（那等于废掉渲染窗口，几百轮的会话首屏必卡），而是让后端
 * /api/rail 只回**索引**：一轮两句话 + 轮首 seq，扫 2000 条消息也就十几 KB。于是
 *  · 已渲染的轮：用 DOM 现算的摘要（流式期间最新，且与屏幕上看到的那句一字不差）；
 *  · 没渲染的轮：用索引行（灰显，带 data-s=轮首 seq），点它时按需往上翻页把它接进文档再定位。
 * 两侧的摘要口径由 WebDefaults.DEF_RAIL_LEAD_CHARS 与本文件 LEAD 锁死为同一个数字，
 * 后端的 railLead() 只做"折叠空白 + 截断"，剥 markdown 记号仍只在前端 oneLine() 一处实现。
 *
 * 成本口径：条目数 = 全部轮数（索引侧）+ 已渲染轮数（DOM 侧），每轮最多 2 条；
 * 重建只在离散事件后发生并走 rAF 合并，绝不挂进流式帧循环。 */

import { collapsed } from './cull.js';
import { foldAllProcess, setFold } from './fold.js';
import { loadPage } from './history.js';
import { paintPager } from './pager.js';
import { esc } from './md.js';
import { goBottom, stopSettle, syncJumpBtn } from './scroll.js';
import { api, state, streamEl } from './state.js';
import { addNote } from './turn.js';

const ONE = 46;            // 一句话的截断字数
const LEAD = 260;          // 只截前这么多字符就够压成一句话，避免读完整篇长回答（后端同值）
const RAIL_PAGE = 100;     // 一次拉多少轮的索引，与后端 WebDefaults.DEF_RAIL_TURNS 对齐
const THROTTLE = 240;      // 两次重建的最小间隔（ms）：上滑连翻几页时不至于反复重算
const LEAD_VIEW = 0.22;    // 跳转后目标停在视口上方 22% 处，留出上文
const HIDE_MS = 300;       // 鼠标离开热区后延迟这么久再收起面板，跨过缝隙/滚动让位的瞬间
const JUMP_PAGES = 24;     // 点一条未渲染的轮，最多自动往上翻几页（与 §4.2 MAX_PAGES 同量级）
const IDX_MAX = 20;        // 索引自动续拉的最大页数（20×100=2000 轮），超出改由按钮手动拉
// 缺 /api/rail 时的口径，与 history 侧「后端版本过旧」提示同一句话：
// 只说"接口无响应"会让人以为是网络抖动去反复刷新，实际是 jar 太旧。
const OLD_BACKEND = '后端版本过旧（无 /api/rail，升级 harness-j 后重开页面）';

let railEl = null;         // #rail 容器
let listEl = null;         // 条目列表
let footEl = null;         // 底部状态行（索引进度 / 加载更早索引）
let queued = 0;            // rAF / timer 句柄
let lastAt = 0;            // 上次真正重建的时刻
let tickQueued = 0;        // 高亮跟滚的 rAF 句柄
let hideAt = 0;            // 离开热区后的延迟收起定时器
let stale = false;         // 索引里是否留着已过时的轮次摘要（跑完一轮后置脏）
let seq = 0;

/* 气泡节点 -> { s: 指纹, rows:[{kind,node,text}] } */
const cache = new WeakMap();

/* 历史索引：turns 按轮首 seq 升序；oldest 是下一页游标（before=oldest）。
 * sid 记下这批索引属于哪个会话 —— 索引请求与切会话是并发的，晚到的响应绝不能
 * 挂到新会话上（否则速览会把两个会话的轮次混着列，正是 history.loadPage 防的那个坑）。 */
let idx = { sid: '', turns: [], oldest: 0, hasMore: false, loading: 0, pages: 0, done: false, error: '' };

/** 压成一句话：剥掉 markdown 记号与换行，只留正文。 */
function oneLine(s) {
  const t = String(s || '')
    .replace(/```[\s\S]*?```/g, ' [代码] ')
    .replace(/^\s*#{1,6}\s+/gm, '')
    .replace(/^\s*[-*+]\s+/gm, '')
    .replace(/^\s*\d+[.)]\s+/gm, '')
    .replace(/\[([^\]]*)\]\([^)]*\)/g, '$1')
    .replace(/[*_`~>#|]/g, ' ')
    .replace(/\s+/g, ' ')
    .trim();
  if (!t) return '';
  return t.length > ONE ? t.slice(0, ONE).trimEnd() + '…' : t;
}

/** 稳定 id：写在 dataset 上（节点被换掉就重新分配），供条目与节点配对。 */
function rid(n) {
  if (!n.dataset.rid) n.dataset.rid = 'r' + (++seq);
  return n.dataset.rid;
}

/** 只截前 LEAD 字符的 textContent：长回答里省掉整棵子树的遍历。 */
function slice(n) {
  if (!n.firstChild || n.firstChild === n.lastChild) return (n.textContent || '').slice(0, LEAD);
  let out = '';
  for (const c of n.childNodes) {
    out += c.textContent || '';
    if (out.length >= LEAD) break;
  }
  return out.slice(0, LEAD);
}

/**
 * 一轮取两条：首条用户指令 + 最后一条"纯回答"的 assistant。
 * 判据贴着 DOM 结构写：工具卡也会挂进 assistant 的 .msg（见 tool.ensureBubbleHost），
 * 所以"最终答案" = 最后一个含 .bubble 且不含 .tool 的 assistant 气泡；
 * 推理块（无 .bubble）、note/banner（不是回答）都不参与。
 */
function rowsOf(turn) {
  const rows = [];
  let ans = null;
  for (const m of turn.querySelectorAll('.msg')) {
    const b = m.querySelector('.bubble');
    if (!b) continue;
    if (m.classList.contains('user')) {
      if (!rows.length) {
        const t = oneLine(slice(b));
        if (t) rows.push({ kind: 'u', node: b, text: t });
      }
    } else if (m.classList.contains('assistant') && !m.querySelector('.tool')) {
      ans = b;                                  // 反复覆盖，留下最后一条
    }
  }
  if (ans) {
    const t = oneLine(slice(ans));
    if (t) rows.push({ kind: 'a', node: ans, text: t });
  }
  return rows;
}

/** 轮指纹：子节点数 + 末节点身份/规模 + 气泡数，够快也够准。 */
function sig(turn) {
  const last = turn.lastElementChild;
  return turn.children.length + ':' + (last ? rid(last) + '/' + last.childElementCount : '')
    + ':' + turn.querySelectorAll('.bubble').length;
}

/* ---------------- 历史索引（/api/rail） ---------------- */

/**
 * 拉一页轮次索引。more=false 取最新一页（切会话/首屏），true 从 oldest 往上续。
 * 失败只记一行状态、不打断页面：速览退化成"只显示已渲染的轮"，也就是改动前的行为。
 */
async function fetchIndex(more) {
  const sid = state.session;
  if (!sid || idx.loading) return null;
  idx.loading++;
  const before = more ? idx.oldest : 0;
  let r = null, boom = '';
  try {
    r = await api(`/api/rail?session=${encodeURIComponent(sid)}&turns=${RAIL_PAGE}`
      + (before ? `&before=${before}` : ''));
  } catch (e) {
    // webDir 兜底把未知 /api/* 当静态资源时（页面形态的响应），r.json() 会抛 SyntaxError。
    // 但真后端不是这条路径：ServeCommand.handleStatic 对 /api/ 前缀直接回
    // 404 {"error":"no such api"} —— 那是合法 JSON，parse 得动、只是没有 turns 数组。
    // 两种形态都归到下面统一的"后端过旧"判断，别只认其中一种（只认异常就漏了现场主形态）。
    r = null;
    boom = /json|JSON|Unexpected|parse/i.test(String((e && e.message) || ''))
      ? OLD_BACKEND : String((e && e.message) || e);
  }
  idx.loading--;
  if (sid !== state.session) return null;              // 请求期间切了会话：这批索引已无主
  if (!r || !Array.isArray(r.turns)) {
    if (!boom) {
      // 200/404 都能走到这里：没有 turns 数组且报了 no such api / 404，就是老后端缺这个路由
      const msg = String((r && r.error) || '');
      boom = /no such api|404|不存在/.test(msg) ? OLD_BACKEND : (msg || '索引接口无响应');
    }
    idx.error = boom;
    paintFoot();
    queueRail();
    return null;
  }
  idx.sid = sid;
  idx.error = '';
  const rows = r.turns.map((t) => ({
    seq: +t.seq || 0,
    q: String(t.q || ''),
    a: String(t.a || ''),
    tools: +t.t || 0,
  }));
  // 游标没前进 = 翻页原地打转（老后端不认 before 时会返回同一页），必须停下而不是继续拉
  if (more && rows.length && r.oldest >= idx.oldest) {
    idx.hasMore = false;
    idx.error = '索引游标未前进，已停止续拉';
  } else if (more) {
    idx.turns = rows.concat(idx.turns);
  } else {
    idx.turns = rows;
    idx.pages = 0;
  }
  idx.pages++;
  idx.oldest = r.oldest || 0;
  idx.hasMore = !!r.hasMore && !!idx.oldest;
  if (!idx.hasMore) idx.done = true;
  paintFoot();
  queueRail();
  return r;
}

/**
 * 索引拿到后接着往下拉，直到覆盖全会话（或撞上 IDX_MAX 上限）。
 * 每页只有十几 KB，串几次也不影响首屏；但要串行 —— 并发打同一个 before 只会拿回同一页。
 *
 * @param force 用户手动点「加载更早」时无视 IDX_MAX：那 20 页的上限是防自动拉取的，
 *              不该变成"侧栏永远列不全"的理由（自动到底后按钮就消失了，正是骗人）。
 */
async function fillIndex(force) {
  const cap = force ? 200 : IDX_MAX;   // 兜底硬上界，绝不让这里变成无界循环
  let guard = 0;
  while (idx.hasMore && guard++ < cap) {
    // 出错就停：fetchIndex 失败路径不改 hasMore（留给用户点按钮重试），
    // 这里若不看返回值就会对着同一个坏接口连打 cap 次请求。
    const r = await fetchIndex(true);
    if (!r) break;
  }
  paintFoot();   // 到底 or 撞上限都要如实反映（撞上限时按钮留着，用户还能再点）
}

/** 切会话/删会话：索引整组作废，绝不能拿上一个会话的轮次继续画。 */
function resetIndex() {
  idx = { sid: '', turns: [], oldest: 0, hasMore: false, loading: 0, pages: 0, done: false, error: '' };
  stale = false;
}

/**
 * 跑完一轮后标脏：索引里那一轮的"最终回答"已过时（跑的过程中它还在变）。
 * 刻意不在这里就重拉 —— 一轮可能对应十几页索引，每次 RunDone 全量重拉就是白白
 * 把带宽和主线程占用送给一个此刻并没有被打开的面板。等面板下次展开时再补。
 */
function markRailStale() {
  if (railEl && railEl.classList.contains('open')) loadRailIndex(); else stale = true;
}

/**
 * 索引行 -> 两条条目（未渲染的"影子"条目）。
 * 与 rowsOf 同判据：没有提问就没有「你」那一行，没有定稿答案就没有「AI」那一行，
 * 工具回传（后端已排除在提问之外）不会凭空造出一行。
 */
function ghostRows(t) {
  const out = [];
  const q = oneLine(t.q);
  const a = oneLine(t.a);
  if (q) out.push({ kind: 'u', text: q, seq: t.seq, ghost: true });
  if (a) out.push({ kind: 'a', text: a, seq: t.seq, ghost: true });
  return out;
}

/**
 * 回推"这条消息属于哪一轮"：取索引中不超过 seq 的最大轮首 seq。
 * 索引行按 seq 升序，二分即可（一轮里几百条消息也只是一次 log n）。
 * 没索引或 seq 比最早的轮还小（不该发生）时回 0，由调用方退回原值。
 */
function floorTurn(s) {
  const a = idx.turns;
  if (!a.length || !s) return 0;
  let lo = 0, hi = a.length - 1, pick = 0;
  while (lo <= hi) {
    const mid = (lo + hi) >> 1;
    if (a[mid].seq <= s) { pick = a[mid].seq; lo = mid + 1; } else hi = mid - 1;
  }
  return pick;
}

/**
 * 双轨合并的主循环。
 *
 * <p>为什么不能"有索引就全用索引"：流式期间 DOM 才是最新的（索引只在离散事件后刷新），
 * 且刚跑完的那一轮还没进索引；反过来只靠 DOM 又会漏掉未渲染的历史轮次。
 *
 * <p>做法是给每一行一个排序键（= 所属轮的轮首 seq），再按文档顺序稳定合并：
 *  · DOM 里已有的轮 → 用 DOM 现算摘要（与屏幕上那句一字不差），并把同 seq 的索引行"消费"掉；
 *  · 只在索引里的轮 → 列成影子条目（灰显、带 data-s）；
 *  · 没有 data-seq 的轮（SSE 现场新建的活尾轮）→ 键取 +∞，永远排在最后。
 * 刻意不做"影子全部前置"：§4.5 把中间的轮折叠成胶囊后，未渲染的轮会夹在已渲染的两段之间，
 * 前置会让条目顺序与文档顺序对不上（点第 3 条跳到会话中后段）。
 *
 * <p>「你」那一行要按槽位补齐，不能整行消费：真实会话里一轮常有上百条工具回传，
 * 首屏那一页可能整页都是 observation（实测 web-1797351087147：127 条里 0 条真提问，
 * 页首是 seq=253 的续块，它的提问在 seq=249）。此时 DOM 侧算不出「你」行，
 * 但该轮的索引行有 q —— 直接消费掉就等于把那句提问又弄丢了，正是本次要修的病症。
 * 只补 q 不补 a：屏幕上没有答案行是诚实的（正在流式 / 那轮确实没定稿回答），
 * 拿索引里可能过时的 a 去填反而会说谎。
 */
function mergeRows() {
  const turns = Array.from(streamEl.querySelectorAll('.wrap.turn'));
  const byKey = new Map();   // 轮首 seq -> holder { rows, hasU }
  const holders = [];        // { key, h } —— 排序键 + 同一个 holder 引用：补齐必须改到被排序的那份
  for (const turn of turns) {
    const sg = sig(turn);
    const hit = cache.get(turn);
    let rs = hit && hit.s === sg ? hit.rows : null;
    if (!rs) { rs = rowsOf(turn); cache.set(turn, { s: sg, rows: rs }); }
    if (!rs.length) continue;
    const own = +turn.dataset.seq || 0;
    // 「⤒ 上文续」宿主的 data-seq 是那一页的首条消息（多半是工具回传），不是本轮 USER 的 seq，
    // 直接拿它当键就消费不掉索引里那一行 → 同一轮既出影子条目又出 DOM 条目（看着像重复轮次）。
    // 所以这类宿主按"索引中不超过自己的最大轮首"回推到真正的轮；正常宿主精确自用。
    const key = !own ? Infinity : (turn.classList.contains('cont') ? (floorTurn(own) || own) : own);
    const prev = key !== Infinity && byKey.get(key);
    if (prev) {
      // 同一轮被页边界劈成两个宿主（续块 + 完整轮）：并到同一个 holder，别各出一套条目
      prev.rows = prev.rows.concat(rs);
      if (rs.some((x) => x.kind === 'u')) prev.hasU = true;
      continue;
    }
    const h = { rows: rs, hasU: rs.some((x) => x.kind === 'u') };
    if (key !== Infinity) byKey.set(key, h);   // 与 holders 指向同一个对象，后面的补齐才会生效
    holders.push({ key, h });
  }
  for (const t of idx.turns) {
    const at = byKey.get(t.seq);
    if (at) {
      // 该轮已渲染但缺「你」行：把索引里的提问补到这一组最前面（影子行，点击可回源定位）
      if (!at.hasU && t.q) {
        const g = ghostRows(t).filter((x) => x.kind === 'u');
        if (g.length) at.rows = g.concat(at.rows);
      }
      continue;
    }
    const rows = ghostRows(t);
    if (rows.length) holders.push({ key: t.seq, h: { rows } });
  }
  // 比较器绝不能写成 a.key - b.key：活尾轮的键是 Infinity，Infinity-Infinity=NaN
  // 会让 sort 结果不可预期（条目顺序与文档顺序错位）。
  holders.sort((a, b) => (a.key === b.key ? 0 : a.key > b.key ? 1 : -1));   // 稳定：同键保持文档顺序
  const rows = [];
  for (const e of holders) rows.push(...collapse(e.h.rows));
  return rows;
}

/**
 * 一轮收敛成两条：提问取组内第一个 u，答案取组内最后一个 a。
 *
 * <p>必须做这一步：§4.2 的翻页会把同一轮劈成两个宿主（真实会话实测 seq=49 那轮，
 * DOM 里是 data-seq=49 的前半 + data-seq=61 的尾巴，靠 floorTurn 归到同一组）。
 * 直接把两组 rows 串起来，一轮就冒出三条 AI —— 条目数还会随翻页次数继续涨（实测 8→11）。
 * 取"最后一个 a"而非"第一个"：尾巴那半截才是该轮的最终答案。
 */
function collapse(rs) {
  if (rs.length <= 2) return rs;
  const u = rs.find((x) => x.kind === 'u');
  let a = null;
  for (const x of rs) if (x.kind === 'a') a = x;   // 反复覆盖，留最后一条
  const out = [];
  if (u) out.push(u);
  if (a) out.push(a);
  return out.length ? out : rs;
}

function build() {
  queued = 0;
  if (!listEl) return;
  const rows = mergeRows();
  lastAt = performance.now();
  let html = '';
  rows.forEach((r, i) => {
    const cls = 'rail-i ' + r.kind + (r.ghost ? ' ghost' : '');
    // 影子行给一句 title：它长得比正文淡，用户第一眼会以为"这条点不动/是坏数据"
    const tip = r.ghost ? ' title="这一轮还没加载进页面，点击自动向上翻页并定位过去"' : '';
    const attrs = r.ghost ? `data-i="${i}" data-s="${r.seq}"`
      : `data-i="${i}" data-r="${rid(r.node)}"`;
    html += `<button type="button" class="${cls}" ${attrs}${tip}>`
      + `<i>${r.kind === 'u' ? '你' : 'AI'}</i><span>${esc(r.text)}</span></button>`;
  });
  listEl.innerHTML = html || '<div class="rail-empty">还没有可跳转的问答</div>';
  listEl._rows = rows;
  markActive();
  syncFoldAll();
  paintFoot();
}

/**
 * 状态行：让"速览为什么只有这几条"不再有猜疑。四种态 ——
 * 还在拉 / 已列全（共 N 轮）/ 撞上自动续拉上限（给手动按钮）/ 后端不认这个接口（降级提示）。
 *
 * <p>撞上上限时必须真给一个按钮：文案写"可继续加载"却没有任何入口，等于骗用户。
 * 按钮每次重建都重绑 onclick（与 pager 的「加载更早」同一写法，重复赋同语义无副作用）。
 */
function paintFoot() {
  if (!footEl) return;
  if (idx.loading) { footEl.innerHTML = ''; footEl.textContent = '正在加载轮次索引…'; footEl.classList.remove('hidden'); return; }
  if (!state.session) { footEl.classList.add('hidden'); return; }
  const loaded = idx.turns.length;
  if (!loaded && !idx.error) { footEl.classList.add('hidden'); return; }
  footEl.innerHTML = '';
  const span = document.createElement('span');
  span.textContent = idx.error ? '速览索引不可用：' + idx.error
    : idx.hasMore ? '已索引 ' + loaded + ' 轮（未列全）'
    : '共 ' + loaded + ' 轮';
  footEl.appendChild(span);
  footEl.classList.remove('hidden');
  if (!idx.hasMore || idx.error) return;
  const b = document.createElement('button');
  b.type = 'button';
  b.className = 'rail-more';
  b.textContent = '加载更早';
  b.onclick = (e) => { e.stopPropagation(); fillIndex(); };
  footEl.appendChild(b);
}

/**
 * 「全部收起/展开」的文案跟着 DOM 现状走，而不是靠一个自记的开关位：
 * 历史回放建出来就是全收起的，若还写着「全部收起」，第一次点击就变成空操作
 * （用户以为没反应）。判据 = 屏幕上是否存在未收起的过程块。
 */
function syncFoldAll() {
  const all = railEl && railEl.querySelector('[data-foldall]');
  if (!all) return;
  const openProc = streamEl.querySelectorAll('.foldable.think:not(.folded), .tool.open').length;
  const folded = openProc === 0;
  if (railEl.classList.contains('all-folded') !== folded) railEl.classList.toggle('all-folded', folded);
  all.textContent = folded ? '全部展开' : '全部收起';
}

/**
 * 按轮首 seq 找已渲染的轮节点。
 * @param exact  定位/翻页判定用 true：只认 {@code data-seq} 精确命中。
 *   页首那个「⤒ 上文续」宿主是回推得到同一轮的（见 floorTurn），但它只装着该轮的尾巴
 *   —— 提问消息根本不在里面。若把它当"这一轮已经渲染了"，点影子的提问行就会原地返回，
 *   既不翻页也定位不到那句提问（实测 trim 档 seq=81）。
 *   只有"合并去重"才该用回推（同一轮不该出两套条目）。
 */
function turnBySeq(s, exact) {
  if (!s) return null;
  const hit = streamEl.querySelector(`.wrap.turn[data-seq="${+s}"]`);
  if (hit) return hit;
  if (exact) return null;
  for (const t of streamEl.querySelectorAll('.wrap.turn.cont')) {
    const own = +t.dataset.seq || 0;
    if (own && floorTurn(own) === +s) return t;
  }
  return null;
}

/**
 * 把还没渲染的一轮接进文档：优先就地还原被 §4.5 折叠成胶囊的那一轮（零请求），
 * 否则顺着 pager 游标往上翻页。刻意走 loadPage('older') 而不是"按 seq 直接取那一页"：
 * 后者会在已渲染区间前面留下空洞（6..23 没渲染却插了 1..5），页面看起来就是历史跳着缺。
 */
async function reveal(s) {
  if (turnBySeq(s, true)) return true;
  for (const rec of collapsed) {
    if (!rec || !rec.node || rec.node.dataset.seq !== String(+s) || rec.node.isConnected) continue;
    if (rec.ph && rec.ph.isConnected) { rec.ph.click(); return !!turnBySeq(s, true); }   // 复用 cull 的还原路径
  }
  const p = state.pager;
  // §4.2 的 MAX_PAGES 熔断是给 IntersectionObserver 自旋用的（IO 会不停命中，表现为页面卡死）。
  // 这里是用户明确点了一条远处的轮次：本函数自己的 JUMP_PAGES 循环就是硬上界，且游标一停
  // 不动 loadPage 就会把 hasMore 置 false 让循环收口，所以不必再被那个熔断挡住 ——
  // 否则速览会出现"点一条历史里靠前的提问，永远到不了"，正是要修的那类问题。
  if (p.capped && p.hasMore) { p.capped = false; p.pages = 0; }
  const from = p.pages;
  for (let i = 0; i < JUMP_PAGES && p.hasMore; i++) {
    if (p.loading) break;
    await loadPage('older');
    if (turnBySeq(s, true)) return { ok: true };
  }
  // 失败要把"翻了几页"和"是不是已经翻到库底"带出去给调用方说明：
  // 原先就地写死 JUMP_PAGES 的文案，实测只翻了 5 页就到底了还说"翻了 24 页"（用户据此
  // 去点「加载更早」，而按钮本就不该出现 —— 报数不实会让人按错的线索排障）。
  return { ok: false, pages: p.pages - from, floor: !p.hasMore || p.oldest <= 1 };
}

/** 滚到目标节点并短暂描边（原 jump 的主体，抽出以便"翻完页再定位"复用）。 */
function focusNode(node, keepBottom) {
  const box = streamEl.getBoundingClientRect();
  const nb = node.getBoundingClientRect();
  const max = Math.max(0, streamEl.scrollHeight - box.height);
  const want = streamEl.scrollTop + (nb.top - box.top) - Math.round(box.height * LEAD_VIEW);
  const top = Math.max(0, Math.min(want, max));
  // 跳看历史 = 用户接管滚动，否则正在贴底的 pump 会把画面立刻拽回最新回复；
  // 只有"跳到最后且已到底"才保持贴底，让新内容继续跟着走。
  state.pinned = !!keepBottom && top >= max - 2;
  /* 跳看之前必须终止贴底沉降：js/scroll.js 的沉降期内 scroll 一律不改 pinned
   * （那是为了不被滚动锚定/高度铺开的夹回误判成"用户上翻"），若这里不显式交还，
   * 刚定位好的那一轮会被下一步的 goBottom 拽回底部，且最长拖满整个沉降窗口。 */
  stopSettle();
  streamEl.scrollTop = top;
  state.lastSetTop = top;        // 复用回声机制，别被 scroll 监听判成用户上翻
  syncJumpBtn();
  node.classList.add('rail-hit');
  setTimeout(() => node.classList.remove('rail-hit'), 1400);
  // 目标若在收起的过程块里（某段推理 / 某张工具卡），顺带展开，免得"定位到了却看不见"
  const fold = node.closest ? node.closest('.foldable') : null;
  if (fold) setFold(fold, false);
  const card = node.closest ? node.closest('.tool') : null;
  if (card) card.classList.add('open');
  setActive(node);
}

/** 条目点击：已渲染的直接定位；影子条目先按需翻页把它接进来。 */
async function jump(i) {
  const rows = listEl && listEl._rows;
  const r = rows && rows[i];
  // 节点已被尾轮刷新/整屏重建换掉：按现状重画一次，别把点击吞掉
  if (!r) return queueRail();
  if (r.node && r.node.isConnected) {
    focusNode(r.node, i >= rows.length - 2);
    return;
  }
  const s = +r.seq || 0;
  if (!s) return queueRail();
  const btn = listEl.querySelector(`[data-s="${s}"]`);
  if (btn) btn.classList.add('busy');
  const rv = await reveal(s);
  if (btn) btn.classList.remove('busy');
  if (!rv.ok) {
    // 还没够到那一轮。把熔断位与页计数复位，让顶部「加载更早」按钮
    // 重新出现且可点 —— 提示文案指着它，就不能是个被隐藏的死按钮。
    if (state.pager.capped || state.pager.hasMore) { state.pager.capped = false; state.pager.pages = 0; paintPager(); }
    // 三种成因分开说，别都推给「加载更早」：
    //  · 已翻到库底（floor）却找不到该轮 → 该行来自索引，而 DOM 结构性地没有这个宿主
    //    （典型就是引擎注入伪轮，见 ServeCommand.railTurns 注释）。此时按钮已经不会出现，
    //    叫用户去点它等于指一条死路，只如实说"这一轮不在页面轮次里"。
    //  · 真没翻够（超长会话撞上 JUMP_PAGES）→ 才让用户继续点按钮。
    //  · 非影子条目（节点游离）→ 该轮已被重建。
    const how = !r.ghost ? '该轮已被重建，请重新展开速览'
      : rv.floor ? `这一轮不在页面的轮次结构里（已翻到最早，翻了 ${rv.pages} 页仍无对应轮）—— 多半是引擎注入，不该由速览列出`
      : `这一轮离当前画面太远，已翻了 ${rv.pages} 页仍未到 —— 再点顶部「加载更早」继续向上补齐`;
    addNote(how, true);
    return queueRail();
  }
  // 接进文档后按 DOM 现算摘要（而不是用索引摘要）：滚过去看到的就该是屏幕上那句话
  const turn = turnBySeq(s, true);
  const fresh = rowsOf(turn).filter((x) => x.node && x.node.isConnected);
  const pick = fresh.find((x) => x.kind === r.kind) || fresh[0];
  build();                       // 翻页改了 DOM：条目立刻重排，别再留影子行
  if (pick) focusNode(pick.node, false);
}

function setActive(node) {
  const id = node ? rid(node) : '';
  for (const b of listEl.children) b.classList.toggle('on', !!id && b.dataset.r === id);
}

/** 高亮跟随视口：把"当前正在看的那一轮"对应条目点亮。 */
function markActive() {
  if (!listEl || !listEl._rows || !listEl._rows.length) return;
  const box = streamEl.getBoundingClientRect();
  const line = box.top + box.height * LEAD_VIEW;
  let pick = null, first = null;
  for (const r of listEl._rows) {      // rows 即文档顺序，第一个越过基准线的就是当前
    if (!r.node || !r.node.isConnected) continue;   // 影子条目不在文档里，不参与跟高亮
    if (!first) first = r;
    if (r.node.getBoundingClientRect().top <= line + 8) pick = r.node; else break;
  }
  // 一个都没越过基准线（滚到最顶）时退回"最早的已渲染条目"，而不是清空高亮；
  // 注意绝不能退回 _rows[0]：那一行很可能是影子条目，setActive 拿到 undefined 就把高亮全抹了。
  setActive(pick || (first && first.node));
}

function queueRail() {
  if (!listEl) return;
  if (queued) return;
  const wait = performance.now() - lastAt;
  // 面板没展开时不抢这一帧：延后到下个周期合并掉（上滑连翻几页尤其明显）
  if (wait < THROTTLE && !(railEl && railEl.classList.contains('open'))) {
    queued = setTimeout(() => { queued = 0; build(); }, THROTTLE - wait);
    return;
  }
  queued = requestAnimationFrame(build);
}

/** 整屏重建（切会话 / 首屏 / 撤销）后调：立刻按现状重画一次。 */
function resetRail() {
  if (queued) { clearTimeout(queued); cancelAnimationFrame(queued); queued = 0; }
  lastAt = 0;
  build();   // 文案/开关态由 syncFoldAll() 按新 DOM 现状重算，不靠上一个会话留下的标记
}

/**
 * 会话切换/首屏入口：作废旧索引 → 拉最新一页 → 串行续拉到底。
 * 与 loadHistory 并发跑（不 await），所以速览不会等历史渲染完才出条目；
 * 反过来索引先回来也没关系，build() 每次都是按当下两边现状重算。
 */
async function loadRailIndex() {
  resetIndex();
  if (!state.session) { resetRail(); return; }
  await fetchIndex(false);
  if (idx.hasMore) fillIndex();
}

/**
 * 浮层从右缘内缩多少像素：让开 #stream 的主滚动条。
 *
 * 病症（"拖右边的滚动条总是先弹出侧边栏"）的机制就是浮层原先铺到 right:0 ——
 * 那条带子和 9px 的滚动条完全重合，鼠标去抓滚动条必然先命中浮层。这里按
 * `offsetWidth - clientWidth` **实测**滚动条宽度，而不是写死 9：
 *  · Chrome 走 css/composer.css 的 `::-webkit-scrollbar { width: 9px }` → 9；
 *  · Firefox 不认那条伪元素规则、用平台默认滚动条（约 11~12px）→ 写死 9 就又压上了；
 *  · macOS 开"滚动条自动隐藏"时是 overlay 滚动条 → 差值 0，退回兜底值，浮层略靠内，
 *    仍然不会挡住任何东西（overlay 滚动条浮在最上层，本就不吃命中测试）。
 * +4px 是手指/鼠标的容差余量。窗口尺寸变化不改这个数，但换显示器/改系统设置会，
 * 所以 resize 时重测一次（走 rAF 合并，不跟布局抢帧）。
 */
function syncRailInset() {
  if (!railEl) return;
  const bar = streamEl.offsetWidth - streamEl.clientWidth;
  const px = (Number.isFinite(bar) && bar > 0 ? bar : 14) + 4;
  const want = px + 'px';
  // 属性存在性判断：tools/h5-check.js 的 DOM 桩里 style 只是裸 {}，
  // 没有 CSSStyleDeclaration 的方法，脚本自检里直接调会抛 TypeError。
  const st = railEl.style;
  if (!st || typeof st.setProperty !== 'function') return;
  if (st.getPropertyValue('--rail-inset') !== want) st.setProperty('--rail-inset', want);
}

/** 面板开合（触屏没有 hover，靠把手点击切换）。 */
function toggleRail(on) {
  if (!railEl) return;
  const open = on == null ? !railEl.classList.contains('open') : !!on;
  railEl.classList.toggle('open', open);
  if (open) {
    if (queued) { clearTimeout(queued); cancelAnimationFrame(queued); queued = 0; }
    build();
    // 展开即视为"我要看全部"：欠着的索引继续拉完；跑过新轮次则整组重取
    // （首屏不抢这两次请求，见 §成本口径 —— 面板没开就没有人看它）
    if (stale) loadRailIndex();
    else if (idx.hasMore && !idx.loading) fillIndex();
  }
}

function initRail() {
  if (railEl) return railEl;
  railEl = document.getElementById('rail');
  if (!railEl) {
    railEl = document.createElement('div');
    railEl.id = 'rail';
    (document.getElementById('main') || document.body).appendChild(railEl);
  }
  if (!railEl.querySelector('.rail-list')) {
    // 兜底：脱离 index.html 单独跑时也要有面板（正常路径由 index.html 首屏就带着，
    // 免得"面板先没有、boot 后闪出来"）
    railEl.innerHTML = '<button class="rail-tab" type="button"'
      + ' title="对话速览：点击展开/收起，点一条直接跳到该处">☰</button>'
      + '<div class="rail-panel"><div class="rail-hd">速览'
      + '<span class="rail-sub">全部轮次 · 你 / AI 各一句 · 点击定位</span>'
      + '<button class="rail-all" type="button" data-foldall="1">全部收起</button></div>'
      + '<div class="rail-list"></div><div class="rail-ft hidden"></div></div>';
  }
  listEl = railEl.querySelector('.rail-list');
  footEl = railEl.querySelector('.rail-ft');
  const tab = railEl.querySelector('.rail-tab');
  if (tab) tab.onclick = (e) => { e.stopPropagation(); toggleRail(); };
  // 一键收/展：只动过程内容（推理块 + 工具卡），问答正文永不参与（见 fold.foldAllProcess）
  const all = railEl.querySelector('[data-foldall]');
  if (all) {
    all.onclick = (e) => {
      e.stopPropagation();
      const folded = !railEl.classList.contains('all-folded');   // 现状全收起 → 这次是展开
      foldAllProcess(folded);
      syncFoldAll();
      if (folded && state.pinned) goBottom();   // 收起会让画面大幅缩短，跟一次底部
    };
  }
  // 开合的事件源只能是"参与命中测试"的节点：#rail 自身 pointer-events:none，
  // 不会成为 event target，浏览器也不保证给它派发 mouseenter（Chrome 实测不派）——
  // 所以绑定点必须是 .rail-tab / .rail-panel / .rail-ft 这些 auto 的节点本身，
  // 而不是它们的父容器。CSS 侧同理不用 #rail:hover。
  //
  // **展开只能由点击把手触发**（原先挂在右缘热区上的 mouseenter 已随 .rail-hot 一起删）：
  // 把手 hover 刻意也不开面板 —— 鼠标要从把手划进面板时经过它，若 hover 即弹，
  // "点一下收起"就永远做不成（收起的瞬间手还搭在把手上，立刻又被弹开）。
  // 把手只参与"别在半路收起"：mouseenter 撤掉收起定时器，mouseleave 重新计时 ——
  // 少了后者，鼠标路径「面板 → 把手 → 正文」就永远不会触发 hide，面板收不起来。
  const hold = () => clearTimeout(hideAt);                 // 鼠标回到浮层上：取消收起
  const hide = () => {
    // 延时收：鼠标斜着划过面板与把手之间的缝隙、或面板内滚动瞬间让位，都不该立刻收走
    clearTimeout(hideAt);
    hideAt = setTimeout(() => railEl.classList.remove('open'), HIDE_MS);
  };
  if (tab) {
    tab.addEventListener('mouseenter', hold);
    tab.addEventListener('mouseleave', hide);
  }
  for (const sel of ['.rail-panel', '.rail-ft']) {
    const n = railEl.querySelector(sel);
    if (!n) continue;
    n.addEventListener('mouseenter', hold);
    n.addEventListener('mouseleave', hide);
  }
  railEl.addEventListener('click', (e) => {
    const b = e.target.closest ? e.target.closest('.rail-i') : null;
    if (b) jump(+b.dataset.i);
  });
  streamEl.addEventListener('scroll', () => {
    if (tickQueued) return;
    tickQueued = requestAnimationFrame(() => { tickQueued = 0; markActive(); });
  }, { passive: true });
  syncRailInset();
  if (typeof window !== 'undefined' && window.addEventListener) {
    let rz = 0;
    window.addEventListener('resize', () => {
      if (rz) return;
      rz = requestAnimationFrame(() => { rz = 0; syncRailInset(); });
    }, { passive: true });
  }
  queueRail();
  return railEl;
}

export { HIDE_MS, JUMP_PAGES, RAIL_PAGE, LEAD, LEAD_VIEW, ONE, THROTTLE, build, cache, fetchIndex,
  fillIndex, floorTurn, focusNode, ghostRows, idx, initRail, jump, loadRailIndex, markActive,
  markRailStale, mergeRows, oneLine, paintFoot, queueRail, resetIndex, resetRail, reveal, rid,
  rowsOf, setActive, sig, slice, syncFoldAll, syncRailInset, toggleRail, turnBySeq };
