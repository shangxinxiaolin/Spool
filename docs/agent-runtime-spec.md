# Java Agent Runtime：架构与总体规格

> 状态：v1.2，未评审。核心运行时已在 SQLite 与 PostgreSQL 上实现，由荆棘滚轮把关；能力边界、已知缺口与合格标准见第 7 节。本文是 Java 实现的架构和交付入口；[详细设计](agent-runtime-design.md)定义协议、Java 执行模型、API 与完整验收清单，[调研](../research/agent-runtime-survey.md)记录设计依据，[量化领域设计](quant-domain-design.md)是一个具体的应用领域。Go 版的文档不在本仓库里，位于同一工作区的 `go/docs/` 下。

## 1. 定位与交付边界

为 Java 应用提供可嵌入的持久化 Agent 执行库，也就是 Agent 的执行基座：Agent 决定做什么，运行时让这件事在进程被杀、重启、限流和漫长的等待之后还能接着做。开发者用普通同步 Java 方法编写 Agent，通过显式步骤调用模型和工具、发起等待、委派子 Agent；Runtime 管理进度、恢复、调度和审计历史。同一个 `Store` 契约有 SQLite 与 PostgreSQL 两种实现，后者让多个进程共用一个数据库。验收示例是退款：业务和台账都在运行时之外。

**Agent 的写法。** “普通同步方法”说的是写法，不是能力。方法里可以有循环、分支和保存在局部变量里的状态；读时钟、取随机数、读写外部世界都通过 `RunContext` 的步骤完成。运行时在它背后做两件事：执行到等待时把运行挂起，不占线程；被唤醒或被接管时让这个方法从头重新执行，已记录的步骤直接返回当时的结果。所以它不是“调用一次、循环、返回”的函数运行器：进度的真值是日志，任何 worker 都能凭日志接管任何一个运行。

**与图式编排的关系。** 运行时不预先定义节点和边，也不靠图调度；一次执行的步骤及其依赖事后可以画成一张有向无环图，但形状要跑了才知道。它也不是超级步模型：没有每轮一次的屏障，状态留在调用栈里，恢复靠重放而不是快照。两种模型的对照见详细设计 5.3 节。

- **保证**：完整保有已提交历史时，已提交回执的步骤在恢复后复用；挂起可以跨进程重启；失权的 worker 无法提交新的执行器写入。
- **副作用边界**：租约保护运行时数据库，无法撤回已发出的外部请求。外部生效次数由下游按稳定幂等键去重的能力决定；非幂等步骤缺失回执时报告 `OutcomeUnknown`，由业务对账。
- **部署**：编译基线 Java 21，运行时支持 JDK 21 到 27，不使用预览特性。最小部署是宿主 JVM 加本地 SQLite 文件；多进程部署换成 PostgreSQL。运维 CLI `arctl` 还没有实现。
- **范围**：不含 HTTP 控制服务、Web 控制台、沙箱、可视化 DAG、模型网关、跨语言 SDK；首版只用 `default` 命名空间，不提供租户强制隔离；不绑定任何 Agent 框架或 Spring。

与 Java 生态现有方案的区别收窄在三条（调研 §7）：任意同步函数加显式步骤，不需要注解、工作流类或框架；按步骤契约自动检测代码漂移，并能离线重放；运行时为每个步骤派生稳定幂等键，并把结果未知显式交给用户代码。"嵌入库""SQLite 起步""租约栅栏""等待不占线程"在 Java 里都已有先例，不作为差异点。

## 2. 总体架构

```mermaid
flowchart LR
    User[应用调用方或审批方]
    subgraph JVM[宿主 JVM]
        API[Runtime / Client / 注册表]
        Sched[调度循环：认领、心跳、扫描]
        Exec[执行器与重放]
        Agent[应用提供的同步 Agent 方法]
        Ctx[RunContext 步骤 API]
        Handlers[模型适配器与工具 handler]
        DbExec[存储执行器：平台线程]
        Store[Store / Tx]
        Journal[事件 / JSON 编解码 / Journal.fold]
    end
    DB[(SQLite 本地文件 / PostgreSQL)]
    External[模型服务与外部工具系统]

    User --> API
    API --> Sched
    API --> DbExec
    Sched -->|认领、续期和扫描| Store
    Sched -->|提交已认领的运行| Exec
    Exec -->|在虚拟线程上调用| Agent
    Agent -->|显式步骤| Ctx
    Ctx -->|委托同一执行器| Exec
    Exec -->|投递 SQL| DbExec
    DbExec --> Store
    Store --> Journal
    Store --> DB
    Exec -->|意图提交后执行| Handlers
    Handlers --> External
```

