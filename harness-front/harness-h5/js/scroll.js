/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { scheduleCull } from './cull.js';
import { $, state, streamEl } from './state.js';

/* ---------------- dom helpers ---------------- */
function el(cls, html) {
  const d = document.createElement('div');
  d.className = cls;
  if (html != null) d.innerHTML = html;
  return d;
}
const PIN_MARGIN = 80;      // 距底 ≤80px 视为「贴在最新回复」
function gapBottom() {
  return streamEl.scrollHeight - streamEl.scrollTop - streamEl.clientHeight;
}
function nearBottom() { return gapBottom() <= PIN_MARGIN; }
// （原 `let lastSetTop = -1;` 的初值已并入 state.js 的 state 字面量）
function goBottom() {       // 只滚，不改 pinned 意图
  const t = streamEl.scrollHeight;
  if (Math.abs(streamEl.scrollTop - t) <= 1) return;
  streamEl.scrollTop = t;
  state.lastSetTop = streamEl.scrollTop;   // 取回写值（内容不足时会被浏览器夹到最大值）
  syncJumpBtn();
}
function stick() { state.pinned = true; settleBottom(); }   // 用户主动发送/切会话/载入历史
function autoScroll() { if (state.pinned) goBottom(); } // 各处仍调它；未贴底则完全不动

/* ---------------- 贴底的「布局沉降期」(修：点会话/刷新后不停在最上面) ----------------
 * content-visibility: auto（§4.6 P1，.wrap.turn 上）让刚插入、尚在视口外的轮次
 * 先按 contain-intrinsic-size 估高（140px/轮），真实高度要等浏览器分帧铺开才长出来。
 * 于是整屏重建那一刻 goBottom() 读到的 scrollHeight 只有一屏高（实测 610），
 * scrollTop 被浏览器夹回 0；等高度长成 5620 之后，再没有任何人补这一刀 ——
 * 结果就是"点一个会话，画面停在最上面，且因为 pinned 仍为 true，连 ↓最新 按钮都不显示"。
 * 单个 requestAnimationFrame 兜不住：铺开要好几帧（实测 2500ms 后仍是 0）。
 * 所以这里给一个有终止条件的沉降定时器，而不是把 cv 关掉（那会退回首屏卡顿）。
 *
 * 这条链路上另有两处会把沉降期**提前掐死**，实测（tools/h5-bottom-probe.js）都会让画面
 * 停在第一条提问上，且都是"点开一条已完成的会话"才暴露 —— 运行中的会话有 SSE 的
 * startPump() 每帧补一次 goBottom 兜着，已完成会话没有 pump，沉降期一夭折就永久停半路：
 *  ① 滚动锚定：浏览器为维持视觉锚点会擅自改写 scrollTop（实测 2585 → 581）。这一下不是
 *     我们写的，回声比对（|scrollTop - lastSetTop| ≤ 2）对不上 → 旧代码判定"用户上翻"并
 *     stopSettle()，等于自己了断。已在 css/stream.css 用 overflow-anchor:none 从源头关掉。
 *  ② 后台 webview 里 rAF 一帧都不回调（实测隐藏页 800ms 内 0 次）：飞书侧边栏/浏览器新标签
 *     都是"先建页、后人看"，而 settleUntil 是墙钟 —— 回到前台时沉降期早已过期，而
 *     content-visibility 的轮次又要等真正上屏才开始铺开高度，两边同时落空。
 * 对策：hidden 时转入低频候场（holdBottom）而不是按墙钟判死；回到前台由 resumeBottom()
 * 立刻重开一整个沉降期；再加 250ms 看门狗，覆盖"前台但 rAF 被节流到 1fps"的 webview。
 * 运行中的会话仍由 pump 接管，沉降期主动让位（见 step 里的 `if (pump)`）。 */
const SETTLE_MS = 1500;      // 沉降期上限：超大页也够铺完，到点就收手
const SETTLE_MIN_MS = 600;   // 收工前的最短观察期：见 step 里「贴稳」判定的注释
const SETTLE_ABS_MS = 5000;  // 沉降的绝对上限（顺延也不越过它）：给超大页铺开留够时间，又不至于永跟
const SETTLE_STILL = 3;      // 连续 N 帧高度不再变化 = 布局已沉降
const SETTLE_TICK_MS = 250;  // rAF 看门狗：这么久等不到下一帧就自己把这一步跑掉
/* 连续被"拽离底部"这么多次就交还方向盘。拽离的常见来源是滚动锚定与离屏轮次铺开，
 * 写回后 scrollHeight 变大、一般 1~2 次就收敛；真有人在跟我们对抢（老浏览器拖滚动条
 * 既不报 wheel 也不报 touch）则连续多次都无效 —— 宁可不跟，也不跟用户抢。 */
