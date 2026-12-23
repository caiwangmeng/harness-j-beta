<!-- 存档：harness-package/SKILL.md 在 2026-12-22 正文切分前的完整原文（601 行 / 约 16.7k token）。
     用途是回退与对照，不参与执行、也不进交付包（文档/ 任何模式都不进包）。
     切分记录见同目录 20261222_技能上下文治理-正文切分与结构护栏.md 。
     注意：本文件名刻意不是 SKILL.md，否则会被 read_skill 的技能扫描误认成一个技能。 -->
---
name: harness-package
description: 把 harness-j-beta monorepo（含 harness-j 与 harness-front 两个子工程）的源码打成一个 zip 交付包（**以 .gitignore 为唯一事实源：凡 git 认为被 ignore 的文件一律不进包**，自动剔除 target/.git/.idea/node_modules/.harness 等构建产物、本地状态，以及 IDE/Maven 插件生成的中间产物如 dependency-reduced-pom.xml；压缩前有一道"暂存目录==git未忽略清单"的严格对账护栏，不一致则不出包；默认剔除含明文密钥的 config/harness.conf 与 config/harness.json、个人私密目录 self/（内部文档 + 飞书 app_secret）、以及内部过程文档目录 harness-j/文档/（2026-12-22 起用户明确要求不打包，-k 亦不放行），只保留 *.example 模板；按本地工作区打包，结束时输出精简结论——成功与否、最新改动时间、未提交/未 push、内置自检 PASS/FAIL、待确认项，并在新包校验通过后删除历史 zip、只保留最新这一个）。当用户要求"打包源码/出交付包/打zip/发版包/harness-j-beta 打包"时使用。
---

# Harness 源码打包

一条命令把 `~/soft/ai/harness-j-beta` monorepo——`harness-j`（Java 多模块）与 `harness-front`（前端）
两个子工程——的源码收进同一个 zip（包顶层是单个 `harness-j-beta/` 目录，与仓库结构一致）。
2026-12-18 起两个子工程不再是独立 git 仓库，git 比对以 monorepo 为准。
自检已内置在脚本里（同目录 `selfcheck.py`），**默认不需要你再手工跑验证命令**——读脚本输出即可。

## 回报格式（2026-12-18 起，必须遵守）

脚本末尾**直接吐一段 Markdown 交付卡片**（标题/粗体/行内代码/引用块都是 harness-h5 的
`.md` 渲染器会上色的语法）。你的活是**原样转述它**，不要再自己排版：

```markdown
## ✅ 打包完成

**`/Users/apple/soft/ai/dist-src/harness-src-<ts>.zip`** — 1.2M · 369 文件 · 自检 11/11 全通过

- 最新改动 2026-12-18 13:59:05  harness-j-beta/harness-front/harness-h5/js/fold.js
- git：harness-j-beta 未提交 5 未 push 0
- AGENTS.md：全局 AGENTS.md 已随包置于顶层（与工程目录同级，3401 字节，sha256 f9ce77876871，源 `~/.harness/config/AGENTS.md`）
- 清理：已删 1 个历史包(harness-src-….zip)；… 仅剩 harness-src-….zip

> ⚠️ 未提交改动已随工作区打进包（对方 clone 仓库拿不到）：`a.js, b.js, c.js 等 5 项`
> 要可复现的交付包就先 commit（需要时 push）再重跑本脚本；自用备份可忽略。
```

三条硬性规则：

1. **PASS 不逐行播报**。全通过时卡片里只有"自检 11/11 全通过"这一处数字，
   **不要**再补"密钥剔除 PASS、私密目录 PASS、文档剔除 PASS、AGENTS.md PASS、中文名编码 PASS…"——用户明确说过这些是噪音
   （旧版曾逐项输出 PASS，2026-12-18 改掉）。自检脚本也已停止逐项打印 PASS。
   项数随口径浮动：默认带全局 AGENTS.md 时是 **11** 项；用 `-A` 或源文件不存在时该项跳过，显示 10/10，属正常。
（12-22 把"覆盖"从逐工程 1 项改成全局 1 项、加了压缩前的 `check-stage.py` 护栏，
并新增 **`文档剔除`** 一项（`harness-j/文档/` 不再进包，见"内部文档目录 `文档/`"一节），
所以总数从 10 → **11**——`check-stage.py` 护栏不占自检项，它失败直接走 `die()` 出 `## ❌ 打包失败`。）
2. **FAIL 才展开，且必须接着排查**。标题会变成 `## ❌ 打包有问题（自检 N 项未过）`，
   下面每个失败项一行 `- ❌ 自检 <项名>：<原因>`；照抄并修，不要原样丢给用户了事。
   主动中止路径（无工程目录 / target 残留 / 密钥残留 / self 残留）由 `die()` 打成
   `## ❌ 打包失败` + `**打包结果 : FAIL** — 原因`。
3. **成败判定只认字面量** `打包结果 : OK` / `打包结果 : FAIL`（它嵌在卡片里，
   OK 只在 `unzip -t` 通过后出现）。别凭"目录里像是生成了文件"下结论。

卡片里另外四行是固定必报项：**最新改动**（包内 mtime 最新的源码文件，不含脚本自写的
MANIFEST.txt，也不含随包拷贝的 AGENTS.md，比 git 提交时间更贴近"打进去的确实是手上这份"）、
**git 状态**（按工程给出未提交/未 push 计数）、**AGENTS.md**（全局约定文档是否随包、字节数与
sha256，见"全局 AGENTS.md"一节）、**清理**（删了哪几个历史包、留下的是哪个路径，见"产物留存"）。

`> 引用块`是唯一允许自由文字的地方：未提交/未 push 的影响、是否先 commit+push 重打、
用了 `-k` 时的"禁止外发"声明。全干净时它写"需确认：无…"。

### 为什么用 Markdown 而不是 ANSI 颜色

别给脚本加 `\033[32m` 之类转义码——harness-h5 的 bash 工具输出走
`stripAnsi()` + 纯文本转义（`harness-front/harness-h5/js/tool.js`、`js/md.js`），
ANSI 会被**剥掉**，颜色只在我回复**正文**的 Markdown 里生效。所以脚本自己吐 md 语法、
我原样转述，才是端到端上色的唯一通路。可用的着色手段（h5 已实现的子集）：
`## 标题`（紫）、`**粗体**`（橙）、`` `行内代码` ``（绿）、`> 引用`（黄边）、
`- [x]`（绿勾）、表格。h5 代码**不因本技能而改**，只能用已有的。

## 忽略口径：白名单 = git 未忽略清单（2026-12-22 起，核心机制）

**凡是 git 认为被 ignore 的文件，一律不进包。** `.gitignore` 是唯一事实源，新增忽略项自动生效，
不需要改脚本、也不需要 Agent 参与判断。

### 为什么不再是纯黑名单

旧做法手写一串 `--exclude`（`target`/`.idea`/`*.class`…），**漏一条就泄漏一次**。
2026-12-22 实测抓到一起真实泄漏：包内带着
`harness-j-beta/harness-j/config/harness.conf.bak-20261219-1101`（含明文密钥的配置备份）。
根因是仓库 `.gitignore` 写的是 `*.bak*`，而脚本只有 `*.bak`——后缀对不上就挡不住。
这类"人的模式清单永远比现实少一条"的问题，靠黑名单修不完。

### 机制（三段式，顺序即优先级，rsync 先匹配先赢）

