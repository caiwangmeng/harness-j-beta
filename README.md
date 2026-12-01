# harness-j

> 为大模型写的微型操作系统（Agent Harness）。技术栈：**Java 21 + 虚拟线程 + 零应用框架纯手工装配**。
> 设计依据：`Harness概要设计-v2.md` / `Harness详细设计-v2.md`（融合 go-tiny-claw 课程 + opencode 1.17 源码 + Claude
> Code/Codex/pi/Aider/SWE-agent 经验）。
> **分层即模块**：架构每一层对应一个独立 Maven 模块，层间单向依赖、零循环。

## 模块地图（层 → Java 模块）

| 模块                   | 层        | 职责                                                                                | 状态              |
|----------------------|----------|-----------------------------------------------------------------------------------|-----------------|
| `harness-schema`     | 通用语言     | Message/Part/ToolCall/LlmEvent/ModelLimit/Ids/错误码                                 | ✅ 实现            |
| `harness-ctx`        | 横切-上下文   | Ctx 取消/超时/attributes、Span 载体                                                      | ✅ 实现            |
| `harness-event`      | 横切-事件    | EventBus 进程内 PubSub + 生命周期事件清单                                                    | ✅ 实现            |
| `harness-store`      | 横切-存储    | SessionStore 接口 + **持久化优先**投影读写；InMemory 实现（SQLite 版同接口替换）                        | 🟡 内存版          |
| `harness-llm`        | 模型接入     | LlmClient 流式接口 + 错误分类 + RetryPolicy + Retrying + Mock                             | 🟡 无真实 Provider |
| `harness-permission` | 权限安全     | Rule/RuleSet(findLast+wildcard) + PermissionEngine + ApprovalManager(挂起/级联reject) | 🟡 简化 arity     |
| `harness-tool`       | 工具执行     | ToolRegistry + Middleware + Truncate(落盘) + 内置 read/write/edit(阶梯+CAS)/bash        | ✅ 核心可用          |
| `harness-context`    | 上下文工程    | PromptComposer(AGENTS/Skills) + Compactor(视图压缩) + Overflow + Recovery + Reminders | 🟡 LLM摘要轨待补     |
| `harness-agent`      | 编排       | Agent 定义 + **AgentRunner 接口**（打破 tools↔engine 循环）                                 | ✅ 实现            |
| **`harness-engine`** | **核心引擎** | **AgentEngine Main Loop**：持久化优先/Thinking双阶段/Fork-Join/溢出三触发/steps软着陆/中断清理         | ✅ **本轮主交付**     |
| **`harness-cli`**    | **入口交互** | Main(headless+REPL) + Assemble(六步DI) + TerminalReporter                           | ✅ **本轮主交付**     |

> 未建模块（后续里程碑）：`harness-observability`(CostTracker/Tracing)、`harness-eval`、`harness-im`、`harness-snapshot`、
`harness-mcp`。当前以接口位或 TODO 标注。

## config/ 目录

`config/harness.conf`（600 权限，已 gitignore）集中存放：

- `JAVA_HOME`：Java 21 路径（`/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home`）
- `HARNESS_PROVIDER/BASE_URL/API_KEY/MODEL`：与 opencode 同一百炼 token-plan 端点（Anthropic 协议，auto 等模型）

CLI 的 `Assemble` 自动加载（查找顺序 `$HARNESS_CONF → ./config/harness.conf → ../config/harness.conf`，环境变量优先）。
一键使用：`./config/harness.sh run -d <dir> -p "任务"` 或 `./config/harness.sh serve 48080`。
模板见 `config/harness.conf.example`。

## 构建与运行

```bash
export JAVA_HOME=/Library/Java/JavaVirtualMachines/temurin-21.jdk/Contents/Home   # 需 21，系统默认是 8
mvn -o clean package -DskipTests

# headless（默认 mock provider，无需 API key，演示完整 Main Loop：一次 bash + 一次收尾）
java -jar harness-cli/target/harness-cli-*.jar run -p "冒烟测试" -d /tmp/demo

# 交互 REPL（支持运行中 /approve <id>、/reject <id>）
java -jar harness-cli/target/harness-cli-*.jar --no-yolo

# 开关：--thinking(慢思考双阶段) --plan(PLAN.md协议) --turns N(软着陆) --session id --model m
```

