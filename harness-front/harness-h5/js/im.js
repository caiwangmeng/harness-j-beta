/* harness-h5 · IM 会话管理台（飞书侧边栏网页应用）
 *
 * 需求出处：飞书的机器人自定义菜单只能"新建"，看不到也切不回去；卡片列表能切，
 * 但没有搜索/重命名/删除，也看不出"谁在用哪条会话"。所以真正的会话列表由这个页面
 * 承载 —— 通过 AppLink 的 mode=sidebar 在飞书侧边栏打开，与聊天窗口并排。
 *
 * 改这里前先读三条约束：
 *  · 零构建零框架：serve 的 handleStatic 按路径直发 .js/.css，所以用原生 ES Module；
 *  · 不复用 js/main.js：那是聊天控制台（SSE + 流式渲染），在窄侧边栏里跑不起来，
 *    而且它 boot 时会 selectSession 抢当前会话，两边互相打断。本页只管"管理"不管"对话"；
 *  · 起 run 一律不在本页：唯一入口是 /api/run 的 busy 表。要看对话就跳 index.html?session=。
 *
 * 数据只有一个来源：GET /api/im（meta + chats + sessions）。它把 IM 私有状态
 * （chat→session 绑定、用户命名、会话使用史）与引擎会话列表在后端拼成一份，
 * 免得前端各拉一个接口再合并 —— 两边谁为准说不清，正是本工程反复返工的那类漂移。 */
'use strict';

const $ = (sel, root) => (root || document).querySelector(sel);
const box = (id) => $('#' + id);
const api = {
  get: (p) => fetch(p, { headers: { accept: 'application/json' } }).then((r) => r.json()),
  post: (p, body) => fetch(p, {
    method: 'POST', headers: { 'content-type': 'application/json' }, body: JSON.stringify(body || {}),
  }).then((r) => r.json()),
};

let DATA = { ok: false, mounted: false, meta: {}, chats: [], sessions: [] };
let CUR = '';        // 当前聚焦的 chat（?chat=oc_x 深链带来，或左栏点选）
let POLL = 0;

/* ---------------- 小工具 ---------------- */
function el(tag, cls, html) {
  const n = document.createElement(tag);
  if (cls) n.className = cls;
  if (html !== undefined) n.innerHTML = html;
  return n;
}
/** 会话标题是模型/用户写的任意文本，一律过这道闸门再进 innerHTML。 */
function esc(s) {
  return String(s == null ? '' : s).replace(/[&<>"]/g, (c) => (
    { '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' }[c]
  ));
}
function say(msg, kind) {
  const t = box('toast');
  if (!t) return;
  t.textContent = msg;
  t.className = 'toast ' + (kind || 'info');
  clearTimeout(say._t);
  say._t = setTimeout(() => { t.className = 'toast hidden'; }, 4200);
}
/** 版本比较：'7.9' 的字典序大于 '7.22'，所以必须逐段比数字。 */
function olderThan(v, want) {
  const a = String(v || '').split('.').map(Number);
  const b = String(want).split('.').map(Number);
  for (let i = 0; i < Math.max(a.length, b.length); i++) {
    const x = a[i] || 0, y = b[i] || 0;
    if (x !== y) return x < y;
  }
  return false;
}
/** 飞书 client_version：悬浮菜单要 7.22+。UA 形如 “… Lark/7.26.9 …”，不写死是国内版还是海外版。 */
function feishuVersion() {
  const m = /(?:Lark|Feishu)\/([0-9][0-9.]*)/i.exec(navigator.userAgent || '');
  return m ? m[1] : '';
}
function param(key) {
  const m = new RegExp('[?&]' + key + '=([^&#]*)').exec(location.search || '');
  if (!m) return '';
  try { return decodeURIComponent(m[1]); } catch (e) { return m[1]; }
}
const chatOf = (c) => (DATA.chats || []).find((x) => x.chat === c) || null;

