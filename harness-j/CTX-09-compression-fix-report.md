# CTX-09 上下文压缩卡死修复报告

日期：2026-12-25　水位线 `DEF_COMPACTION_THRESHOLD=0.6`

## 症状
会话到 0.6 水位线触发压缩后**卡住**：不自续、不推进，必须外部点暂停。运行时痕迹
`compaction_start` 20 次 / `compaction_done` 仅 8 次；复现时 6 秒内 299 次压缩、主模型 0 次调用。

## 根因（两处，叠加成闭环）

### P0-1　`SummaryCompactor.Llm.resolveTailStart` 的 ceiling 在「单轮超 ceiling」时完全失效
`resolveTailStart` 默认按**轮**粒度切 tail。ceiling 回缩的唯一出口是：

```java
while (byTurns < lastTurn && regionTokens(...) > ceil) { byTurns = starts.get(++pos); }
```

工具密集会话里，用户提一次问、agent 跑上百步，**这整轮就是十几万 token**，本身就超 ceiling。
此时 `byTurns == lastTurn`，`while` 第一段条件恒假 → **ceiling 形同不存在** → 保护区 = ceiling 的
6~8 倍（纯函数 ProbeO 实测：`kept=120010`, `ceiling=15000`, **8.0×**）→ head 只剩一条 system
→ 压缩对投影**零收益** → 溢出判定输入不变 → 预检每轮恒触线。

这条发生在 `llm-summary` **主路径**，不需要子引擎降级。

### P0-2　压缩无收益时没有止损，且预检 `continue` 绕过 safety_cap
零收益后，预检分支 `continue` 回循环顶——而 `continue` 在 `turn++` **之前**，
`DEF_SAFETY_TURN_CAP` 对这条循环完全不计数。于是「触线→压缩→无收益→再触线」无限自挤。

`WindowGauge.GaugeState.staleToCompact()` 只对 `UNDER` 放行，`OVER` 恒不 skip，与零收益形成闭环。

### P1-2　子引擎 `compactionService=null` → 降级 marker → 投影 0.02%
`runSubagent` 给子引擎传 `null` 压缩服务，子会话压缩走 `marker()` 降级（只落 marker、不产 summary）。
`Projection.workingMemory` 铁律「无 summary 顶替绝不清空 head」→ 压缩后投影只剩
[marker, summary, 新消息]，实测占 usable 0.02%（用户看到的「压缩后只剩 1%」）。

## 修复

| 位置 | 改动 |
|---|---|
| `SummaryCompactor.resolveTailStart` | 检测到「最后一个真人轮自身超 ceiling」→ 改走新增的消息粒度 `shrinkTail`（按 token 预算回缩，切点对齐 observation 之前不拆对，保底 tail/head 各 ≥1 条）。无真人轮形状**维持原「全入 head」语义**（避免孤儿 observation）。 |
| `SummaryCompactor.shrinkTail`（新增） | 从尾向前累加到 `tokenBudget`；`isObservation` 左移对齐；左移天然停在 `lastTurn+1`（探针 ProbeP 证实），故无需额外下界参数。保护区实际下界是「一个完整 step」（并行批次不可拆），极端单块超 ceiling 时交给 P0-2 的止损闸，不再空转。 |
| `AgentEngine.triggerCompaction` | 止损闸**下沉到唯一漏斗**，三个自动触发点（pre_check / stream_finish×2 / provider_413）全覆盖。两道闸：连续无收益 ≥ `DEF_COMPACTION_STALL_LIMIT(2)`、总次数 ≥ `DEF_COMPACTION_ROUNDS_CAP(10)`。命中即拒绝入队、返回 false，调用方**不得 continue**（否则原地空转），改落入真实轮次交 provider 裁决。手动压缩不受闸约束。 |
| `CompactionCoordinator.drain` | 返回「本轮压缩有无收益」：每条压缩前后各取同源纯读视图 `hooks.view` 比**字符量**（非条数——压缩必增 marker/summary/续跑残骸，条数判收益必假阴性）。无收益记 `compaction_no_gain` 事件。 |
| `AgentEngine.handleTasks` | 把 drain 收益写回 per-run 的 `RunState.compactionStalls`（有收益归零）。手动压缩路径传 null 不对账。 |
| `RunState` | 新增 per-run `compactionStalls` / `compactionRounds`（严禁实例字段：会复现 blocked 跨会话串味事故）。 |
| `EngineDefaults` | 新增 `DEF_COMPACTION_STALL_LIMIT=2` / `DEF_COMPACTION_ROUNDS_CAP=10`（R3 规划本已写「连续无收益 ≤2 次后停机 WARN」，代码从未实现，本次补上）。 |
| `runSubagent` | 子引擎 `compactionService` 继承父引擎而非 null（`Llm` 字段全 final、compact 按入参 sessionId 读写，父子共用无共享可变状态）。 |

## 验证

### 纯函数（ProbeL / ProbeO，ceiling 边界）
```
形状                        修复前占ceiling   修复后占ceiling
1 真人轮 × 200步×3k字          6.0×            0.5×
2 真人轮 × 100步×3k字          —               0.5×
6 真人轮 × 30步×3k字           —               0.9×
40 真人轮 × 2步×1k字           —               0.5×
```
ProbeO（未打补丁旧 jar）实测：用例1 在旧实现下 `tailStart=0, kept=120010, 8.0×` → **失败**；
证明新增回归用例是有效护栏，不是「跟着新代码一起绿」。

