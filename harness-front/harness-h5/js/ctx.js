/* harness-j H5 · 由 app.js 拆分而来（单文件 → ES Module）；行为与 12cac2f 等价 */

import { $, api, state } from './state.js';
import { fmtTok } from './stats.js';

/* ---------------- 上下文窗口仪表 ----------------
 * 口径全在后台（harness-context/ContextMeter）：used = 最近一次实测 prompt 三桶（锚点）+ 锚点后新增文本
 * 按动态密度换算的增量；guarded 才是判定值（增量含 1.15 余量），水位线 watermark 也由后台给。
 * 页面只做两件"简单计算"：used/limit 的百分比、按阈值上色——不复制任何判定逻辑。
 * 两个来源同一套字段：SSE 的 ContextWindow 事件（实时）与 /api/stats 的 ctx（刷新后读回 event 表）。 */
const CTX_WARN = 70;                  // 占窗口 ≥70% 转黄
const CTX_BAD = 90;                   // ≥90% 转红
const ctxCls = (p) => (p >= CTX_BAD ? 'bad' : p >= CTX_WARN ? 'warn' : '');
const fmtK = (n) => {
  const v = Math.max(0, Math.round(n || 0));
  if (v >= 1e6) return (v / 1e6).toFixed(1).replace(/\.0$/, '') + 'M';
  if (v >= 1000) return (v / 1000).toFixed(1).replace(/\.0$/, '') + 'k';
  return String(v);
};
/* 百分比：-1 = 未知（模型没声明窗口 / 还没有快照）。未知绝不当 0% 显示。 */
const ctxPct = (c) => (c && c.known !== false && c.limit > 0) ? c.used * 100 / c.limit : -1;
const ctxChip = (c) => {
  const p = ctxPct(c);
  if (!c || p < 0) return '';
  return ` · 上下文 <span class="cx ${ctxCls(p)}">${c.estimated ? '~' : ''}${Math.round(p)}%</span>`;
};
function ctxTip(c) {
  const rows = [`上下文占用 ${fmtTok(c.used)} / ${fmtTok(c.limit)} tokens`];
  rows.push(`实测锚点 ${fmtTok(c.anchorTokens)} + 密度换算增量 ${fmtTok(c.delta)}`
    + `（新增 ${fmtTok(c.deltaChars)} 字符 × ${(c.ratio || 0).toFixed(4)} tk/char）`);
  if (c.watermark > 0) {
    rows.push(`压缩水位线 ${fmtTok(c.watermark)}（判定值 ${fmtTok(c.guarded)}，`
      + (c.guarded >= c.watermark ? '已触线，下一轮会压缩' : `余量 ${fmtTok(c.watermark - c.guarded)}`) + '）');
  }
  rows.push(`参与上下文 ${c.messages} 条 · 相位 ${c.phase === 'measured' ? '本轮实测回传' : '发请求前预测'}`);
  if (c.estimated) rows.push('整段按密度估算：还没有 provider 回传的 usage 基线');
  return rows.join('\n');
}
function renderCtx() {
  const box = $('#ctx');
  if (!box) return;
  const c = state.ctx;
  const bar = (w) => `<span class="ctx-bar"><i class="ctx-fill" style="width:${w}%"></i></span>`;
  if (!c) {
    box.className = 'ctx na';
    box.title = '本会话还没有上下文快照：跑一轮后显示真实占用';
    box.innerHTML = `<span class="ctx-lb">上下文</span><span class="ctx-pct">—</span>${bar(0)}`;
    return;
  }
  const p = ctxPct(c);
  if (p < 0) {
    // 未声明窗口：给绝对值，不猜百分比
    box.className = 'ctx na';
    box.title = ctxTip(c) + '\n模型未声明上下文窗口，只显示绝对 token 数';
    box.innerHTML = `<span class="ctx-lb">上下文</span><span class="ctx-pct">${fmtK(c.used)}</span>${bar(0)}`;
    return;
  }
  box.className = 'ctx' + (ctxCls(p) ? ' ' + ctxCls(p) : '');
  box.title = ctxTip(c);
  // 进度条夹到 100%，文字用真值——超线也得看得见（夹成 100% 会把"已超"和"刚好"混为一谈）
  box.innerHTML = `<span class="ctx-lb">上下文</span>`
    + `<span class="ctx-pct">${c.estimated ? '~' : ''}${Math.round(p)}%</span>`
    + `${bar(Math.min(100, p))}`
    + `<span class="ctx-tok">${fmtK(c.used)}/${fmtK(c.limit)}${c.estimated ? ' <span class="ctx-est">估</span>' : ''}</span>`;
}


export { CTX_BAD, CTX_WARN, ctxChip, ctxCls, ctxPct, ctxTip, fmtK, renderCtx };
