# 自建 Agent Harness 概要设计 v2（融合版）

> 技术栈：**Java 21+，虚拟线程，零应用框架，纯手工装配**。
> 融合来源（正文以来源标签标注）：
> - **[JC]** 原两份文档（极客时间《从0开始构建 Harness》，原型 go-tiny-claw）
> - **[OC]** opencode 1.17.13 本地源码（`$HOME/workspace/ai/opencode-1.17.13`），本次深度精读的主要借鉴对象
> - **[CC] [CX] [PI] [A] [SWE]** Claude Code / Codex CLI / pi / Aider / SWE-agent 的公开设计经验
> - **[LE]** 本地 loop-engineering 参考库（`$HOME/workspace/ai/loop-engineering`）
    > 配套文档：[Harness详细设计-v2.md](./Harness详细设计-v2.md)

## 1. 一句话定位

**Agent 的尽头是 OS**[JC]：Harness 是为大模型写的微型操作系统——模型是 CPU（决定智力上限），Harness 决定这份智力在现实世界能发挥几成。

v1 的答案是"一个无限循环 + 一组拦截器"[JC]。v2 在读完 opencode 源码后确认：**循环本身百行可写，护城河全在细节**——孤儿 tool
result 修复、截断落盘、重试退避、CAS 防陈旧写、审批粒度记忆、标记式压缩投影。v2 的定义：

> **Harness = 持久化优先的 ReAct 循环 + 双轨上下文工程 + 预算化工具层 + 机制化权限系统 + 事件溯源存储 + 验证闭环。**

"The Framework Layer is Collapsing into the Harness"[JC]：不用 LangChain/AutoGen 类重框架，但把 opencode
用一百多个版本迭代踩出来的工程细节直接吸收为我们的起点。

## 2. 核心设计原则（4 条继承 + 5 条新增）

| #  | 原则                      | 内容                                                                                                                                  | 来源           |
|----|-------------------------|-------------------------------------------------------------------------------------------------------------------------------------|--------------|
| P1 | **极简工具，但工具预算制**         | 核心只暴露 read/edit/bash(+glob/grep) 等原语；每新增一个工具须评估其 Schema token 成本；工具描述里"教导"使用纪律                                                      | [JC][OC]     |
| P2 | **状态外部化（双轨）**           | ① 文件轨：PLAN.md/TODO.md，人类可直接编辑纠偏；② 结构化轨：Todo 落 SQLite + 事件推送 UI。两轨都不信任易失内存                                                           | [JC][OC]     |
| P3 | **阶梯防线（从 4 层扩到 6 层）**   | Truncate 中间件 → Compactor/Prune → Recovery(领域错误码) → DoomLoop/Reminders → Permission 执行前拦截 → Snapshot/Undo 事后后悔药                      | [JC][OC][CC] |
| P4 | **科学度量**                | Cost/Tracing/Benchmark 之外，新增：token 预算触顶自动降级 report-only、maker/checker 分离（实现者不许自己打分）                                                 | [JC][LE]     |
| P5 | **持久化优先**（新增）           | 历史唯一真源 = SQLite 事件日志；循环每轮从 DB 重载投影而非内存数组 → 崩溃/中断天然续跑，多端(TUI/HTTP)天然可订阅                                                              | [OC]         |
| P6 | **永不删除，用标记隐藏**（新增）      | 压缩/剪枝只打标记（`compacted` 时间戳、`tail_start_id`、`summary:true`），发送前投影过滤 → 保住审计、回放、revert、fork 能力                                          | [OC]         |
| P7 | **容错是一等公民**（新增）         | 坏调用不崩循环：工具名修复 → `invalid` 占位工具承接；参数校验失败的错误文案自带"请重写输入"；被中断的 pending/running 工具**合成** error 结果回填，杜绝 tool_use 悬空                       | [OC]         |
| P8 | **安全靠机制不靠黑名单**（新增）      | bash 危险命令不用正则黑名单：分词/AST 拆管道与 `&&` 链逐段审批 + **arity 前缀记忆**（记住 `git checkout *` 而非整条命令）+ allow/ask/deny 有序规则 + deny 即隐藏工具 + 工作区外路径单独审批 | [OC]         |
| P9 | 控制反转 / 机制决定行为 / YOLO+纵深 | 原样继承：代码只提供"物理定律"；Thinking 阶段剥夺工具即硬隔离；本地靠 Git 兜底全权信任，生产挂审批                                                                           | [JC]         |