```
allow 清单 = git -C <工程> ls-files -c -o --exclude-standard -z
rsync 参数 = --exclude=<EXCLUDES>     # 硬否决：用户 -x、密钥、私密目录，能在 allow 内再收窄（只减不加）
           + --include-from=<白名单>   # allow 里的文件 + 它们的**各级父目录**
           + --exclude='*'            # 兜底：不在白名单里的一律不进
```

- `-c` 已跟踪 / `-o` 未跟踪（含新写的源码）/ `--exclude-standard` 应用**全部** gitignore 层级
  （仓库根 + 各级子 `.gitignore` + `core.excludesFile` + `.git/info/exclude`）。
- 打包口径仍是"工作区当前状态"（见下一节）：未提交、未跟踪的真源码**照常进包**，
  白名单挡的只是"被 git 忽略的东西"。两件事别混。
- 实现拆在 `scripts/mk-inc.py`（清单→规则）与 `scripts/check-stage.py`（压缩前对账护栏）。

### 六条实现红线（每条都是本机实测踩过或验证过的，改脚本前必读）

1. **必须 `-z`（NUL 分隔），不能按行读。** `git ls-files` 对非常规文件名会加引号+八进制转义
   （实测 `d\back.java` 输出成 `"d\\back.java"`）。旧写法配 `sed '/^"/d'` 会把这种行**直接丢掉**
   = 真源码静默漏打。`-z` 给的是原始字节，与 `core.quotepath` 无关，中文名也一并解决。
2. **白名单必须包含各级父目录。** rsync 先匹配先赢，只列文件本身时它的祖先目录会先撞上
   `--exclude='*'` 被剪枝，永远走不到文件那层（实测：漏写 `/proj/` 后连普通文件都 MISS）。
3. **`--include-from` 文件里绝不能混放 exclude 模式。** 该文件**每一行都是 include**——
   把 `target` 写进去等于放行整棵 `target/` 树（实测翻车成 2876 个文件，比不过滤还多）。
   排除必须走命令行 `--exclude`，且排在 `--include-from` **之前**。
