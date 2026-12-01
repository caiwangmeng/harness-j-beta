# harness-j 实现纪要 v1（M1-M3 骨架：入口层 + 核心引擎层）

> 对应设计：`Harness概要设计-v2.md` / `Harness详细设计-v2.md`
> 生成时间：2026-11-27。工程根：`/Users/apple/soft/ai/harness-j/`（11 个 Maven 模块，49 个 Java 文件，约 3400 行）
> 本轮目标：按"分层即模块"原则搭建工程，**先落地入口层与核心引擎层**，其余层给接口+可运行实现。

---

## 1. 交付物总览

```
harness-j/
├── pom.xml                    父POM：Java 21(release)、jackson-bom 2.17.2、junit-bom 5.10.2、shade
├── harness-schema/            统一数据模型（唯一通用语言）
├── harness-ctx/               Ctx：取消/超时/attributes + Span 载体
├── harness-event/             EventBus + 生命周期事件清单
├── harness-store/             SessionStore 接口 + InMemory 实现（持久化优先语义）
├── harness-llm/               LlmClient 流式接口 + 错误分类 + RetryPolicy + Retrying + Mock
├── harness-permission/        Rule/RuleSet(findLast+wildcard) + PermissionEngine + ApprovalManager
├── harness-tool/              ToolRegistry + Middleware + Truncate + read/write/edit/bash
├── harness-context/           PromptComposer / Compactor / Overflow / Recovery / ReminderInjector
├── harness-agent/             Agent 定义 + AgentRunner 接口（破 tools↔engine 环）
├── harness-engine/            ★核心引擎：AgentEngine Main Loop（本轮主交付）
├── harness-cli/               ★入口层：Main/Assemble/TerminalReporter（本轮主交付）
└── tools-verify/Check.java    离线工具层校验器（不依赖 surefire）
```

层间依赖单向：`cli → engine → {llm, store, permission, tool, context, agent, event} → {schema, ctx}`，零循环。

## 2. 关键点：设计铁律 → 代码落点

