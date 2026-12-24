# ShadowGit 修复方案（待决策，未实施）

日期：2026-12-24　依据：web-1797911038692 会话 13:49 熔断现场 + 源码逐行核对

## 0. 设计约束（来自需求方）

1. 尽量不进 harness-j 核心代码（AgentEngine / ServeCommand / Main / harness-common / harness-event 一律不动）
2. 保持独立模块 + 事件驱动，将来可以整块摘掉不留残留
3. 可插拔：一个开关即可完全停用

现状有利：`harness-snapshot` 的 pom 只依赖 log/common/schema/ctx，**不依赖 engine**，是叶子模块。所有修复都能落在模块内部。

---

## 1. 已确证的病灶（三条，按因果排序）

### 病灶 A：脏链头把软失败升级成永久熔断（致命，必修）

```
ShadowGit.java:124  commit-tree 成功 → 造出 7436f352
ShadowGit.java:134  update-ref step-13 失败（对象已被并发 prune 删掉）  ← L367-370 只 warn，吞异常
ShadowGit.java:136  update-ref head    失败（同一对象）
ShadowGit.java:137  headCache.put(sid, commit)   ← 无条件执行，内存链头 = 野指针
下一轮 track：headOf() 命中脏缓存 → commit-tree -p 7436f352 → git fatal
ShadowGit.java:141  disabled = true  → 该工作区永久失去快照（直到重启进程）
```

实测印证：`.harness/snapshot/d35f9d1d` 里 `cat-file -e 7436f352...` → NOT-FOUND；
本会话快照链定格在 `step-12 13:48:54`，而该会话此后又跑了 200+ 轮（含 run4 的 92 轮）。

### 病灶 B：prune --expire=now 与 track 抢同一个仓库（竞态根源，必修）

`schedulePrune()`(L157-169) 在**后台虚拟线程**跑 `repack -a -d` + `prune --expire=now`，
而影子仓 `gitDir` 是**同工作区所有会话共享**的（`INSTANCES.computeIfAbsent(workTree)`，L46/L51）。
13:49:16.493 会话 web-1797906004733 满 40 步断链触发 gc，同一秒删掉了本会话刚 commit-tree 出的对象。

关键技术点（决定修法）：
- `git repack -a -d` 自身**有缓冲**——默认等价 `--unpack-unreachable=default`（近 2 周不可达对象解包保留），不是杀手
- **杀手是紧随其后的 `prune --expire=now`**：对 loose 对象按 mtime 判定，`now` = 零缓冲
- 新造对象的 mtime = now，只要 expire 给任何缓冲期，它就不可能被删

### 病灶 C：track 内部顺序把窗口拉宽（加固项，必修）

现在的顺序是「造对象 → 删旧 ref → **起 gc** → 才锚定 ref」。
gc 在新对象无 ref 保护时就开跑，等于自己制造竞态。顺序应当是「造对象 → **先锚定** → 再清理 → 再回收」。

注：breakChain 时新 ref 固定叫 `step-1`(L135)，而旧链里也有 `step-1`。
先写后删会让删除列表误伤自己，**清理列表必须排除本轮目标 ref**——这是个必须处理的细节。

---

## 2. 修改清单

### 改动 1　`ShadowGit.java` updateRef 返回成功与否（L364-371）

```java
// 现在：吞异常、void
private void updateRef(String ref, String commit) {
    try { run(..., "git", "update-ref", ref, commit); }
    catch (Exception e) { log.warn("update-ref {} 失败...", ref, e.getMessage()); }
}

// 改为：返回 boolean，失败带原因上报（不抛，保持 track 不因软失败中断）
private boolean updateRef(String ref, String commit) {
    try { run(...); return true; }
    catch (Exception e) { alert(...REF_FAIL...); log.warn(...); return false; }
}
```

### 改动 2　`ShadowGit.java` track 重排 + 脏链头防护（L126-138）

新顺序（每步都有明确理由）：

```
1. commit-tree  →  得到 commit
2. stepOk = updateRef(step-<n>, commit)      ★ 提前锚定，使新对象立即可达
   headOk = updateRef(head, commit)
3. if (stepOk) headCache.put(sid, commit)    ★ 判据只用 stepOk
   else       headCache.remove(sid)          ★ 绝不留野指针；下轮从 ref 水合回真实旧链头
4. if (breakChain) 删除旧 step ref，逐个 updateRef(-d, 可选 oldvalue)，
   删除列表 = steps 排除本轮目标 ref；任一删除失败 → 跳过本轮 prune
5. if (breakChain && 清理干净) schedulePrune()
6. return stepOk ? commit : null
```

