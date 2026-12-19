/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { esc } from './md.js';
import { autoScroll } from './scroll.js';
import { pollWaiting } from './session.js';
import { $, api, state } from './state.js';
import { addNote, msgNode } from './turn.js';

/* approval / question 卡片 */
/*
 * 审批必须「可查、可重放」：SSE 按 session 过滤且服务端每 5 分钟主动断流，
 * 页面切到别的会话就收不到本会话的 PermissionAsked。过去错过只能干等超时
 * （实测 120s 一到就 blocked，一次扔掉 33 轮 / 53 轮工作）。
 * 现在：卡片自带倒计时，并由 /api/pending 在 boot / SSE 重连 / 切回会话时重建。
 */
const approvals = new Map();   // requestId -> {node, deadlineAt, timer}
const drafts = new Map();      // sessionId -> 未发送的输入内容（各会话独立，互不覆盖）
function approvalCard(d) {
  const id = d.requestId;
  if (approvals.has(id)) return;   // 事件推送与 /api/pending 拉取会重复到达
  const m = msgNode('card live', '需要人工审批');
  m.innerHTML = `<div class="t">🔒 ${esc(d.tool)} <span class="cd"></span></div>
    <div class="res">${esc((d.resource || '').slice(0, 300))}</div>
    <div class="reason">${esc(d.reason || '')}</div>
    <div class="btns">
      <button class="btn p" data-a="once">允许一次</button>
      <button class="btn" data-a="always">始终允许</button>
      <button class="btn d" data-a="reject">拒绝</button>
    </div>`;
  const rec = { node: m, deadlineAt: d.deadlineAt || 0, timer: 0 };
  approvals.set(id, rec);
  m.querySelectorAll('.btn').forEach(btn => {
    btn.onclick = () => {
      // 带 session：服务端据此校验归属，杜绝跨会话越权批准。
      api('/api/approve', { id: id, decision: btn.dataset.a, tool: d.tool, session: state.session })
        .then(r => {
          if (r && r.resolved === false) { addNote('审批未生效：' + (r.error || '未知'), true); return; }
          settleApproval(id, btn.dataset.a === 'reject' ? '已拒绝' : '已批准 ✓');
        });
    };
  });
  tickApproval(id);
  rec.timer = setInterval(() => tickApproval(id), 1000);
  state.pendingApproval = id;
  notify('会话 ' + shortSid(state.session) + ' 等你审批：' + d.tool, (d.resource || '').slice(0, 120));
  autoScroll();
}
function tickApproval(id) {
  const rec = approvals.get(id);
  if (!rec) return;
  const cd = rec.node.querySelector('.cd');
  if (!cd) return;
  if (!rec.deadlineAt) { cd.textContent = ''; return; }
  const left = rec.deadlineAt - Date.now();
  if (left <= 0) {
    settleApproval(id, '⏱ 已过期（超时视为拒绝）');
    notify('审批已过期，该命令被拒绝', '回到该会话让 Agent 重新发起');
    return;
  }
  const s = Math.ceil(left / 1000);
  cd.textContent = '· 剩 ' + (s >= 60 ? Math.floor(s / 60) + '分' + (s % 60) + '秒' : s + '秒');
  cd.classList.toggle('urgent', s <= 60);
}
function settleApproval(id, label) {
  const rec = approvals.get(id);
  if (!rec) return;
  clearInterval(rec.timer);
  approvals.delete(id);
  const b = rec.node.querySelector('.btns');
  if (b) b.innerHTML = `<span class="done">${esc(label)}</span>`;
  if (state.pendingApproval === id) state.pendingApproval = null;
  pollWaiting();   // 同 settleQuestion：批完立刻熄角标
}
function remindApproval(d) {
  const rec = approvals.get(d.requestId);
  if (rec) { const cd = rec.node.querySelector('.cd'); if (cd) cd.classList.add('urgent'); }
  notify('审批即将超时：' + (d.tool || ''), '还剩 ' + Math.max(1, Math.round((d.remainingMs || 0) / 1000)) + ' 秒');
}
/**
 * 拉取本会话挂起的审批并重建卡片。boot / SSE onopen（含自动重连）/ 切回会话三处调用。
 */
