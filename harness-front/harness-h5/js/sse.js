/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { approvalCard, approvals, loadPending, questionCard, questionProgress, questions, remindApproval, settleApproval, settleQuestion } from './card.js';
import { ctxChip, renderCtx } from './ctx.js';
import { refreshTail } from './cull.js';
import { send } from './input.js';
import { esc } from './md.js';
import { collapseProcess } from './fold.js';
import { markRailStale, queueRail } from './rail.js';
import { autoScroll, el, startPump, stopPump, syncJumpBtn } from './scroll.js';
import { loadSessions, pollWaiting } from './session.js';
import { $, api, state, streamEl } from './state.js';
import { fmtTok, loadStats, promptOf, renderTodos } from './stats.js';
import { spinStart, spinStop, toolCard } from './tool.js';
import { onRunDone, onRunStarted, onRunTiming, onToolDone, onToolStart, onToolTick, onToolTiming, reattach, runChip, sync } from './timing.js';
import { addNote, beginTurn, ensureBubble, ensureThinking, ensureTurn, finalizeBubble, finalizeThinking } from './turn.js';

/* ---------------- SSE ---------------- */
function connect() {
  if (state.es) state.es.close();
  state.es = new EventSource('/api/event?session=' + encodeURIComponent(state.session || ''));
  // 重连即补拉：断开窗口内服务端不会重送事件，错过 RunStarted/ToolTiming 会让秒表与耗时全丢，
  // 所以除了审批/问题卡片，计时现场也要按服务端真值重算一次。
  state.es.onopen = () => { $('#conn').className = 'conn on'; loadPending(); pollWaiting(); sync(); };  // 重连即补拉：断开窗口内错过的事件服务端不会重送
  state.es.onerror = () => $('#conn').className = 'conn off';
  state.es.onmessage = (ev) => {
    let e;
    try { e = JSON.parse(ev.data); } catch { return; }
    const d = e.data || {};
    if (d.sessionId && state.session && d.sessionId !== state.session) return;
    switch (e.type) {
      case 'TurnStarted':
        finalizeBubble();
        state.running = true;
        setRunning(true);
        loadStats(false);
        break;
      case 'RunStarted':
        // 计时锚点：以服务端"这轮开始"为准（比本页发发送请求更早/更准，且刷新后仍一致）
        onRunStarted();
        break;
      case 'ToolTick':
        // 服务端心跳：工具已跑过 3s。用它校正本地起点，长命令的秒表不因网络往返而偏。
        onToolTick(d.callId, d.elapsedMs);
        break;
      case 'RunTiming':
        // 本轮耗时分解（模型/工具/等你），落库由后端做，页面只接事件显示
        onRunTiming(d);
        break;
      case 'ToolTiming':
        // 权威耗时（tool.execute 真实区间，不含审批等待）
        onToolTiming(d.callId, d.name, d.ms);
        break;
      case 'ContextWindow':
        // 后台每步两帧（pre_request 预测 / measured 实测），实时刷新顶部仪表
        state.ctx = d;
        renderCtx();
        break;
      case 'ThinkingDelta':
        ensureThinking(d.phase).appendChild(document.createTextNode(d.text || ''));
        autoScroll();
        break;
      case 'TextDelta': {
        ensureBubble();
        state.curBuf += d.text || '';
        // 只追加增量，不再每帧把整篇重写成 textContent —— 旧写法第 n 帧要重排 n 个字符，
        // 一段长回答就是 O(n²)（§1-7）。markdown 解析留到 finalizeBubble() 一次做完，
        // 并且走 §4.4 的摘要态。
        if (d.text) {
          state.pendingText = (state.pendingText || '') + d.text;
          if (!state.raf) state.raf = requestAnimationFrame(() => {
            state.raf = 0;
            const t = state.pendingText;
            if (!t) return;
            state.pendingText = '';
            if (state.curBubble && state.curBubble.isConnected) {
              state.curBubble.insertAdjacentText('beforeend', t);
              autoScroll();
            }
          });
        }
        break;
      }
      case 'ToolCallStarted':
        finalizeBubble();
        // 需求 a：这一步之前的那段推理已经"用完了"（模型已经决定动手），立刻收起它。
        // 卡片随后 append 在同一轮里，画面就稳定在「一行推理标题 + 当前工具卡」。
        finalizeThinking();
        spinStart();
        onToolStart(d.callId, d.name);
        toolCard(d.callId, d.name, d.argsPreview, 'running', null);
        break;
      case 'ToolCallDone':
        toolCard(d.callId, d.name, null, d.isError ? 'err' : 'ok', d.outputPreview);
        // 兜底定格：ToolTiming 没到（未装配观测件/事件丢失）时也要让秒表停下来
        onToolDone(d.callId);
        break;
      case 'PermissionAsked':
        approvalCard(d);
        break;
      case 'PermissionResolved':
        // 已在别处处理/已超时/被级联取消 → 卡片落终态，绝不留"待选择"僵尸按钮
        settleApproval(d.requestId, d.allowed ? '已处理 ✓' : ('已失效（' + (d.mode || '') + '）'));
        break;
      case 'PermissionReminder':
        remindApproval(d);
        break;
      case 'QuestionAsked':
        questionCard(d);
        break;
      case 'QuestionProgress':
        questionProgress(d);
        break;
      case 'QuestionReplied':
        // 已在别处答完/超时/被停止 → 卡片落终态，绝不留还能点的僵尸按钮
        settleQuestion(d.requestId, d.rejected
          ? (d.mode === 'timeout' ? '⏱ 超时未答齐，任务已按现状继续' : '已结束（' + (d.mode || '已取消') + '）')
          : '已收齐全部回答 ✓');
        break;
      case 'TodosUpdated':
        renderTodos(d.todosJson);
        break;
      case 'ReminderInjected':
        addNote(d.text || '已注入防死循环提醒', false);
        break;
      case 'RetryScheduled':
        addNote(`LLM 重试中(第 ${d.attempt} 次, ${d.delayMs}ms)`, false);
        break;
      case 'ErrorOccurred':
        addNote(d.message || '运行错误', true);
        break;
      case 'RunDone':
        finalizeBubble();
        finalizeThinking();
        onRunDone();   // 收掉本轮计时与在飞秒表（权威 ms 由 ToolTiming 逐个给出）
        // 需求 b：整轮收尾 = 最终答案已给出 → 本轮所有过程内容（推理块 + 工具卡）默认收起，
        // 画面只剩「你的指令 + 模型回答」。只收刚结束的这一轮，别动更早的轮次：
        // 用户可能正手动展开着上面某一轮看细节，全屏收起会把他的阅读现场抹掉。
        collapseProcess(state.turnEl);
        queueRail();
        spinStop();
        state.running = false;
        setRunning(false);
        // 兜底收卡：本轮已结束（含 llm_error 等异常路径），还挂着的问题点了也没人接，
        // 正常路径由 QuestionReplied 收，这里只清残留。
        for (const [qid] of questions) settleQuestion(qid, '任务已结束，该提问失效');
        for (const [aid] of approvals) settleApproval(aid, '任务已结束，该审批失效');
        // 这里顺带把"已完成"登记拉回来：本会话跑完时若页面可见，syncDone 会就地判为已读
        // （不弹通知、不挂角标）；切去别的窗口时它照样会在下一次轮询里通知回来。
        pollWaiting();   // 整轮结束 = 挂起项清零；无挂起项时上面两个 settle 不会触发刷新
        addStopBanner(d.stopReason);
        loadStats(true).then(async (s) => {
          const txt = `■ ${s.turns} 轮 · 输入 ${fmtTok(promptOf(s))} / 输出 ${fmtTok(s.output)}`
            + (s.hit < 0 ? '' : ` · 命中 ${s.hit}%`) + ctxChip(state.ctx) + runChip();
          // 尾轮刷新（§4.4 必做）：落库真值带完整 output/usage/diff，SSE 预览只有 150 字符。
          // 只重建最后一轮，不再全树 innerHTML='' 重建 —— 那正是旧版每轮跑完都卡一下的成因。
          await refreshTail();
          // 尾轮节点被整体换掉，卡头上的耗时读数随之丢失 —— 按 callId 回查重贴（见 timing.js 顶部注释）。
          reattach();
          // refreshTail 用落库真值重建了尾轮节点：折叠态由 history 侧默认收起，
          // 但节点身份换了，rail 的摘要缓存靠指纹失配重算，这里显式催一次。
          queueRail();
          markRailStale();   // 这一轮的"最终回答"变了：索引里那句已过时（面板开着就立刻重取）
          // chip 放在尾轮之后（不在 .wrap.turn 内）：refreshTail() 替换尾轮节点时不会被连带清掉，
          // 也就不需要旧版"append → 重建 → 再 append 一次"的补丁写法。
          const old = $('#done-chip');
          if (old) old.remove();
          const chip = el('wrap done-wrap');
          chip.id = 'done-chip';
          chip.appendChild(el('done', txt));
          streamEl.appendChild(chip);
          beginTurn();   // chip 之后另起一轮：下一条注入/新指令不得再挤进刚结束的这轮
          autoScroll();
        });
        loadSessions();
        break;
    }
  };
}
function setRunning(on) {
  $('#stop').classList.toggle('hidden', !on);
  $('#send').classList.toggle('hidden', on);
  $('#inject-hint').textContent = on ? '● 任务运行中 —— 直接输入即可注入新指令' : '';
  // 运行中禁点撤销：与后端 /api/revert 的 409 同语义，别让用户在引擎正写文件时触发回滚
  const rv = $('#revert');
  if (rv) rv.disabled = on || !state.session;
  if (on) startPump(); else { stopPump(); syncJumpBtn(); }   // 回答结束立刻交还滚动控制权
}