| 设计原则/铁律                  | 代码落点                                                                                                                                                                                            |
|--------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| P5 持久化优先：内存不持有历史         | `AgentEngine.buildHistory()` 每轮调 `store.workingMemory()` 重载投影（详细设计 §2①）                                                                                                                         |
| 三重退出条件                   | `AgentEngine.loop()`：`isFinishedText && !hasUnresolvedTools && lastAssistant.id > lastUser.id`（§2②，对齐 OC prompt.ts:1111）                                                                        |
| Thinking 双阶段"小黑屋"        | `enableThinking` 时先 `streamOnce(tools=List.of())` 无工具纯文本规划，再带工具行动（F-02；机制硬隔离非提示词）                                                                                                               |
| ToolCall↔ToolResult 成对连续 | `executeToolCalls()` 按模型发出顺序回填 `Message.observation(callId,…)`（约束3）；`Part.ToolState` 四状态机跟踪                                                                                                     |
| arguments 延迟解析           | `ToolRegistry.execute()` 用 Jackson 解 `JsonNode` 交工具自取，Main Loop 不懂工具细节（约束2）                                                                                                                     |
| F-08 Fork-Join           | 全只读批次 → `Executors.newVirtualThreadPerTaskExecutor()` 并发 + 预分配数组按索引保序；含写 → 串行（§2）                                                                                                               |
| F-12 视图压缩、全量存储           | `Compactor.compact()` 纯函数：远期工具输出掩码/保护区掐头去尾，永不删 ToolCall、不改 store 数据                                                                                                                             |
| F-14 Recovery 错误码        | 工具内嵌 `ERR_*` 码（ERR_EDIT_NOT_FOUND/MULTI_MATCH/STALE_CONTENT…），`Recovery.enhance()` 按码拼接救援指南                                                                                                     |
| F-15 Reminders 防死循环      | `ReminderInjector.fingerprint(name+归一化args)` 滑动计数，连续≥3 失败注入 synthetic USER 严厉警告，成功复位（阈值3与 OC DOOM_LOOP 互证）                                                                                      |
| F-16/17 权限执行前拦截          | 工具经 `BaseTool.AskGateway` → `PermissionEngine.decide`（ALLOW/ASK/DENY）→ ASK 时 `ApprovalManager.request` 挂起 `CompletableFuture`；**reject 级联拒绝同 session 全部 pending** 且默认断循环（可配 continueLoopOnDeny） |
| F-25 LLMEvent 流式协议       | `LlmEvent` sealed：Text/Reasoning/ToolInput 三段式 + ToolCallReady + Finish(usage)；参数完整才落库执行（§1/§3）                                                                                                 |
| F-26 重试分类                | `LlmException` 5 类；ContextOverflow/Aborted/Auth **永不重试**，5xx/限流退避；有 retry-after 用之，否则 500ms×2ⁿ 封顶 30s（`RetryPolicy`）                                                                            |
| F-27 截断中间件               | `ToolRegistry` 统一出口应用 `Truncate`：2000行/50KB，完整输出落盘 `tool-output/`，提示语含"勿整读、用 Grep/offset"指引；bash 自带 tail 保留并豁免                                                                                  |
| F-28 坏调用兜底               | 未知工具 → isError 文案"可用工具列表+请重写调用"；非法 JSON → "请重写输入使其满足 schema"；工具抛异常 → catch 转 isError（循环永不崩）                                                                                                     |
| edit 容错阶梯                | `EditTool.ladder()` L1 精确→L2 换行归一→L3 Trim→L4 去缩进窗口；多处命中>1 拒绝盲替换（安全底线）；**CAS**：`FileStates` 记录 read 快照，写前比对不符 → ERR_STALE_CONTENT（吸收 OC 教训）                                                      |
| bash 四底线                 | 120s 超时(不报 error 返回已捕获输出+转后台提示)、workDir 绑定、stdout+stderr 合并原样回传、**尾保留** + ProcessHandle 进程树杀 + stdin=/dev/null（修常驻服务卡死坑）                                                                        |
| F-34 steps 软着陆           | `--turns N` 到限步强制小黑屋（无工具），逼模型文本收尾而非硬砍                                                                                                                                                           |
| Reporter 反转              | 引擎零 print；`TerminalReporter` 仅订阅 EventBus（F-04 终态，为 TUI/SSE 留位）                                                                                                                                 |
| AgentRunner 破环           | `harness-agent` 只放接口，engine 实现；未来 task 工具只依赖接口                                                                                                                                                  |
| 装配序列                     | `Assemble.build()` 六步纯手工 DI（store→provider→retrying→registry(4工具)→permission/approvals→engine→reporter），与详细设计 §0 一致                                                                             |

## 3. 我做了的（含验证证据）

1. **工程骨架**：父 POM + 11 个分层模块 pom；依赖版本全部离线可得（jackson 2.17.2 / junit 5.10.2）。
2. **schema 层**：Message/Part(sealed+ToolState 四态)/LlmEvent(sealed)/ModelLimit/Ids(单调 id)/ToolDefinition——v2 设计的
   parts 模型完整落地。
3. **ctx 层**：Ctx（父→子级联取消、withTimeout、checkCancelled 协作式、attributes 链式查找）+ Span 载体。
4. **event 层**：EventBus（类型订阅+通配订阅+异常隔离）+ 14 类生命周期事件。
5. **store 层**：Session/SessionStore/Task(Compaction/Subtask)/InMemorySessionStore——含 `workingMemory()` 压缩投影+孤儿
   observation 剔除；RWMutex+拷贝视图。
6. **llm 层**：LlmClient(Request.toolless=小黑屋语义)、LlmException 分类、RetryPolicy、RetryingLlmClient、**MockLlmClient(
   脚本化，全链路测试基石)**。
7. **permission 层**：Rule/RuleSet(**findLast 遮蔽 + wildcard `git *` 特例匹配裸 git** + 默认 allow 底色)
   、DefaultPermissionEngine(session 覆写叠加+deny 即隐藏 filterVisible)、ApprovalManager(**once/always/reject + reject
   级联 + 超时兜底 + ctx 取消联动**，taskId=ToolCallID)。