图中箭头表示调用或数据访问。`Agent → RunContext → 执行器` 是一次方法执行中的回调。包依赖从入口指向协议：`journal` 不依赖项目内其它包，`store` 只依赖 `journal`，执行器依赖 `api` 与 `store`，调度器依赖 `store`。与 Go 版不同，Java 没有独立的步骤包，步骤 API 就是 `RunContext` 接口上的方法。

| Java 包 | 职责 | 现状 |
|---|---|---|
| `api`、`api.step`、`api.control`、`api.error` | 注册 Agent、工具与模型提供方，启动运行，`Worker`、`Client`；错误种类与控制信号 | 已实现 |
| `journal.event`、`journal.payload`、`journal.codec`、`journal.projection` | 事件信封、载荷、摘要与 `Journal.fold` 及行转移 | 已实现 |
| `store`、`store.model`、`store.wait`、`store.error` | `Store` 是数据库边界；`Tx` 只在回调期间有效 | 已实现 |
| `store.jdbc` | 两种方言共用的存储内核：整个 `Store` 契约、会话抽象、行锁与时钟的钩子 | 已实现 |
| `store.sqlite` | SQLite 方言：一条连接、用语句开合的事务、迁移 001 到 003 | 已实现 |
| `store.postgres` | PostgreSQL 方言：连接池、行锁、迁移 001 到 003 | 已实现 |
| `store.conformance`（测试源码） | `Store` 契约套件，每种后端跑同一组用例 | 已实现 |
| `internal.executor`、`internal.sched`、`internal.worker` | 执行器负责步骤编号、重放、挂起与终结；调度器负责认领、续期、回收与扫描 | 已实现 |
| `internal.client`、`internal.runtime`、`internal.registry`、`internal.db`、`internal.id` | 控制面、运行时装配、注册表、存储执行器、UUIDv7 | 已实现 |
| `llm`、`testing`、`arctl` | 模型接入、测试辅助、运维命令行 | `Provider` 接口已有；荆棘滚轮用的子进程工具在测试源码的 `gauntlet` 包里；`testing` 包与 `arctl` 未开始 |

进程里的线程分四类，互不借用（详细设计 6.1 节）：

- **Agent 执行片段**跑在虚拟线程上，每个正在执行的运行占一个，上限是 `concurrency`。它是该运行唯一的写入者。
- **handler** 跑在片段为它启动的虚拟线程上，工具、effect 与模型调用各一个，上限是 `concurrency × stepConcurrency`。
- **存储执行器**是平台线程，所有来自片段与 `Client` 的 SQL 都在它上面执行。SQLite 用 1 个线程，PostgreSQL 的线程数等于连接池大小。
- **调度循环**是平台线程，认领、心跳与各扫描分别一个；步骤超时的闹钟另有一个线程。

分开的原因是一条实测事实：JDBC 驱动在调用期间会占住载体线程，写锁等待时可达数秒，而 JFR 的 `jdk.VirtualThreadPinned` 事件对此不报警（调研 §3.5.2）。虚拟线程在这里只负责让"执行中的阻塞"便宜；挂起的运行没有线程，进度保存在数据库里。

## 3. API 与编程契约

