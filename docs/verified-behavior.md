# 已验证的运行行为

<!-- 由 scripts/behavior_docs.py 生成，请勿手工编辑。 -->

## 公开接口与并行默认值

`RunContext` 的公开方法名（重载合并）：`approval`、`continueAsNew`、`effect`、`isReplaying`、`llm`、`now`、`parallel`、`patch`、`runId`、`sleep`、`sleepUntil`、`subAgent`、`tool`、`waitForSignal`。

`ParallelOptions.DEFAULTS`：`failFast=true`，`concurrency=0`。

场景源码：[PublicApiProbeTest.publicApiAndParallelDefaults](../src/test/java/io/github/shangxinxiaolin/spool/probe/PublicApiProbeTest.java)

## 并发度为 1，首个分支失败

Run：`FAILED`；错误码：`bad`；排队分支实际调用次数：0。

场景源码：[ParallelTest.failFastFinishesWhenOnlyQueuedBranchesRemain](../src/test/java/io/github/shangxinxiaolin/spool/runtime/ParallelTest.java)

## 捕获并行分支错误后挂起、重放

Run：`COMPLETED`；输出：`"handled"`；被中断分支状态：`SCHEDULED`，实际调用次数：1。

场景源码：[ParallelTest.replayKeepsTheFailFastErrorWhenASiblingHasNoReceipt](../src/test/java/io/github/shangxinxiaolin/spool/runtime/ParallelTest.java)

## 新任务与租约过期的任务被同批领取

新任务事件：`[RUN_STARTED]`；旧任务事件：`[RUN_STARTED, RUN_RECOVERED]`。

场景源码：[SqliteStoreTest.mixedBatchRecordsEachRunsOwnClaimHistory](../src/test/java/io/github/shangxinxiaolin/spool/store/sqlite/SqliteStoreTest.java)

## 步数上限为 3，Agent 捕获超限异常

请求 3 步：`COMPLETED`，实际执行 3 步；请求 4 步：`FAILED`，实际执行 3 步，错误码 `budget_exceeded`。

场景源码：[EvolutionTest.catchingTheBudgetErrorCannotCompleteTheRun](../src/test/java/io/github/shangxinxiaolin/spool/runtime/EvolutionTest.java)
