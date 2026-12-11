# Spool — 面向量化 Agent 的实盘交易与风控 Runtime

Spool 的目标是让量化 Agent 在重启、断线或成交回报迟到之后，仍能回答三个问题：**当时为什么决定交易？这笔单在券商那里是什么状态？账户现在还能承担多少风险？** 面向需要审批、持仓约束和成交对账的非高频策略，模型可参与提案，最终下单权属于执行层。

**现在可以运行的是 Java 持久化执行内核。** 同步 Agent 方法可以调用工具、等待审批并在进程重启后复用已提交的步骤回执。SQLite 适合本地运行，多个 JVM 可用 PostgreSQL 共用队列。现有 11 道行为栅栏验证内核；意图协议、账户风控、订单台账、模拟盘和券商接入仍是设计，当前版本不能独立用于实盘。

**下一步：让一笔单走完。** 先在模拟场所跑通「提案 → 风控预留 → 发单 → 部分成交 → 撤单 → 对账」，再在券商已接单、本地尚无回执时强杀执行进程，以场所台账核对订单数、成交和剩余预留。通过后才接首个券商，单独验证断线补报和账户停单。首版不引入 Netty：模拟盘不需要网络；券商接入优先使用其 SDK 或 JDK HTTP/WebSocket 客户端。何时值得换传输层、每阶段凭什么进入下一阶段，见[交易产品演进路线](docs/quant-domain-design.md#12-产品演进路线)。

## 总体架构

目标是两层：决策慢层负责「为什么交易」，执行快层负责「这一单怎么样了、账户还能承担多少风险」。下图是目标设计，虚线的部分尚未实现。

```mermaid
flowchart TB
    Market["行情端口"]
    Model["模型端口"]
    subgraph Slow["决策慢层：策略写在持久化执行内核上（内核已实现）"]
        direction LR
        Trigger["触发与快照"]
        Decision["策略评估<br/>可选模型提案<br/>审批"]
        Journal[("运行历史<br/>步骤回执<br/>意图与等待")]
        Trigger --> Decision --> Journal
    end
    subgraph Fast["执行快层：执行引擎（待实现）"]
        direction LR
        Gate["意图去重<br/>风控与预留"]
        Orders["订单 / 成交<br/>对账"]
        Ledger[("账户台账<br/>带序号的事件流")]
        Gate --> Orders --> Ledger
    end
    subgraph Venue["场所端口（待实现）"]
        Sim["模拟场所"]
        Broker["实盘适配器"]
    end
    Market --> Slow
    Model --> Slow
    Slow <-->|"↓ 意图 / 撤单 / 查询<br/>↑ 账户快照 / 执行事件"| Fast
    Fast <-->|"报单 / 撤单 / 回报"| Venue
    classDef pending stroke-dasharray: 5 5
    class Fast,Venue pending
```

- **决策慢层**：策略是写在运行时上的普通同步方法。触发去重、决策快照、模型提案和审批都是步骤，重放时已有回执的步骤直接返回；等待期间运行挂起，不占线程。模型只是可选的提案来源，不直接下单。
- **执行快层**：意图去重、账户级风控、资金与仓位预留、订单、成交、持仓与对账。它用当前的账户、行情和限额独立校验，慢层重启时继续处理已受理的订单。
- **两层之间**：慢层向快层发意图、撤单命令和查询；快层向慢层提供账户快照和按游标补读的执行事件。协议规定同一个意图 ID 发多少次，快层只认一次。

## 快速开始：运行今天可用的内核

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

## 一次调仓的消息流转

把内核用到交易上，一个决策周期是下面这样。这是目标设计：运行时一侧的步骤 API 已经可用，执行引擎与场所尚未实现。

```mermaid
sequenceDiagram
    participant S as 策略<br/>（决策慢层）
    participant R as 运行时<br/>（持久化执行内核）
    participant E as 执行引擎<br/>（执行快层，待实现）
    participant V as 场所<br/>（模拟场所或券商，待实现）

    Note over S,R: 运行被认领，策略从头执行<br/>已有回执的步骤<br/>直接返回记录的结果
    S->>R: ctx.tool<br/>读取行情与账户快照
    opt 大额交易需要人工放行
        S->>R: ctx.approval<br/>审批意图内容
        Note over S,R: 运行挂起<br/>直到审批人做出决定
    end
    S->>R: ctx.tool 提交意图<br/>声明为幂等
    Note over R: 意图先写入运行历史<br/>再发出请求
    R->>E: submit(intentId, 内容)
    E->>E: 去重 / 风控<br/>预留资金或仓位
    E-->>R: 受理回执<br/>不含成交量
    R-->>S: 受理回执
    E->>V: 报单
    S->>R: ctx.waitForSignal<br/>等待成交信号，带超时
    Note over S,R: 运行挂起，不占线程
    V-->>E: 受理，然后是成交回报<br/>可能分多次、乱序或重复
    E->>E: 按事件 ID 去重<br/>只有成交改变持仓
    E->>R: 成交信号
    R-->>S: 运行唤醒，从头重放
    S->>R: 按游标读取执行事件
    R->>E: events(after = 游标)
    E-->>R: 事件与最新序号
    R-->>S: 事件<br/>缺口先补读<br/>重复按事件 ID 去重
    alt 已全部成交
        S->>S: 本周期结束
    else 等待超时
        S->>R: ctx.tool 查询意图状态
        R->>E: status(intentId)
        E-->>R: 状态、成交量、剩余量
        Note over S: 超时只说明不知道结果<br/>先查询，再决定
    end
    Note over S,E: 进程在任意两步之间崩溃：重启后从头重放<br/>已有回执的步骤不再执行<br/>没有回执的意图用同一个意图 ID 重发<br/>执行引擎按 ID 去重，不会产生第二张订单
```

图里有三处各对应一条规则，出处在[交易与风控设计](docs/quant-domain-design.md)：

- **受理不是成交。** 提交意图的回执只说明快层保存了意图并分配了订单号；持仓、现金与费用只由成交回报改变。
- **重放不产生第二张订单。** 崩溃后重启，运行从头重放，已有回执的步骤直接返回。没有回执的意图用同一个意图 ID 重发，快层按 ID 去重；同 ID 不同内容会被拒绝。
- **超时只说明不知道结果。** 等待成交超时后先查询意图状态，再决定重提还是继续等待，不自动补单。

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

**内核验收要求两种后端上所有适用的荆棘滚轮用例实际执行并通过。** `mvn test` 包含这些用例；单独验收时要求 PostgreSQL 可用：

```shell
mvn test "-Dgroups=gauntlet" "-Dspool.test.postgres.required=true"
```

任何一道失败，不论其余测试通过多少，这个构建都不合格。11 道栅栏的清单见[总体规格 7.4 节](docs/agent-runtime-spec.md#74-合格标准荆棘滚轮)，每道的用例与通过条件见[详细设计 13.6 节](docs/agent-runtime-design.md#136-荆棘滚轮)。

使用 Python 3 运行 `python scripts/behavior_docs.py --write` 可在全量测试通过后更新探针文档。去掉 `--write` 则只校验：文档过期、探针缺失或测试失败都会返回非零状态。GitHub Actions 在 push 和 pull request 上运行校验；普通 `mvn test` 不写文档。

## 延伸阅读

- [总体规格](docs/agent-runtime-spec.md)：架构速览、交付范围与当前差距。
- [详细设计](docs/agent-runtime-design.md)：协议、Java 执行模型、API、存储、调度、测试与验收。
- [调研](research/agent-runtime-survey.md)：Java 生态的引擎与框架、JDK 平台能力、驱动与库选型，以及设计依据的实测。
- [交易与风控设计](docs/quant-domain-design.md)：交易意图、账户级风控、订单与成交、场所对账、产品验收和演进路线。