| 入口 | 契约 |
|---|---|
| `Runtime.create`、`register`、`registerTool`、`registerProvider` | 进程内装配，worker 启动前完成注册；数据库的 schema 版本与构建不一致时拒绝创建。Agent 和工具的版本显式声明；运行只由注册了对应 `(agent_type, agent_version)` 或声明兼容旧版本的 worker 认领 |
| `Runtime.start`、`RunHandle` | 启动返回持久化的 `run_id`，不等待执行。相同 `(namespace, agent_type, idempotency_key)` 返回已有运行 |
| `Runtime.newWorker`、`Worker` | worker 随 `run()` 才开始认领，在调用线程上阻塞到关闭并排空；关闭 worker 不取消它的运行 |
| `Runtime.Client` | 查询运行与历史，发信号、审批或取消。`await` 等待终态，调用方超时不取消运行。按 `afterSeq` 读取事件，支持断点 |
| `Agent.run(RunContext, String)` | 普通同步方法，输入输出是 JSON 文本。循环、状态和等待都写在方法里（见 1 节）。没有注解，不需要工作流类，一个 lambda 就是一个 Agent |
| `RunContext` 的步骤方法 | `effect`、`llm`、`tool`、`subAgent`、`sleep`、`waitForSignal`、`approval`、`parallel`、`now`、`patch`、`continueAsNew`。每次调用按调用顺序占一个步骤号 |
| 控制流 | 挂起、取消、续接是 `Error` 的子类（`ControlSignal`），抛出后展开调用栈，业务代码必须让它传播。`catch (Exception e)` 捕获不到它们 |
| 错误 | 步骤失败抛 `StepException`，按 `kind()` 与 `code()` 分支。重放时只保留种类、代码和消息 |

步骤之间只依赖输入和已记录结果做确定性计算；直接读时钟、取随机数、自起线程或执行业务 I/O 都要放进显式步骤。`ctx.now()` 与 `ctx.patch()` 各占一个步骤号。续接只用于顶层运行，同一个事务里结束当前运行并创建后继。

## 4. 运行状态与执行时序

```mermaid
stateDiagram-v2
    [*] --> PENDING : 创建
    PENDING --> RUNNING : 认领并递增纪元
    RUNNING --> PENDING : 租约过期回收
    RUNNING --> SUSPENDED : 等待或重试退避
    SUSPENDED --> PENDING : 等待解决或取消唤醒
    RUNNING --> COMPLETED : 成功
    RUNNING --> FAILED : 失败或到期
    RUNNING --> CANCELLED : 协作取消
    RUNNING --> CONTINUED : 创建后继运行
    PENDING --> CANCELLED : 从未认领时直接取消
    PENDING --> FAILED : 从未认领的运行到期
    SUSPENDED --> FAILED : 到期
```

终态为 `COMPLETED`、`FAILED`、`CANCELLED`、`CONTINUED`，不会被信号或定时器重新唤醒。取消请求与结束竞争时，以锁内读到的 `cancel_requested` 为准；取消先提交时不发布成功输出，也不创建后继运行。

```mermaid
sequenceDiagram
    participant W as 调度循环
    participant E as 执行器（虚拟线程）
    participant D as 存储执行器（平台线程）
    participant S as Store / Tx
    participant H as Handler
    W->>S: 原子认领并追加启动或恢复事件
    W->>E: 提交运行片段
    E->>D: 读取同一快照的运行及步骤投影
    D->>S: loadJournal
    E->>E: 从头调用 Agent，按步骤序号匹配投影
    alt 有终态回执
        E->>E: 校验描述符，返回记录的输出或错误
    else 新步骤或获准再次尝试
        E->>D: 带栅栏提交 STEP_SCHEDULED 和步骤投影
        E->>H: 事务外调用，传入稳定幂等键
        H-->>E: 输出或错误
        E->>D: 带栅栏提交回执和步骤投影
    else 存在未解决的等待
        E->>D: 锁内复查并持久化挂起
        E-->>W: 控制信号展开栈，片段结束，归还名额
    end
```

每次进入 Agent 方法时步骤序号从 1 开始。先比较已有步骤的 `kind`、`name`，不符是 `Nondeterministic`；再比较输入摘要，不符同样是 `Nondeterministic`；然后比较契约指纹，默认不符是 `Drift`。方法正常返回却少走了已记录的步骤也属于不确定性。发布前用历史做离线重放检查，不调用真实 handler。

| 步骤投影 | 重放动作 |
|---|---|
| 无记录 | 写入新意图，执行 handler 或创建等待 |
| `scheduled` | 有意图、无回执。幂等工具用原键恢复；模型可重调但可能重复计费；不能安全重试时报告 `OutcomeUnknown` |
| `waiting` | 继续挂起；`retry_ready` 时提交 `attempt + 1` 的新意图再执行，幂等键不变 |
| `succeeded` 或 `failed` | 复用已记录的输出或错误。等待步骤的 `succeeded` 表示已有解决值 |