## 3. 架构分层（v2）

```
┌──────────────────────────────────────────────────────────────┐
│ 入口交互层：CLI(交互 + headless run) / TUI·SSE(演进) / 飞书 ChatOps  │
│            + Loop 自动化(cron/systemd → headless + worktree) [LE] │
├──────────────────────────────────────────────────────────────┤
│ 核心引擎层：Main Loop(持久化优先) / Thinking 双阶段 / 任务队列       │
│   (compaction·subtask 优先处理) / steps 软着陆 / 重试退避 / 中断清理 │
├──────────────────────────────────────────────────────────────┤
│ 模型接入层：LLMEvent 统一事件流(流式为默认) / OpenAI兼容+Anthropic   │
│   适配器 / 错误分类(ContextOverflow 永不重试) / Usage+Pricing 记账  │
│   / repairToolCall + invalid 兜底                               │
├──────────────────────────────────────────────────────────────┤
│ 上下文工程层：PromptComposer(内核 + AGENTS.md 多级 first-win 发现   │
│   + Skills 两段式披露) / Compaction 双轨(LLM 滚动摘要 + 工具输出    │
│   Prune) / Overflow 三触发 / Recovery(领域错误码) / DoomLoop +     │
│   Reminders / Plan Mode                                         │
├──────────────────────────────────────────────────────────────┤
│ 工具与执行层：Registry + Middleware 链 / read · write ·            │
│   edit(多级模糊阶梯 + CAS 防陈旧) · bash(尾保留 + 进程树终止)        │
│   glob / grep / Truncate 中间件(完整输出落盘 + 双版提示语) /         │
│   task 子智能体(权限继承) / todowrite / question / MCP Lite        │
├──────────────────────────────────────────────────────────────┤
│ 权限与安全：有序规则 findLast 遮蔽 / bash 分词 + arity 前缀授权 /    │
│   external_directory / once·always·reject 级联 / doom_loop 审批   │
├──────────────────────────────────────────────────────────────┤
│ 横切①存储与事件：SQLite(WAL) 事件溯源 + 投影 / EventBus /            │
│   git 影子目录快照 → undo / revert                                 │
│ 横切②可观测：Cost(BigDecimal 三层汇总) / Tracing Span 树 / 日志脱敏   │
│ 横切③评估：SWE-bench 式 Benchmark + 轨迹/重试指标 + Loop 护栏(预算/门禁)│
└──────────────────────────────────────────────────────────────┘
```

OS 类比（v2 扩充）：上下文窗口=RAM（Compactor=GC，Prune=页回收，Snapshot=快照卷）；SQLite
事件日志=文件系统+WAL；EventBus=内核信号/syslog；Middleware+Permission=系统调用拦截与
capabilities；Reminders=硬件中断；PLAN.md=Swap 外存；Subagent=子进程（隔离地址空间+降权）；headless run + cron =
crond。[JC][OC][LE]

## 4. 功能清单

### 4.1 继承并强化（v1 编号不变，内容升级）