为什么 stepOk 是正确判据而不是「两个都成功」：
- step ref 写成功 → commit 已可达，prune 删不掉 → `headCache` 存它是安全的，撤销点没丢
- 只有 step ref 写失败 → commit 不可达 → 此时**必须**清空缓存，否则复现病灶 A
- head ref 单独失败只是"链头指针落后一帧"，可由 step ref 补救，不该连累本轮

净效果：最坏情况从「整个工作区永久熔断」降级为「丢一帧快照 + 一条告警」。

### 改动 3　`ShadowGit.java` 熔断分级（L139-144）

现在任何异常一次就 `disabled = true`。改为区分两类：

| 失败类型 | 处理 | 理由 |
|---|---|---|
| `git timeout`（exec L478 抛的 IOException） | **立即熔断** | git 真不可用/仓库损坏，重试只会重复卡 20-60s |
| 软失败（ref 写不进、对象不可达、cat-file 非 0） | 连续计数，**≥3 次才熔断** | 单次竞态不该废掉整条能力 |
| 成功后 | 计数清零 | — |

**兼容性硬约束**：现有测试 `hangingGitHitsTimeoutAndCircuitBreaks`（ShadowGitTest:76-99）
断言超时后 `track` 返回 null **且** `available()==false`。所以超时类必须保留"一次即熔断"，
否则该测试红。这条是本方案不能踩的既有契约。

### 改动 4　`ShadowGit.java` prune 加缓冲期 + 体积闸门（L157-169）

```java
// 现在
run(..., "git", "prune", "--expire=now");

// 改为
run(..., "git", "prune", "--expire=" + policy.pruneExpire());   // 默认 1 小时，可 -D 覆盖
```

再加两道降频（实测影子仓仅 5.1M，回收需求本就很弱）：
- **体积闸门**：`.harness/snapshot` 总量 < `pruneFloorBytes`（默认 64M）时直接跳过 gc，只清 ref
- **退避**：距上次 prune 不足 N 小时不重复跑（N 默认 6）
- **让路**：`AtomicBoolean tracking` 置位时 prune 等待/跳过，避免与 track 抢 index（廉价保险）

这三道是"减少触发次数"，改动 2/3 的顺序与缓冲才是"消掉后果"，互为纵深。

### 改动 5（可选，推荐）　新增 `SnapshotPolicy.java`（同模块）

把阈值从散落的字面量收成一个策略对象，支持 `-D` 覆盖——沿用 `keepSteps()`(L394-405) 已有的风格：

| 项 | 默认 | 系统属性 |
|---|---|---|
| keepSteps | 40 | `harness.snapshot.keep`（现有） |
| 熔断阈值（软失败次数） | 3 | `harness.snapshot.breakAfter` |
| prune expire | 60m | `harness.snapshot.pruneExpireMin` |
| prune 体积闸门 | 64M | `harness.snapshot.pruneFloorMb` |
| prune 退避 | 6h | `harness.snapshot.pruneBackoffMin` |
| 总开关 | on | `harness.snapshot.disable=true` |

**为什么不直接往 `SnapshotDefaults.java` 加常量**：该类在 `harness-common`（核心模块）。
为守住"不进核心"的约束，新常量一律落在 snapshot 模块内，`SnapshotDefaults` 一行不动。

### 改动 6（可选）　事件驱动出口，满足"以后可以整块摘掉"

`harness-snapshot` 不依赖 `harness-event`，且 pom 里也没有——加依赖就是反向耦合。
所以走**模块内自定义 sink**：

```java
// 新增于 snapshot 模块，纯 POJO + 函数式接口
public record SnapshotAlert(Level level, String kind, String sessionId,
                            String workTree, int step, String commit, String detail) {}
public interface SnapshotAlertSink { void on(SnapshotAlert a); }
// ShadowGit 增：setAlertSink(SnapshotAlertSink) / 内部 alert(...) 空实现即 no-op
```

kind 取值：`REF_FAIL` / `RESCUE`（本轮 stepOk 失败已弃帧，未连累链头）/ `BREAK`（真熔断）/
`GC_SKIP` / `GC_DONE` / `HYDRATE_FAIL`（ref 水合失败）。

接法（在 cli 装配层，**3 行、可整块删除、删掉零残留**）：

```java
// Assemble.java L117 之后
ShadowGit sg = ...;
sg.setAlertSink(a -> bus.publish(new Events.ErrorOccurred(a.sessionId(), "snapshot", a.detail())));
```

这样 `harness-event` 也**不需要新增 Event record**（复用 `Events.ErrorOccurred`，见 Events.java:170）。
要更强的可观测性再考虑加专用事件类型——那属于可裁剪的第二步。

不接 sink 时，告警只落 log 与本模块状态，**核心侧零改动**。

### 改动 7（可选）　健康查询入口，便于自检