const SETTLE_FIGHT = 6;
const SETTLE_HOLD_MS = 1000;     // 页面隐藏时的候场节拍（隐藏页 setTimeout 仍跑，只是被压到 ~1s）
const SETTLE_HOLD_MAX = 300000;  // 候场最长 5 分钟，之后视为人不回来了，干净收场
let settleRaf = 0, settleUntil = 0, settleH = -1, settleStill = 0, settleFight = 0;
let settleWatch = 0, settleHold = 0, settleHeld = 0, settleStart = 0, settleChanged = false, settleWrote = -1;
function settleBottom(ms) {
  if (!state.pinned) return;
  settleUntil = Math.max(settleUntil, performance.now() + (ms || SETTLE_MS));
  settleH = -1; settleStill = 0; settleFight = 0; settleChanged = false; settleWrote = -1;
  // 已在沉降/候场中：续期 + 落一步就够，绝不重入第二条循环（两条循环抢同一个 scrollTop
  // 会让 settleStill 永远数不满，白耗一整个窗口）
  if (settleRaf || settleHold) { goBottom(); return; }
  /* 新起一轮沉降（首次登记，或 resumeBottom 从隐藏态回来后重启）→ 计时基准归零。
   * 必须归零：settleStart 是"绝对上限"的起点，沿用上一次的旧值会让回到前台这一路
   * 立刻越过 SETTLE_ABS_MS，并让「贴稳」里的最短观察期形同虚设。 */
  settleStart = performance.now();
  const step = () => {
    const now = performance.now();
    settleRaf = 0;
    // 本帧真跑起来了就撤掉上一条看门狗，避免它稍后把新登记的帧抢跑（见下方 watch 注释）
    if (settleWatch) { clearTimeout(settleWatch); settleWatch = 0; }
    // 用户上翻（wheel/touch 都会 stopSettle）→ 交还控制权
    if (!state.pinned) { settleUntil = 0; return; }
    // 流式 pump 已经在逐帧贴底了，不必再叠一份（每帧两次 scrollHeight 读取 = 两次 reflow）
    if (pump) { settleUntil = 0; return; }
    // 页面被隐藏：布局不再铺开、rAF 也停了。按墙钟判死就是"切回来发现停在上面"的成因，
    // 所以转入低频候场，等真正可见再重开一个完整沉降期。
    if (document.hidden) return holdBottom();
    if (now > settleUntil) {
      /* 硬窗口到点但高度仍在长 → 顺延一轮再继续。上限由 settleStart 的绝对窗口把住
       * （SETTLE_ABS_MS），不会无限跟。这条是必要的：content-visibility 的铺开时长
       * 与轮数/内容体量相关，实测一次整屏重建约 1s，超大页（几十轮 + 长 diff）
       * 完全可能超过 SETTLE_MS —— 原来"到点就收手"就把这种页面截在半路。 */
      if (settleChanged && now - settleStart < SETTLE_ABS_MS) {
        settleUntil = now + SETTLE_MS; settleChanged = false; settleH = -1; settleStill = 0;
      } else { settleUntil = 0; return; }
    }
    /* 只在「上一帧我们写下的游标被人拽走」时才计一次对抢：settleWrote 记的是我们上次实际
     * 写进 DOM 的值（被夹后的真值），下一帧明显低于它 → 有别的写入者在动这个容器。
     * 刻意不用 state.lastSetTop：那条会被 scroll 监听的回声判定消费成 -1，拿它比对会时灵时不灵。
     * 反过来，"scrollTop 没动但 gap 又涨了"是底部内容在生长（流式输出 / 高度铺开），
     * 那正是沉降期要跟的情形，绝不能计入对抢 —— 否则每帧写回都被算一次，6 帧就把跟随关掉，
     * 画面重新停在半路（要修的病症换个姿势复发）。 */
    if (settleWrote >= 0 && streamEl.scrollTop < settleWrote - 2 && ++settleFight >= SETTLE_FIGHT) { stopSettle(); return; }
    goBottom();
    settleWrote = streamEl.scrollTop;
    const h = streamEl.scrollHeight;
    if (settleH >= 0 && h !== settleH) settleChanged = true;   // 高度在长 = 还在铺开
    settleStill = h === settleH ? settleStill + 1 : 0;
    settleH = h;
    /* 「贴稳」判定必须排除"假贴底"：整屏重建那一刻 sh 先停在估高（实测 1191），
     * goBottom 把 scrollTop 夹到 sh-ch 后 gap 确实是 0，但一秒后 sh 跳到 4724 ——
     * 旧版在这里数满 3 帧不变就直接收工，于是再无人跟到底，画面停在第一条提问上；
     * 更糟的是收工那刻 gap<=1 让 syncJumpBtn 把「↓ 最新」按钮也藏掉，用户既到不了
     * 底部也看不到入口（原注释描述过这个现象，但把原因归到了 pinned 上）。
     * 判据：高度从未变过（短会话，首帧就是终值）→ 立刻收工不白跑；
     * 变过 → 还在铺开，至少观察满 SETTLE_MIN_MS 才允许收工。 */
    if (settleStill >= SETTLE_STILL && gapBottom() <= 1
      && (!settleChanged || now - settleStart >= SETTLE_MIN_MS)) {
      settleUntil = 0; syncJumpBtn(); return;
    }
    arm(step);
  };
  // 可见页：先落一步同步滚动，再进入逐帧沉降（隐藏态已在上一行分叉进 holdBottom）
  goBottom();
  if (document.hidden) return holdBottom();
  settleWrote = streamEl.scrollTop;
  arm(step);
}
/* 登记下一帧并挂上看门狗 —— 沉降循环唯一的推进出口（step 内部与入口都走它）。
 * 为什么每帧都要挂：隐藏/被节流的 webview 里 rAF 可能整段时间一帧不回（实测隐藏页
 * 800ms 内 0 帧），而 settleUntil 是墙钟；只挂第一帧的话，"刚登记完 rAF 页面就被隐藏、
 * 且那个 webview 根本不派发 visibilitychange"这一路就彻底僵死，再没人滚动。
 * setTimeout 在节流页里仍然会跑，所以 SETTLE_TICK_MS 没等到下一帧就自己把这一步跑掉；
 * 前台正常页里 rAF 总是先到，step 开头会把这条定时器清掉，等于不触发。
 * 不整体改用 setTimeout 驱动：rAF 与 vsync 对齐，沉降这几帧里写 scrollTop 不额外抖动。 */
