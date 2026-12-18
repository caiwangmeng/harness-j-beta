/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { mic } from './mic.js';
import { el, stick } from './scroll.js';
import { loadSessions } from './session.js';
import { setRunning } from './sse.js';
import { $, api, state } from './state.js';
import { renderThink } from './stats.js';
import { markAskSent } from './timing.js';
import { addNote, addUser, beginTurn } from './turn.js';

/* ---------------- 多行输入辅助 ----------------
 * textarea 高度完全由 JS 接管（style.css 里不再写 max-height，避免两套上限打架），
 * 因此"增高"与"还有几行没露出"的提示必须同一来源，否则撑到上限后末尾被静默裁掉。 */
const INPUT_LINE = 21;                    // 单行行高（14px × 1.5，与 #input font 对齐），仅用于换算"藏了几行"
const INPUT_MAX = 220;                    // 高度上限（约 10 行），超出转为框内滚动；下限交给 CSS min-height
function inputMore() {
  let d = document.getElementById('input-more');
  if (!d) {
    d = document.createElement('span');
    d.id = 'input-more';
    d.className = 'input-more';
    const wrap = document.querySelector('#composer .inputwrap');
    const mic = document.getElementById('mic');
    wrap.insertBefore(d, mic || null);   // 紧跟输入框，而不是排到发送按钮后面
  }
  return d;
}
function growInput() {
  const inp = $('#input');
  if (!inp) return;
  inp.style.height = 'auto';
  const need = inp.scrollHeight;
  const h = Math.min(need, INPUT_MAX);
  inp.style.height = h + 'px';
  const hidden = need - h;
  const d = document.getElementById('input-more');
  if (hidden > 2) {
    const el = inputMore();
    const lines = Math.max(1, Math.round(hidden / INPUT_LINE));
    el.textContent = `+${lines} 行`;
    el.title = `已撑到高度上限，末尾还有约 ${lines} 行未显示——框内滚动可看，发送内容不受影响`;
    el.classList.remove('hidden');
  } else {
    if (d) d.classList.add('hidden');
  }
}

/* ---------------- 发送 ---------------- */
async function send() {
  const inp = $('#input');
  const text = inp.value.trim();
  if (!text || !state.session) return;
  inp.value = '';
  growInput();             // 清值不会触发 input 事件，主动收回自动增高留下的高度与溢出角标
  $('#empty') && $('#empty').remove();
  beginTurn();           // 一条用户指令开启一轮：后续 assistant/工具/审批全进同一个 .wrap.turn
  markAskSent();         // 计时起点 = 按下发送（比 RunStarted 回包更早，也更贴合"我等了多久"的体感）
  addUser(text);
  stick();
  const resp = await api('/api/run', { session: state.session, prompt: text, thinking: state.thinking });
  if (resp && typeof resp.thinking === 'boolean' && resp.thinking !== state.thinking) {
    state.thinking = resp.thinking;
    renderThink();
  }
  if (resp.injected) {
    addNote('已注入 —— Agent 下一轮立即看到你的指令'
      + (state.thinking ? '（本轮起启用慢思考）' : ''), false);
  } else {
    state.running = true;
    setRunning(true);
    setTimeout(loadSessions, 800);   // 首句自动命名后刷新左侧标题
  }
}


export { INPUT_LINE, INPUT_MAX, growInput, inputMore, send };