## 5. 持久化、事务与恢复协议

| 数据 | 契约 |
|---|---|
| `runs` | 运行身份、输入、固定的 Agent 版本、调度、租约、取消和最终结果 |
| `events` | 每个运行按 `(run_id, seq)` 只追加，`seq` 在事务内分配。17 种事件名与 Go 版一致；执行器写入带 owner epoch，控制面和扫描器事件使用 `writer_epoch = 0` |
| `step_results` | 按 `(run_id, step_seq)` 保存完整步骤投影。`loadJournal` 在同一快照里返回运行和步骤投影，热路径不解析事件；离线校验 `Journal.fold(events) == step_results` |
| `signals`、`timers`、`approvals` | 等待及外部输入的持久化状态；更新与关联的事件、投影和唤醒同事务提交 |
| `schema_migrations` | 带校验和的前向迁移；`Store.migrate()` 或 `arctl migrate` 显式执行，worker 启动时只检查版本 |

Java 使用 `Instant`，模型里截断到毫秒；两种方言的时间列都是整数 UTC epoch 毫秒；载荷里的时间是 RFC 3339 文本。协议字段为 `snake_case`，业务 JSON 作为 JSON 值写入，字段缺省与显式 `null` 可区分。`STEP_SCHEDULED` 的 `kind`、`name`、`fingerprint` 是载荷顶层的三个键。摘要用的规范化 JSON 取 RFC 8785 的字符串与键排序规则；整数原样保留，其他数字写成不带指数与末尾零的十进制小数。默认内联载荷上限 1 MiB，超限拒绝写入；默认不记录步骤输入，只保留摘要。幂等键为 `{run_id}/{step_seq}`，与认领纪元和尝试次数无关。

| 事务 | 并发与提交约束 |
|---|---|
| 认领 | 按单队列、到期唤醒时间、注册版本和可用名额筛选 `PENDING`；通常按优先级、创建时间排序，周期性保留先进先出名额。`RUNNING`、新 owner、`owner_epoch + 1`、`attempt + 1`、租约与 `RUN_STARTED` 或 `RUN_RECOVERED` 同事务 |
| 心跳与回收 | 续期检查 `RUNNING`、owner、epoch 和 `lease_until > db_now()`；等于截止时间即过期。影响零行表示失权，连接或锁异常单独处理。回收置回 `PENDING`，下次认领才递增纪元 |
| `withRun` | 先取写锁，再以锁后时间校验所有权；失权不调用回调。`Tx` 只在回调期间有效，回调结束即失效。日志与投影同事务写入，回调抛异常整体回滚。回调内不得再发起存储调用 |
| 等待解决 | 早到信号先入箱，挂起前在锁内复查。只解决仍在等待的步骤，只有 `SUSPENDED` 运行需要唤醒为 `PENDING`。持久退避的失败回执与重试定时器一起写入 |
| 结束和续接 | 终态事件、结果、结束时间与关联清理同事务；续接也在该事务创建后继；子运行解决父步骤时先锁子、再锁父 |

SQLite 的事务边界只有一种写法：连接保持自动提交，用语句 `BEGIN IMMEDIATE` 到 `COMMIT` 或 `ROLLBACK` 开启和结束事务，任何异常路径都显式回滚。驱动在自动提交模式下拒绝 `Connection.commit()`，默认的 `setAutoCommit(false)` 发出的又是 DEFERRED 事务，两者都不能用（调研 §3.5.2）。连接固定设置 `busy_timeout = 5000`、WAL、`synchronous = NORMAL`、`foreign_keys = ON`；驱动用 sqlite-jdbc 3.55.0.0 及以上。PostgreSQL 使用 `READ COMMITTED`，每个写事务先锁运行行再读状态与时钟，认领用 `FOR UPDATE SKIP LOCKED`，租约判断用等锁之后的 `clock_timestamp()`；被数据库以死锁丢弃的事务整个重来。协议的语句只有一份，在 `store.jdbc` 的内核里，两种方言只提供事务、加锁、时钟与迁移脚本。两种后端运行同一套契约套件，运行时场景也在两种后端上各跑一遍。