### 线上真实历史对照（ProbeT，/tmp/probe/real.db = 生产 harness.db 副本）
取真实会话按新旧实现跑同一 resolveTailStart（usable=200k，历史确实超线）：
```
会话(真实)                 形状        旧 headTok   新 headTok   旧实现结论
sub-1797859049166-002201   真人轮×1(40步)      0      62,023     零收益(head空) ← P0-1 单轮超ceiling
web-1797906004733          真人轮×2          986         986     有收益(新旧一致)
cli-3b79b1f5156f           真人轮×10      75,258      75,258     有收益(新旧一致)
```
即：**线上确实存在单真人轮装几十步的会话**（P0-1 主因形状），旧实现压不动（head=0）；
正常多轮会话新旧行为完全一致（无回归）。修复后真实会话 tail 占 ceiling 全部 ≤0.94×。

### 端到端（ProbeN，真实 SummaryCompactor.Llm + 真实 AgentEngine，摘要轨 mock）
形状：1 个真人轮 + 60 个巨型 step（约 48 万字符），必然触线且单轮远超 ceiling。
```
                 修复前           修复后
stopReason       永不返回(外部kill)  natural
主模型调用         0 次             3 次
compaction_start  299              3
compaction_done   8                3
投影条数          122(压完不降)      122 → 9
耗时              无限             701 ms
残留任务          持续堆积          0
no_gain/stall_stop —               2 / 1  ← 止损闸按预期工作
```
四项断言 N1(投影被裁) N2(自续) N3(次数≤12) N4(闸拦停) 全 PASS。

### 回归
- `harness-context`：81 全绿（含新增 5 用例：单轮超ceiling回缩、切点不拆对、正常形状不受影响、并行批次整批进tail）
- 全仓 `mvn install`：全 SUCCESS（签名变更未波及下游公共 API）
- 全仓 `mvn test`：context 81 / engine 107 / cli 144 / observability 20 / multi-input 5 等全绿（BUILD SUCCESS）

改动规模：6 文件（见 git diff，含新增用例 5 个：ceiling 回缩×2、并行批次、无user轮大历史、微型历史对照）。
注：曾疑"tail 起点落在 ASSISTANT 造成连续同角色会被 provider 400"——已核实 Anthropic 官方文档
（docs.claude.com/en/api/messages：*Consecutive user or assistant turns will be combined into a single
turn*），服务端自动合并，无需客户端整形。

### 终极验证：线上真实历史 × 真实 AgentEngine 主循环（ProbeV）
构造数据只能证明函数级正确；本验证用生产库副本里的真实会话（`web-1797906004733`，875 条消息、
13 个真人轮、投影 ≈107k tokens、窗口 150k ⇒ 0.6 线≈88.8k，**确实超线**），跑完整 `eng.run()`：
```
                      修复前(线上实测)      修复后(同一真实历史)
stopReason            永不返回·外部终止      natural
主模型调用             0 次                  3 次
投影条数              压完不降               359 → 67
占 usable             贴顶/塌陷             72.3% → 10.7%   ← 正合 tailBudgetRatio=0.10
compaction start/done 299 / 8               4 / 4           ← 无悬挂任务
no_gain / stall_stop  无留痕(当时没这机制)    2 / 1           ← 止损闸按预期拦停
tailStartId           —                     可回查=true，投影含真实正文 38 条
残留任务               持续堆积               0
耗时                  无限                   2343 ms
```
V1 自压自续 / V2 占用落正常区间 / V3 次数有界 / V4 未退化成空 tail —— 四项全 PASS。
探针一律跑在 /tmp 的库副本上，生产 harness.db 未被写入。

## 已证伪的两个疑虑（避免后续重复排查）
1. **「tailStartId 因 normalize 合成 id 而悬空 → Projection 退化成空 tail」**
   用线上真实历史 + 真实 SummaryCompactor.Llm 落库后回查（ProbeU）：两个会话的 `tailStartId`
   均**非** `synth:` 前缀，且都能在压缩前的 raw 消息中找到（`可回查=true`）。该假设不成立。
   压缩后投影 **37 条 / 9.78%**、**61 条 / 7.99%**（≈ `tailBudgetRatio=0.10` 预期），健康。
2. **「生产库是否存在 0 真人轮会话」** —— 全表 11 个会话逐一按 `isHumanTurn` 精确语义统计
   （role=USER && 非 observation && 非引擎代笔），**全部 ≥1 真人轮**，最少的是 `sub-` 会话
   99 条/**1 真人轮**（正是 P0-1 的"单轮装几十步"形状）。故 P1 修的是逻辑洞，P0-1 才是线上主因。
3. **「tail 起点落在 ASSISTANT → 连续两条 assistant → provider 400」**
   Anthropic 官方文档明确 *Consecutive user or assistant turns in your request will be combined
   into a single turn*（docs.claude.com/en/api/messages），服务端自动合并，客户端无需整形——
   这也解释了本工程 `AnthropicClient.buildBody` 从不合并同角色的原因。

## 遗留 / 后续建议
0. 一处过程性误判已纠正：曾把真实库 sub- 会话在 usable=980k 下的"head=0"当作零收益 bug
   复现——实际该会话总量(81k)未超 ceiling(196k)，**没到线不压是正确行为**；有效对照仅取
   历史确实超线的小窗口口径（见上表）。
1. `staleToCompact()` 仍只对 UNDER 放行——P0-2 的止损闸是「压不动就停手交 provider」，
   治标；若要更彻底，可让 GaugeState 在「连续无收益」时也进入一个可 skip 的终态。
2. 并行工具批次的保护区下界是「一个完整 step」，极端（单块 > ceiling）时仍会偏大，
   靠止损闸兜底不再空转。彻底解法需要在 step 内进一步拆 observation（涉及拆对安全，成本高）。
3. ProbeN 的 mock 主模型恒报大 usage 是**探针形状**；真实 provider 413 走同一漏斗，已被闸覆盖。