/* ---------------- 渲染 ---------------- */
function renderMeta() {
  const m = DATA.meta || {};
  const connected = m.connected === 'true';
  // SDK 说"还连着"、但底层心跳循环停了 = 假活：TCP 挂着，平台侧早已摘掉这条 device_id，
  // 事件不会再送进来。本次故障就是被这个形态困住——日志一行错误都没有，管理台还显示"已连接"。
  // heartbeat 读不到（旧版通道/SDK 字段变动）时按 unknown 处理，不能当成故障吓人。
  const hb = m.heartbeat || '';
  const zombie = connected && hb === 'false';
  const badge = box('status');
  badge.textContent = !DATA.mounted ? 'IM 未接入'
    : zombie ? '连接假活·事件不会到达'
    : connected ? '飞书已连接' : '通道已挂载·未连接';
  badge.className = 'badge ' + (!DATA.mounted ? 'off'
    : zombie ? 'off' : connected ? 'on' : 'warn');
  const cv = feishuVersion();
  const vb = box('ver');
  vb.textContent = cv ? '飞书 ' + cv : '浏览器窗口';
  vb.className = 'badge ' + (cv && olderThan(cv, '7.22') ? 'warn' : 'mute');
  vb.title = cv
    ? '自定义菜单（悬浮样式）需要飞书 7.22 及以上'
    : '这里不是飞书客户端：链接会开成普通浏览器窗口，功能不受影响';
  const set = (id, v) => { const n = box(id); if (n) n.textContent = v || '—'; };
  set('menuNew', m.menuNew);
  set('menuList', m.menuList);
  set('menuConsole', m.menuConsole);
  set('appMode', m.appMode);
  set('base', m.base);
  set('bot', m.bot);

  // ---- 长连接活性（判据与后端 ImLiveness 一致，前端只做翻译） ----
  set('lastInbound', m.lastInboundAgo || (m.lastInboundMs && m.lastInboundMs !== '0' ? '刚刚' : '本次启动以来无入站'));
  set('inboundCount', m.inboundCount ? (m.inboundCount + ' 条' + (m.lastInboundKind ? '（最近 ' + m.lastInboundKind + '）' : '')) : '');
  set('heartbeat', hb === 'true' ? '在跑' : hb === 'false' ? '已停' : hb === 'unknown' ? '读不到' : '');
  set('reconnectCount', m.reconnectCount);
  const w = box('watch');
  if (w) {
    // 三种要出字的形态：假活（最要紧）、已断开、久无入站。其余留白，别制造噪音。
    let msg = '', bad = false;
    if (zombie) {
      msg = '长连接假活：SDK 仍报已连接，但心跳循环已停 —— 事件不会再送进来，'
        + '点了菜单/发了消息都会毫无反应，且日志里不会有错误。重启 serve 可恢复'
        + '（后端刻意不自动重连，避免打断正在跑的任务）。';
      bad = true;
    } else if (DATA.mounted && !connected) {
      msg = '长连接已断开（isConnected=false）：重启 serve 可恢复。';
      bad = true;
    } else if (DATA.mounted && connected && m.lastInboundAgo
      && /^(1[5-9]|[2-9]?\d) (小时|天)/.test(m.lastInboundAgo)) {
      msg = '已 ' + m.lastInboundAgo + ' 没有任何入站事件。心跳仍在跑，通常只是没人用；'
        + '若你确实在飞书里点过菜单/发过消息，那就是事件没送达。';
    }
    w.textContent = msg;
    w.className = 'watch' + (msg ? (bad ? ' bad' : ' warn') : ' hidden');
  }
  box('hint').className = 'hint' + (DATA.mounted && connected ? ' hidden' : '');
  box('hint').textContent = DATA.mounted
    ? '通道已挂载但长连接没通：看 ~/.harness-j/harness.log 里的「飞书」行（多半是代理或凭据）。'
    : 'IM 未接入：本页面仍可搜索/重命名会话（这些是引擎能力），但「切到飞书」「推卡片」需要先在 '
      + 'self/feishu/feishu_config.json 里配好 app_id/app_secret 并重启 serve。';
}