```java
public SnapshotHealth health()   // available / disabled / 连续失败数 / 最近告警 / 各会话链步数 / 影子仓体积
```
在 `ServeCommand` 暴露与否由你定；不暴露就只在测试里用。

### 改动 8　测试（`harness-snapshot/src/test`，新增 `ShadowGitFailureTest.java`）

1. `refFailureNeverPoisonsChainHead`：人为让 update-ref 失败（对 gitDir 的 refs 目录设只读权限制造失败）
   → 断言 track 返回 null、`available()` 仍 true、下一轮 track 成功、无脏 headCache
2. `softFailuresNeedThreeStrikesToBreak`：连续 2 次软失败不熔断，第 3 次才熔断
3. `breakChainAnchorsNewCommitBeforeDeletingOldRefs`：`-Dharness.snapshot.keep=3` 造断链
   → 断言新 commit 可 `cat-file -e`、且 `step-1` 未被误删（针对病灶 C 的细节）
4. `concurrentPruneCannotDeleteFreshCommit`：两实例同 gitDir 交替 track + 手工跑带 expire 的 prune
   → 断言无 nonexistent object
5. `healthExposesFailureCount`（若做改动 7）

回归要求：现有 6 个测试全绿，尤其 `hangingGitHitsTimeoutAndCircuitBreaks` 的"超时即熔断"语义不变；
`tools-verify/SnapshotCheck.java` 跑通。

---

## 3. 明确不改的部分

- `AgentEngine.java`（L612-613 每轮 track、L688 stepSpan 属性、L544 调用栈）——**一行不动**
- `Main.java` 的 `doRevert()`(L396-429)、`ServeCommand.java` 的撤销入口——不动
- `SnapshotHook` 接口的**现有方法签名**不动（新增 set/health 属向后兼容扩展；若走接口 default 方法则连实现类都不受影响）
- `SnapshotDefaults.java`（在 harness-common）不动
- `harness-event` / `harness-schema` / `harness-common` 不动
- `revert()` 内部 L258 会先 track——改动 2/3 修好后这条链路自动受益，无需单改

## 4. 可摘除性证明

将来不想要这块时：
1. `--no-snapshot`（`Assemble.java:117` 已接好 → `SnapshotHook.noop()`）或 `-Dharness.snapshot.disable=true`
2. 删改动 6 的 3 行 sink 注册
3. 整目录 `harness-snapshot/` 从 `<modules>` 摘掉

引擎侧只通过 `SnapshotHook` 接口接触，无任何实现细节泄漏；
`TrackResult` 等新增类型一律留在 snapshot 模块内，不外溢。

## 5. 待你决策的点

| 编号 | 问题 | 我的倾向 |
|---|---|---|
| D1 | 改动 1-4（纯 bug 修复，只动 ShadowGit.java）与改动 5-7（策略化+事件出口）是否一次做完 | 先做 1-4（治熔断），5-7 紧随；两者都不碰核心 |
| D2 | 事件出口要不要接进 EventBus（需加 cli 侧 3 行） | 建议接，成本极低且不接就丢了可观测性 |
| D3 | 熔断阈值取 3 次是否合适 | 合适。软失败连续 3 次基本等于仓库真坏了 |
| D4 | prune expire 取 60 分钟够不够 | 够（新对象 mtime=now，任何正缓冲都封死竞态）；体积闸门 64M 是主要降频手段 |
| D5 | 熔断是否要自愈（冷却后重试），还是保持"本进程永久关" | **建议自愈**：上次 12-22 那批 skill 脚本改动（`~/.harness/skills` 不在任何 git 仓库里）正是因为永久失去快照而无退路 |
| D6 | 是否顺手把 `INSTANCES` 静态 Map 的常驻实例加淘汰 | 优先级低（每实例只几个字段），可留待以后 |

## 6. 现场事实备查（12-24 22:43 实测）

- 影子仓：`.harness/snapshot/d35f9d1d`，**5.1M**；`in-pack 2523 objects (1.82MiB)` + 松散 139 (620KiB)
- `alternate` 指向主仓 `.git/objects`，对象复用生效（"281M/525 commit" 的历史膨胀已治住）
- `refs/harness/` 下 32 条会话链；断链机制在别处正常（web-1797867078666 = 40 refs、web-1797704378412 = 41 refs）
- 本会话链止于 `step-12 = d78fc6a (13:48:54)`，`step-1 = 43823e9 (11:44:29)`
- 熔断仅与进程绑定：同工作区其他会话链头时间为 12-23 12:10 / 12-24 22:09 / 12-24 22:29（今日），重启后已恢复
- `~/.harness/skills/harness-package/scripts/` **不在任何 git 仓库内**（`git rev-parse` → not a git repository），
  这是"关掉 ShadowGit"唯一的实质漏区，也是 D5 建议自愈的主因
