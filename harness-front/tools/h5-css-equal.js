/* CSS 拆分的确定性判据：比对「浏览器解析到的规则序列」。
 *
 * 为什么不只看文件文本：拆分真正可能破坏的是层叠 —— 同名规则谁在后、@media 块的位置、
 * !important 竞争关系。而这些最终都体现在 document.styleSheets 里按加载顺序排列的 cssRules 上，
 * 直接读它比截图/量几何稳定得多：几何要等异步渲染与贴底动画跑完，两轮采样就能差出十几个节点
 * （h5-css-check.js 实测如此），而规则序列与渲染时机无关，同一套样式必然给出同一份答案。
 *
 * 判据：拆分前的单文件规则序列（除 done.css 的新增部分）必须与多文件版逐条一字不差。
 *
 * 基线样式表按下列顺序取（与 h5-equiv.js 取 h5-pre-split tag 同一套思路）：
 *   1) 命令行第 2 参给的文件路径；
 *   2) git tag {@code h5-css-split} 里的 harness-h5/style.css（提交本次改动后仍可跑）；
 *   3) HEAD 里的 style.css（本次提交之前，这一条就能命中）。
 * 都取不到就明确报错 —— 校验拿不到基线时必须失败，不能"没得比所以通过"。
 * 跑法：node tools/h5-css-equal.js [baselineCss] [newRoot=../harness-h5] */
const fs = require('fs');
const path = require('path');
const { execFileSync } = require('child_process');

const NEW = path.resolve(process.argv[3] || path.join(__dirname, '../harness-h5'));
// argv[2] = 基线 css（可省，省了就从 git 取）；argv[3] = 被测前端目录（一般不用改）
const BASE_ARG = process.argv[2] && fs.existsSync(path.resolve(process.argv[2]))
  ? path.resolve(process.argv[2]) : null;
const GIT_ROOT = path.resolve(__dirname, '../..');
const say = (m) => process.stderr.write(m + '\n');

/** 取拆分前的 style.css 原文（三条兜底，见文件头）。 */
function loadBaseline() {
  if (BASE_ARG) return { src: BASE_ARG, css: fs.readFileSync(BASE_ARG, 'utf8') };
  const tries = [
    ['tag h5-css-split', 'git show h5-css-split:harness-front/harness-h5/style.css',
      ['show', 'h5-css-split:harness-front/harness-h5/style.css']],
    ['HEAD', 'git show HEAD:harness-front/harness-h5/style.css',
      ['show', 'HEAD:harness-front/harness-h5/style.css']],
  ];
  for (const [label, cmd, args] of tries) {
    try {
      const css = execFileSync('git', args, { cwd: GIT_ROOT, maxBuffer: 1 << 24 }).toString('utf8');
      if (css.trim()) return { src: label + '（' + cmd + '）', css };
    } catch (e) { /* 该基线不存在，试下一条 */ }
  }
  return null;
}

/* 零依赖的极简 CSS 分词器：把一张表拆成 [{selector, body}] 的有序序列。
 * 只处理本仓库实际用到的构造：注释、@规则（含嵌套 @media）、普通规则、字符串里的花括号。
 * 刻意不复述浏览器语义 —— 这里要的是「两侧用同一把尺子量同一份文本」，尺子本身简单即可信。 */
