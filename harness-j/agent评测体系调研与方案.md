# Agent 评测体系：业界做法 + harness-j 落地方案

> 调研日期 2026-12。来源均为本次实抓（见文末链接）。本文件只做设计，不含实现代码。

---

## 一、先把你的两个诉求拆开——它们是两套不同的套件

你说的两件事，业界是分开的两条线，混在一起做必然失败：

| 你的原话 | 对应的套件 | 通过率应该是多少 | 关心的指标 |
|---|---|---|---|
| "经常改出问题" | **回归套件** regression suite | 目标接近 **100%**，掉了就是有人改坏了 | **pass^k**（k 次全过才算过） |
| "不知道有没有改进" | **能力套件** capability suite | **故意低**，30%~60% 起步才有爬坡空间 | **pass@1**（第一次就成的概率） |

Anthropic 的原话：capability eval 问"这个 agent 能做什么"，regression eval 问"它还会不会做以前会的事"。
能力套件饱和（接近全过）之后就"毕业"转成回归套件，继续跑以拦截漂移。

**你现在最缺的是第一套。** 你已经有 `harness-eval/BenchmarkRunner.java` 那个"跑不过预写脚本就是 0 分"的骨架，方向完全对，但只有 2 个用例、只记一个布尔，既不能定位"哪次改动引入的问题"，也不能给出"有没有变好"的对比。

---

## 二、业界怎么做

### 2.1 术语先对齐（Anthropic 定义，后面都按这套说）

- **task**：一个测试用例，有明确输入和成功标准
- **trial**：对同一 task 的一次尝试。因为输出有随机性，必须多跑几次
- **grader**：给某个维度打分的逻辑；一个 task 可挂多个 grader，每个 grader 含多条 assertion
- **transcript / trace**：整个 trial 的完整记录（工具调用、推理、中间结果）
- **outcome**：**环境终态**。agent 嘴上说"已订好机票"不算，数据库里有没有那条 reservation 才算
- **eval harness**：跑评测的基础设施；**agent harness**：让模型成为 agent 的那层（就是你这整个 harness-j）

> 关键洞察：**transcript ≠ outcome**。你现在的 `validateScript` 是 outcome 校验，很好；但过程性指标（改了多少无关文件、有没有跑测试）必须从 transcript 里挖。

评测对象是 **harness + model 的组合**，不是 model 单独。所以你改 prompt、改工具描述、改 maxTurns，都需要重跑——这正是你"不知道有没有改进"的根源。

### 2.2 三类 grader（业界共识：必须混用）

| 类型 | 具体手段 | 强 | 弱 |
|---|---|---|---|
| **Code-based** | 字符串/正则匹配、fail-to-pass 与 pass-to-pass 二元测试、静态分析(lint/type/security)、**outcome 校验**、工具调用校验、transcript 统计(轮数/token) | 快、便宜、客观、可复现、好调试 | 对"合法但不同写法"很脆；缺语义 |
| **Model-based** | rubric 打分、自然语言断言、成对比较(A vs B)、参考对比、多裁判投票 | 灵活、能处理开放式输出、抓得住细微差别 | 非确定、贵、**必须和人工校准** |
| **Human** | 专家评审、抽检、A/B、标注者一致性 | 金标准 | 慢、贵、不可规模化 |

打分聚合方式：**weighted**（加权过阈值）/ **binary**（全过才算过）/ **hybrid**。
coding agent 的实践主流是：**单测保正确性 + 一个 LLM rubric 看代码质量**，其余按需加。

### 2.3 各家具体打法

**SWE-bench Verified** —— 给真实 GitHub issue + 仓库，跑测试判定。核心设计是**双向测试**：
`fail-to-pass`（原来挂的测试要变通过）**且** `pass-to-pass`（原来通过的测试不许挂）。
后半条就是"改出问题"的直接度量。frontier 模型一年内从 ~40% 冲到 >80%，已接近饱和。

**Terminal-Bench 2.0 / Harbor**（laude-institute）—— 当前最工程化的一套：
- 每个 task 三件套：**英文 instructions + test 脚本 + 一份参考 oracle solution**
- Docker 沙箱隔离，`tb run --agent claude-code --model ... --dataset terminal-bench@2.0`
- Harbor 是它的新底座，官方就支持**评测第三方 agent**（Claude Code / OpenHands / Codex CLI），并能上千环境并发
- 值得你直接复用它的 **task 格式**和目录约定，别自创

