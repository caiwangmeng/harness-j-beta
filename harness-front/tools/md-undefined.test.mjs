/* 代码块高亮"逐字符 undefined"回归测试（零依赖，node 直接跑）
 *
 * 守的是用户实报的现象：回复里 ```markdown / ```json 代码块渲染成一串 undefined 夹缝文本。
 * 根因在 js/md.js 的 hl()：COMMENT 表缺失该语言时 cmt='' 被拼进正则首组，变成空捕获组 ()，
 * 在每个位置零宽命中 → str/id/num 全 undefined → return id 把 "undefined" 字符串注入正文。
 * 触发条件是围栏标签写了完整名（markdown/json/toml）——写 md 会被 ALIAS 映射成 '' 提前返回，
 * 所以这个 bug 只在 Agent 输出完整语言名时必现，手写 ```md 反而正常。
 *
 * 跑法：node tools/md-undefined.test.mjs
 */
import fs from 'fs';
import os from 'os';
import path from 'path';
import { fileURLToPath } from 'url';

const HERE = path.dirname(fileURLToPath(import.meta.url));
const H5 = path.resolve(HERE, '..', 'harness-h5');
// 落点走 os.tmpdir()（可被 $HARNESS_TMP_DIR 覆盖）：写死 /tmp 在别的机器上未必可写，
// macOS 上它还是 /private/tmp 的软链，与后端脚本的目录对不上。
// 刻意内联而不 import 同目录的 CJS h5-env.js —— ESM 载入 CJS 的具名导出跨 node 版本不稳。
const TMP = (() => {
  const d = path.join(process.env.HARNESS_TMP_DIR || os.tmpdir(), 'harness', 'h5-tools', 'md-undefined');
  fs.mkdirSync(d, { recursive: true });
  return d;
})();

let pass = 0, fail = 0;
const ok = (name, cond, extra = '') => {
  if (cond) { pass++; console.log('  PASS ' + name); }
  else { fail++; console.log('  FAIL ' + name + (extra ? ' :: ' + extra : '')); }
};

// md.js 只 import state.js 的 $（模块图求值时碰 document），剥掉依赖以便 node 直跑
const src = fs.readFileSync(path.join(H5, 'js/md.js'), 'utf8')
  .replace(/^import .*$/gm, ''); // 文件自带 export 列表，勿再追加（会撞重复导出）
const mod = path.join(TMP, 'md.js');
fs.writeFileSync(mod, src);
const { md, hl } = await import('file://' + mod);

console.log('md.js 高亮 undefined 回归');

// 1. 曾必现的语言：无注释规则 / 未收录，且围栏名是完整写法
const LANGS = ['markdown', 'json', 'toml', 'yaml', 'dockerfile', 'unknown-lang', ''];
const SNIP = '## 二、网络（联网前必读）\n`curl -x "$https_proxy" -w %{http_code}` A1 **bold** 883字符\n';
for (const L of LANGS) {
  const r = hl(SNIP, L);
  ok('hl 无 undefined: ' + (L || '(空标签)'), !r.includes('undefined'));
}

// 2. 整篇渲染：表格 + markdown 围栏（原报错形态）
const doc = ['| 段 | 字符 |', '|---|---|', '| 一、平台 | 628 |', '',
  '```markdown', '## 网络', 'bash 里 curl 默认直连 -x "$https_proxy"', '```', '',
  '1. 每轮都用得上；', '2. 懒加载拿不到；'].join('\n');
const html = md(doc);
ok('md() 整篇无 undefined', !html.includes('undefined'));
ok('markdown 围栏仍被识别为代码块', html.includes('<span class="lang">markdown</span>'));
ok('表格未退化成 undefined 段落', html.includes('<table>'));

// 3. 反向：有注释/关键字规则的语言不能被修坏（占位符不能吞掉正常高亮）
ok('sh 注释仍高亮', hl('# 注释\nexport x=1', 'sh').includes('t-com'));
ok('java 关键字仍着色', hl('public class Foo {}', 'java').includes('t-kw'));
ok('java 类型仍着色', hl('public class Foo {}', 'java').includes('t-type'));
ok('json 字符串仍高亮', hl('{"a":"b"}', 'json').includes('t-str'));
ok('js 行注释仍高亮', hl('// hi\nconst a = 1', 'js').includes('t-com'));
ok('数字仍着色', hl('const a = 12', 'js').includes('t-num'));

// 4. 兜底分支不该影响正常字符：普通文本原样透传
ok('纯中文块不被注入标签', hl('一二三、网络', 'markdown') === '一二三、网络');

console.log(fail ? `\nFAIL ${fail} / pass ${pass}` : `\nPASS ${pass} / fail 0`);
process.exit(fail ? 1 : 0);