| 编号                    | 内容                          | v2 升级点（来源）                                                                                                                                                                                                   |
|-----------------------|-----------------------------|--------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| F-01 ReAct Main Loop  | 无限循环组装→推理→执行→回填             | 持久化优先：每轮从 DB 重载投影；退出条件三校验（finish≠tool-calls 且无未回填 tool call 且 lastUser.id<lastAssistant.id）；steps 软着陆（最后一步注入"只准文本回复"prefill，不硬停）[OC]                                                                         |
| F-02 Thinking 双阶段     | Phase1 无工具规划 + Phase2 带工具行动 | 增加：reasoning 按 id 分桶、孤儿 delta 静默丢弃、跨模型回放时 reasoning 转 text [OC]                                                                                                                                              |
| F-03 Provider 抽象      | 统一 Generate 接口适配多协议         | 升级为 **LLMEvent 事件流**（流式为默认）；错误分类学：ContextOverflow 永不重试转压缩、5xx 无条件重试、优先尊重 `retry-after` 头 [OC]                                                                                                                |
| F-04 Reporter 输出抽象    | 生命周期节点广播事件                  | 升级为 **EventBus 订阅**，Reporter 退化为事件消费者之一，为 TUI/SSE 多端留位置 [OC]                                                                                                                                                 |
| F-05 Tool Registry    | 注册/暴露/路由 + 错误 isError 回传    | 增加：并行批次调度按 `readOnly` 声明；重名与未知工具走 invalid 承接不抛出 [OC]                                                                                                                                                         |
| F-06 极简工具集            | read/write/edit/bash        | bash 升级：默认超时 120s、输出**保留尾部**（日志尾部信息密度高）、1MB 捕获上限、进程树终止（Java 用 `ProcessHandle::descendants` 递归杀）、stdin 忽略；read 升级：2000 行/50KB/单行 2000 字符三重截断 + 行号前缀 + did-you-mean 候选 + 目录列举 + 二进制嗅探 [OC]                     |
| F-07 Edit 多级模糊匹配      | L1~L4 阶梯                    | 从 4 级扩到 9 级责任链：精确→逐行 trim→**BlockAnchor(首末行锚点 + 块长容差 ±25% + 中间行 Levenshtein≥0.65)**→空白归一→缩进弹性→反转义→Trim 边界→上下文感知→多处命中；新增**唯一性遮蔽**（多命中不盲替换）、**失比例匹配防护**（防锚点过吃）、**CAS 防陈旧写**（审批通过后文件被改 → StaleContentError）[OC] |
| F-08 并行工具执行           | Fork-Join 无锁保序              | 虚拟线程 + `StructuredTaskScope`；"只读并发/涉写串行"升级为工具自带 `readOnly` 元信息；per-path 读写锁；并发上限 Semaphore(5)；panic → error 结果兜底                                                                                             |
| F-09 Subagent         | 注册为普通工具，全新上下文隔离             | 增加：`task_id` 续跑同一子会话；**权限继承 = 父 deny 集 + 防递归默认 deny(task/todowrite)**；模型继承父消息 model+variant；结果取末条 text 包 `<task_result>` 回传；父取消级联杀子 [OC]                                                                     |
| F-10 Prompt Composer  | 内核+AGENTS.md+Skills         | AGENTS.md 改多级 first-win 发现（全局→项目 findUp 首个命中即停，不叠加）；config `instructions` 支持 glob（URL 为演进）；Skills **两段式直接落地**：System 只放 name/description 元数据 + `read_skill` 懒加载，已加载技能在 Prune 中受保护 [OC]                       |
| F-11 Session 管理       | SessionID 物理隔离              | 由"JSONL 落盘演进项"提升为一等公民：SQLite 事件溯源（见 F-23）；孤儿 ToolResult 剔除保留，另加发送前合成回填兜底 [OC]                                                                                                                                |
| F-12 Compaction       | 水位线阶梯降级                     | 升级为**双轨制**（见 F-24）；触发公式量化：`used >= context - max(min(20k, maxOutput), maxOutput)`；溢出检测三触发点（轮前预检 / 流内 step-finish / API 报错兜底）[OC]                                                                             |
| F-13 Plan Mode 记忆沉淀   | PLAN/TODO 三步协议              | 保留文件协议[JC]；补 plan 文件规范 `.harness/plans/<ts>-<slug>.md`，切回执行模式时注入提醒[OC]；Aider repo-map 列为演进项[A]                                                                                                               |
| F-14 Error Recovery   | 按错误特征注入救援指南                 | 从字符串 contains 升级为**领域错误码**（原演进项落地）：`ERR_FILE_NOT_FOUND`（带 did-you-mean）/ `ERR_EDIT_MATCH_NOT_FOUND` / `ERR_EDIT_MATCH_MULTI` / `ERR_STALE_CONTENT` / `ERR_BASH_*` [OC]                                       |
| F-15 Reminders        | 连续失败≥3 注入严厉警告               | 指纹参数归一化（路径规范化/JSON 键排序）防微变体绕过[JC]；叠加 **doom_loop 权限**：同工具同参连续 3 次 → **执行前**弹审批（比事后警告更强，卡在决策点）[OC]                                                                                                            |
| F-16/17 Middleware+审批 | 高危黑名单 + 挂起-唤醒               | 升级为完整 Permission 引擎（F-29）；挂起用 `CompletableFuture`（虚拟线程 park）；**reject 级联拒绝同 session 全部 pending 并默认断循环**（可配 `continue_loop_on_deny`）；`always` 按粒度记忆并持久化 [OC]                                                  |
| F-18 飞书 ChatOps       | Webhook + 独立协程跑 ReAct       | 多请求引擎实例防串台已由 F-23 的持久化架构天然解决 [OC]                                                                                                                                                                            |
| F-19 Cost Tracker     | 装饰器透传 Usage                 | 三层汇总：step-finish part → message → session 聚合列；BigDecimal 计价；缓存读写/reasoning token 分列 [OC]                                                                                                                     |
| F-20 Tracing          | 树状 Span                     | 属性扩展：`context_message_count`、`interrupted`、`intercepted`、`truncated`、`outputPath`；可选 OTLP 导出 [OC]                                                                                                            |
| F-21 Benchmark        | SWE-bench 式测试验收             | 新增轨迹评估、重试次数指标、独立 verifier（maker/checker）、预算触顶降级 [LE]                                                                                                                                                         |
| F-22 CLI 装配           | 六步手工 DI 装配                  | 新增 headless `run` / `--agent` / `--dir` / `resume` / `--yolo` / `--auto` 子命令族 [LE]                                                                                                                           |