async function loadPending() {
  if (!state.session) return;
  let r = null;
  try { r = await api('/api/pending?session=' + encodeURIComponent(state.session)); } catch (e) { return; }
  if (!r) return;
  // 历史重建后旧节点已游离：按钮点了也改不到画面，timer 还在空跑。先注销再按服务端态重建。
  for (const [id, rec] of approvals) {
    if (!rec.node.isConnected) { clearInterval(rec.timer); approvals.delete(id); }
  }
  for (const [id, rec] of questions) {
    if (!rec.node.isConnected) { clearInterval(rec.timer); questions.delete(id); }
  }
  const skew = r.serverNow ? r.serverNow - Date.now() : 0;
  if (Array.isArray(r.pending)) {
    for (const p of r.pending) {
      if (approvals.has(p.id)) continue;
      approvalCard({
        requestId: p.id, tool: p.tool, resource: p.resource, reason: p.reason,
        // 按服务端时钟折算剩余量，避免客户端时钟偏差把倒计时算成负数直接作废
        deadlineAt: p.deadlineAt ? (p.deadlineAt - skew) : 0
      });
    }
  }
  // 挂起提问同样可重放：刷新页面/切走再回来，未答完的问题必须还在，且保留已答进度
  if (Array.isArray(r.questions)) {
    for (const q of r.questions) {
      if (questions.has(q.id)) continue;
      questionCard({
        requestId: q.id, questionsJson: q.questionsJson,
        deadlineAt: q.deadlineAt ? (q.deadlineAt - skew) : 0, answered: q.answered, answers: q.answers
      });
    }
  }
}
function shortSid(s) { return (s || '').replace(/^.*[-_]/, '').slice(0, 8) || s || ''; }
function notify(title, body) {
  try {
    if (!('Notification' in window) || Notification.permission === 'denied') return;
    const show = () => { try { new Notification(title, { body: body || '' }); } catch (e) {} };
    if (Notification.permission === 'granted') return show();
    /* 未授权（首次在本机用控制台，permission='default'）时 requestPermission() 是异步的：
     * 旧写法"先 new 再 request"，第一条通知必然静默丢掉 —— 而"任务跑完了"恰恰常常就是第一条，
     * 用户配了半天发现从来不弹，只会以为这功能没生效。现在授权回来就补发，拒绝就安静。
     * 角标是主通道，通知只是"把人叫回来"的加速器，所以这里失败不许影响别处。 */
    const r = Notification.requestPermission();
    if (r && typeof r.then === 'function') r.then((p) => { if (p === 'granted') show(); });
  } catch (e) {}
}
/*
 * 提问卡片必须「一次问完、答完才走」。
 * 旧实现是每题一组按钮、点任意一个就立刻 POST /api/answer，后台一收到答案就把引擎线程唤醒，
 * 于是用户刚点第 1 题，Agent 已经带着「其余题 = (无回答)」开始跑了——这就是
 * 「页面没等用户全部答完就开始」的直接成因。现在：
 *   1) 所有问题渲染在同一张卡片，逐题只写本地 state，不发请求；
 *   2) 底部一个「提交全部回答」，未答齐一直禁用并提示还差几题；
 *   3) 提交时按题序组装 answers[] 一次性发出（后台同样会校验收齐才唤醒，双保险）；
 *   4) 卡片可被 /api/pending 重放（刷新/SSE 断流不再丢提问），并有倒计时与「跳过」出口。
 */
