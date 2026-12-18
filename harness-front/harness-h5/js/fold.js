/* harness-j H5 · 可折叠过程块（需求 a/b 的唯一实现处）
 *
 * 只放"折叠"这一件事的原语，被 turn.js（建块/收尾）与 rail.js（跳转时顺带展开）共用。
 * 刻意单独成模块：折叠态是跨模块共享的 DOM 约定，任何一处复制一份
 * 都会变成两套真相（谁后写 .folded 谁说了算）。
 *
 * 收起 = 给外壳打 .folded、正文 .fb 整块 display:none：
 *  · 不用 height/max-height 过渡 —— 推理正文是流式追加的，高度每帧都在变，
 *    动画期间会反复 reflow（本页对 reflow 极敏感，见 scroll.js 的沉降注释）。
 *  · 不用 <details>/<summary> —— SSE 往 .fb 里直接追加文本节点、历史回放整块重写 .fb，
 *    浏览器维护的 open 态与 JS 态会变成两套真相。
 *  · 收起后节点仍留在 DOM 里：滚动位置不会被裁掉，点开零成本、零回源。
 *    这与 §4.5 的整轮胶囊淘汰（cull.js）是两回事：那个为封顶节点数，这个为可读性。 */

import { fmtNum } from './md.js';
import { el } from './scroll.js';
import { streamEl } from './state.js';

const FOLD = { off: '⤓ 展开', on: '⤒ 收起' };

/** folded=true 收起；opts.summary 顺带更新标题行的体量提示（多少字）。 */
function setFold(box, folded, opts) {
  if (!box || !box.classList) return box;
  const f = !!folded;
  box.classList.toggle('folded', f);
  box.setAttribute('aria-expanded', f ? 'false' : 'true');
  const tg = box.querySelector('.tg');
  if (tg) tg.textContent = f ? FOLD.off : FOLD.on;
  const fs = box.querySelector('.fs');
  if (fs && opts && opts.summary != null) fs.textContent = opts.summary;
  return box;
}

/** 建一个折叠壳挂到 host 下，返回外壳节点（正文 = box.querySelector('.fb')）。 */
function foldShell(host, cls, titleHtml) {
  const box = el('foldable ' + cls);
  box.setAttribute('aria-expanded', 'true');
  const hd = el('fh', '<b>' + (titleHtml || '') + '</b><span class="fs"></span><span class="tg"></span>');
  const fb = el('fb');
  box.appendChild(hd);
  box.appendChild(fb);
  (host || streamEl).appendChild(box);
  // 整行可点，不只那个小箭头 —— 热区太小的折叠控件等于没有
  hd.onclick = () => setFold(box, !box.classList.contains('folded'));
  return box;
}

/**
 * 收起态标题行的体量提示：让"被收起来的东西有多大"可见，不然用户不敢点。
 * 刻意扣掉按钮文案 —— putLong/addMore 会把「展开全文（另有 N 行未显示）」这类
 * 入口按钮塞进正文里，那属于控件说明而不是内容，算进去会把体量报虚。
 */
function foldStat(box) {
  const fb = box.querySelector('.fb');
  if (!fb) return '';
  let len = String(fb.textContent || '').replace(/\s+/g, ' ').trim().length;
  for (const b of fb.querySelectorAll('button')) {
    len -= String(b.textContent || '').replace(/\s+/g, ' ').trim().length;
  }
  return len > 8 ? fmtNum(len) + ' 字' : '';
}

/**
 * 收起一个范围内所有"过程"内容（需求 b：最终答案给出时，模型推理 + 工具调用全部收起）。
 * 只收过程，绝不动 .bubble —— 那是用户要看的最终答案。
 * 返回被收起的节点数，调用方据此决定要不要跟一次滚动（画面会明显缩短）。
 */
function collapseProcess(scope) {
  const root = scope && scope.querySelectorAll ? scope : streamEl;
  let n = 0;
  for (const box of root.querySelectorAll('.foldable.think')) {
    if (box.classList.contains('folded')) continue;
    setFold(box, true, { summary: foldStat(box) });
    n++;
  }
  for (const card of root.querySelectorAll('.tool.open')) { card.classList.remove('open'); n++; }
  return n;
}

/**
 * 展开/收起范围内所有过程块（顶栏「一键展开/收起」用）。
 * 与 collapseProcess 的区别：这个是双向的，且会把工具卡一起处理。
 */
function foldAllProcess(folded, scope) {
  const root = scope && scope.querySelectorAll ? scope : streamEl;
  let n = 0;
  for (const box of root.querySelectorAll('.foldable')) {
    setFold(box, folded, folded ? { summary: foldStat(box) } : null);
    n++;
  }
  for (const card of root.querySelectorAll('.tool')) { card.classList.toggle('open', !folded); n++; }
  return n;
}

export { FOLD, collapseProcess, foldAllProcess, foldShell, foldStat, setFold };