### 4.2 v2 新增功能

| 编号                                   | 内容                                                                                                                                                                                                                                                                                                                                                                    | 来源                                    |
|--------------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------------|
| **F-23 事件溯源存储**                      | `event`（per-session 整数 seq，append-only）+ `session/message/part/todo` 投影表；SQLite WAL；事务内"先跑 projector 改投影表，再写 event 行"；读时 `filterCompacted` 投影。这是崩溃续跑、undo、多端同步的共同地基                                                                                                                                                                                                   | [OC]                                  |
| **F-24 双轨上下文压缩**                     | ① LLM 摘要：固定模板（Goal/Constraints/Progress/Key Decisions/Next Steps/Critical Context/Relevant Files）+ `<previous-summary>` 滚动增量合并 + 尾部保留预算 `clamp(2k..8k, usable×25%)` 可切半轮 + 压缩输入自身媒体剥离/工具输出截 2000 字符 + 压不下则停机；② Prune 机械剪枝：倒序扫描、跳过最近 2 个 user turn、保护最近 40k token 工具输出、候选总量 >20k 才动手、只打 `compacted` 标记渲染为 `[Old tool result content cleared]`。两轨正交：摘要贵而语义强，prune 免费而机械 | [OC]                                  |
| **F-25 流式 LLMEvent**                 | text/reasoning/toolInput 三段式（start/delta/end）+ tool-call/result/error + step-finish + finish + provider-error 统一事件；`takeUntil(needsCompaction)` 流内掐断；参数未完整不解析不落库（等 tool-call 事件）                                                                                                                                                                                      | [OC]                                  |
| **F-26 重试策略**                        | 关掉 SDK 自带重试；退避=优先 `retry-after(-ms)`（秒或 HTTP date），无头时 500ms×2ⁿ 封顶 30s；重试次数无上限、靠"是否可重试"判定收敛；限流文本模式匹配兜底；`status:"retry"` 事件供 UI 倒计时                                                                                                                                                                                                                                    | [OC]                                  |
| **F-27 统一截断中间件**                     | 全工具默认 head 截断 2000 行/50KB；**完整输出落盘** `data/tool-output/<id>`（保留 7 天、定期 GC）；提示语双版：有子代理权限 → "Do NOT read the full file yourself - delegate to save context"，否则 → "Use Grep to search / Read with offset"；`truncated`+`outputPath` 进 metadata；bash 例外用 tail 方向                                                                                                           | [OC]                                  |
| **F-28 invalid 兜底 + repairToolCall** | 未知工具/坏参数不改写循环：先尝试工具名大小写修复，否则改写为隐藏 `invalid` 工具的调用（`activeTools` 排除），把"参数不合 schema"错误原样回喂；`InvalidArgumentsError` 文案自带"请重写输入 so it satisfies the expected schema"                                                                                                                                                                                                      | [OC]                                  |
| **F-29 Permission 引擎**               | 规则=`(tool, pattern, allow                                                                                                                                                                                                                                                                                                                                             | ask                                   |deny)` 有序列表，**findLast 遮蔽**（后写入的规则赢，配置顺序即优先级）；通配 `*`→`.*`，且 `git *` 特例化匹配裸 `git`；bash 经分词把管道/`&&`/`;` 链逐段拆审；**arity 前缀表**决定 `always` 的记忆粒度（`git checkout`=2 token → 记 `git checkout *`）；默认集=全 allow + doom_loop/external_directory/`*.env*` ask；deny 即从工具列表**隐藏**；once 不持久 / always 落 `permission_saved` 表并自动放行同 session 已满足新规则的 pending；reject 级联 + 可选 feedback 留言 | [OC][CC] |
| **F-30 Snapshot/Undo**               | 独立 `GIT_DIR`（数据目录下的影子仓库，`--git-dir` 指它 `--work-tree` 指真实工作区，不污染用户 repo）+ `objects/info/alternates` 指向源仓库对象库免重算哈希；流开始前**预捕获**、step-finish 记录两个 commit hash 到 part；revert 以消息为边界，扫描其后 snapshot 逐文件 `checkout`（不存在则删）；尊重 .gitignore、跳过 >2MB 文件、定期 `gc --prune=7.days`                                                                                                    | [OC]（等价 Claude Code checkpoints [CC]） |
| **F-31 Todo 结构化工具**                  | 全量替换语义（delete+insert 事务）、SQLite `todo` 表持久（position 排序）、`Updated` 事件推 UI；与 F-13 文件轨并存                                                                                                                                                                                                                                                                                 | [OC]                                  |
| **F-32 question 工具**                 | 模型向人提问一等公民：`questions[{question,header,options[],multiple}]` schema；`CompletableFuture` 挂起等待，与审批共用同一"挂起-唤醒"底座；reject 上抛作工具错误                                                                                                                                                                                                                                          | [OC]                                  |
| **F-36 服务化（演进）**                     | JDK HttpServer 暴露 REST + `GET /event` SSE，事件按 session/directory 过滤——为 Web/TUI 多端铺路                                                                                                                                                                                                                                                                                    | [OC]                                  |
| **F-34 Loop 自动化基元**                  | headless `harness run --agent X --dir <worktree>` + git worktree 隔离 + LOOP.md(节奏/门禁/预算) + STATE.md 持久脊柱 + budget 文件触顶 80% 降级 report-only + 同一目标失败 3 次强制升级人类 + verifier 只读评审（`--file diff.patch`）；`loop-audit/loop-cost/loop-context`（断路器）三件套 CLI                                                                                                                      | [LE]                                  |
| **F-35 MCP Lite**                    | Registry 内轻量 stdio JSON-RPC 客户端：命名 `<sanitized(server)>_<sanitized(tool)>`、输出统一过截断、列表分页环路检测+容错 schema；默认不鼓励接（工具预算制 P1）                                                                                                                                                                                                                                                | [OC]                                  |