function renderChats() {
  const list = box('chats');
  list.innerHTML = '';
  const chats = DATA.chats || [];
  for (const c of chats) {
    const row = el('button', 'chat' + (c.chat === CUR ? ' on' : ''));
    row.type = 'button';
    row.innerHTML = '<span class="cdot ' + (c.running ? 'run' : c.waiting ? 'wait' : 'idle') + '"></span>'
      + '<span class="cmain"><b>' + esc(c.label || '(未命名)') + '</b>'
      + '<i>' + esc(c.brief) + (c.opens && c.opens.length ? ' · ' + esc(c.opens.join(' ')) : '') + '</i></span>';
    row.title = 'chat=' + c.chat + '\n会话=' + (c.session || '未绑定')
      + '\n用过：' + ((c.history || []).length) + ' 条'
      + '\n最近活跃：' + (c.lastActive || '—');
    row.onclick = () => { CUR = c.chat; renderChats(); renderSessions(); };
    list.appendChild(row);
  }
  if (!chats.length) {
    list.appendChild(el('div', 'empty', '还没学到任何 chat。先在<b>单聊</b>里给机器人发一句话'
      + '（<code>/sessions</code> 就行），或在下面手工绑定。'));
  }
  // 手工绑定：首次配置的破局口。菜单点了没反应多半是还没有 open→chat 映射，
  // 而这个映射又只能靠"发过消息"学到 —— 死循环，必须给一条手工出路。
  const form = el('div', 'bindform');
  form.innerHTML = '<div class="bttl">手工绑定（排障用）</div>'
    + '<input id="bOpen" placeholder="ou_… 你的 open_id" autocomplete="off" spellcheck="false">'
    + '<input id="bChat" placeholder="oc_… 单聊 chat_id" autocomplete="off" spellcheck="false">'
    + '<button id="bGo" type="button">绑定</button>';
  list.appendChild(form);
  box('bGo').onclick = doBind;
}

function renderSessions() {
  const kw = (box('q').value || '').trim().toLowerCase();
  const wrap = box('sessions');
  wrap.innerHTML = '';
  const cur = chatOf(CUR);
  if (cur) wrap.appendChild(el('div', 'curchat',
    '聊天 <b>' + esc(cur.brief) + '</b> 当前会话 <b>' + esc(cur.session || '未绑定') + '</b>'
    + (cur.running ? ' · 运行中' : '') + (cur.waiting ? ' · 等你 ' + cur.waiting : '')));
  else if (CUR) wrap.appendChild(el('div', 'curchat warn', '聊天 <b>' + esc(CUR) + '</b> 还没学到绑定'
    + '（在单聊里发一句话即可）'));

  // 使用史横条：卡片列表给不了"切回去"，这里补上（含已删除的，标出来而不是偷偷滤掉）
  if (cur && cur.history && cur.history.length > 1) {
    const bar = el('div', 'hist');
    bar.appendChild(el('span', 'hlb', '本聊天用过'));
    for (const h of cur.history) {
      const b = el('button', 'chip' + (h.id === cur.session ? ' on' : '') + (h.gone ? ' gone' : ''),
        esc(h.gone ? h.id + '（已删）' : (h.label || h.id)));
      b.type = 'button';
      b.title = h.id + ' · ' + h.turns + ' 轮';
      b.onclick = () => doSwitch(h.id);
      bar.appendChild(b);
    }
    wrap.appendChild(bar);
  }

  const all = DATA.sessions || [];
  const rows = all.filter((s) => !kw
    || (s.label || '').toLowerCase().includes(kw)
    || (s.title || '').toLowerCase().includes(kw)
    || s.id.toLowerCase().includes(kw)
    || String(s.workdir || '').toLowerCase().includes(kw));
  if (!rows.length) {
    wrap.appendChild(el('div', 'empty', all.length ? '没有匹配「' + esc(kw) + '」的会话。' : '还没有会话。'));
    return;
  }
  wrap.appendChild(el('div', 'cnt', rows.length + ' / ' + all.length + ' 条会话'));
  for (const s of rows) wrap.appendChild(sessionRow(s, cur));
}

function sessionRow(s, cur) {
  const isCur = !!cur && cur.session === s.id;
  const mine = s.chat && s.chat === CUR;              // 就是本聊天在用
  const taken = s.chat && !mine ? s.chatBrief : '';    // 被别的聊天占着（切不过去，如实标出来）
  const row = el('div', 'sess' + (isCur ? ' current' : '') + (s.busy ? ' busy' : '') + (s.isIm ? ' fs' : ''));
  row.innerHTML = '<div class="srow"><span class="snm">' + esc(s.label || '(未命名)') + '</span>'
    + '<span class="sflags">'
    + (s.isIm ? '<em class="f fs">IM</em>' : '')
    + (s.busy ? '<em class="f run">运行中</em>' : '')
    + (s.waiting ? '<em class="f wait">等你 ' + s.waiting + '</em>' : '')
    + (taken ? '<em class="f taken" title="正被另一条聊天使用，从这里切不过去">占用 ' + esc(taken) + '</em>' : '')
    + '</span></div>'
    + '<div class="smeta">' + esc(s.id) + ' · ' + s.turns + ' 轮 · $' + esc(s.cost)
    + ' · ' + esc(String(s.updated || '').replace('T', ' ').slice(5, 16))
    + (s.chat ? ' · ' + esc(s.chatBrief) : '')
    + (s.workdir ? '<br>' + esc(s.workdir) : '') + '</div>';
  const ops = el('div', 'ops');
  // 没聚焦 chat 时"切换"无处可切（切换是改 chat→session 绑定），禁用并说明，
  // 而不是点了才报错——让用户以为页面坏了。
  ops.appendChild(btn('切换', 'primary', () => doSwitch(s.id), !CUR || !!taken));
  ops.appendChild(btn('重命名', 'plain', () => doRename(s)));
  ops.appendChild(btn('打开对话', 'plain', () => {
    location.href = '/index.html?session=' + encodeURIComponent(s.id);
  }));
  row.appendChild(ops);
  return row;
}