> 离线环境 surefire 的 junit-platform provider 不可下载，`mvn test` 暂不能跑；已用
> ①可执行 jar 端到端冒烟，②`tools-verify/Check.java` 独立校验工具层（write/read行号/edit
> L1+L4+多处安全底线+CAS防陈旧/bash合并输出/未知工具兜底，全 PASS）。联网后 `mvn test` 即启用 JUnit 5 用例。

## 设计铁律在代码中的落点

- **持久化优先**：`AgentEngine.buildHistory()` 每轮从 `store.workingMemory()` 重载，内存不持有真源。[§2]
- **三重退出条件**：`loop()` 中 `isFinishedText && !hasUnresolvedTools && lastAssistant.id>lastUser.id`。[§2②]
- **ctx 第一参数全链路透传**：所有接口首参 `Ctx`，取消/超时经 `Ctx.withTimeout` 级联。[约束1]
- **ToolCall↔ToolResult 成对**：`executeToolCalls()` 按发出顺序 `Message.observation(callId,...)` 回填。[约束3]
- **延迟解析**：`ToolRegistry` 用 Jackson 把 `rawArguments` 解成 `JsonNode` 交工具自己读，Main Loop 不懂工具细节。[约束2]
- **deny 即隐藏 / 审批挂起**：`runOneTool` 的 AskGateway 调 `PermissionEngine.decide`，ASK 时 `ApprovalManager.request`
  park `CompletableFuture`。[§6]
- **视图压缩全量存储**：`Compactor.compact()` 纯函数掩码，`FileStates` 记录 read 快照供 edit CAS。[§4.3/§5.2]
- **Thinking 小黑屋**：`enableThinking` 时 Phase1 以 `tools=List.of()`（请求不带工具）硬隔离。[§2]
- **Fork-Join**：全只读批次走虚拟线程并发、含写则串行，结果按索引保序。[§5.4]

## 目录

```
harness-j/
├── pom.xml                 # 父：Java 21、jackson-bom、junit-bom、shade
├── harness-schema/ ... harness-cli/   # 11 个分层模块
└── tools-verify/Check.java # 离线工具层冒烟校验器
```

## Web 控制台

前端目录：`/Users/apple/soft/ai/harness-front/harness-h5`（零构建 vanilla JS）。

```bash
HARNESS_WEB_DIR=/Users/apple/soft/ai/harness-front/harness-h5 \
  $JAVA_HOME/bin/java -jar harness-cli/target/harness-cli-0.1.0-SNAPSHOT.jar serve 48080
# 打开 http://localhost:48080
```

能力：多会话侧栏 / SSE 流式打字机 / 思考块 / 工具卡片(状态+输出展开) / 审批卡片(once/always/reject) /
提问卡片(选项+自答) / 运行中输入=注入转向 / 停止按钮 / 花费统计。API：/api/{sessions,history,run,stop,approve,answer,event}。

## 日志在哪里

- **会话日志**（每个 session 一份）：`<系统临时目录>/harness/logs/harness-<sid>.log`
    - macOS 下系统临时目录即 `$TMPDIR`（如 `/var/folders/.../T/`），可用 `harness-j-log` 直接看最近会话；
    - CLI run/repl：boot 输出会自动并入 `harness-<sid>.log`，整个进程只产出这一份文件；
    - serve：每个会话独占一份文件，并发互不串台；进程级启动噪声落在 `harness-serve-boot-<ts>.log`。
- 进程 stdout 镜像（nohup 落点）：`~/.harness-j.log`（`harness-j-log [行数|follow]`）
- 事件溯源表: `<工作区>/.harness/harness.db`（`harness-j-log db`）
- Span trace: `<工作区>/.harness/traces/*.json`（`harness-j-log trace`）
- 工具输出全文: `<工作区>/.harness/tool-output/`