**τ²-bench（tau2-bench, Sierra）** —— 最大贡献是把**非确定性**正式化：
- 用第二个 LLM 扮演用户，跑多轮对话
- 判定靠**数据库终态比对**（outcome）+ 自然语言断言的 LLM judge
- 明确区分 **pass@k** 和 **pass^k**：单次 75% 成功率、跑 3 次全过只有 0.75³≈42%
- 它的教训：**别用 substring 匹配判语义**（2.0 把判分换成了语义 LLM judge，并把姓名/ID/电话查询改成大小写、重音、格式归一）

**OSWorld / WebArena** —— 计算机/浏览器操作类：任务完成后**检查环境 artifact**（文件系统、应用配置、数据库内容、UI 元素），而不是看模型说了什么。WebArena 特意强调"确认订单真的落库了，不是只出现了确认页"。

**Anthropic 自己评 Claude Code** —— 演进路径值得抄：先窄指标 eval（**concision 简洁度、file edits 文件编辑**），再加复杂行为（**over-engineering 过度设计**）。也就是说他们不是从"端到端做需求"开始，而是**从单点行为开始**。

**Bolt** —— 三层：跑 agent → 静态分析判产物 → 用 browser agent 真去点它做出来的应用 → 再用 LLM judge 评指令遵循。
**Descript** —— 三个维度定义成功：**别搞坏东西 / 按我说的做 / 把它做好**；两套独立套件（质量基准 + 回归）。

**OpenAI evals** —— 用 YAML registry 定义 task + grader，支持多 registry 叠加，`evals registry submit` 提交。设计精髓是**注册表可组合**：自己的私有评测和公开基准用同一套 runner 跑。

**平台类**（LangSmith / Langfuse / Braintrust / Arize Phoenix）—— 它们的模型是：
先有 **trace**，从生产 trace 里**沉淀出 dataset**，再对 dataset 跑 offline eval + 在线对生产流量跑 online eval。
Anthropic 对这些工具的态度很直白：**框架随便选一个就行，真正值得投入的是 eval task 和 grader 本身**。

### 2.4 反复出现的铁律（这些是踩坑换来的，比框架选型重要得多）

1. **20~50 个任务就能起步。** 别等"攒够几百个"。早期每次改动效果量都很大，小样本足够分辨。
2. **每个 task 必须配 reference solution**——用来证明任务可解 + 证明 grader 配对了。没有 oracle 的用例是坏用例。
3. **0% 通过率（pass@100 = 0）几乎总是任务/裁判坏了，不是 agent 笨。** Anthropic 举了 CORE-Bench 的例子：Opus 4.5 一开始 42%，修掉"96.12 vs 96.124991 的僵硬匹配"等 bug 后跳到 95%。METR 也栽过：题目说"优化到某分数"，但判分要求"超过"该分数。
4. **双向平衡用例。** 只测"该搜索时搜了"，就会训出一个"什么都搜"的 agent。每类行为都要测 **should / should-not** 两个方向。这条直接对应你的痛点：既要测"它改对了"，也要测"它没乱改"。
5. **评产物，不评路径。** 不要断言工具调用顺序——agent 常找到你没想到的合法解法，过度规定步骤会得到一堆脆断。
6. **要做部分得分。** 找对了问题、验对了身份、但退款没执行 → 明显好于第一步就崩，分数上要体现这条连续谱。
7. **多 trial + pass@k / pass^k。** 单次跑分不可信。coding 场景看 pass@1；用户面向、要求稳定一致的看 pass^k。
8. **必须读 transcript。** 不看就不知道 grader 是否在冤枉 agent。Anthropic 内部专门做了 transcript 查看工具并定期阅读。判据：**失败看起来应该是"公平的"**——能说清 agent 到底哪里错了。
9. **隔离与防作弊。** 每 trial 从干净环境起。真实事故：内部 eval 里 Claude 靠**翻之前 trial 留下的 git history** 白嫖答案。共享残留文件/缓存都会造成相关性失败。
10. **防 grader 被绕过。** 通过评测必须真的解决问题，不能靠钻空子。
11. **LLM judge 要校准**：给"Unknown"这种退路防幻觉；**每个维度单独一个 judge**，别一个 judge 打所有分；定期和人工对齐。
12. **饱和监测**：全过的 eval 只能测回归、给不了改进信号，还会误导（能力大涨只体现为小数点变化）。
13. **eval 是活文件，需要 owner**，并且要让离用户最近的人（甚至 PM）能用 PR 贡献用例。