function arm(fn) {
  settleRaf = requestAnimationFrame(fn);
  settleWatch = setTimeout(() => {
    settleWatch = 0;
    if (!settleRaf) return;                         // 已由 rAF 接走，无需插手
    cancelAnimationFrame(settleRaf); settleRaf = 0;
    fn();
  }, SETTLE_TICK_MS);
}
/**
 * 隐藏态候场：低频等页面回到前台，然后重开一个完整的沉降期补上这一刀。
 * 刻意不清 settleUntil —— 这份"我们本想贴底"的意图要跨隐藏期活下来；
 * 但也给它 SETTLE_HOLD_MAX 的绝对上界，免得人再也没回来时留着一个每 1 秒醒一次的定时器。
 */
function holdBottom() {
  if (settleHold) return;
  if (!settleHeld) settleHeld = performance.now();
  if (performance.now() - settleHeld > SETTLE_HOLD_MAX) { settleUntil = 0; settleHeld = 0; return; }
  settleHold = setTimeout(() => {
    settleHold = 0;
    if (!state.pinned) { settleUntil = 0; settleHeld = 0; return; }
    if (document.hidden) return holdBottom();
    settleHeld = 0;
    settleBottom();      // 回到前台：重新给足 SETTLE_MS，让正在铺开的高度跟到底
  }, SETTLE_HOLD_MS);
}
/**
 * 切回前台时立刻补一刀（visibilitychange / pageshow / focus 都调它）。
 * 隐藏期间 rAF 一帧都不跑（实测隐藏页 800ms 内 0 次回调），而 content-visibility 的轮次
 * 也要等真正上屏才铺开高度 —— 也就是说隐藏态下根本沉不了降；运行中的会话有 SSE pump
 * 每帧兜着看不出来，**已完成的会话没有 pump**，于是永久停在第一条提问上。
 * 有候场定时器时它最迟 1 秒后也会自己醒，但 visibilitychange 是即时事件：人已经盯着屏幕了，
 * 就别让人再等一个节拍。条件收得很窄 —— 只服务"本想贴底却没贴上"，
 * 用户早已上翻（pinned=false）时绝不动他的位置。
 */