function btn(text, kind, fn, disabled) {
  const b = el('button', 'op ' + kind, esc(text));
  b.type = 'button';
  if (disabled) { b.disabled = true; b.title = '先在左栏选一条聊天，或该会话正被别的聊天使用'; }
  b.onclick = (e) => { e.stopPropagation(); fn(); };
  return b;
}

/* ---------------- 动作 ---------------- */
async function refresh() {
  let d;
  try {
    d = await api.get('/api/im');
  } catch (e) {
    say('取数失败：' + (e && e.message ? e.message : e), 'err');
    return;
  }
  if (!d || !d.ok) { say('后端未就绪：' + ((d && d.error) || '无响应'), 'err'); return; }
  DATA = d;
  if (!CUR && (d.chats || []).length) CUR = d.chats[0].chat;
  renderMeta();
  renderChats();
  // 搜索框的值刻意不重设：它由用户持有，轮询去动它会把人正在打的字吞掉。
  // 这里只重画结果区（renderSessions 自己读 #q 现值做过滤）。
  renderSessions();
  box('fresh').textContent = '刷新于 ' + new Date().toLocaleTimeString();
}

async function act(body, okMsg) {
  let r;
  try {
    r = await api.post('/api/im', body);
  } catch (e) {
    say('请求失败：' + (e && e.message ? e.message : e), 'err');
    return false;
  }
  if (r && r.ok) { if (okMsg) say(okMsg, 'ok'); return true; }
  say((r && r.error) || '操作失败', 'err');
  return false;
}

async function doSwitch(sid) {
  if (!CUR) { say('先在左栏选一条聊天（或给它手工绑定）', 'warn'); return; }
  if (await act({ action: 'switch', chat: CUR, session: sid }, '已切到 ' + sid)) await refresh();
}

async function doNew() {
  if (!CUR) { say('先在左栏选一条聊天（或给它手工绑定）', 'warn'); return; }
  if (await act({ action: 'new', chat: CUR }, '已新建并绑定')) await refresh();
}

async function doRename(s) {
  const name = window.prompt('会话名称（当前：' + (s.label || '') + '）', s.label || s.id);
  if (name == null || !name.trim()) return;
  if (await act({ action: 'rename', session: s.id, name: name.trim() }, '已改名')) await refresh();
}

async function doPush() {
  if (!CUR) { say('先在左栏选一条聊天', 'warn'); return; }
  await act({ action: 'push', chat: CUR }, '会话列表卡片已发到飞书');
}

async function doLink() {
  if (!CUR) { say('先在左栏选一条聊天', 'warn'); return; }
  await act({ action: 'nudge', chat: CUR, what: 'console' }, '管理台链接已发到飞书');
}

async function doBind() {
  const open = (box('bOpen').value || '').trim();
  const chat = (box('bChat').value || '').trim();
  if (!open || !chat) { say('两个 id 都要填', 'warn'); return; }
  if (await act({ action: 'bind', openId: open, chat: chat }, '已绑定')) {
    CUR = chat;
    await refresh();
  }
}

/* ---------------- boot ---------------- */
function init() {
  CUR = param('chat');
  box('q').addEventListener('input', () => renderSessions());
  box('refresh').onclick = refresh;
  box('newBtn').onclick = doNew;
  box('pushBtn').onclick = doPush;
  box('linkBtn').onclick = doLink;
  document.addEventListener('visibilitychange', () => { if (!document.hidden) refresh(); });
  // 8s，与主控制台的 /api/waiting 同拍。IM 侧的状态是"人在飞书里点了菜单"这种异步变化，
  // 不轮询就永远看不到——而侧边栏正开着聊天窗口，人多半不会主动点刷新。
  POLL = setInterval(refresh, 8000);
  refresh();
}

init();