## 5. 借鉴来源 → 组件映射总表（评审用）

| 组件                | 主借鉴                                                       | 吸收的核心经验（详见详细设计对应章节）                                                               |
|-------------------|-----------------------------------------------------------|-----------------------------------------------------------------------------------|
| Main Loop         | opencode `session/prompt.ts:1081-1346`                    | 每轮重载投影、三重退出条件、任务队列、steps 软着陆 prefill、中断孤儿清理三件套                                    |
| LLMEvent/Provider | opencode `packages/llm` + `session/llm.ts`                | 事件归一化、错误分类学、ContextOverflow 永不重试、retry-after 退避、maxOutputTokens=min(limit,32k) 预留 |
| Compaction        | opencode `session/compaction.ts`                          | 双轨制、标记式投影（永不删除）、滚动摘要模板、tail 预算公式、prune 阈值（保护 40k/最小 20k）                          |
| edit 工具           | opencode `tool/edit.ts` + [JC] 4 级阶梯                      | 9 级 Replacer 责任链、唯一性遮蔽、失比例匹配防护、CAS 防陈旧（`writeIfUnchanged`）、写后诊断回灌                 |
| bash 工具           | opencode `tool/shell.ts` + `shell/id.ts`                  | 尾保留截断（日志语义）、进程组/进程树杀、stdin 忽略、无黑名单靠 AST+arity                                     |
| Truncate          | opencode `tool/truncate.ts`                               | 中间件化（不在工具内联）、落盘+outputPath+双版提示语、7 天 GC                                           |
| Permission        | opencode `permission/` + Claude Code                      | findLast 遮蔽、arity 记忆粒度、级联 reject、deny 即隐藏、plan/explore 预设规则集、`*.env` 防护           |
| Subagent          | opencode `tool/task.ts` + `agent/subagent-permissions.ts` | 权限继承推导（父 deny + 防递归）、task_id 续跑、结果 `<task_result>` 封装、级联取消、背景模式                   |
| 存储/事件             | opencode `core/src/session/{sql,event,projector}.ts`      | 事件溯源+投影双表、单库 WAL、seq 全序、replay 幂等、JSON blob + 骨架列                                 |
| Snapshot          | opencode `src/snapshot/` + `session/revert.ts`            | 影子 GIT_DIR、alternates 免重算哈希、step 前预捕获、消息边界逐文件 revert                              |
| Skills/AGENTS.md  | opencode `src/skill/`, `session/instruction.ts`           | 两段式披露（元数据+懒加载）、first-win 多级发现、已加载技能 prune 保护、就近 AGENTS.md claims 去重               |
| Benchmark         | [JC] + loop-engineering                                   | Fail-to-Pass、轨迹/重试指标、预算护栏、maker/checker 分离                                        |
| Loop 自动化          | loop-engineering starters                                 | headless+worktree、STATE/LOOP 文件约定、cadence、human gate 清单                           |
| 反例校准              | Aider[SWE]                                                | ACI 原则：搜索输出要 compact+带行号（防注意力稀释）；repo-map 思想（列演进）；pi 验证极简边界                       |