function resumeBottom() {
  if (document.hidden || !state.session || !state.pinned) return;
  if (settleHold) { clearTimeout(settleHold); settleHold = 0; settleHeld = 0; }
  if (gapBottom() <= PIN_MARGIN) { settleUntil = 0; syncJumpBtn(); return; }
  settleBottom();
}
function stopSettle() {
  if (settleRaf) { cancelAnimationFrame(settleRaf); settleRaf = 0; }
  if (settleWatch) { clearTimeout(settleWatch); settleWatch = 0; }
  if (settleHold) { clearTimeout(settleHold); settleHold = 0; }
  settleUntil = 0; settleH = -1; settleStill = 0; settleFight = 0; settleHeld = 0;
  settleStart = 0; settleChanged = false; settleWrote = -1;
}
function syncJumpBtn() {
  const b = $('#bottom');
  // 兜底：原先只看 pinned，可 content-visibility 下"pinned=true 但根本没贴到底"是可能出现的
  // （见 settleBottom 注释），那样连 ↓最新 入口都被藏掉，用户只能硬滚。故再加一条距离判定。
  if (b) b.classList.toggle('hidden', (state.pinned && gapBottom() <= PIN_MARGIN) || gapBottom() <= 4);
}
/* scroll 是高频事件，而 nearBottom()/syncJumpBtn() 都要读 scrollHeight（每次触发 reflow）。
   合并到一帧一次：拖滚动条期间的 reflow 从几十次降到个位数（§1-8 / §4.6）。 */
let scrollEval = 0;
streamEl.addEventListener('scroll', () => {
  if (state.lastSetTop >= 0 && Math.abs(streamEl.scrollTop - state.lastSetTop) <= 2) {
    state.lastSetTop = -1;                 // 程序自己滚的，忽略
    return;
  }
  /* 沉降期（含候场）内的 scroll 有两种来源，旧代码一律当"用户上翻"处理，这就自杀了：
   *  · 我们自己逐帧写 scrollTop 的副产物 —— state.lastSetTop 很可能已被下一帧的更大目标值
   *    覆盖，回声匹配不上（实测 scrollHeight 在铺开中长到 3169，而我们写的是 4113）；
   *  · 浏览器滚动锚定的擅自改写（overflow-anchor 已关，但旧内核/别处布局变化仍可能拽）。
   * 两种都不是用户意图，正确动作是**什么都不做**：下一步 step 会把位置写回，
   * 连续写不回（SETTLE_FIGHT 次）才在 step 里交还方向盘。
   * 代价是老浏览器里"用鼠标拖着滚动条上翻"最多被写回 6 帧才交还 —— 而拖滚动条既不报
   * wheel 也不报 touch，只能这么折中；沉降期一共才 1.5 秒，撞上窗口本身是极小概率。
   * 真正的用户接管一律由 wheel / touchstart / keydown 这些输入事件即时判定。 */
  if (settleRaf || settleHold || settleUntil > performance.now()) { syncJumpBtn(); return; }
  if (scrollEval) return;
  scrollEval = requestAnimationFrame(() => {
    scrollEval = 0;
    state.pinned = nearBottom();     // 用户上翻 → 立刻停止跟随；翻回底部 → 恢复
    syncJumpBtn();
    scheduleCull();                  // 上翻途中节点数越界就顺手折叠（只在 !pinned 时动手）
  });
}, { passive: true });
streamEl.addEventListener('wheel', (e) => {
  if (e.deltaY < 0) { stopSettle(); state.pinned = false; syncJumpBtn(); }   // 上滚即刻交还控制权
  else if (nearBottom()) { state.pinned = true; syncJumpBtn(); }
}, { passive: true });
/* 流式期间逐帧补一次贴底（代码块/表格撑高会不断抬高 scrollHeight）。
   是否需要跟随完全由 state.pinned 决定：wheel/touch/scroll 三个入口都会同步更新它，
   不再加时间窗防抖，否则用户刚滚轮子的几十毫秒内会被误伤。 */
let pump = 0;
streamEl.addEventListener('touchstart', () => {
  // 手指落下就是用户接管滚动：先终止沉降，再按当前距底远近决定跟不跟
  // （旧版只重算 pinned，没停沉降 —— 结果这一帧之后 settle 又把画面拽回底部，抢用户的手势）
  stopSettle();
  state.pinned = nearBottom(); syncJumpBtn();
}, { passive: true });
function startPump() {
  if (pump) return;
  const step = () => {
    if (!state.running) { pump = 0; return; }
    if (state.pinned) goBottom();
    pump = requestAnimationFrame(step);
  };
  pump = requestAnimationFrame(step);
}
function stopPump() {
  if (pump) { cancelAnimationFrame(pump); pump = 0; }
}


export { PIN_MARGIN, SETTLE_ABS_MS, SETTLE_FIGHT, SETTLE_HOLD_MS, SETTLE_MIN_MS, SETTLE_MS, SETTLE_STILL, SETTLE_TICK_MS, autoScroll, el, gapBottom, goBottom, holdBottom, nearBottom, pump, resumeBottom, scrollEval, settleBottom, settleHold, settleRaf, settleUntil, startPump, stick, stopPump, stopSettle, syncJumpBtn };