const questions = new Map();   // requestId -> {node, picked:[], qs:[], deadlineAt, timer}
/* 属性值转义：esc() 不动引号，label 里带 " 会把 data-v/title 撑破 */
const att = (s) => esc(s).replace(/"/g, '&quot;');
function questionCard(d) {
  const id = d.requestId;
  if (questions.has(id)) return;   // 事件推送与 /api/pending 拉取会重复到达
  let qs = [];
  try {
    qs = JSON.parse(d.questionsJson || '[]');
    if (!Array.isArray(qs)) qs = [];
  } catch (e) {}
  if (!qs.length) qs = [{ question: '需要你确认', options: [] }];
  const m = msgNode('card q live', 'Agent 提问');   // live: 倒计时挂在 JS 里，刷新/淘汰时不得被静默替换
  const rec = { node: m, picked: qs.map(() => ''), qs, deadlineAt: d.deadlineAt || 0, timer: 0 };
  // 重放回填：/api/pending 会带上已记录的作答，刷新页面不必从头再点一遍
  if (Array.isArray(d.answers)) {
    d.answers.forEach((a, i) => { if (i < rec.picked.length && a) rec.picked[i] = String(a); });
  }
  questions.set(id, rec);
  let html = `<div class="t">❓ 需要你确认（共 ${qs.length} 项，全部作答后点提交）<span class="cd"></span></div>`;
  qs.forEach((q, qi) => {
    const opts = Array.isArray(q.options) ? q.options : [];
    html += `<div class="qi" data-q="${qi}">`
      + `<div class="qq"><b>${qi + 1}/${qs.length}</b>${q.header ? ` <span class="qh">${esc(q.header)}</span>` : ''}`
      + `<div class="qt">${esc(q.question)}</div></div>`;
    if (opts.length) {
      html += `<div class="btns">`;
      opts.forEach((op) => {
        const label = (op && op.label) ? op.label : String(op);
        html += `<button class="btn" data-v="${esc(label)}" title="${esc(op && op.description ? op.description : label)}">${esc(label)}</button>`;
      });
      html += `</div>`;
    }
    html += `<input class="qin" placeholder="${opts.length ? '或自行输入…' : '请输入回答…'}" data-custom="1"></div>`;
  });
  html += `<div class="btns qfoot">
      <button class="btn p" data-act="submit" disabled>提交全部回答</button>
      <button class="btn d" data-act="skip">跳过（按无回答继续）</button>
      <span class="qhint"></span></div>`;
  m.innerHTML = html;

  const foot = m.querySelector('[data-act="submit"]');
  const hint = m.querySelector('.qhint');
  const paint = () => {
    if (!foot.isConnected) return;   // 卡片已落终态（被别处答完/超时/RunDone 收卡）：别再改游离节点
    const left = rec.picked.filter((v) => !String(v || '').trim()).length;
    foot.disabled = left > 0;
    foot.textContent = left > 0 ? `还差 ${left} 项未作答` : `提交全部回答（${qs.length} 项）`;
    hint.classList.toggle('ok', left === 0);
    hint.textContent = left === 0 ? '已答齐，可以提交' : `已答 ${qs.length - left}/${qs.length}`;
  };
  rec.paint = paint;

  m.querySelectorAll('.qi').forEach((grp) => {
    const qi = +grp.dataset.q;
    const inp = grp.querySelector('[data-custom]');
    // 回填视觉：选项命中就高亮，否则把已记录的自由文本写回输入框
    const pre = rec.picked[qi];
    if (pre) {
      let hit = false;
      grp.querySelectorAll('button[data-v]').forEach((b) => {
        const on = b.dataset.v === pre;
        b.classList.toggle('sel', on);
        if (on) hit = true;
      });
      if (!hit) inp.value = pre;
      grp.classList.add('answered');
    }
    const multi = !!qs[qi].multiple;   // 多选题：可勾若干项，逗号合并回灌
    grp.querySelectorAll('button[data-v]').forEach((btn) => {
      btn.onclick = () => {
        if (multi) {
          const cur = rec.picked[qi] ? rec.picked[qi].split(', ') : [];
          const at = cur.indexOf(btn.dataset.v);
          if (at >= 0) cur.splice(at, 1); else cur.push(btn.dataset.v);
          rec.picked[qi] = cur.join(', ');
        } else {
          rec.picked[qi] = btn.dataset.v;
          inp.value = '';
        }
        grp.querySelectorAll('button[data-v]').forEach((b) => b.classList.toggle('sel',
          multi ? rec.picked[qi].split(', ').includes(b.dataset.v) : b === btn));
        grp.classList.toggle('answered', !!rec.picked[qi]);
        paint();
        autoScroll();
      };
    });
    inp.oninput = () => {
      rec.picked[qi] = inp.value.trim();
      if (!multi) grp.querySelectorAll('button[data-v]').forEach((b) => b.classList.remove('sel'));
      grp.classList.toggle('answered', !!rec.picked[qi]);
      paint();
    };
    inp.onkeydown = (e) => {
      // 同主输入框：IME 上屏不算提交；回车只跳到下一题，绝不提前发送
      if (e.key !== 'Enter' || e.isComposing || e.keyCode === 229) return;
      e.preventDefault();
      const next = m.querySelectorAll('.qi')[qi + 1];
      if (next) next.querySelector('[data-custom]').focus(); else foot.focus();
    };
  });

  foot.onclick = () => {
    if (rec.picked.some((v) => !String(v || '').trim())) return;
    foot.disabled = true;
    api('/api/answer', { id: id, answers: rec.picked.slice(), session: state.session })
      .then((r) => {
        if (r && r.answered === false) return settleQuestion(id, '该提问已结束（超时或任务已停止）');
        // 后台坚持「收齐才唤醒」；complete=false 说明服务端仍缺题 → 恢复按钮让用户补答
        if (r && r.complete === false && r.remaining > 0) {
          addNote(`后台仍缺 ${r.remaining} 项答案，请补答后再提交`, true);
          paint();
          return;
        }
        settleQuestion(id, '已提交全部回答 ✓');
      })
      .catch(() => { addNote('提交失败，答案未送达，请重试', true); paint(); });
  };
  m.querySelector('[data-act="skip"]').onclick = () => {
    const blanks = rec.picked.map((v) => (String(v || '').trim() ? v : '（用户跳过了该问题）'));
    m.querySelectorAll('.qfoot button').forEach((x) => { x.disabled = true; });
    api('/api/answer', { id: id, answers: blanks, session: state.session })
      .then(() => settleQuestion(id, '已跳过未答项，任务继续'))
      .catch(() => { addNote('提交失败，请重试', true); paint(); });
  };

  tickQuestion(id);
  rec.timer = setInterval(() => tickQuestion(id), 1000);
  notify('会话 ' + shortSid(state.session) + ' 在等你回答 ' + qs.length + ' 个问题', '全部答完并提交后任务才继续');
  paint();
  autoScroll();
}
function tickQuestion(id) {
  const rec = questions.get(id);
  if (!rec) return;
  const cd = rec.node.querySelector('.cd');
  if (!cd) return;
  if (!rec.deadlineAt) { cd.textContent = ''; return; }
  const left = rec.deadlineAt - Date.now();
  if (left <= 0) {
    settleQuestion(id, '⏱ 已超时未答齐（未答项按“无回答”处理）');
    notify('提问已超时', '未答完的问题按无回答处理，任务已按现状继续');
    return;
  }
  const s = Math.ceil(left / 1000);
  cd.textContent = '· 剩 ' + (s >= 60 ? Math.floor(s / 60) + '分' + (s % 60) + '秒' : s + '秒');
  cd.classList.toggle('urgent', s <= 60);
}
function settleQuestion(id, label) {
  const rec = questions.get(id);
  if (!rec) return;
  clearInterval(rec.timer);
  questions.delete(id);
  const b = rec.node.querySelector('.qfoot');
  if (b) b.innerHTML = `<span class="done">${esc(label)}</span>`;
  rec.node.querySelectorAll('button').forEach((x) => { x.disabled = true; });
  rec.node.querySelectorAll('.qi [data-custom]').forEach((x) => { x.disabled = true; });
  pollWaiting();   // 角标立刻回落，别等下一个轮询周期还亮着"在等你"
}
/**
 * 提问进度回推（服务端对账用）：前端已提交但后台说没收齐时给出提示。
 */
function questionProgress(d) {
  const rec = questions.get(d.requestId);
  if (!rec) return;
  const hint = rec.node.querySelector('.qhint');
  if (hint) hint.textContent = `后台已收到 ${d.answered}/${d.total} 项`;
}


export { approvalCard, approvals, att, drafts, loadPending, notify, questionCard, questionProgress, questions, remindApproval, settleApproval, settleQuestion, shortSid, tickApproval, tickQuestion };