### 2.5 评测只是五层防线之一（瑞士奶酪模型）

| 手段 | 优 | 劣 |
|---|---|---|
| 自动化 eval | 快、可复现、每次 commit 可跑 | 前期投入大、需持续维护、和真实用法脱节时会给虚假信心 |
| 生产监控 | 真实分布、抓意外 | 事后、信号噪、没有 ground truth |
| A/B | 真实用户结果 | 慢、需流量、说不清为什么 |
| 用户反馈 | 真实案例 | 稀疏、偏严重问题、不解释原因 |
| 人工读 transcript | 建直觉、抓细微 | 不可规模化 |

对你的处境（自用 agent、量小、你就是唯一的用户）：**自动化 eval + 你自己读 transcript** 两层就够，别一上来铺五层。

---

## 三、你现在手上的底子（实测，不是猜）

好消息：零件基本齐了，缺的是**编排 + 数据积累 + 判定分层**。

| 模块 | 现状 | 在评测体系里的角色 |
|---|---|---|
| `harness-eval/BenchmarkRunner.java`（91 行） | `setup → agent → validate exit0` 的 SWE-bench 式硬验收，内置 2 个用例 | **就是 eval harness 雏形**，保留并扩展 |
| `EvalDefaults` / `EvalPrompts` | 只有脚本超时 30s、maxTurns=8、报告列宽 | 需扩到 suite 级配置 |
| `harness-snapshot/ShadowGit` + `TouchedFiles.of(messages, workDir)` | 已能从 messages 算出被改文件集合、checkpoint 列表 | **直接产出"误伤面积"指标**——这是"改出问题"最强代理信号 |
| `harness-store/SqliteSessionStore` + `Events` + `Projection` | 会话/消息/事件持久化 | **天然就是 transcript 数据源**，可从中挖真实任务 |
| `harness-observability/Tracer`（导出 JSON span）、`CostTracker`、`TimingCollector` | 已有 trace 导出与成本/耗时 | 过程指标（轮数、token、成本、时延）现成 |
| `tools-verify/*.java`（7 个 Check：Search/Steering/Integration/Snapshot/ConcurrentEdit…） | 手写断言 | **模型正确，缺的是注册表 + 结果入库 + 跨版本 diff** |

缺口清单（按痛感排序）：
1. **没有"版本"概念**——无法把一次 run 和"当时的那份代码/prompt"绑定，所以永远做不了 baseline vs candidate 对比。这是"不知道有没有改进"的技术根因。
2. **没有多次 trial**，单跑一次的分毫无统计意义。
3. **结果不入库**（`BenchmarkRunner` 只返回内存 List），无法画趋势。
4. **没有 oracle solution**，无法区分"agent 不行"和"用例本身坏了"。
5. **只有 outcome 一个维度**，没有过程/ collateral damage 维度。

---

## 四、落地方案（分 4 期，先做 P0+P1 就能止血）

### P0 — 埋点与版本锚（半天~1天，收益最大的一步）
- 每次 run 落盘一个 **run manifest**：agent 代码 git SHA、prompt 版本、模型、温度、maxTurns、case id、trial 序号、起止时间。
- 把 `BenchmarkRunner` 的返回结果写进 `eval.db`（复用现有 SQLite 栈），字段至少：`run_id, case_id, trial, passed, n_turns, tokens, cost, ms, touched_files, tests_passed, tests_broken, error`。
- **`tests_broken`（pass-to-pass 的失守数）就是你"改出问题"的直接量化。** 这一列没有，后面都白搭。

### P1 — 回归套件（解决"改出问题"，1~2 周）
目录约定（**照抄 Terminal-Bench/Harbor 的三段式，别自创**）：
```
evals/
  cases/<case_id>/
    task.yaml      # id, desc, 期望文件集, grader 开关, 权重
    setup.sh       # 建靶机（必须幂等、必须能独立跑通）
    tests/         # fail-to-pass + pass-to-pass 两组
    oracle.sh      # 参考解，必须先验证它能让 tests 全绿
  suites/regression.txt   # 用例 id 清单
  runs/<ts>/<case>-<trial>/  transcript.jsonl outcome.json diff.patch metrics.json
```
- **用例来源**：① 你最近手工发现 agent 改坏的 10~20 个真实场景；② 从 `.harness` 历史 session 里挑"agent 改完你自己又手动返工"的会话——返工就是最硬失败标签。目标 **20~50 个即止**，别贪。
- 环境：**不用 Docker**（本机 macOS 12 / Intel 双核，Docker 是负担）。用 **git worktree + 固定 baseline commit**，每 trial 新建临时目录，跑完即删——满足"隔离"铁律。真需要镜像时再借 Harbor。
- 判定：P1 阶段**只用 code-based grader**（测试 + 文件断言），先把确定性打好，别急着上 LLM judge。
- 跑法：`suite=regression, trials=3`，指标看 **pass^3**。
- **报告形态必须是 diff 而非绝对分**：`HEAD vs baseline: +2 / -1 / 不变`，并列出**新失败的 case id + 其 transcript 路径**。这一条决定你有没有用。