8. **tool 层**：ToolRegistry(重名告警/按名排序 payload 稳定/中间件链/异常兜底) + Truncate(落盘+7天目录+双版指引) + 内置
   read(行号/三重截断/目录/二进制嗅探/did-you-mean)/write(原子写+自动建目录)/edit(**4 级阶梯+唯一性+CAS**)/bash(
   四底线+尾保留+进程树杀)。
9. **context 层**：PromptComposer(内核+**AGENTS.md 多级 first-win**+Skills 元数据两段式+Plan Mode 三步协议注入)
   、Compactor(机械视图压缩)、Overflow(量化水位线)、Recovery(错误码救援表)、ReminderInjector。
10. **agent 层**：Agent(primary/subagent 预设：explore=只读沙箱 10 轮关慢思考) + AgentRunner 接口。
11. **engine 层（主交付）**：AgentEngine 完整 Main Loop + streamOnce 事件消费 + executeToolCalls(
    Fork-Join/Recovery/Reminders/审批) + runSubagent(隔离 session 递归引擎) + compaction 任务处理。
12. **cli 层（主交付）**：零依赖参数解析(`run -p -d -s --thinking --plan --turns --no-yolo`)、headless + 交互 REPL(运行中
    /approve|/reject)、TerminalReporter(ANSI 着色)、demo mock 脚本。
13. **验证**：
    - `mvn -o clean package -DskipTests`：11 模块全绿，产出 2.4MB 可执行 fat-jar；
    - jar 冒烟：`turn1 bash(输出回填) → turn2 文本 → 原因=natural 结束`；`--thinking`、`--plan` 均稳定；
    - `tools-verify/Check.java` 8 项断言全 PASS：write 建文件 / read 带行号 / edit L1 / edit L4 缩进容错 / **edit
      多处命中安全底线** / **edit CAS 防陈旧写** / bash 合并输出 / 未知工具兜底；
    - `mvn -o test-compile` 全绿（引擎 JUnit 用例可编译，见 §4.9）。

## 4. 我没做的（诚实清单 = 后续里程碑）

| #  | 缺口                                                                    | 现状                                                                                        | 补位里程碑                                                                   |
|----|-----------------------------------------------------------------------|-------------------------------------------------------------------------------------------|-------------------------------------------------------------------------|
| 1  | **真实 Provider**                                                       | llm 层只有 Mock；未写 OpenAI 兼容/Anthropic 的 HTTP+SSE 客户端                                        | M1/M3；替换 `Assemble.buildClient` 即可，接口已就位                                |
| 2  | **SQLite 事件溯源**                                                       | 用 InMemorySessionStore；跨进程 resume 未真正成立（单进程内"每轮重载 DB"语义已成立）                               | M1/M7；实现 `SessionStore` 接口的 sqlite-jdbc 版（注意本机 .m2 无 sqlite-jdbc，需联网拉取） |
| 3  | **CostTracker/Tracing**                                               | usage 透传了但没计价没落 session；Span 有载体没导出                                                       | M7；装饰器插在 RetryingLlmClient 外                                            |
| 4  | **LLM 摘要压缩轨**                                                         | Compactor 只实现机械掩码；OC 的固定模板滚动摘要+tail 预算+prune 标记未做（Task.Compaction 队列与 runCompaction 占位已在） | M4                                                                      |
| 5  | **doom_loop 执行前审批**                                                   | Reminders 事后警告已做；OC 的"执行前弹审批"两段式未接 Permission                                             | M5                                                                      |
| 6  | **bash arity/AST**                                                    | 权限对 bash 整条命令匹配，未做管道/&&拆链 + `git checkout *` 前缀记忆粒度                                       | M6                                                                      |
| 7  | **Snapshot/Undo**                                                     | 未做 git 影子目录；YOLO 的"后悔药"暂缺（README 已注明用用户 git 兜底）                                           | M7                                                                      |
| 8  | **Subagent task 工具**                                                  | AgentRunner+runSubagent 已通，但 task 工具未注册（tools↔engine 破环接口已就位）；权限继承是透传父规则非"deny 集推导"       | M5                                                                      |
| 9  | **JUnit 运行**                                                          | 用例已写并 test-compile 通过；本机离线缺 surefire junit-platform provider 跑不了                          | 联网后 `mvn test` 即启用                                                      |
| 10 | **MCP / question 工具 / serve(SSE) / 飞书 im / eval / worktree-loop CLI** | 设计模块未建（§0 已声明）                                                                            | M6-M9                                                                   |
| 11 | **read_skill 工具**                                                     | PromptComposer 只注入技能元数据；SKILL.md 正文懒加载工具未注册                                               | M4                                                                      |
| 12 | **错误码贯通**                                                             | edit/bash 已用 ERR_* 码；write/read 部分仍是中文文案（Recovery 双轨匹配已兼容）                                | M2 顺手统一                                                                 |
| 13 | **流式 start/end 事件利用**                                                 | ToolInputDelta 分片在 Mock 里没分片发出（真实 provider 需要），引擎端缓冲逻辑已兼容                                 | 接真实 Provider 时验证                                                        |

