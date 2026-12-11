# Spool — 可恢复的 Java Agent 运行时

面向 Java Agent 的持久化执行运行时。Agent 是一个普通的同步 Java 方法：它通过显式的步骤调用使用模型和工具、发起等待、委派子 Agent；进度、恢复、调度和审计历史交给 Runtime。架构速览与交付范围见[总体规格](docs/agent-runtime-spec.md)，协议与 Java 执行模型的完整定义见[详细设计](docs/agent-runtime-design.md)。

当前状态：核心运行时已在 SQLite 与 PostgreSQL 两种后端上实现，两者共用一份存储协议和一套契约测试；换成 PostgreSQL 之后，多个进程可以共用一个数据库。一个构建只有在 11 道行为栅栏（荆棘滚轮）全部通过之后才算合格，合格标准与已知缺口见[总体规格第 7 节](docs/agent-runtime-spec.md#7-实现状态与差距)。[已验证的运行行为](docs/verified-behavior.md)由代码探针生成；设计范围与后续计划见[详细设计 14.1 节](docs/agent-runtime-design.md#141-实现状态)。

**应用场景：量化交易的决策慢层。** 一次量化决策是“观察 → 判断 → 提案 → 等待执行反馈 → 再判断”的循环：慢，有副作用（下单），会被进程重启打断。运行时在这里承担触发去重、决策快照、审批、交易意图的发送记录与等待成交，崩溃后决策周期从断点继续；意图去重、资金预留、订单与对账属于独立的执行快层。这部分目前是设计，执行引擎、意图协议的实现与模拟盘尚未开始，见[量化领域设计](docs/quant-domain-design.md)。

## 快速开始

需要 JDK 21 及以上，不使用预览特性。下面两段代码由测试 `QuickStartTest` 原样运行。

```java
SqliteStore store = SqliteStore.open("agent.db");
store.migrate();                       // 显式迁移；Runtime.create 只检查版本
Runtime runtime = Runtime.create(Options.of(store));
runtime.register("triage", Triage::run, RegisterOptions.of("1.0.0"));
runtime.registerTool("ticket.create", new TicketTool(),
        ToolOptions.builder("1.0.0").timeout(Duration.ofSeconds(10)).build());
Worker worker = runtime.newWorker(WorkerOptions.builder().id("worker-1").build());
Thread workerThread = Thread.ofPlatform().name("ar-worker").start(worker::run);
RunHandle handle = runtime.start(RunOptions.builder("triage", "{\"report_id\":\"r-42\"}")
        .idempotencyKey("r-42").build());
Run run = runtime.client().await(handle.id(), Duration.ofMinutes(5));
runtime.close();                       // 停止并排空 worker，然后关闭数据库
workerThread.join();
```

几条约定：

- **注册先于 worker。** 第一个 worker 创建之后，注册表关闭，再注册会抛 `IllegalStateException`。
- **`Worker.run()` 在调用线程上阻塞**，直到 `close()` 请求停止并且排空完成。把它放在平台线程上调用；在虚拟线程上调用会被拒绝，因为它的循环直接执行 SQL。
- **输入与输出都是 JSON 文本。** 运行的输入与输出、每个步骤的输入与输出都是 `String`，内容是一个 JSON 值；运行时不绑定任何 JSON 库。
- **让控制信号传播。** `Suspended`、`Cancelled`、`ContinueAsNew` 是 `Error` 的子类，`catch (Exception e)` 捕获不到它们；不要 `catch (Throwable t)` 之后照常返回。

### 换成 PostgreSQL

Agent 代码、注册、worker 与 `Client` 都不用改，只换一个 `Store`：

```java
PostgresStore store = PostgresStore.open("jdbc:postgresql://db:5432/spool", "spool", "secret", 16);
store.migrate();                       // 同样是显式迁移
Runtime runtime = Runtime.create(Options.of(store));
// 注册、启动、等待与上面相同
```

最后一个参数是连接池大小，它同时是运行时为这个 store 开的平台线程数；worker 的调度循环与这些线程共用连接池。数据库编码必须是 `UTF8`。让多个 JVM 指向同一个数据库，它们就分担同一个队列：认领用 `FOR UPDATE SKIP LOCKED`，一个运行在同一时刻只会被一个 worker 拿到。这段代码除第一行的地址来自测试数据库外，由 `QuickStartTest` 原样运行，本机没有可用的 PostgreSQL 时该用例跳过。

写入 PostgreSQL 的 JSON 原样保存，重放时读到的就是写入时的文本。有两种 JSON 转义在入口处被拒绝，与后端无关：`\u0000` 和不成对的代理项，因为 PostgreSQL 不接受它们。

## 一个会等待的 Agent

```java
static String withApproval(RunContext ctx, String input) {
    // 步骤 1：调用被记录下来，重放时直接返回记录的输出，不再调用模型
    String draft = ctx.llm(LlmCall.builder("stub", "m-1", "2026-01-01", "summarize " + input).build());
    // 步骤 2：运行在这里挂起，直到有人做出决定；期间不占任何线程
    ApprovalOutcome decision = ctx.approval(new ApprovalRequest("Create ticket", draft, draft,
            Duration.ofHours(24), List.of()));
    if (decision != ApprovalOutcome.APPROVED) {
        return "{\"ticket\":null}";
    }
    // 步骤 3：只有方法真正走到这里才执行
    return "{\"ticket\":" + ctx.tool("ticket.create", input) + "}";
}
```

首次执行在第 2 步挂起，虚拟线程随之结束。审批人调用 `Client.approve` 之后，worker 认领这个运行，从方法第一行重跑：第 1 步直接返回记录的输出，第 2 步拿到决定，只有第 3 步真正执行。崩溃之后的恢复走的是同一条路，没有单独的恢复代码。

步骤 API 的全部方法：`effect`、`tool`、`llm`、`subAgent`、`parallel`、`sleep`、`sleepUntil`、`waitForSignal`、`approval`、`now`、`patch`、`continueAsNew`。每次调用按调用顺序占一个步骤号；步骤之间只做廉价的确定性计算，读时钟用 `ctx.now()`，随机数与外部数据通过步骤取得。

## 包与文件索引

目录名对应 `src/main/java/io/github/shangxinxiaolin/spool/` 下的实际路径。公开包是 `api`、`journal`、`store`、`llm`，实现细节都在 `internal` 下。

| 目录 | 内容 | 职责 |
|---|---|---|
| `api/`、`api/config/`、`api/control/` | `Runtime`、`RunContext`、`Agent`、`RunHandle`、`Worker`、`Client`；选项记录 | 对外入口。不访问数据库 |
| `api/step/` 及 `wait/`、`parallel/` | `StepContext`、`ToolHandler`、`EffectHandler`、`LlmCall`、`Branch`、等待与并发选项 | 步骤参数与 handler 接口 |
| `api/error/`、`api/error/control/` | `StepException` 及其子类、`ErrorKind`、`ErrorCodes`；三个控制信号 | 步骤代码可分支的失败，与不是失败的控制流 |
| `journal/event/`、`journal/payload/` | `Event`、17 种 `EventType`、`Payloads`、`RecordedError` | 日志里写什么 |
| `journal/codec/` | `Json`、`JsonValue`、`RawJson`、`Codec` | 不依赖第三方库的 JSON、规范化与摘要 |
| `journal/projection/` | `Journal.fold` 及行转移、`Descriptor`、`StepResult` | 由事件推导投影；执行器写投影行也走这里 |
| `store/`、`store/model/`、`store/wait/`、`store/error/` | `Store`、`Tx`、`Run`、`ClaimQuery`、`Signal`、`Timer`、`Approval`、异常 | 存储契约，不含方言 |
| `store/jdbc/` 及其 `run/`、`wait/`、`journal/` 子包 | `JdbcStore`、`Session`、`JdbcTx`、`Migrations` | 两种后端共用的存储内核：协议的每条语句与事务只写一份 |
| `store/sqlite/`、`store/postgres/` | `SqliteStore`、`PostgresStore`，各自的会话与事务；`src/main/resources/.../migrations/` 下的脚本 | 两种方言：事务边界、行锁、数据库时钟、迁移脚本 |
| `llm/` | `Provider`、`LlmRequest` | 模型调用接口，由应用实现 |
| `internal/executor/` | `Execution`、`Executor`、`StepEngine` | 一个运行片段：五种结局、栅栏、取消与放弃 |
| `internal/executor/step/`、`handler/`、`parallel/` | 各步骤种类；handler 线程；并发块 | 协议落到每种步骤上 |
| `internal/sched/`、`internal/worker/` | `WorkerLoop`、`Heartbeat`、`Scanner`、`Scheduler`、`InFlight` | 认领、心跳、扫描、关闭与排空 |
| `internal/client/`、`internal/runtime/`、`internal/registry/`、`internal/db/`、`internal.id/` | 控制面、运行时装配、注册表、存储执行器、UUIDv7 | 装配与共享基础设施 |
| `src/test/java/` | 折叠与 JSON；`store/conformance` 的存储契约套件，两种后端各跑一遍；PostgreSQL 专属的并发用例；存储执行器；走公共 API 的端到端测试类，同样在两种后端上各跑一遍；`gauntlet/` 是荆棘滚轮，其中的跨进程用例会启动并强杀一个真实的子 JVM | 每个端到端测试都核对 `fold(events) == projection` |

## 构建与测试

```shell
mvn test
```

编译带 `-Xlint:all -Werror`，任何告警都会让构建失败。运行时依赖是 `slf4j-api`、`sqlite-jdbc`、`postgresql` 与 `HikariCP`，测试另有 `testcontainers-postgresql`。

`mvn test` 需要一个 PostgreSQL：存储契约套件在上面跑一遍，运行时场景也在上面再跑一遍。它按这个顺序找一个：环境变量 `SPOOL_TEST_POSTGRES_URL`（连同 `SPOOL_TEST_POSTGRES_USER`、`SPOOL_TEST_POSTGRES_PASSWORD`）指向的数据库；Docker 可用时由 Testcontainers 启动的一个。都没有时，本机跳过这些用例；`CI` 环境下，或加了 `-Dspool.test.postgres.required=true` 时，跳过即失败。测试在数据库里为每个用例建自己的 schema，JVM 退出时删除。

**合格只有一条定义：荆棘滚轮全部通过。** 它是标记为 `gauntlet` 的一组测试，每道栅栏对应运行时的一句承诺，比如进程在步骤执行中被杀后由另一个进程从断点接管、模型调用被限流后自愈、挂起的运行不占线程。`mvn test` 总是包含它；单独运行：

```shell
mvn test -Dgroups=gauntlet
```

任何一道失败，不论其余测试通过多少，这个构建都不合格。11 道栅栏的清单见[总体规格 7.4 节](docs/agent-runtime-spec.md#74-合格标准荆棘滚轮)，每道的用例与通过条件见[详细设计 13.6 节](docs/agent-runtime-design.md#136-荆棘滚轮)。

使用 Python 3 运行 `python scripts/behavior_docs.py --write` 可在全量测试通过后更新探针文档。去掉 `--write` 则只校验：文档过期、探针缺失或测试失败都会返回非零状态。GitHub Actions 在 push 和 pull request 上运行校验；普通 `mvn test` 不写文档。

## 延伸阅读

- [总体规格](docs/agent-runtime-spec.md)：架构速览、交付范围与当前差距。
- [详细设计](docs/agent-runtime-design.md)：协议、Java 执行模型、API、存储、调度、测试与验收。
- [调研](research/agent-runtime-survey.md)：Java 生态的引擎与框架、JDK 平台能力、驱动与库选型，以及设计依据的实测。
- [量化领域设计](docs/quant-domain-design.md)：把运行时用于量化策略的决策慢层，以及它与执行快层之间的意图协议。