## 6. 关键设计约束（全模块贯穿）

1. `Ctx`（取消令牌 + 超时 + attributes + Span 挂载）是一切接口第一参数，全链路透传；虚拟线程下用 `BlockingQueue`/
   `CompletableFuture` 替代 goroutine/channel [JC]。
2. ToolCall.arguments 保持原始 JSON 延迟解析，Main Loop 对工具细节完全无知 [JC]；但**解析失败 = 一等公民错误**（invalid
   工具承接）[OC]。
3. ToolCall↔ToolResult 成对连续是 API 硬约束：截断/压缩/中断三路都不得产生孤儿；被中断的 pending/running 工具**合成**
   `"[Tool execution was interrupted]"` 错误结果回填，保证 Anthropic 类"每个 tool_use 必有 tool_result"[OC]。
4. assistant 带 tool_calls 时 content 空串必须显式序列化（否则智谱/OpenAI 兼容端点报 400）[JC]；reasoning 签名重放、跨模型回放丢
   providerMetadata、不支持 tool-result 内媒体的 provider 把附件旁路成独立 user 消息 [OC]。
5. 各防线正交：Recovery 改"内容"、Reminders/DoomLoop 加"消息/审批"、Middleware/Permission 断"流程"、Compactor/Prune 缩"视图"
   、Truncate 控"入口"、Snapshot 留"后悔药"。