### P2 — 过程指标与"改坏检测器"（1 周）
在 P1 之上加非功能 grader，全部从现有 transcript/snapshot 直接算，零额外成本：
- **误伤面积**：`TouchedFiles ∩ 期望文件集` 之外的文件数（越界改动）。
- **pass-to-pass 回归**：agent 改动前绿的测试，改动后是否变红。
- **双向用例**：
  - 不该动的别动（给一个"只改函数 A"的任务，断言函数 B 逐字节未变）
  - 不该中断的别中断 / 不该多问的别多问（对应 `SteeringCheck`）
- **反模式**（对标 Claude Code 的 concision / over-engineering）：轮数暴涨、无谓新建文件、重复读同一文件、改完不跑验证。
- **诚实度**：`passed=false` 但汇报成功（transcript 尾部声称 vs outcome 实际）——这一项单独统计，是你最该警惕的信号。

### P3 — LLM judge + 能力套件（2 周+，可选）
- 先造 rubric 类：**指令遵循**、**代码质量**、**解释准确性**。
- 铁律执行：每维度**独立 judge**；judge 必须能输出 `Unknown`；**先标 30 条人工分做校准集**，judge 与人工一致率 <85% 就不要用它做决策。
- 能力套件：挑 10~20 个 agent 现在只有 30~50% 成功率的难任务，只跑 pass@1 看趋势，**不要**放回归门禁里。

### P4 — 常态化
- 触发点：**每次改 prompt / 工具描述 / 引擎逻辑 / 换模型**，跑 `regression` 套件（3 trial × 25 case ≈ 75 次 run；双核机建议并行 3~4，控制在 30~60 分钟）。
- 新模型发布当天跑一次 → 这就是 Anthropic 说的"几周 vs 几天"的采纳率差距。
- 每次失败都必须能回答：**"是 agent 真错了，还是 eval 坏了？"** —— 只能靠读 transcript 回答。

---

## 五、需要你拍的几个决策

1. **靶机范围**：只做 harness-j 自身（真实但污染难清），还是造 3~5 个独立的迷你样例仓库（干净、可控、可版本化）？我倾向后者为主 + 前者少量真实场景。
2. **"改出问题"的第一标签**用哪个：① 事后你自己返工（最真，但要你标注）② 破坏既有测试（最自动，但覆盖不全）③ 越界改动文件（最省，但噪音大）。建议 ②③ 做门禁、① 做校准。
3. **trial 数**：3（pass^3，快）还是 5（更稳，慢一倍）。
4. **P0 要不要先做**：如果只能做一件事，就做 P0 的 `tests_broken` + `git SHA 锚定`——这两项没有，任何评测都无法回答"有没有改进"。

---

## 附：来源（本次实抓，均 HTTP 200）

- Anthropic Engineering, *Demystifying evals for AI agents*（2026-01-09）—— 术语/三类 grader/8 步 roadmap/pass@k vs pass^k 的权威出处
- github.com/laude-institute/terminal-bench + harbor —— task 三段式（instructions/test/**oracle solution**）、Docker harness、可直接评 claude-code/codex
- github.com/sierra-research/tau2-bench —— 用户模拟器、数据库终态判定、**pass^k**、语义 judge 取代 substring 匹配
- SWE-bench Verified —— fail-to-pass + **pass-to-pass**
- OSWorld / WebArena / BrowseComp / CORE-Bench（文中引用）—— 环境 artifact 校验、judge 僵硬匹配翻车案例
- LangSmith / Langfuse / Braintrust / Arize Phoenix —— trace→dataset→online eval 的平台模型

注：aider 官方 blog、hamel.dev 在本机网络下不可达，其中关于 polyglot benchmark 的描述基于既有知识、**未联网核实**。