function parse(css) {
  const out = [];
  let i = 0, n = css.length;
  const skipWs = () => { while (i < n && /\s/.test(css[i])) i++; };
  while (i < n) {
    if (css.startsWith('/*', i)) { const e = css.indexOf('*/', i + 2); i = e < 0 ? n : e + 2; continue; }
    skipWs();
    if (i >= n) break;
    if (css.startsWith('/*', i)) continue;
    if (css[i] === '@') {
      // @规则：@media/@supports 带块，@import/@charset 带分号
      const brace = css.indexOf('{', i);
      const semi = css.indexOf(';', i);
      if (brace >= 0 && (semi < 0 || brace < semi)) {
        const prelude = css.slice(i, brace).trim().replace(/\s+/g, ' ');
        let d = 0, j = brace;
        for (; j < n; j++) {
          if (css[j] === '{') d++;
          else if (css[j] === '}') { d--; if (d === 0) { j++; break; } }
        }
        const inner = css.slice(brace + 1, j - 1);
        out.push({ at: prelude, children: parse(inner) });
        i = j;
        continue;
      }
      const e = semi < 0 ? n : semi;
      out.push({ stmt: css.slice(i, e + 1).trim().replace(/\s+/g, ' ') });
      i = e + 1;
      continue;
    }
    // 普通规则：选择器 + { 声明块 }
    const brace = css.indexOf('{', i);
    if (brace < 0) break;
    const selector = css.slice(i, brace).replace(/\/\*[\s\S]*?\*\//g, '').trim().replace(/\s+/g, ' ');
    let d = 0, j = brace, q = null;
    for (; j < n; j++) {
      const c = css[j];
      if (q) { if (c === '\\') { j++; continue; } if (c === q) q = null; continue; }
      if (c === '"' || c === "'") { q = c; continue; }
      if (c === '{') d++;
      else if (c === '}') { d--; if (d === 0) { j++; break; } }
    }
    const body = css.slice(brace + 1, j - 1).replace(/\/\*[\s\S]*?\*\//g, '').trim().replace(/\s+/g, ' ');
    out.push({ selector, body });
    i = j;
    skipWs();
  }
  return out;
}
const flat = (rules, prefix) => rules.flatMap((r) => (r.at
  ? flat(r.children, (prefix ? prefix + ' ' : '') + r.at + ' {')
  : [r.selector ? (prefix ? prefix + ' ' : '') + r.selector + ' { ' + r.body + ' }' : (prefix ? prefix : '') + r.body]));

/** 从 index.html 里按出现顺序取出样式表，串成"浏览器看到的规则序列" */
function sequence(root) {
  const html = fs.readFileSync(path.join(root, 'index.html'), 'utf8');
  const hrefs = [...html.matchAll(/<link[^>]+rel=["']?stylesheet["']?[^>]*href=["']([^"']+)/g)]
    .map((m) => m[1].split('?')[0]);
  const files = [];
  for (const h of hrefs) {
    const f = path.join(root, h);
    if (!fs.existsSync(f)) throw new Error('index.html 引用了不存在的样式表: ' + h);
    files.push({ h, css: fs.readFileSync(f, 'utf8') });
  }
  return { files, seq: files.flatMap((f) => flat(parse(f.css), '')) };
}

const ORDER = ['base', 'sidebar', 'topbar', 'timing', 'stream', 'message', 'card', 'composer',
  'markdown', 'tool', 'side-ops', 'floating', 'fold', 'rail'];

(async () => {
  let fail = 0;
  const base = loadBaseline();
  if (!base) {
    say('✗ 取不到拆分前的 style.css（传文件路径，或打一个 tag：git tag h5-css-split && git push --tags）');
    process.exit(2);
  }
  const A = { css: base.css, files: [{ h: 'style.css', css: base.css }] };
  const B = sequence(NEW);               // css/*.css
  say('基线：' + base.src + '，' + A.css.split('\n').length + ' 行');

  /* 1) 切片文件必须逐字节等于原文件的行段（文本层证据） */
  /* 先剥掉结尾换行再 split：否则 "…}\n" 会多出一个空串元素，把 895 行的文件数成 896，
     于是"覆盖到最后一行"永远被判成没覆盖完。与拆分脚本同一口径。 */
  const lines = A.css.replace(/\n$/, '').split('\n');
  let cursor = 1;
  for (const name of ORDER) {
    const raw = fs.readFileSync(path.join(NEW, 'css', name + '.css'), 'utf8');
    const m = raw.match(/由 style\.css 拆分而来（原第 (\d+)-(\d+) 行/);
    if (!m) { say(`✗ css/${name}.css 头部缺少来源行号标注`); fail++; continue; }
    const a = Number(m[1]), b = Number(m[2]);
    if (a !== cursor) { say(`✗ css/${name}.css 起点 ${a} ≠ 期望 ${cursor}（切片必须首尾相接，不许跳读）`); fail++; }
    const body = raw.slice(raw.indexOf('*/') + 2).replace(/^\n/, '');
    const want = lines.slice(a - 1, b).join('\n');
    // 刻意不做 trim/归一化：拆分脚本对每个文件写的是 slice(...).join('\n') + '\n'，
    // 所以还原原文时应去掉这一个换行。允许"末尾空白差不多就行"会同时放过
    // 漏搬最后一行和多塞空行两类真问题。
    const eq = body === want + '\n' || body === want;
    say(`${eq ? '✓' : '✗'} css/${name}.css  L${a}-${b} ${eq ? '与原文件逐字节一致' : '与原文件有出入'}`);
    if (!eq) fail++;
    cursor = b + 1;
  }
  if (cursor !== lines.length + 1) { say(`✗ 切片未覆盖全文（止于 ${cursor - 1}，共 ${lines.length} 行）`); fail++; }
  else say(`✓ ${ORDER.length} 个切片首尾相接覆盖 style.css 全部 ${lines.length} 行`);

  /* 2) 规则序列必须与单文件版一字不差（层叠层证据：顺序/覆盖/@media 位置） */
  const legacySeq = flat(parse(A.css), '');
  const onlyNew = B.seq.slice(legacySeq.length);
  const modSeq = B.seq.filter((r) => !onlyNew.includes(r) || legacySeq.includes(r));
  const cmpA = legacySeq, cmpB = B.seq.slice(0, legacySeq.length);
  let diff = 0;
  for (let i = 0; i < Math.max(cmpA.length, cmpB.length); i++) {
    if (cmpA[i] === cmpB[i]) continue;
    diff++;
    if (diff <= 6) say(`✗ 规则 #${i} 序列不同\n    单文件: ${(cmpA[i] || '(缺)').slice(0, 130)}\n    多文件: ${(cmpB[i] || '(缺)').slice(0, 130)}`);
  }
  say(`${diff === 0 ? '✓' : '✗'} 浏览器侧规则序列：单文件 ${cmpA.length} 条 vs 多文件前 ${cmpB.length} 条，逐条一致=${diff === 0}`);
  if (diff) fail++;
  /* 3) 多出来的规则只能来自新增域（done.css），不许有规则在拆分中丢失或凭空多出 */
  const extra = B.seq.length - legacySeq.length;
  const doneRules = flat(parse(fs.readFileSync(path.join(NEW, 'css/done.css'), 'utf8')), '');
  const okExtra = extra === doneRules.length && B.seq.slice(legacySeq.length).every((r, i) => r === doneRules[i]);
  say(`${okExtra ? '✓' : '✗'} 末尾多出 ${extra} 条规则，全部来自新增域 done.css（${doneRules.length} 条）${okExtra ? '' : ' → 有规则丢失或错位'}`);
  if (!okExtra) fail++;

  say(`\n===== ${fail === 0 ? 'PASS ✅ CSS 模块化：文本切片与浏览器解析的规则序列均零变化' : 'FAIL ❌ 见上，逐条修'} =====`);
  process.exit(fail === 0 ? 0 : 1);
})().catch((e) => { say('FAILED ' + (e && e.stack || e)); process.exit(2); });