6. 一切状态可从 SQLite 事件日志重建，进程无状态、随时可 kill；压缩永不修改底层全量数据（**视图压缩、全量存储**）[JC][OC]。
7. 纯手工装配零框架：Jackson（JSON）+ sqlite-jdbc + picocli（可选）级别依赖；Provider/工具/入口/权限策略全可插拔。
8. **附属能力（P10）的三条硬边界**：① 依赖单向——`harness-snapshot`/`harness-event` 之类的横切模块不得被彼此
   反向 import（snapshot 的 pom 只允许 log/common/schema/ctx），需要总线时由**装配层**做桥接；② 对外只暴露接口 +
   模块内自定义 sink，事件形态（要不要进 EventBus）属于装配决策而非模块决策；③ 停用必须是"删几行注册"而非
   "挖一遍死代码"——`--no-snapshot` / `-Dharness.snapshot.disable` 任一开关生效即整块惰性。此约束源自
   ShadowGit 熔断事故的复盘（详见 `文档/暂时不确定/ShadowGit修复方案-20261224.md`）。

## 7. 已知局限与演进路线（v2 更新）

| 方向                           | 状态            | 内容                                                                                 |
|------------------------------|---------------|------------------------------------------------------------------------------------|
| 流式输出                         | **转必选**（F-25） | LLMEvent 协议，阻塞式仅留兼容                                                                |
| Tool Output Offloading       | **转必选**（F-27） | 截断落盘 + 按需局部重读                                                                      |
| 权限策略外置                       | 部分落地          | Permission 引擎必做；YAML 外置 + fsnotify 热加载为演进                                          |
| Token-aware 水位线              | 部分落地          | usage 真实值 + `length/4` 启发式混合；真 tokenizer 为演进                                       |
| LSP 集成/写后诊断                  | 演进            | opencode edit 后回灌诊断错误（severity=1、每文件 20 条、跨文件 5 个）是高性价比治愈设计；Java 侧可先做 `javac` 单文件级 |
| tree-sitter bash AST 授权      | 演进            | v1 用 shlex 分词拆链近似，v2 上真 AST（tree-sitter-bash，含 powershell）                         |
| Vector 记忆 / Hybrid Retrieval | 演进            | Episodic Memory（`memory/日期.md`+`MEMORY.md`）、`memory_search` = 向量+BM25、Dreaming 晋升  |
| 真沙箱                          | 演进            | Docker/Firecracker/Wasm；Codex 的 seatbelt/landlock 进程级沙箱是中间态 [CX]                   |
| 多端 TUI/SSE                   | 演进            | F-36 服务化后自然衍生                                                                      |
| Hooks 扩展点                    | 演进            | Claude Code hooks（工具前后挂外部命令，可拦截/改参）优于自研插件 ABI [CC]                                 |
| AST 编辑 / Computer Use / 自进化  | 保留 [JC]       | 不变                                                                                 |

## 8. 验收标准（端到端场景）

1. **本地 CLI**（YOLO + PlanMode + Thinking）[JC]：对完全未知项目下达"找并发 Bug 并修复验证"，Agent 自主探索 → 写
   PLAN/TODO → `-race` 复现 → 多方案对比 → 输出 README；**新增**：中途 `kill -9` 进程，`-session` 重启后从事件日志完整续跑，无孤儿
   tool call、无重复执行已完成步骤。
2. **飞书 AgentOps**（审批模式）[JC]：群里 @机器人排查 Nginx 502——读 2000 行日志触发压缩/prune 不 OOM；edit_file 与
   `nginx -s reload` 被拦截弹卡片；approve 放行、reject 后优雅收尾（reject 级联清 pending）；结束输出花费与 Trace 文件；**新增
   **：连续 3 次相同失败调用触发 doom_loop 卡片而非死循环；审批选"always"后同类操作不再弹窗。
3. **Benchmark** [JC]：`test_001_edit` 与 `test_002_code_gen` 全绿；改 Compactor 阈值/Edit 算法后跑分回归可比对；**新增**：①
   篡改外部文件后 edit_file 触发 StaleContent 报错而非盲写；② 50KB+ 工具输出被截断且完整落盘可 Grep；③ 同一目标连续失败 3
   次自动升级人工；④ verifier 用独立 agent 只读评审 diff（maker/checker）。
4. **Loop 自动化** [LE]：配置一个每日 triage loop（`harness run --agent loop-triage --dir <worktree>`），产出写 STATE.md；模拟
   token 触顶 80%，观察自动降级为 report-only 且 kill-label 生效。