## 6. 分阶段交付与验收

阶段编号与估算见[详细设计 14.2 节](agent-runtime-design.md#142-里程碑)，场景编号见其 13.2 节，与 Go 版的场景编号一致，另有 Java 新增的 S-46、S-47。

| 阶段 | 交付与验收 |
|---|---|
| M1 存储修正与单步闭环 | 修正现有存储代码的事务缺陷；控制信号；JDBC 事务边界与 `Tx` 失效；迁移 002；黄金样例；一致性套件骨架；存储执行器；最小执行器加 `effect`。对照 S-01、S-13、S-14、S-28、S-46、S-47 |
| M2 恢复与栅栏 | 心跳、回收、纪元栅栏、在途策略、子 JVM 崩溃注入、jcstress；`Client` 的查询、等待与取消。对照 S-02、S-15、S-22 到 S-24、S-26、S-43、S-44 |
| M3 持久等待 | 信号、审批、定时器、截止、持久退避、并发步骤；`arctl` 的查询类命令。对照 S-03 到 S-08、S-16 到 S-21、S-30 |
| 退款演示 | 详细设计 13.4 节的任务基线在 SQLite 上的可运行版本。只在台账支持稳定键去重的用例中断言退款恰好生效一次；不支持去重的用例断言结果未知且不自动重发。对照 S-41、S-42、S-45 |
| M4 Agent 层与双存储 | 模型、工具、子 Agent、流式输出、预算、事务型副作用、续接；PostgreSQL 后端与完整一致性套件。对照 S-06、S-07、S-09、S-10、S-31 |
| M5 与 M6 生产化、验证与发布 | 漂移与补丁、离线重放、完整故障矩阵、基准、监听器与桥接、静态加密、保留与归档；soak、多 JDK 矩阵、运行手册演练、发布。对照详细设计 13.5 节的全部清单 |

M1 到 M3 加退款演示合计估算 9 人周，先打通不依赖模型调用的恢复闭环。

## 7. 实现状态与差距

### 7.1 实现状态

截至 2026-12-10，`mvn test` 通过：`Store` 契约套件、运行时场景与荆棘滚轮在 SQLite 与 PostgreSQL 上各跑一遍，全部在 JDK 21 上运行；通过公共 API 可以跑通注册、发起、执行、重放、等待、子 Agent、并发步骤、取消、续接与关闭。逐项清单见[详细设计 14.1 节](agent-runtime-design.md#141-实现状态)。

- **已实现**：公共 API 与 `RunContext` 的全部步骤方法（`txEffect` 除外）；17 种事件、折叠与行转移；SQLite 存储的事务、迁移、认领、租约、栅栏、信号、定时器、审批与取消；PostgreSQL 存储的连接池、行锁、`SKIP LOCKED` 认领、死锁重试与成对的迁移；两种后端共用的一致性套件；执行器的片段生命周期、重放校验、在途策略、重试退避、并发块与子 Agent；四类线程与关闭排空。
- **已修的原有缺陷**：`migrate` 只执行脚本的第一条语句；`runs` 插入的参数与列错位；`step_results` 的占位符数量；`Payloads.Scheduled` 在字段赋值前调用访问器；JSON 把缺失的键解成 `null` 值；子运行结束不解决父步骤；对终态的父运行追加事件。
- **尚未开始**：模型提供方适配器与令牌流、`TxEffect` 与 `maxTokens` 的强制、并发块里的子 Agent 分支、监听器与指标、`arctl` 与离线重放、按矩阵逐点注入的崩溃点与 jcstress 等测试辅助、多 JDK 矩阵。

### 7.2 对模型调用能做到什么

运行时不改变模型本身的延迟、可用性和随机性。它管的是调用失败或进程崩溃之后流程不丢不乱，以及一次运行之内结果固定下来。

| 问题 | 做到的 | 做不到的 |
|---|---|---|
| 延迟 | 调用期间不占平台线程；每次调用可以设超时；互相独立的调用可以用 `parallel` 并发发出；恢复时已完成的调用不再等待 | 单次调用不会变快；没有令牌流，首字延迟改善不了；不做模型路由，也不降级到别的模型 |
| 可靠性 | 瞬时错误和超时按策略重试，退避等待是持久的；调用中途进程被杀，接管后这次调用重做，已完成的不重做；每次尝试都记在日志里 | 没有现成的模型适配器，哪些错误算瞬时错误要应用在 `Provider` 里判断，未归类的一律当永久失败；不做备用模型切换和熔断；`maxTokens` 预算不强制；回执丢失时会重复调用，重复的是费用 |
| 非确定性 | 模型输出只取一次并记进日志，重放时返回记录的输出；换了模型、提示词或参数，旧运行重放时报漂移错误；步骤的顺序或数量变化判为不确定错误 | 不能让模型本身变确定，两个运行同样的输入仍可能得到不同输出；不校验输出内容的质量 |

### 7.3 已知缺口

- **失败的运行不能从断点续跑。** 重试耗尽或遇到不可重试的错误后，运行以 `FAILED` 结束，进度留在日志里，但重新发起是一次从头开始的运行。计划提供一个带着旧回执分叉的命令，尚未实现。
- **默认的重试策略撑不过一次真实的限流。** 默认 3 次尝试、退避最长 30 秒，是为短暂抖动设的。可以按限流的节奏配置策略，或者让 Agent 代码捕获瞬时错误后 `ctx.sleep` 再试；这两条现在就能用，但不是默认行为。
- **多进程只验证到一次强杀。** 跨进程的结论来自一道真实的子进程强杀用例，加上同一 JVM 内交错事务的并发测试；长时间、多进程的压力测试没有做。
- **性能只做过冒烟测量。** 本机同机，单个 worker 顺序执行 1,000 个空操作 `effect`，PostgreSQL 上平均每步约 3 毫秒，SQLite 上约 1.2 毫秒。这是平均值而不是 p99；每步 p99 的目标值尚未验证。

### 7.4 合格标准：荆棘滚轮

一个构建合格，当且仅当荆棘滚轮全部通过。它是按行为组织的一组测试，每道栅栏对应运行时的一句承诺，通过条件都是二元的；任何一道失败，不论其余测试通过多少，这个构建都不合格。除只属于一种后端的用例外，每道栅栏在 SQLite 与 PostgreSQL 上各跑一遍。

`mvn test` 总是包含它；单独运行用 `mvn test -Dgroups=gauntlet`。每道栅栏的用例和通过条件见[详细设计 13.6 节](agent-runtime-design.md#136-荆棘滚轮)。

| 编号 | 承诺 |
|---|---|
| G-01 | 进程在步骤执行中被杀，另一个进程从断点接管 |
| G-02 | 有回执的步骤不重做，模型的输出只取一次 |
| G-03 | 回执丢失时按幂等性处理 |
| G-04 | 瞬时故障自愈，不重做已完成的步骤 |
| G-05 | 重试有上限，耗尽后明确失败，进度保留 |
| G-06 | 挂起的运行不占线程，也不占租约 |
| G-07 | 慢的模型调用不阻塞其他运行，也不会因超过租约而被重复 |
| G-08 | 漂移默认失败；步骤的顺序或数量变化判为不确定 |
| G-09 | 并行步骤的结果与完成顺序无关 |
| G-10 | 多个 worker 不重复执行；并发的事务不丢唤醒、不共享运行 |
| G-11 | 存储原样保存 JSON 文本 |

截至 2026-12-10，11 道全部通过。没有栅栏的地方就是 7.3 节列的缺口，不能当作已保证。

## 8. 文档索引

| 文档 | 内容 |
|---|---|
| [详细设计](agent-runtime-design.md) | 协议、Java 执行模型、API、存储、调度、运维、安全、可观测性、测试与验收、实施计划 |
| [调研](../research/agent-runtime-survey.md) | Java 生态的引擎、框架、JDK 平台能力、驱动与库选型，以及 Java 侧的空位与竞争 |
| [量化领域设计](quant-domain-design.md) | 决策慢层与执行快层、意图协议、失败恢复、模拟盘验收 |
| Go 总体规格与详细设计（不在本仓库） | 协议同源的 Go 版，位于同一工作区的 `go/docs/`；两版的差异对照见详细设计 15.2 节 |