## 5. 环境与已知坑（重要）

- **必须 JDK 21**：系统默认 `java` 是 1.8（`/Library/Java/JavaVirtualMachines/jdk1.8.0_151`）；可用 21 在
  `/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home`。命令行构建务必先 `export JAVA_HOME=…temurin-21…`。
- **IDEA 打开全红的根因**（连 `String` 都解析不了）：
    1. IDEA 注册的 SDK "21" 指向 `~/soft/dev/java/jdk-21.jdk/Contents/Home`——该目录**损坏**：缺 `lib/modules`（JDK
       核心镜像），实测 `bin/java -version` 报 `Failed setting boot class path`。SDK 无效 → 所有模块解析不到 JDK 系统类 →
       一切爆红。
    2. **IDEA 2021.1 版本过老**：不识别 `maven.compiler.release=21`（导入后把模块标成 `JDK_1_8`，见各 `.iml`），且不支持本项目大量使用的
       Java 17+ `sealed` 与 Java 21 模式匹配 switch——就算修好 SDK，语法层仍会报错。

    - **解法（必须）**：升级 IDEA ≥ 2023.2（Java 21 完整支持），Project Structure→SDKs 删除坏 "21"，添加
      `/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home`，Project SDK 选中它 → Maven 面板 Reload All Maven
      Projects（iml 语言级会自动纠正）。
    - 临时替代（不升级）：`⌘;` 只把 SDK 路径改指 temurin-21 可消掉 String 等类红线，但 sealed/pattern-switch 语法红仍在，不推荐长期用。
- **surefire 离线不可跑**：`.m2` 缺 `surefire-junit-platform` provider；用 jar 冒烟 + `tools-verify/Check.java` 代替（§3.13）。

## 6. 运行手册

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home
cd /Users/apple/soft/ai/harness-j
mvn -q -o clean package -DskipTests

# headless：演示完整循环（bash→observation→文本→退出）
$JAVA_HOME/bin/java -jar harness-cli/target/harness-cli-0.1.0-SNAPSHOT.jar run -p "冒烟测试" -d /tmp/demo

# 交互 + 审批（非 YOLO 下 ASK 规则会挂起等待 /approve <id>）
$JAVA_HOME/bin/java -jar harness-cli/target/harness-cli-0.1.0-SNAPSHOT.jar --no-yolo

# 开关：--thinking 双阶段 | --plan PLAN.md 协议 | --turns N 软着陆 | -s 会话复用 | --model m
```

## 7. 下一步建议（按 ROI）

1. **真实 Provider（OpenAI 兼容流式）** → CLI 立刻可跑真任务（半天量级，Mock 的 Request/事件协议已就位）。
2. **SQLite SessionStore** → 兑现"崩溃续跑"验收场景 1。
3. **CostTracker + usage 落库** → 溢出触发与 O(n²) 曲线才有真实数据，解锁双轨压缩调参。
4. **doom_loop 前置审批 + bash 拆链 arity** → 生产审批剧本（验收场景 2）补全。