/* 中止原因要说人话（blocked = 审批被拒/超时/doom 拦停，模型就此没有后续动作） */
const STOP_TXT = {
  blocked: ['⛔ 本轮被拦停', '工具调用被拒绝、审批超时或命中 doom_loop，循环已中止 —— 所以模型说完那句就没有下文的。批准该操作或重新下达指令即可继续。'],
  max_turns: ['⏹ 轮数上限', '已到达 maxTurns，最后一轮强制无工具收尾。'],
  safety_cap: ['⏹ 安全阀触发', '单次运行超过 5000 轮，被强制停止。'],
};
function addStopBanner(r) {
  if (!r || r === 'natural') return;
  if (r.startsWith('cancelled')) return addNote('已取消：' + r.slice(9), false);
  if (r.startsWith('llm_error')) return addNote('模型错误：' + r.slice(10), true);
  /* 截断收口（truncated:length / truncated:stream-truncated）。前缀匹配而非查表 ——
   * 后缀是引擎透传的收口原值，以后再加档位不必回来改这里。
   * 必须显式区分：这两者的观感与"半句话就停了"完全一样，历史上都记 natural，
   * 用户只能反复发"继续"（实测某会话 7 次）。 */
  if (r.startsWith('truncated')) {
    const kind = r.slice(10);
    return addNote('输出被截断' + (kind ? '（' + kind + '）' : '')
      + '：已自动续写仍未写完，发「继续」可接着写', true);
  }
  const t = STOP_TXT[r] || ['■ 结束：' + r, ''];
  ensureTurn().appendChild(el('banner', '<b>' + esc(t[0]) + '</b>' + esc(t[1])));
}


export { STOP_TXT, addStopBanner, connect, setRunning };