4. **转义只转 `* ? [ ]`，`#` 和 `\` 不转。** 本机 rsync 2.6.9 实测：`[br]` 不转义会被当字符类
   （MISS）、转义后 HIT；而 `a#hash.md` 原样写 HIT、写成 `a\#hash.md` 反而 MISS（注释只在行首
   生效，我们的规则都以 `/` 开头）；`d\back.java` 规则里写 1 个 `\` 即 HIT，写 `\\` 就 MISS。
5. **`-k` 必须往 allow 里补密钥文件。** `harness.conf`/`harness.json` 本身就被 `.gitignore` 忽略，
   天然不在 allow 里；只把它们从 `EXCLUDED_USED` 摘掉**不够**，白名单照样挡住 → `-k` 静默失效
   （实测加白名单当场就失效了）。故有 `append_secret_allow`，且它必须排在 `build_rules` **之前**。
6. **用户 `-x` 必须同步作用到 allow 清单。** 否则 `-x config` 把 allow 内的文件挡在包外，
   护栏 4 拿原始 allow 当基准 → 判"漏打 1"**中止整个打包**，把用户主动的收窄说成交付失败
   （实测踩过）。现在把生效后的排除写进 `$WORK/excl` 交给 `mk-inc.py`，复刻 rsync 语义过滤
   （裸名=匹配任一段、`/` 锚定 transfer root、`*` 不跨 `/`，均已实测）。
   12-22 补：该复刻原先会把带**尾斜杠**的模式（`文档/`）切成空尾段而匹配不上 → 已剥尾斜杠，
   细节与代价见"`文档/`"一节第 3 条。

### 护栏 4 与自检「覆盖」项

- **护栏 4（压缩前，`check-stage.py`）**：暂存目录文件集合必须严格等于最终 allow 清单，
  不等就 `die` → 不生成包、**不动历史包**。必须在压缩前：`selfcheck.py` 跑在 `unzip -tq` 之后，
  那时脏包已落盘，紧跟的"只留最新包"清理块会照样删掉用户上一个干净包——等于用一次失败交付
  换掉唯一可用产物。
- **自检「覆盖」项升级为双向严格比对**（旧的是逐工程单向只比漏打）：`漏打` 与 `白名单外混入`
  都判 FAIL。新口径天然不含"被忽略的已跟踪文件"，所以旧版为 `dependency-reduced-pom.xml`
  准备的 GEN_PATTERNS 豁免在这项里已不再是必需（保留是为退化路径服务，见下）。
- **退化路径**：工程不是 git 仓库（取不到清单）→ 该工程退回纯黑名单口径，卡片里明确告警
  `以下工程不是 git 仓库、取不到 .gitignore 清单，只能按内置黑名单打包`；护栏 4 对它输出
  `SKIP` 放行（否则非 git 工程永远打不出包），自检「覆盖」同时退回旧的单向比对。
  **全部**工程都非 git 时 `allow.pkg` 为空 → 判 SKIP，**绝不能**判成"该打 0 个文件"，
  那会把正常打进的文件全说成"白名单外混入"（实测踩过）。

### 维护指引

- 想让某文件进/出包：**改仓库的 `.gitignore`**，不要改脚本的 `EXCLUDES`。新脚本自动跟随。
- **唯一的例外是"git 跟踪着、但交付方不想要"的东西**（12-22 的 `harness-j/文档/` 就是这类：
  35 个已跟踪的迭代纪要，`.gitignore` 拿它没办法，因为**它本来就该在仓库里**）。
  这种才动 `EXCLUDES`，且必须按"`EXCLUDES` + 对应目录变量 + `selfcheck.py` 项"三处同步，
  并在 MANIFEST 里把差额解释清楚（见"内部文档目录 `文档/`"一节）——
  漏掉第三处不会静默出错，护栏会当场 FAIL，这是刻意的。
- 怀疑漏打/多打：看卡片 `覆盖` 行的 `allow=N 包=M`，或 `MANIFEST.txt` 的
  `allow :` / `stage :` 两行，不要自己拿 `git status` 的总数去推断。
  **12-22 起 `allow :` 报的是"最终该打数"（已与 `stage :` 相等）**，
  括号里才列 `git 未忽略 N - 被硬否决挡掉 M`；比对时别拿那个 N 当基准去喊漏打。
- **禁止**为了"让某个本地产物进包"而放宽白名单。真有这种需求（如随仓库分发的 vendor jar）
  应该在 `.gitignore` 里用 `!lib/*.jar` 之类显式反选，让它先变成"git 没忽略"。

## 打包口径：以本地工作区为准（必须遵守）

- **默认打的是磁盘上的工作区当前状态**，不是 `HEAD`、也不是远端。用户说"打包最新的源码"时，
  就是要手上这份正在改的代码，**不要**为了"干净"而先 `git stash` / `git checkout` / 要求提交。
- 因此包内容可能与仓库不一致。脚本会自动检测并区分两类偏差：
  - **未提交**：`git status` 里那些**确实被打进包**的文件（含未跟踪的新文件、以及被删掉的文件）。
  - **未 push**：`@{u}..HEAD` 领先的提交；若该仓库没有上游分支，则整条分支都算未 push，会如实说明。
- **Agent 义务**：把 `需确认` 段转达给用户，并给出后续选项：直接交付（自用/对方能拿到工作区）
  ／先 `commit`+`push` 再重打（要能 clone 复现的交付包）。
  脚本已把结论写进 `MANIFEST.txt` 的 `state:` 行，回报时可用它佐证。
- 反例提醒：工作区"脏"不等于包内容有偏差。`.harness/`、`.DS_Store`、`target/` 等被 exclude 剔除的
  路径会让 `git status` 报 dirty，但没进包——脚本已按"是否在暂存目录里存在"过滤掉这类噪音，
  不要自己再拿 `git status` 的总数去吓用户。

## 中间产物：默认不打包、也不提示用户（2026-12-15 起，必须遵守）

IDE / Maven 插件生成的东西**不是人写源码**，一律不进包，且**不要为它们向用户提问或写说明**
（历史上 `dependency-reduced-pom.xml` 曾被当成"需要你确认的多打项"汇报，那是错的）。

- 脚本里 `GEN_PATTERNS=(…)` 集中维护这些模式，并在 rsync 排除后拼进 `EXCLUDES`：
  `dependency-reduced-pom.xml`（maven-shade-plugin）、`.flattened-pom.xml`（flatten-plugin）、
  `release.properties` / `*.versionsBackup`（release-plugin）、`nb-configuration.xml` / `nbactions.xml`（NetBeans）、
  `.classpath` / `.project` / `.factorypath`（Eclipse）、`gradle-app.setting`、`*.orig` / `*.rej` / `*.swp` / `*.pyc`。
- **12-22 起这些模式的角色变了**：主口径已经是"git 未忽略白名单"（见"忽略口径"一节），
  这些文件早被 `.gitignore` 覆盖、天然进不了包，`GEN_PATTERNS` 退居**第二道保险**——
  只在工程不是 git 仓库、退回纯黑名单时才起作用。所以：
  - 自检「覆盖」项（新口径）**不再需要**为 `dependency-reduced-pom.xml` 做豁免；
    旧文档里"git 比包多 1 是正常的"那句已失效——该文件已于 12-22 `git rm --cached`
    移出索引（commit `19ed911`），现在 `git ls-files` 里根本没有它。
  - 日后发现新形态生成物：**首选改仓库 `.gitignore`**（新脚本自动跟随，无需改代码）；
    只有确实想给非 git 工程也兜住时，才加进 `GEN_PATTERNS`。

## 密钥口径：config 只打 example，源文件不进包（2026-12-08 起，必须遵守）

- `harness-j/config/harness.conf` 与 `harness.json` 内含**明文密钥/token**（已被 gitignore，但会躺在工作区里）。
  它们已进默认 EXCLUDES，因此默认交付包**零密钥**，包内只保留可读模板：
  `harness.conf.example`、`harness.json.example`、`harness.sh`、`config/.gitignore`。
- 12-22 起还有**白名单这道更强的闸**：`config/.gitignore` 里被忽略的一切（含 `harness.conf.bak-20261219-1101`
  这类带时间戳的备份、`*.local.conf`）都不在 allow 清单里，压根不会被复制——不再依赖我们
  有没有猜到它的文件名形态。**不要**把这类文件手工塞回 allow。
- 排除用的是 rsync 的**整文件名精确匹配**，所以 `harness.conf` **不会**误伤 `harness.conf.example`
  （若写成 `harness.conf*` 就会连模板一起干掉——别这么改；`保留模板` 自检正是为兜这个错）。
  唯一要留意的是 `*.bak` 匹配不到 `*.bak-20261219-1101`，故黑名单项已改成 **`*.bak*`**。
- 用户明确要"**自用备份，连密钥一起打**"时才用 `-k` / `--keep-secrets`；脚本会打印
  `==== 已按要求保留真实配置（-k）` 并在 `MANIFEST.txt` 写 `secrets : … 禁止外发`。
  **这条结论必须出现在 `需确认` 里**：带 `-k` 的包不得发给外部人员。
  `-k` 时自检的 `密钥剔除` 显示 `PASS  N/A（-k 显式保留…）`，`覆盖` 也不会因这两个文件判 FAIL。
- 护栏：默认模式下若暂存目录里仍出现 `harness.conf`/`harness.json`（说明排除规则被改坏），
  脚本直接以 `打包结果 : FAIL` 中止，而非仅仅告警。

## 私密目录 `self/`：任何模式都不进包（2026-12-20 起，必须遵守）

monorepo 根 `harness-j-beta/self/` 是**个人本地目录**（`.gitignore` 里写的是 `/self/`），内容不是源码：

- `self/清库与清日志-风险评估-20261219.md` —— 内部架构/运维风险评估文档（30KB）。
- `self/feishu/feishu_config.json` —— **明文 `app_id` / `app_secret`** 与 allowlist，属第三方凭证。

三条口径：

1. **默认剔除**：`EXCLUDES` 里有 `'/self'`（带前导斜杠 = 只匹配 transfer root 第一层，
   不会误伤任意深层同名路径；2026-12-20 实测 `git ls-files` 中无路径段等于 `self` 的文件）。
2. **`-k` 也不放行**：`-k` 的语义只是"保留 harness.conf/harness.json 供自用备份"，
   不等于"把个人笔记和第三方 app_secret 一起塞进交付物"。因此 `self` **不在** `SECRET_PATTERNS` 里
   （摘出去就等于放行）。将来真要做"完全自用整机备份"，那是另一个脚本的活，别放宽这里。
3. **两道硬护栏，改坏必炸**（这是重点——`self/` 不在 git 索引里，
   selfcheck 的 `覆盖` 项只比 `git ls-files` 找漏打，**永远发现不了它被多打**）：
   - shell 侧护栏 3：暂存目录 `find -maxdepth 3 -type d -name self` 命中即 `die` →
     `**打包结果 : FAIL** — 暂存目录仍含私密目录（…）`（已实测：把 `'/self'` 改成无效模式后确实中止，且不产出包、不清历史包）。
   - python 侧新增自检项 **`私密目录`**：包内命中正则 `(^|/)self/` 即 FAIL，
     报 `内部/凭证文件混入: …`。全通过时总数因此从 8 项变 **9 项**（12-21 加 `AGENTS.md` 项到 10、12-22 加 `文档剔除` 项到 **11**；现状以「回报格式」第 1 条为准）。
- 日后发现新的私密目录（如 `private/`、`notes/`、`secrets/`）：**加进 `PRIVATE_DIRS`**
  （并同步在 `EXCLUDES` 里加对应 `'/名字'`），重打确认 `私密目录 : PASS`，不必征求用户同意。
- 但**「只是不想交付的过程文档」不要塞进 `PRIVATE_DIRS`** —— 那一项的语义是"含内部资料/明文凭证、
  泄露即事故"，卡片里的措辞也是"禁止外发"。纯文档口径请走下一节 `DOC_DIRS`，两道的 die 文案与
  自检项名不同，混用会让用户以为包里藏了凭证。

## 内部文档目录 `文档/`：任何模式都不进包（2026-12-22 起，必须遵守）

用户明确要求：`harness-j-beta/harness-j/文档/` 下的文件**都不需要打包**。

实测口径（2026-12-22）：该目录 35 个文件 / 约 500K，全部是**已跟踪**的 md ——
`历史迭代/` 下按日期归档的实施纪要（飞书接入、引擎注入治理、上下文工程迭代、可移植性改造…）、
`Harness运行时输入与产物清单.md`、`前后端联调测试.md`、`暂时不确定/`。
它们是设计与运维**过程文档，不是源码**，交付包只给代码，故与 `self/` 同级处理：默认剔除、`-k` 也不放行。

### 与 `self/` 的关键区别（决定了护栏形态不同）

| | `self/` | `文档/` |
| --- | --- | --- |
| 是否在 git 索引 | **否**（`.gitignore` 写 `/self/`） | **是**，35 个文件都跟踪着 |
| `.gitignore` 能不能解决 | 已经是忽略态 | 不能——它是真源码级跟踪的文档，改 ignore 会动仓库 |
| 靠什么挡在包外 | 白名单天然不含 + 排除 | 只能靠 `EXCLUDES` 的**硬否决排除** |
| 「覆盖」自检能否发现被多打 | **不能**（只比 allow，allow 里没它） | 能（混进来就是"白名单外混入"） |
| 因此护栏 | shell 护栏 3 是**唯一**能抓它的手段 | shell 护栏 3.5 + 自检 `文档剔除` 项，双道 |

### 四条口径

1. **排除模式写成裸名 `文档`，不是 `/self` 那种锚定式——这是实测选的，不是随手写的。**
   本机 rsync 2.6.9 的三种形态对比（用暂存目录实测）：

   | 模式 | 深层 `harness-j/文档/` | 第 0 层 `文档/` | 结论 |
   | --- | --- | --- | --- |
   | `文档`（裸名） | 挡住 | **挡住** | ✅ 选它，最宽 |
   | `/文档`（锚定） | **挡不住** | 挡住 | ❌ 文档在第 2 层，直接漏 |
   | `*/文档/` | 挡住 | **挡不住** | ❌ 看着"更严谨"，实际漏最上层 |

   `/self` 用锚定是因为 self/ 只可能在 monorepo 根、且要避免误伤深层同名包路径；
   `文档` 没有这个约束，就该用裸名（匹配**任意一段**，各级同名目录一并剔除）。
   误伤已核：本机 git 索引里**不存在**名字恰为 `文档` 的文件（`grep -x` 为 0），
   相近名 `文档-说明.md`、`README文档.md`、`新文档x/` 也都不命中（rsync 按段整段匹配、非子串）。
   日后若真要"同名**文件**保留、只排目录"，可用 `文档/`（rsync 认，护栏 4 也已能对上账），
   但别用 `*/文档/`。
2. **必须三处同步**（改一处就会当场 FAIL，属"改坏必炸"，不会静默交付）：
   `EXCLUDES` 的 `'文档'` + `DOC_DIRS=('文档')`（护栏 3.5 靠它在暂存区反查）+
   `selfcheck.py` 的 `文档剔除` 项（由 shell 经 `DOC_DIRS=` 环境变量传入）。
   实测：只把 `EXCLUDES` 改成 `文档XXX` → 压缩前 `die`
   `暂存目录仍含内部文档目录（harness-j-beta/harness-j/文档）…`，**不生成包、不清历史包**。
3. **`mk-inc.py` 的 rsync 语义复刻必须能吃下这条排除**，否则 allow 对账基准里还留着那 35 个 md
   → 护栏 4 直接报"漏打 35"中止。裸名本来就命中它的"无斜杠 → 匹配任一段"分支，所以
   **加排除时不用改 python**；但本次顺手补了一个坑：原 `pparts = pat.lstrip('/').split('/')`
   遇到带尾斜杠的模式（`文档/`）会切出一个空尾段、永远匹配不上 → 已改成
   `[x for x in pat.strip('/').split('/') if x]`（12-22 实测：改前 `文档/` 报漏打 35，改后正常 11/11）。
   代价是复刻会把"同名文件"也算成已排除，方向上属于**安全侧误报**（只会让护栏喊混入/中止，
   不会静默把该排的放进包）。
4. **`-k` 不放行**：`文档` 不进 `SECRET_PATTERNS`。`-k` 只是"保留真实 config 供自用备份"，
   不等于"把内部纪要一起塞进交付物"。实测 `-k` 包仍是 369→371 文件（只多了 harness.conf/harness.json），
   且 exclude 行照样列着 `文档`，可据此复核。

### MANIFEST 的 `allow` 行必须解释差额（12-22 实测踩过的坑）

新口径下 git 未忽略是 402、最终该打 367，差额正是被硬否决挡掉的文档。
旧文案只写"allow = git 视为未忽略 N 个"，会让人对着 `stage : 367` 以为漏打 35 而去查 bug。
现改成：

```
allow   : 367 个文件（= git 未忽略 402 个 - 被硬否决排除挡掉 35 个：见 exclude 行的 文档 与 /self 等）
docs    : 已剔除 文档/（历史迭代纪要等内部过程文档，非源码；-k 亦不放行）
```

计数由 `build_rules()` 累加全局 `ALLOW_EFF` / `ALLOW_DROP`（直接取自 `mk-inc.py` 输出的
`dropped=`，并数 `eff.<i>` 的 NUL，**不做减法推算**——推算会把"git 有、磁盘已删"和"文件名含换行被跳过"
也算成排除）。注意 `build_rules` 是**直接调用**而非 `$()` 命令替换，函数内赋值才能跨调用保留。

## 全局 `AGENTS.md`：默认随包放进顶层，与工程目录同级（2026-12-21 起）

`~/.harness/config/AGENTS.md` 是**本机 harness 的全局工作约定**（平台事实、网络代理口径、
工具使用约定等），不在任何 git 仓库里——接收方 clone 仓库拿不到它。因此本技能默认把它
**拷到包顶层**，位置与 `harness-j-beta/` 同级（zip 解出来就是 `AGENTS.md` + `harness-j-beta/` + `MANIFEST.txt`），
让对方把源码放进自己的 harness 工作区时能直接复用这套约定。

- 实现：rsync 工程之后单独 `cp -p "$AGENTS_SRC" "$STAGE/AGENTS.md"`。
  **必须 `-p`**（保留原 mtime）——否则 `newest` 行会把"刚拷贝"当成"最新改动"；即便如此
  `newest` 的扫描也已把顶层 `AGENTS.md` 与 `MANIFEST.txt` 一并排除，双保险。
- 路径可覆盖：`HARNESS_PKG_AGENTS=/path/to/AGENTS.md`；关掉它用 `-A` / `--no-agents`。
- 自检新增一项 **`AGENTS.md`**：本次应当附带时（`AGENTS_EXPECT=1`）校验包内确有 `AGENTS.md`
  且解压字节数与暂存一致（防写空/截断）。`-A` 或源文件不存在 → 该项**跳过不判**，
  所以全通过数会从 11 项回到 10 项，这是预期，不是漏检。
- `顶层结构` 项通过环境变量 `EXTRA_TOPS` 允许 `AGENTS.md` 出现在顶层，**不要**再把它
  当成"多余顶层项"排错。
- 卡片正文固定多一行 `AGENTS.md：…`（字节数 + sha256 前 12 位 + 源路径），让对方能校验完整性。
  异常态不占正文行，而是并进末尾引用块（与未提交/未 push/-k 那几条同级）：
  ① 源文件不存在 → `本次没带上全局 AGENTS.md`（提示设 `HARNESS_PKG_AGENTS`，**不 FAIL**，
     因为打包对象是源码，缺附属文档不该判交付失败）；
  ② 内容命中 `password:` / `app_secret=` / `api_token:` 之类字面量 → `疑似含凭证字面量，
     外发前请人工复核；不想带它就 -A 重打`（只告警、不阻断——全局约定文档形态由人维护）。
  正常附带时**不产生任何引用块条目**，别为了"说明带了 AGENTS.md"去刷屏。
- **它不进 `SECRET_PATTERNS`、也不受 `-k` 影响**：`-k` 的语义仍是"保留 harness.conf/harness.json"。
  2026-12-21 实测本机这份 AGENTS.md 无密钥（3401 字节 / sha256 f9ce77876871），故默认外发安全；
  但它是**人手维护的文档**，日后可能被人贴进 token——所以有上面第 ② 条告警兜底，
  交付前看到 `AGENTS.md：…` 行里的字节数突变（本机基准 3401）就顺手瞄一眼内容再发。
- 反例提醒：不要因为 `AGENTS.md` 不在 `git ls-files` 里就去改"覆盖"项的比对口径；
  覆盖检查只看工程目录内的文件（它按 `p + "/"` 前缀收敛），顶层这份拷贝天然不参与。

## 产物留存：只保留最新包（2026-12-14 起，必须遵守）

- **默认行为**：新包生成并通过 `unzip -t` 校验后，删除输出目录（默认 `~/soft/ai/dist-src`）里
  **同一命名家族**的历史 zip，该目录只剩最新这一个；结论汇成一行 `清理     : …`。
- 顺序是**先打后删**，这是硬约束，不要调换：清理块必须待在 `unzip -tq` 之后。若先删后打，
  打包中途失败（rsync/护栏/无工程目录可打包等会让 `set -e` 直接退出）就会把用户唯一的产物清空。
  实测：`bash package-src.sh -o <带旧包的目录> /nonexistent-project-xyz` → 打印
  `打包结果 : FAIL …`、退出码 1，且**旧包仍在**（die() 不会走清理块）。
- 删除范围严格受限，改脚本时别放宽：
  1. 只查 `$OUT_DIR` 第一层（`-maxdepth 1 -type f`），子目录与目录类型一律不碰；
  2. 模式由**本次包名**推导：`harness-src-20261214-143120.zip` → `harness-src-*.zip`；
     `-n` 传了不带 `-YYYYMMDD-HHMMSS` 尾巴的名字时退化为 `<名字>-*.zip`（基本匹配不到）——
     **宁可少删，也不要把 `harness-docs.zip`、别的系列、手工备份一起干掉**；
  3. 显式跳过刚生成的 `$ZIP` 自身。
  因此同目录里 `*-docs.zip`、`*.zip.bak`、中文名备份、`sub/*.zip`、与包同名的目录都不会被删（已实测）。
- 用户要**保留历史包**时用 `-K` / `--keep-old`，`清理` 行输出"按 -K 保留历史包，未做清理"。
  典型场景：要同时留"给 A 客户的版本"和"给 B 客户的版本"，或用户明确说别删旧包。
- **Agent 义务**：把 `清理` 行如实转达（删了哪几个、留下的是哪个路径）。若用户事后说
  "我要上一个包"，此时**已经没了**——不要假装还能找回；只能按对应 git 版本重打
  （`git -C <工程> checkout <sha>` 后重跑，或用 `git archive`；**不要**为了"翻旧包"去改脚本绕过清理）。
  所以拿不准时先问一句要不要 `-K`，比删完再道歉便宜。

## 禁止事项

- **禁止执行 `mvn clean`（以及任何 `mvn` / `gradle` / `npm run build` 等构建或清理命令）来"清理再打包"。**
  打包只读工作区当前文件，构建产物 `target/` 由脚本 `--exclude=target` 在打包时剔除，无需、也不得先构建。
  原因：正在运行的 harness-j `serve` 进程依赖其已加载的 classpath，`mvn` 会原地覆盖
  `target/*.jar`、`target/classes`，令其后首次惰性加载的类抛 `NoClassDefFoundError`（历史故障即源于此）。
- 若怀疑 `target/` 里有陈旧产物被打进包，看自检的 `垃圾目录` 行，而不是 `mvn clean`。
  脚本已内置护栏：暂存目录若仍残留 `target/` 目录会直接以 FAIL 中止打包。

## 执行

```bash
bash ~/.harness/skills/harness-package/scripts/package-src.sh
```

脚本做的事：按工程取 `git ls-files -c -o --exclude-standard -z` 作为 **allow 白名单**、
由 `mk-inc.py` 转成 rsync include 规则 → rsync 暂存（硬否决 `--exclude` 在前、白名单在中、
`--exclude='*'` 兜底；不执行任何构建）→ 拷贝全局 `AGENTS.md` 到暂存目录顶层（`-A` 关闭，
见"全局 AGENTS.md"一节）→
护栏校验 `target/` 与 `harness.conf`/`harness.json`、私密目录 `self/`、内部文档目录 `文档/` 确已剔除，
并由 `check-stage.py` 比对**暂存目录 == allow 清单**（任一不符即 FAIL 中止、不生成包、
不清历史包）、告警其他凭证文件 →
写 MANIFEST.txt（git 分支/commit/未提交数/**未 push 提交数**/secrets 结论/**ignore 口径与 allow 数**/
**stage 对账结论**/一致性结论/文件数/**newest 最新改动时间**）→
压缩（有 python3 时用它，中文文件名带 UTF-8 标志位；否则回退 `zip -r -X -9`）→
`unzip -tq` 硬闸门 → 调 `selfcheck.py`（只回计数与失败项）→ 清理历史包只留最新（`-K` 关闭）→
**末尾一次性吐 Markdown 交付卡片**（见"回报格式"）。中途不刷屏；失败要么走 `die()` 打
`## ❌ 打包失败`，要么卡片标题转 `## ❌` 并逐条列出失败项。

## 默认值（均可覆盖）

| 项 | 默认 | 覆盖方式 |
| --- | --- | --- |
| 工程根 | `~/soft/ai` | `HARNESS_PKG_ROOT=/path` |
| 打包对象 | `harness-j-beta`（monorepo，含 harness-j、harness-front 两子工程） | 位置参数传目录 |
| 输出目录 | `~/soft/ai/dist-src` | `-o DIR` 或 `HARNESS_PKG_OUT` |
| 包名 | `harness-src-<时间戳>.zip` | `-n NAME` 或 `HARNESS_PKG_PREFIX` |
| **忽略口径** | **白名单 = git 未忽略清单**（`.gitignore` 为唯一事实源，自动跟随） | 改仓库 `.gitignore`；**不要**改脚本放宽（见"忽略口径"节） |
| 排除项（硬否决） | `.git .harness .idea target node_modules dist *.class *.log *.iml` `harness.conf` `harness.json` `/self` `文档` **+ GEN_PATTERNS** … | `-x PATTERN`（可多次，**只能追加**，摘不掉默认项）；追加项会同步从 allow 清单里剔除 |
| **内部文档目录 `文档/`** | **任何模式都剔除**（含 `-k`）——`harness-j/文档/` 那 35 个已跟踪纪要属过程文档，非源码 | **无可选项**——要它进包请手工另打包，别改脚本（见"`文档/`"一节） |
| 非 git 工程 | 取不到清单 → **退回纯黑名单**并告警 | 无（要让白名单生效就得是 git 仓库） |
| 中间产物 | **默认剔除且不提示** | 首选改 `.gitignore`；兜底才动 `GEN_PATTERNS` |
| 真实密钥 | **默认剔除**（只留 `*.example`） | `-k` / `--keep-secrets` 保留（仅限自用，禁止外发） |
| 私密目录 `self/` | **任何模式都剔除**（含 `-k`） | **无可选项**——要它进包请手工另打包，别改脚本 |
| 全局 `AGENTS.md` | **默认附带**，放包顶层（与工程目录同级） | `-A` / `--no-agents` 不带；`HARNESS_PKG_AGENTS=/path` 换源 |
| 历史包 | **默认删除，只留最新这一个** | `-K` / `--keep-old` 保留全部历史包 |

常用变体：

```bash
# 指定输出目录与包名（注意：-n 的名字若不带 -YYYYMMDD-HHMMSS 尾巴，
# 清理逻辑会保守到几乎不删旧包，见"产物留存"一节第 2 条）
... package-src.sh -o ~/Downloads -n harness-src-20261207

# 只打某个子工程 / 连真实 config 一起打（自用备份，包内含密钥）
... package-src.sh ~/soft/ai/harness-j-beta/harness-j
... package-src.sh -k

# 保留历史包（要同时留多份交付版本时）
... package-src.sh -K

# 连整个 config 目录都不要（模板也一并没了）
... package-src.sh -x config

# 不带全局 AGENTS.md（对方自己维护约定文档时）/ 换一份别的 AGENTS.md 进包
... package-src.sh -A
... HARNESS_PKG_AGENTS=~/docs/AGENTS-team.md bash ... package-src.sh
```

注意：附带 `AGENTS.md` 是脚本里的 `cp`，**不受 `-x` 影响**（`-x AGENTS.md` 只会误伤工程内同名文件），
要关掉只能用 `-A`。工程内部若也有 `AGENTS.md`（如 monorepo 将来新增仓库级约定），两者互不冲突——
仓库那份照常在 `harness-j-beta/AGENTS.md`，全局这份在顶层。

`-o` 指向**混合目录**（如 `~/Downloads`）时，清理照样会删掉该目录下匹配本次包名前缀的
历史 zip（那里可能有用户更早的交付包）。要往这种目录输出又不动旧包，记得配 `-K`。

默认口径即为"**外发安全**"：包内零密钥，接收方按 `config/harness.conf.example`、
`harness.json.example` 自行填写即可跑起来。因此**不需要**每次交付前再手动加 `-x`，
回报时也**不要**再提示用户"包里含密钥、建议加 -x 重打"——那已不成立。
反之，用了 `-k` 就必须明确告知"此包含明文密钥，只能自用"。

## 验证

**自检已由 `selfcheck.py` 内置并汇进末尾卡片**，正常情况下**照抄卡片即可**，不需要再手工跑
unzip/python 比对命令。`selfcheck.py` 现在的输出协议是给 shell 解析的（不是给人看的）：
`CHK_TOTAL=n CHK_PASS=n CHK_BAD=n` 恒为首行，其后 `NOTE|…`（PASS 但必须转达的事，如 -k 带密钥）、
`FAIL|项名|原因`（仅失败项）。`SELFCHK_VERBOSE=1` 才逐项打印 `ITEM|名|PASS|详情`。
下面这些是**出现 FAIL 时的排查手册**：

1. `打包结果` 不是 OK（脚本退出码非 0）→ 看 FAIL 行的原因；四条主动中止路径分别是
   "没有任何可打包的工程目录"、"暂存目录仍含构建产物 target/"、"默认应排除 harness.conf…却仍在暂存区"、
   "暂存目录仍含私密目录（self）"。
2. `git：… 未提交 N` 非 0 → 属正常业务情况（工作区口径），卡片已把文件名列进引用块；
   `未 push=N>0` 才说明远端缺提交。两者都**不判 FAIL**，别拿来吓用户。
3. `密钥剔除` / `保留模板` FAIL → 排除规则被改成前缀通配或被人删了；按"改密钥排除"一节修回，
   别用 `-k` 掩盖。
3.5. `私密目录` FAIL（或 shell 侧 `打包结果 : FAIL … 仍含私密目录`）→ `EXCLUDES` 里的 `'/self'`
   被删/被改坏。此时**这个包不能交付**：`self/feishu/feishu_config.json` 含明文飞书
   `app_secret`。修回 `'/self'`（以及新增的 `PRIVATE_DIRS` 项）后重打，
   并提醒用户：**已发出去的旧包若含该目录，需要去飞书后台轮换 app_secret**。
   （历史事实：**2026-12-20 12:25 那个包**（harness-src-20261220-122537.zip）确实打进了
   `self/` 两个文件；12-18 的包没有——`self/*.md` 是 12-19 21:05、`self/feishu/` 是 12-20 00:03 才产生的。
   12-20 修复后重打，脏包已被"只留最新包"的清理逻辑删除，若当时已把 12-25 那份发给过外部人员，
   需要去飞书后台轮换 app_secret。）
3.6. `文档剔除` FAIL（或 shell 侧 `打包结果 : FAIL … 仍含内部文档目录`）→ `EXCLUDES` 里的裸名
   `'文档'` 被删/被改成锚定式（`/文档` 挡不住第 2 层的 `harness-j/文档`，见"`文档/`"一节）。
   这条**不涉及凭证**，包里的只是内部纪要，所以处理方式与 3.5 不同：不需要轮换任何 secret，
   但若此前已把含 `文档/` 的包发出去，按用户 12-22 的口径应提醒一句"包里多带了内部过程文档"
   （其中含架构/根因分析纪要，是否算敏感由用户判断，别自作主张定性为事故）。
   修回 `'文档'` 三处同步（`EXCLUDES` / `DOC_DIRS` / `selfcheck.py`）后重打。
   另一种形态：`文档剔除` FAIL 且报的是**某个新同名目录**（如 `harness-front/文档/`）——
   裸名本来就能匹配任一层，说明该模式根本没生效，回去查 `EXCLUDED_USED` 拼装而不是查路径。
4. `垃圾目录` / `中间产物` FAIL → `--exclude` 列表被 `-x` 之类改坏，或新出现了未登记的文件
   `target/`/`node_modules/`/`.idea/`（含**目录名或扩展名**命中，如 `.project`、`*.versionsBackup`）→
   补进 `GEN_PATTERNS` 后重打。
5. `覆盖` FAIL → 12-22 起是**双向严格比对**（allow 清单 vs 包内集合），两种失败方向：
   - `漏打=` 非空：allow 里有、包里没有。优先怀疑 `EXCLUDES` 里某条误伤
     （如 `build`、`out`、`dist` 撞上了同名**源码**目录）——注意用户 `-x` 追加的排除
     已同步作用于 allow（红线 6），所以正常收窄不会走到这条；真报漏打多半是脚本被改坏。
     另一种可能：`mk-inc.py` 的转义写错（红线 4），个别特殊字符名静默进不去——
     把 MISS 的文件名打出来对照 `esc()` 的字符集。
   - `白名单外混入=` 非空：**这个包不能交付**，说明白名单被绕过（`--include-from` 里混进了
     exclude 模式、或 `--exclude='*'` 兜底被删）。见"忽略口径"红线 3。
   - `无 git 清单可比（所有工程均非 git 仓库）` 是 PASS 不是 FAIL——非 git 工程本就退回黑名单，
     卡片引用块会另行告警，别当成漏检去改脚本。
   - **历史口径已废**：旧版"多打不判 FAIL、只记 `含未提交 n 项`"只适用于**非 git 退化路径**
     （那儿仍按 `git ls-files` 单向比漏打）。工作区未提交内容进包本身依然不是错——
     它现在会出现在 allow 里，因此不会被算成混入。
6. `中文名编码` FAIL → python 打包分支没生效（回退到了 `zip -r -X -9`，Info-ZIP 不设 UTF-8 标志位），
   检查 `command -v python3`。
7. `顶层结构` FAIL → 有多余顶层项（多半是暂存/输出目录混进了别的文件），先 `ls` 那个目录。
   合法顶层 = 各工程目录 + `MANIFEST.txt` +（默认口径下）`AGENTS.md`；后者由 shell 侧经
   `EXTRA_TOPS` 登记，**别**为了让数字对上就用 `-A` 关掉随包约定文档。
7.5. `AGENTS.md` FAIL → 两种形态：`应随包附带但顶层没有 AGENTS.md`（`cp` 那步被改坏）或
   `包内 N 字节 ≠ 暂存 M 字节`（zip 写入不完整，罕见）。回到 `cp -p "$AGENTS_SRC" "$STAGE/AGENTS.md"`
   这条路径修；顺手确认源存在：`ls -l ~/.harness/config/AGENTS.md`。
   `-A` 或源不存在时该项**不参与判定**，全通过数回到 10 项属正常（12-22 起总数含 `文档剔除` 项），别当成漏检。
8. `清理` 行显示仍有历史包 → 包名推导出的 `PAT` 与现存文件名对不上（见"产物留存"第 2 条），
   而不是要你去手写 `rm`。
9. 体积基准：**2026-12-22（剔除 `文档/` 35 项 + 附带全局 AGENTS.md）实测** 369 文件 / 1.2M，
   顶层构成 `harness-j-beta 367 + MANIFEST.txt 1 + AGENTS.md 1`；git 未忽略原始 402、被硬否决挡掉 35。
   **12-22 起 `覆盖` 行应显示 `allow=N 包=N 完全一致`（两侧数字相等）**，且这个 N
   = MANIFEST `allow :` 括号外的数 = `stage :` 的数，三处对得上才算口径自洽。
   差额若不再是 35 而是更大，先怀疑新增目录撞上了某条裸名排除（`logs`/`out`/`build` 都是裸名，
   本来就有误伤风险），而不是急着说"文档被多排了"。
   旧那句"git 比包多 1 是正常的"已失效：`dependency-reduced-pom.xml` 早在 12-22
   被 `git rm --cached` 移出索引（commit `19ed911`），且新口径下它本就不会出现在 allow 里。
   历史参考（**旧口径时代，且当时还带着 `文档/`**，别拿它对表）：12-21 是 389 文件 / 1.4M，
   12-20 是 385 文件，12-18 是 273 文件 / 812K。数量随提交增长属正常，
   **别拿旧基准当"漏打"证据**，以当次自检的集合差为准。若 >20MB 说明 `target/` 混进来了，排除失效。
10. 涉及**中文文件名的过滤/计数/比对**一律走 python 的 `zipfile.namelist()`（`selfcheck.py` 就是这么写的），
    不要用 `unzip -Z1`/`zipinfo`：macOS 自带 BSD unzip 不解 UTF-8，会显示成乱码并且**按前缀 grep 时会漏行**
    （实测 `unzip -Z1 | grep -c '^harness-j/'` 得 163，python 得 164）。它输出的**总条目数**仍是准的，
    所以 `cut -d/ -f1 | sort | uniq -c` 这类不依赖中文名匹配的用法可以保留。

## 改脚本的坑（bash 3.2）

本机是 `/bin/bash` 3.2.57，下面每条都是真实踩过的坑（不止四个）：

1. **`$VAR` 紧跟全角中文标点（`（`、`，`、：、））会被并进变量名**，在 `set -u` 下报
   `unbound variable`（实测炸过 `$CHK_SIZE，`、`$OUT_DIR）`）。在 echo/赋值里挨着中文时一律写成 `${VAR}`。
   改完可用这个自检：正则 `\$(?!\{)([A-Za-z_]\w*)(?=[^\x00-\x7f])` 在非注释行上应 0 命中。
2. **不要在 `VAR="$(... <<'PY' … PY)"` 里内联 python heredoc**：bash 3.2 解析 python 源码里的
   `(` 会直接 `syntax error near unexpected token '('`。需要跑 python 就**落成同目录的 .py 文件**
   （`selfcheck.py` 即因此独立出来），用 `SELF_DIR="$(cd "$(dirname "$0")" && pwd)"` 定位。
   12-22 改白名单时又踩一次：`build_allow` 想用 `$(python3 - <<'PY' …)` 数 NUL 条数 ——
   该函数的返回值正走命令替换，必炸。改成 `tr -dc '\000' | wc -c`，需要 python 的地方一律
   走独立脚本（`mk-inc.py`）。
2.5. **`VAR="$(cmd)"` 在 `set -e` 下拿不到失败码**：非 0 退出会当场中止脚本，
   下一行 `rc=$?` 根本不执行。要判多种返回码（如 `mk-inc.py` 的 0/3）必须写成
   `rc=0; VAR="$(cmd)" || rc=$?`。
3. **`echo "**$***"` 会被 bash 吞掉一个星号**（`$*` 优先于字面量解析），粗体标记残缺成
   `**…*\`。写 `${1}` / `"$*"` 之类时把 `*` 隔开，或干脆改用 `**${1:-默认}**`。
4. **BSD 工具别喂多字节分隔符**：`paste -sd '；'`、`tr '|' '：'` 在 LANG=en_US.UTF-8 下按字节
   处理会把全角字符切坏。统一改 ASCII 分隔再用 `sed 's/,/；/g'` 还原。
5. **`set -u` 下删变量要删干净**：卡片重构时留了 `NEEDS_N=$((NEEDS_N + 1))` 却删掉初始化，
   当场 `unbound variable`（且是在打包成功后才炸，包已生成、结论没打出来）。用 python
   `re.sub` 批量删行时留意 `$` 在模式里是行尾锚点——未转义会**静默不匹配**，改完必须 grep 复核命中数。
6. **`set -e` 下别写 `VAR="$( [ 条件 ] && echo x )"`**：条件为假时命令链退出码非 0，整个脚本
   当场中止，而且是在赋值行"什么都没打印"地死掉（12-21 加 AGENTS.md 时实测：`AGENTS_EXPECT`
   用这种写法，源文件不存在的那次直接静默 FAIL，ERR trap 只报行号）。统一改成
   `VAR="$( { [ 条件 ] && echo x; } || true )"`，要默认值就用 `|| echo 0`。
7. **给卡片新增一行前先想清"异常态说什么"**：AGENTS.md 行的三种状态（已附带 / 源不存在 / `-A` 跳过）
   都必须有可读文案，且后两种要把补救办法（`HARNESS_PKG_AGENTS=`、`-A`）写进引用块，
   不要只在 stdout 打 `⚠` 就完事——Agent 转述的是卡片。

主动中止请用 `die "原因"`（它打印 `打包结果 : FAIL` 再 exit 1）；**别直接写 `exit 1`**，
那样 `ERR trap` 不会触发，用户看不到失败结论。

## 改密钥排除要注意（维护点）

`harness.conf`/`harness.json` 出现在**两处**，改动必须同步，否则 `-k` 会失效（只从 EXCLUDES 摘不干净）：
1. `EXCLUDES=(… 'harness.conf' 'harness.json')` —— rsync 实际排除依据；
2. `SECRET_PATTERNS=(…)` —— `-k` 时按名字从排除列表里摘回来。
`self/` 是第三处独立口径：`EXCLUDES` 里的 `'/self'` + `PRIVATE_DIRS=('self')` + `selfcheck.py` 的
`私密目录` 项，三处都要同步，且**永远不要**把它加进 `SECRET_PATTERNS`（那等于给 `-k` 放行 app_secret）。
`文档/` 是**第五处独立口径**（12-22 起，见"内部文档目录 `文档/`"一节）：`EXCLUDES` 里的裸名 `'文档'`
+ `DOC_DIRS=('文档')`（护栏 3.5）+ `selfcheck.py` 的 `文档剔除` 项（shell 侧经 `DOC_DIRS=` 传名进去），
同样**不进 `SECRET_PATTERNS`** —— `-k` 的语义只是"保留真实 config"，不该把内部纪要一起放回交付包。
将来若新增别的真实配置（如 `config/harness.local.json`），前两处都要加；MANIFEST 的 `exclude:` 行
只记录**生效后的**排除项（`EXCLUDED_USED`），所以用 `-k` 打的包里不会列出 `harness.conf`，可据此复核
（但**会**列出 `文档`，因为 `-k` 摘不掉它 —— 可据此复核"自用备份也没夹内部文档"）。

全局 `AGENTS.md` 是**第四处独立口径**，改它要同步三处（与 self 同理，不在 git 索引里）：
1. shell 侧 `KEEP_AGENTS` / `AGENTS_SRC` + `cp -p "$AGENTS_SRC" "$STAGE/AGENTS.md"`（决定是否进包）；
2. shell 侧调自检时传的 `EXTRA_TOPS` / `AGENTS_EXPECT` / `AGENTS_BYTES`（决定"顶层结构"是否放行、
   以及"AGENTS.md"项是否参与判定）；
3. `selfcheck.py` 的 `AGENTS.md` 项（字节数一致性校验）。
**不要**把它塞进 `EXCLUDES`（rsync 传的是工程子目录，顶层这份是脚本自己 cp 的，exclude 管不到它），
也**不要**加进 `SECRET_PATTERNS`（`-k` 与它无关）。

## 故障

- `rsync: ... No such file` → 工程路径不对，用位置参数显式传目录，或设 `HARNESS_PKG_ROOT`。
- `打包结果 : FAIL … 仍含构建产物 target/` → 排除规则被 `-x` 之类改坏了，
  修正 `--exclude=target`（默认已在列表里）后重打；**绝不可用 `mvn clean` 绕过此护栏**。
- `打包结果 : FAIL … 默认应排除 harness.conf/harness.json…` → 有人改坏/删掉了 EXCLUDES 里的这两项；
  若用户确实要带密钥，用 `-k` 显式声明，而不是绕过护栏。
- `打包结果 : FAIL … 仍含私密目录` → `'/self'` 被删/改坏（见"私密目录"一节）。**此包不可交付**，
  修好后重打；若此前已有包发出去，提醒用户轮换 `self/feishu/feishu_config.json` 里的 app_secret。
- `打包结果 : FAIL … 仍含内部文档目录（harness-j-beta/harness-j/文档）` → `EXCLUDES` 里的裸名 `'文档'`
  被删/被改成 `/文档`（锚定式挡不住第 2 层，见"`文档/`"一节）。这条**不含凭证风险**，只是口径回退；
  已实测：改坏后 die、不生成包、历史包不动。修回时三处同步（`EXCLUDES` / `DOC_DIRS` / `selfcheck.py`）。
  用户若临时说"这次要把文档也带上"，**不要放宽 EXCLUDES**——让他事后单独
  `zip -r docs.zip harness-j/文档` 另发一份，交付包口径保持"只给源码"。
- `打包结果 : FAIL … 暂存目录与 git 未忽略清单不一致（漏打 N 混入 M）` → 压缩前护栏 4
  （`check-stage.py`）拦的，**包没生成、历史包也没被清理**。
  - `混入 > 0`：白名单被绕过，按"忽略口径"红线 3 查 `--include-from` / `--exclude='*'`。
  - `漏打 > 0`：先跑 `python3 scripts/mk-inc.py <allow> /tmp/r /<工程目录> /tmp/e <名> <excl>`
    看 `rules=` 与 `skipped=`；`skipped>0` 说明有文件名含换行无法表达（会另打 `!!` 行）。
    若护栏本身报异常（输出既不是 `OK` 也不是 `SKIP`），多半是 `allow.pkg` 没生成 → 查 `build_rules`。
  - 输出是 `SKIP 无 git allow 清单` → **不是失败**，是全部工程都非 git 仓库，正常放行。
- `!! 白名单规则文件为空`（脚本会 die）→ allow 清单非空但转不出规则，`mk-inc.py` 被改坏或
  路径全被排除。此时**宁可不出包也不能出一个空包**，这是设计意图。
- `卡片 git：xxx 未提交 N` 里 N 变大 → 先确认不是脚本误判：新口径下"被 .gitignore 忽略的
  已跟踪文件"不进包，`git status --porcelain -uall` 的总数与包内容本就无直接关系，以卡片为准。
- 非 git 目录打包后 `覆盖` 项显示"按旧法只比漏打" → 是预期降级，不是 bug；
  但引用块必须有"取不到 .gitignore 清单"那句告警，缺了才说明 shell 侧 `FALLBACK` 拼装被改坏。
- 卡片 `AGENTS.md：… 未附带：源文件不存在` → 本机 `~/.harness/config/AGENTS.md` 被挪走/改名，
  或换了用户。用 `HARNESS_PKG_AGENTS=/实际路径` 重打，或明确 `-A` 交付；自检不会因此判 FAIL（10/10 属正常）。
- 解出来的包**顶层多了/少了 `AGENTS.md`** 但 `顶层结构` 仍 PASS → 说明 `EXTRA_TOPS` 与 `KEEP_AGENTS`
  判定一致，是预期；真正该担心的是 `顶层结构` FAIL 同时列出意外项，那多半是暂存目录被复用污染。
- 空目录不会进包（如 `harness-front/harness-cli` 当前是空的），只收文件；这是预期行为。
- 需要包含 git 历史（`.git` 在排除列表里）→ `-x` 无法反向包含，直接另用
  `git -C ~/soft/ai/harness-j-beta archive --prefix=harness-j-beta/ HEAD -o /tmp/beta.zip`。
- 用户明确要"**只打已提交的版本**"（不要工作区改动）→ 本技能默认做不到（rsync 打工作区）；
  改用上面的 `git archive` 逐工程导出再合并，并说明该包不含未提交内容。

## 技能自身

本技能装在 harness 全局技能目录 `~/.harness/skills/harness-package/`，含四个文件：

| 文件 | 职责 |
| --- | --- |
| `scripts/package-src.sh` | 主流程：取 allow 白名单 → rsync 暂存 → 护栏 → 压缩 → 吐 Markdown 卡片 |
| `scripts/mk-inc.py` | 把 NUL 分隔的 allow 清单转成 rsync `--include-from` 规则，并回写"最终有效清单"（含父目录规则、特殊字符转义、排除复刻） |
| `scripts/check-stage.py` | **压缩前**护栏：暂存目录文件集合必须严格等于 allow 清单（NUL 读），不等则 `SKIP`/`OK`/`MISS+EXTRA` |
| `scripts/selfcheck.py` | **压缩后**自检（被主脚本调用）：密钥/模板/垃圾目录/私密目录/**文档剔除**/覆盖/中文名/顶层结构/AGENTS.md |

同名时项目级 `.harness/skills` / `.claude/skills` 会覆盖它。改了 SKILL.md 或脚本需重启 harness 会话，
启动日志 `[skills] ... - harness-package [global]` 才反映新版本；当前会话内可直接 `bash` 跑脚本。
