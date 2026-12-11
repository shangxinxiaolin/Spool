# 开源 Agent Runtime 实现调研：Java 生态

> 调研日期：2026-12-10。回答两个问题：开源项目的 Agent Runtime 在 JVM 上是怎么实现的；用 Java 做一个面向 LLM Agent 的持久化运行时，可以借鉴什么、还剩什么位置。
>
> 本文是 Go 版调研（`go/research/agent-runtime-survey.md`，与本仓库并列，不在本仓库里）的 Java 续篇。通用引擎的协议骨架（追加写日志、从头重跑、条件写入做归属、幂等留给下游）、Temporal 与 DBOS 等引擎在 Go SDK 中的实现步骤、LangGraph 的检查点机制，Go 版已经核实，本文不重复，只写 Java 侧的新事实、差异和 2026 年下半年出现的新项目。文中「Go 调研 §x.y」指向 Go 版调研的章节。

## 目录

- 0 一页速览
- 1 调研范围与方法
- 2 核心机制对照：2.1 存储与重放 · 2.2 副作用、人工介入与 Agent 支持 · 2.3 Java 平台能力对照
- 3 各引擎的实现步骤：3.1 Temporal Java SDK · 3.2 Restate Java SDK · 3.3 其它 JVM 持久化引擎 · 3.4 Java Agent 框架自带的运行时 · 3.5 JDBC 驱动与嵌入式存储
- 4 官方对 Agent 的指引（Java 侧）：4.1 Temporal · 4.2 Restate · 4.3 Java Agent 框架 · 4.4 与 Go 侧的差异
- 5 Java 生态现状与创新性核查：5.1 独立的运行时或引擎库 · 5.2 框架自带的持久化 · 5.3 需要外部服务的方案 · 5.4 主流框架星标快照 · 5.5 核查结论 · 5.6 另一种 Agent Runtime：沙箱 · 5.7 检索边界
- 6 可借鉴的机制清单
- 7 差异化定位建议
- 8 未核实项

## 0. 一页速览

1. **Java 的格局与 Go 不同。** Go 调研 §5.2 看到的是一条长尾：十几个自称持久化的小仓库，最大的只有 12 星。Java 这边，通用引擎里 Temporal、Restate、DBOS 都有一等的 SDK，但前两者需要独立服务端，DBOS 需要 PostgreSQL；"嵌入库加 SQLite"出现在 2026 年新出的一批工作流库与 Agent 框架里，Airbnb 的 Skipper 和 AgentScope 的 Durable 模块是代表。所以"单二进制、无服务端"在 Java 侧不是空白，而是已经很拥挤（3.3 节、5.1 节、5.5 节）。
2. **在 JVM 上承载同步代码只有两种方式。** Temporal Java 用自己的调度器推进一组 workflow 线程，线程停在 `Condition.await()` 上；Restate Java 把用户代码放在虚拟线程上，等待时阻塞在 future 上，真正挂起时用异常展开调用栈。本设计属于后者，而且"单例、空栈、只在一处识别"的挂起异常在 Restate 与 Temporal 里都有先例（3.1 节、3.2 节）。
3. **副作用上没有谁承诺恰好一次，这一点与 Go 版的结论相同。** 值得注意的是取消怎样传到用户代码：Temporal Java 不中断线程，Restate Java 不取消用户线程，LangChain4j 不中断已开始的工具，AgentScope Durable 按执行方的能力协商并把无法证实的结果停在 `UNKNOWN`。"运行时给每个步骤派生稳定幂等键，并把结果未知显式交给用户代码"在 Java 侧没有先例（2.2 节、3.4 节）。
4. **确定性校验在 Java 侧更严，漂移检测照样缺席。** Temporal Java 没有"缓存命中就跳过校验"的开关；Restate 按位置比对命令字段；AgentScope Durable 钉住三个版本并在恢复时校验。按步骤契约自动计算指纹、把"同一条路但契约变了"与"走了另一条路"分开处理，在调研读过的所有 Java 材料里都没有自动实现（2.1 节、5.5 节）。
5. **编译基线取 Java 21。** 结构化并发到 28 才转正，之前的预览 API 连续变形；ScopedValue 在 25 转正，但绑定只经预览的 `StructuredTaskScope` 继承；JDK 没有公开的 continuation API。升到 25 能拿到的东西对这个运行时大多用不上（2.3 节）。
6. **sqlite-jdbc 会占住载体线程，任何 JDK 版本都一样，而且 JFR 看不见。** 实测把载体线程数设为 1，虚拟线程上的一次 JDBC 调用让无关的虚拟线程饿死了 0.5 到 1.9 秒，`jdk.VirtualThreadPinned` 事件计数为 0。另外两条实测：仓库现有的 sqlite-jdbc 3.49.1.0 落在 SQLite 官方公布的 WAL-reset 损坏 bug 范围内；驱动的 `setAutoCommit(false)` 默认发 DEFERRED 事务，且与显式 `BEGIN IMMEDIATE` 不能混用，仓库现有代码恰好两种写法都有（3.5.2 节）。
7. **两个原型现在不互通。** Java 原型把 `STEP_SCHEDULED` 的描述符写成嵌套对象，Go 原型写成顶层三个键，Go 读取时会静默丢弃嵌套形式；两边的规范化 JSON 在 `<>&` 的转义、U+2028 的转义和含增补平面字符的键排序上规则不同。只要提示词里出现 `<`，同一个输入就会算出不同的摘要（3.5.6 节）。
8. **空位还在，但比 Go 版说的窄。** 没有找到同时满足"面向 Agent 的原语、嵌入无服务端、SQLite 起步、普通同步函数、漂移检测、租约栅栏"六个条件的项目；前三个条件在 Java 里已被占据，后三个里的"普通同步函数加显式步骤"与"漂移检测"仍是差异点。需要正视两个竞争风险：Spring AI 3.0 会把节点级检查点带进正式版，AgentScope Durable 的协议面与本设计重叠度最高（5.5 节、第 7 章）。

## 1. 调研范围与方法

六路并行，每路要求给出"算法步骤加文件行号，或官方链接"。读源码的对象从 Maven Central 下载 sources jar 解压后逐文件读；读文档的对象只采用实际打开过的页面。

| 路 | 对象 | 版本 | 方式 |
|---|---|---|---|
| 1 | Temporal Java SDK | `io.temporal:temporal-sdk` 1.42.0 | 读源码，辅以同版本 `temporal-testing`、`temporal-workflowcheck` 的源码与主 jar 的字节码 |
| 2 | Restate JVM SDK；其它 JVM 持久化引擎的存在性 | `dev.restate:*` 2.12.0 | 读源码与协议定义；九个引擎查 Maven 元数据与官方文档 |
| 3 | Java Agent 框架自带的运行时 | Spring AI 2.1.0、LangChain4j 1.24.1、Google ADK Java 1.16.0、LangGraph4j 2.0.0-beta2、Embabel 1.5.5、AgentScope Java 2.1.0-beta2、Spring AI Alibaba 2.1.0.1、Semantic Kernel Java 1.5.0、Quarkus LangChain4j 2.0.0 | 读源码；每个对象回答同一组八个问题 |
| 4 | JDK 平台能力，21 到 27 | JEP 索引与各 JEP 页、各版本 API 文档、OpenJDK 源码、本机 Temurin 21.0.13 | 读官方页面；本机实测 `jcmd` 与 JFR 配置 |
| 5 | 官方对 Agent 的指引；Java 生态现状与创新性核查 | 约 20 个仓库 | 读官方文档与仓库页面；星标取 2026-12-10 快照 |
| 6 | JDBC 驱动与库选型 | 50 余个 Maven 坐标 | 读源码与官方文档；版本取 Maven Central 元数据 |

主调研者在这六路之外亲自做了四组实测，结果写在对应章节里：

- **跨语言摘要与线格式**（3.5.6 节）：用同一组 JSON 输入分别驱动 Go 的 `encoding/json` 与 Java 原型的 `JsonValue`，用同一段结构体定义验证 Go 如何序列化嵌入的描述符。
- **JDBC 事务边界**（3.5.2 节）：在 sqlite-jdbc 3.49.1.0 与 3.55.0.0 上验证"显式 `BEGIN IMMEDIATE` 加 `Connection.commit()`"的实际结果。
- **载体线程占用**（3.5.2 节）：把载体线程数设为 1，量一个虚拟线程上的 JDBC 调用对另一个虚拟线程的影响，并记录 JFR 的 `jdk.VirtualThreadPinned` 事件数，含两个对照组。
- **关键页面复核**：SQLite 官方文档的 WAL-reset 一节、Adoptium 的安全公告、JEP 543 与 JEP 506 的原文、Airbnb Skipper 的版本页、AgentScope Durable 的 README，都对原页做了复核。

读源码用的 sources jar 解压在系统临时目录下，调研结束后清理；行号对应上述版本，版本一换行号就会变。

与 Go 版调研的分工：通用引擎的协议骨架、Temporal 与 DBOS 等引擎在 Go SDK 里的实现步骤、LangGraph 的检查点机制、沙箱类运行时的一般情况，都在 Go 版里，本文用「Go 调研 §x.y」引用，不再重复。

## 2. 核心机制对照

Go 调研 §2 已经给出了 Temporal、DBOS、Restate、Inngest、LangGraph 在存储模型、日志单元、重放方式、确定性校验上的对照。本节换成 Java 视角：2.1 和 2.2 把 Java 侧的实现放进同一张表，2.3 单独回答一个 Go 版没有的问题，即 JDK 平台本身提供了什么。

### 2.1 存储与重放

Go 调研 §2.1 的五个维度，换成 Java 侧的实现。"本设计"一列是设计文档的决定，放在这里便于对照。

| 维度 | Temporal Java 1.42.0 | Restate Java 2.12.0 | AgentScope Durable 2.1.0-beta2 | Skipper | 本设计 |
|---|---|---|---|---|---|
| 存储模型 | 服务端事件历史，worker 无状态 | 服务端 invocation journal，SDK 只是 endpoint | 关系库（SQLite 或 PostgreSQL）里的 Session、Thread、Turn、Run | 快照加租约，嵌入式 SQLite，生产 MySQL | 关系库（SQLite 或 PostgreSQL）里的事件日志加投影 |
| 记忆化键 | 命令按序进队列，与历史里的命令事件按序匹配 | 命令序号加顺序分配的 completion id | Step 同时有 id 和 index；按序号命中的规则未核实 | 默认按位置：类、方法、迭代计数 | 调用顺序 `(run_id, step_seq)` |
| 重放方式 | 每个任务从头跑代码；命令队列不清空，缓存命中的增量任务也做匹配 | 每次尝试收齐已记录条目后从头跑，没有增量重放 | 从状态 checkpoint 重放其后的 journal；粒度由 harness 声明 | 重跑工作流类，跳过已存盘的步骤 | 每次执行从函数第一行重跑，命中投影的步骤不执行 |
| 确定性校验 | 有，`NonDeterministicException`，前缀 `[TMPRL1100]` | 有，SDK 报 570，服务端对应 RT0016；比对命令类型与字段 | 要求 harness、definition、state 版本一致 | 默认按位置匹配；可选命名检查点与版本门 | kind 与 name 不一致是 `Nondeterministic`，指纹不一致按 `DriftPolicy` |
| 等待时的开销 | workflow 线程停在 `Condition.await()`，占一个平台或虚拟线程 | 用户虚拟线程停在 `future.get()`；挂起时用异常展开栈 | `WAITING` 或 `PAUSED` 时释放调用 | `waitUntil` 不占线程 | 挂起时控制信号展开栈，虚拟线程退出 |
| 代码变更 | `getVersion` 标记、Worker Versioning、`WorkflowReplayer` | 不可变部署，`pause` 加 `resume` 迁移 | 钉住三个版本，恢复时校验 | 改名工作流类、包、方法是破坏性变更 | 版本钉住、`ctx.patch`、离线重放 |

三个观察。第一，Java 侧承载"同步代码"的方式只有两种：Temporal 用自己的调度器推进一组 workflow 线程，Restate 把用户代码放在虚拟线程上、等待时阻塞在 future 上。本设计与 Restate 同属后者。第二，"从头重跑"在 Java 侧比在 Go 侧更彻底：Temporal Java 没有跳过确定性校验的开关，Restate 没有增量重放。第三，只有 Temporal、Restate 的服务端和 AgentScope Durable 会校验代码版本，Skipper 把它做成可选项，图框架们大多不处理。

### 2.2 副作用、人工介入与 Agent 支持

| 维度 | Temporal Java | Restate Java | AgentScope Durable | 本设计 |
|---|---|---|---|---|
| 副作用语义 | Activity 结果只记录一次，尝试至少一次；超时后旧尝试仍在跑 | `run` 闭包可能被执行多次直到结果被记录；旧尝试里的调用会跑完 | 不承诺外部操作恰好一次；无法证实的记为 `UNKNOWN` | 有回执的不再执行；无回执的按幂等性重试或报告结果未知 |
| 取消传到用户代码的方式 | 不中断线程；取消随心跳响应到达，Activity 在下一次 `heartbeat()` 看到 | Java 版不取消用户线程，Kotlin 版取消；被取消方在下一个 await 点得到 409 | 控制命令带 requestId 与 expectedRevision | 中断片段线程，并在步骤 API 入口检查取消标志 |
| 稳定幂等键 | 调用方可给入口幂等键；没有逐步骤的键 | 入口幂等键与调用幂等键；没有逐步骤的键 | 模型调用带 `Idempotency-Key`；工具恢复按能力协商 | 运行时为每个步骤派生 `{run_id}/{step_seq}` |
| 人工介入 | Signal、Update 加 `Workflow.await` | awakeable、signal、工作流 promise | Interaction 加 `respond`、`signal`、`pause`、`resume` | `approval` 与 `waitForSignal` 是一等步骤，带持久超时 |
| 定时器 | `Workflow.newTimer`，服务端执行 | `Restate.sleep` 与 timer，服务端执行 | README 未提独立计时器 | `sleep`、`sleepUntil`，落在 `timers` 表里由扫描器触发 |
| 官方 Agent 指引 | Spring AI 与 Google ADK 两个 Public Preview 插件，需要 Server | 无 Java 专用文档，只有通用集成要求 | 自带 Agent 适配器 | 不绑定任何 Agent 框架 |
| 许可 | Apache-2.0（SDK） | MIT（SDK）；BSL 1.1（服务端） | Apache-2.0 | 仓库尚未声明许可证 |

### 2.3 Java 平台能力对照（JDK 21 到 27）

事实来自 [JEP 索引](https://openjdk.org/jeps/0)与各 JEP 页的 Status、Release 字段、各版本 API 文档、OpenJDK 源码，以及本机 Temurin 21.0.13 的实测。读这一节要带着一个问题：一个"每个正在执行的运行占一个线程、等待时线程必须退出"的运行时，能从平台拿到什么。

#### 2.3.1 特性与版本

| 特性 | JDK 21 | JDK 25 | JDK 26 | JDK 27 | JDK 28（目标，未发布） |
|---|---|---|---|---|---|
| 虚拟线程（JEP 444） | final | final | final | final | final |
| `synchronized` 不再固定载体线程（JEP 491） | 否，会固定 | 是（24 引入） | 是 | 是 | 是 |
| Scoped Values（JEP 446 到 506） | 预览 | final | final | final | final |
| StructuredTaskScope（JEP 453 到 543） | 预览 | 第 5 次预览 | 第 6 次预览 | 第 7 次预览 | 转正目标（JEP 543） |
| Stable Values，26 起改名 Lazy Constants | 无 | 预览 | 预览 | 预览 | 预览 |
| Compact Object Headers（JEP 519、534） | 无 | 可选 | 可选 | 默认开启 | 默认开启 |
| AOT 类加载与链接（JEP 483） | 无 | 有（24 引入） | 有 | 有 | 有 |
| 模块导入声明（JEP 511） | 无 | final | final | final | final |
| JFR 协作采样、方法计时（JEP 518、520） | 无 | 有 | 有 | 有 | 有 |
| `jdk.jfr.Contextual` 注解 | 无 | 有 | 有 | 有 | 有 |
| `jcmd Thread.dump_to_file` | 有 | 有 | 有 | 有 | 有 |
| `ExecutorService.close()` | 有（19 引入） | 有 | 有 | 有 | 有 |

#### 2.3.2 虚拟线程解决的是执行中的阻塞，不是持久化等待

JEP 444 在 JDK 21 交付了虚拟线程：由一个 FIFO 的 work-stealing `ForkJoinPool` 调度，调度器不做时间片抢占；栈以 stack chunk 的形式放在堆上。三个属性会影响运行时的容量规划：`jdk.virtualThreadScheduler.parallelism` 默认等于可用处理器数，`jdk.virtualThreadScheduler.maxPoolSize` 默认取 `max(parallelism, 256)`，第三个是 `minRunnable`。除此之外没有其它调度器属性。

**载体线程被固定的情形**，JEP 444 与 JEP 491 的原文划得很清楚：

- JDK 21：在 `synchronized` 块内阻塞，以及执行 native 方法或外部函数。
- JDK 24 起：`synchronized` 不再固定，阻塞获取 monitor 和 `Object.wait()` 都会卸载。仍然固定的有四类：native 代码回调 Java 后阻塞、解析类符号引用时阻塞于类加载、在类初始化器内阻塞、等待另一个线程完成类初始化。最后一种在 JDK 26 改为多数情况下卸载。

对本项目的直接含义是：sqlite-jdbc 全部经 JNI（维护者在 [第 1136 号 issue](https://github.com/xerial/sqlite-jdbc/issues/1136)里的原话是 "Yes, we use JNI for everything related to sqlite."，请求 FFM 实现的[第 717 号 issue](https://github.com/xerial/sqlite-jdbc/issues/717)被标为 wontfix），所以无论哪个 JDK 版本，调用期间都会占住载体线程。3.5.2 节的实测把后果量了出来。

**诊断手段的边界。** `jdk.VirtualThreadPinned` 默认启用、阈值 20 毫秒；`jdk.VirtualThreadStart` 与 `jdk.VirtualThreadEnd` 默认禁用。JDK 24 起这个事件带上了固定的原因和载体线程标识。`jcmd Thread.dump_to_file` 在 JDK 21 就有，只是手册页从 22 才收录；它的 JSON 输出在 25、26、27 连续变化，27 才引入 `formatVersion`，不宜依赖稳定解析。

**中断语义**，这是 Java 里做协作式取消的全部材料：

| 阻塞点 | 被 `Thread.interrupt()` 之后 |
|---|---|
| `Thread.sleep` | 清除中断标志并抛 `InterruptedException` |
| 阻塞式 socket 读写 | 可中断，卸载并关闭 socket |
| `LockSupport.park` | 返回，不抛异常，中断标志保持置位 |
| 等待 monitor（`synchronized`） | 不响应中断，只设置中断标志 |

`ExecutorService` 自 JDK 19 起是 `AutoCloseable`：`close()` 有序关闭并等待已提交的任务结束，不中断它们；只有调用 `close()` 的线程自己被中断时才按 `shutdownNow()` 处理。

#### 2.3.3 结构化并发：27 及之前全是预览

| JEP | 版本 | 状态 |
|---|---|---|
| 428、437 | 19、20 | 孵化器 |
| 453、462、480、499 | 21、22、23、24 | 预览 |
| 505、525、533 | 25、26、27 | 预览 |
| [543](https://openjdk.org/jeps/543) | 28 | `Integrated`，页面原文 "We here propose to finalize Structured Concurrency in JDK 28, without further change." |

API 在预览期间一直在变：JDK 25 把公开构造器换成静态工厂 `open()` 并引入 `Joiner`，`allSuccessfulOrThrow()` 返回子任务流；JDK 26 改为返回结果列表；JDK 27 给 `StructuredTaskScope` 和 `Joiner` 加了第三个类型参数，移除了 `awaitAll()`。按 [JEP 12](https://openjdk.org/jeps/12)，预览特性的 class 文件绑定到具体的 JDK 版本，编译和运行都要 `--enable-preview`，官方强烈建议不要分发使用预览 API 的程序。结论是任何编译基线下运行时都不能依赖它；并发步骤只能用 `Thread.ofVirtual()`、`Future` 和信号量自己搭。

#### 2.3.4 ScopedValue 在 25 转正，但继承只走 StructuredTaskScope

[Scoped Values](https://openjdk.org/jeps/506)（JEP 506，Release 25）的规则是：一次绑定、有界生命周期，没有 `set` 方法，只允许嵌套重绑定。它相对 `ThreadLocal` 的卖点是"不可变"和"继承不昂贵"，而继承有一条硬性前提，JEP 原文是："values in the parent thread are automatically inherited by child threads created with StructuredTaskScope."；"Unlike with thread-local variables, there is no copying of a parent thread's scoped value bindings to the child thread."。JDK 25 源码里，只有 `Thread.start(ThreadContainer)` 会调用 `inheritScopedValueBindings`，不带容器的 `start()` 不继承。

推断：即使用 JDK 25 编译，用 `Thread.ofVirtual().start()` 起的并发步骤分支也拿不到父线程的 ScopedValue 绑定，除非改用预览的 `StructuredTaskScope`。所以"把运行上下文显式作为参数传进步骤 API"在 21 和 25 上是同一个答案，这一点不因基线而变。

Stable Values（JEP 502）在 25 是预览，26 起改名 Lazy Constants（JEP 526、531），到 28 仍是预览，API 已经变过形。JDK 没有公开的 continuation API：`jdk.internal.vm.Continuation` 只限定导出给 JDK 内部模块，虚拟线程的三个 JEP 都没有承诺要公开它。

#### 2.3.5 启动、内存与 JFR

- Compact Object Headers 把对象头从 96 位减到 64 位，25 是默认关闭的产品选项，27 起默认开启。JEP 给出的数字是 SPECjbb2015 堆占用减少 22%。
- AOT 缓存自 JDK 24 起可用（JEP 483、514、515），只省去类的加载和链接；JDK 28 计划再缓存编译好的本地代码。它属于运行时的启动选项，不要求编译基线。
- JFR 自定义事件的基类 `jdk.jfr.Event` 在 21 到 27 的 API 文档里用法一致。JDK 25 新增 [`@Contextual`](https://docs.oracle.com/en/java/javase/25/docs/api/jdk.jfr/jdk/jfr/Contextual.html)，用来标注事件里与同线程其它事件相关的上下文字段，让 `jfr print` 在锁竞争、I/O 这些 JVM 事件旁显示 `run_id` 一类的关联信息。
- JEP 509 的 CPU 时间采样只在 Linux 上，且是实验特性。JDK 25 把 socket 与文件读写的 JFR 阈值从 20 毫秒降到 1 毫秒，21 与 25 的默认录制不能直接对比数据量。

#### 2.3.6 版本时间线与支持期限

| JDK | GA | 性质 |
|---|---|---|
| 21 | 2023-09-19 | LTS |
| 24 | 2025-03-18 | 非 LTS |
| 25 | 2025-09-16 | LTS |
| 26 | 2026-03-17 | 非 LTS |
| 27 | 2026-09-15 | 非 LTS |
| 28 | 计划 2027-03-09 | 非 LTS，结构化并发在此转正 |
| 29 | 计划 2027-09 | 下一个 LTS |

[Oracle 的支持路线图](https://www.oracle.com/java/technologies/java-se-support-roadmap.html)（2026-10-20 更新）写明：21 的 Premier Support 到 2028 年 9 月、Extended Support 到 2031 年 9 月；25 分别到 2030 年 9 月和 2033 年 9 月。[Adoptium](https://adoptium.net/support/)对两个 LTS 的可用性承诺是至少到 2031 年 9 月和 2033 年 9 月。

本机是 Temurin 21.0.13+9。它不含 [CVE-2026-114938](https://adoptium.net/news/2026/11/temurin-november-2026-cspu-java4shell) 的修复，含修复的 21 版本是 21.0.13.1+2。

#### 2.3.7 工具链

- maven-compiler-plugin 的 `release` 参数从 3.6 起就有，只是把 `--release` 透传给 javac。javac 只接受运行它的 JDK 的版本及其之前有限的几个版本，所以 `--release 25` 要求构建机上就有 JDK 25。稳定版是 3.16.0。
- JUnit 6.0.0 于 2025-09-30 发布，Java 17 基线，Platform、Jupiter、Vintage 共用版本号；`org.junit.jupiter:junit-jupiter` 的坐标和包名都没变。5.x 最新是 5.14.5，6.x 最新稳定版是 6.1.3。
- Maven 4 仍是候选版（4.0.0-rc-7），当前稳定线是 3.10.2。

#### 2.3.8 基线结论

以下为推断，依据是上面各小节。

1. **编译基线取 Java 21。** 本项目是嵌入宿主应用的库，基线决定的是用户能用的最低 JVM。21 是 LTS，支持期至少到 2031 年，覆盖了 Spring Boot 3 与 4 的大部分用户。
2. **升到 25 能拿到的东西，对这个运行时大多用不上。** ScopedValue 的继承只走预览的 `StructuredTaskScope`；JEP 491 对全 JNI 的 sqlite-jdbc 无效；AOT 缓存和 Compact Object Headers 是运行时选项，不要求编译基线。`@Contextual` 有用，但可以做成 25 以上的可选增强。
3. **预览特性不进任何发布物。** 结构化并发、Lazy Constants 都在此列，与基线选 21 还是 25 无关。
4. **要给新 JDK 加增强时，用多版本 jar 或独立工件，不抬高整体基线。** Temporal Java SDK 的主 jar 基线是 Java 8，把 JDK 21 的虚拟线程实现放在 `META-INF/versions/21/` 下（见 3.1 节），这是 Java 生态现成的做法。
5. **虚拟线程在这里的用途是让"执行中的阻塞"便宜，不是让"等待"便宜。** 一个挂起的虚拟线程不占载体线程，但栈和线程本地变量还在堆上。人工审批和定时器这种以小时计的等待仍然要落盘并让函数返回。
6. **数据库调用走有界的平台线程。** 这一条对 21 和 25 都成立，原因见 2.3.2 与 3.5.2。

## 3. 各引擎的实现步骤

### 3.1 Temporal Java SDK 1.42.0

对象是 `io.temporal:temporal-sdk:1.42.0`（Apache-2.0，Maven Central 的 `release` 就是它）。方法是下载 sources jar 逐文件读源码，行号都来自解压后的文件。路径省略公共前缀 `io/temporal/internal/`，`sync/` 是 `sync/` 包，`sm/` 是 `statemachines/` 包，`rp/` 是 `replay/` 包，`wk/` 是 `worker/` 包。

**线程模型：一个 run 是一组真实线程，外加一把 run 级的锁。** Java 不像 Go 那样有自己的协程调度器。`SyncWorkflow.start` 把 workflow 方法包成一个 `Runnable`，交给 `DeterministicRunner.newRunner(...)`（`sync/SyncWorkflow.java:93-135`）；每个 workflow 至少有两条 workflow 线程，一条只跑构造器，一条跑方法。线程本体是 `workflowThreadExecutor.submit(task)`（`sync/WorkflowThreadImpl.java:222-228`）。阻塞的终点都一样：`Promise.get()` 未完成时调 `WorkflowThread.await`，线程停在 `Condition.await()` 上，只有持锁的调度器能唤醒它（`sync/WorkflowThreadContext.java:52-85`）。`DeterministicRunnerImpl.runUntilAllBlocked()` 全程持 run 级的 `ReentrantLock`，按固定的优先级顺序逐个推进线程，同一时刻只有一个线程在执行（`sync/DeterministicRunnerImpl.java:52`、`:177-249`）。

`WorkerFactoryOptions.setUsingVirtualWorkflowThreads(true)` 只换承载线程：执行器变成 `Executors.newThreadPerTaskExecutor(...)`，每次提交新建一个虚拟线程，没有池也没有上限；调度协议一行没改，SDK 里也没有任何 park、unmount 或 ScopedValue 的钩子。这个类放在主 jar 的 `META-INF/versions/21/` 下，而主 jar 的基线类是 class 主版本 52，也就是 Java 8。一个要照顾旧基线又在高版本上用新特性的库，这是现成的打包先例。

**死锁检测。** 一条 workflow 线程让出控制超过 1000 毫秒就抛 `PotentialDeadlockException`，消息前缀 `[TMPRL1101]`（`sync/WorkflowThreadScheduler.java:79-114`）。它存在的理由是：一个不让出的 run 会占住整个进程的 workflow 线程池，池的默认上限是 600。

**命令与重放。** 每个会写历史的调用（Activity、Timer、SideEffect、版本标记）都先过 `checkEventLoopExecuting()`，再建一个状态机，状态机的转移把命令放进有序队列。命令队列不在回包时清空：`takeCommands()` 返回所有未取消的命令，要等历史里对应的命令事件按序回来才消费（`sm/WorkflowStateMachines.java:715-723`）。匹配只有一个入口 `handleCommandEvent`（`:554-668`）：队列为空、状态机不接受这个事件、或者 `validateCommand` 逐项比较 `eventType`、`activityId`、`activityType`、`timerId` 不等，都抛 `NonDeterministicException`，前缀 `[TMPRL1100]`（`worker/NonDeterministicException.java:13-20`）。

和 Go SDK 最大的不同在这里：Java 没有独立的重放匹配器，也没有"sticky 命中就跳过校验"的开关。全量重放和缓存命中的增量任务走同一条按序匹配路径，区别只是 `handleEvent` 对已处理过的事件直接返回（`sm/WorkflowStateMachines.java:315-318`）。推断：因为命令队列不清空，增量任务带回的命令事件仍然要和队列里残留的命令逐个对上，所以 Java 每次任务都在校验，没有 Go 那种"只有全量历史才跑匹配器"的空隙。

**重放时哪些东西不执行。** Activity、Local Activity、SideEffect 的函数体、Update 的校验器，在重放时都只读记录。日志和指标被 `ReplayAwareLogger`、`ReplayAwareScope` 挡掉。`WorkflowUnsafe.isReplaying()` 的文档写明业务逻辑不得依赖它。

**控制流用 `Error` 展开。** 三处值得记：

- Continue-As-New 的 API 是返回 `void` 的 `Workflow.continueAsNew(...)`，实现末尾调 `WorkflowThread.exit()`，后者抛 `DestroyWorkflowThreadError`（`sync/WorkflowThreadImpl.java:388-392`）。
- 版本超出支持范围时抛 `UnsupportedVersion`，这个类继承 `Error`，注释写明用意是让应用代码不会误捕获，默认行为是让 workflow 阻塞而不是失败（`sm/UnsupportedVersion.java:3-18`）。
- SideEffect 的函数抛了异常，SDK 把它包成 `Error` 再抛，注释是 "SideEffect cannot throw normal exception as it can lead to non-deterministic behavior. So fail the workflow task by throwing an Error."（`sync/SyncWorkflowContext.java:1179-1183`）。

共同思路是把"不是业务失败、业务代码不该处理"的信号放到 `Exception` 之外，躲开 `catch (Exception e)`。

**版本标记。** Java 只有 `Workflow.getVersion(changeId, minSupported, maxSupported)`，没有 `patched` 和 `deprecatePatch`，等价写法是判断返回值是否为 `DEFAULT_VERSION`（`-1`）。首次执行写一条名为 `Version` 的 marker；重放时先对整批事件做预读，把 marker 提前载入，函数不必等到任务结束就能返回（`sm/WorkflowStateMachines.java:394-403`）。两种位置错误都是非确定性：在已有 marker 之前新增了调用，或者同一个 `changeId` 出现第二个 marker。

**信号与等待。** 信号是接口上带 `@SignalMethod` 的方法，没有 SignalChannel。信号事件不由任何命令产生，所以不进命令队列、不参与确定性匹配；没有 handler 时先放进缓冲区。`Workflow.await(cond)` 和带超时的版本在求值条件时置 `readOnly = true`，此时调用任何改变 workflow 状态的 API 都抛 `ReadOnlyException`。

**取消不靠线程中断。** 取消请求随心跳响应到达 Activity：`sendHeartbeatRequest` 读到 `cancelRequested` 就触发取消令牌，Activity 代码在下一次 `heartbeat()` 时看到（`act/HeartbeatContextImpl.java:488-492`、`:211-214`）。线程只在 worker 被强制关闭时才被中断。心跳节流的系数是 `0.8 × heartbeatTimeout`，再与 30 秒取小。

**对违规用法的约束。** SDK 运行时不拦截 `Thread.sleep`、`System.currentTimeMillis`、原生线程和锁，约束靠三样东西：`workflow/package-info.java` 里的约束清单；死锁检测的副作用；以及一个独立的字节码静态检查器 `io.temporal:temporal-workflowcheck`。后者基于 ASM 扫描 classpath，规则表默认禁止 `System.currentTimeMillis`、`nanoTime`、`UUID.randomUUID`、`new Random()`、`Thread`、`CompletableFuture`、`Executor`，并刻意放开了 `java.util.concurrent.locks`，理由是误报太多（`workflowcheck.properties:124-126`）。

**测试。** 离线重放在独立 artifact `temporal-testing` 里：`WorkflowReplayer` 伪造一个名为 `__replay_only` 的查询，带上完整历史走非缓存通道，于是新建执行器、确定性匹配全程执行（`wk/QueryReplayHelper.java:50-76`）。`TestWorkflowEnvironment` 起一个进程内测试服务，支持自动时间跳跃。

**移植到嵌入式运行时要保留的东西**（推断，依据是上面的实现）：

1. 谁能恢复一个 run 的执行流必须唯一；完成回调要经调度器投递，不能在别的线程上直接改用户可见的状态。
2. 会写日志的调用只能在受控的入口产生，否则重放时无法与历史对齐。
3. 已记录的结果按产生顺序回填，对不上就显式报错，不静默跳过。
4. 重放阶段不执行外部副作用，也不写日志和指标。
5. 结束必须是最后一步，之后不再唤醒任何执行流。
6. 不是业务失败的控制信号不要放在 `Exception` 体系里。
7. 进程内缓存只是加速；缓存进度可能领先于持久层时必须丢弃并全量重放。

### 3.2 Restate Java SDK 2.12.0

对象是 `dev.restate` 下的 JVM 多语言 SDK（Java 与 Kotlin 共用注解、状态机和线协议）。Maven 上有 33 个工件，`sdk-api` 的 `release` 是 2.12.0（2026-12-09），线索里的 2.9.0 已落后三个小版本。许可证 MIT，仓库 61★。方法是下载 sources jar 读源码，行号都来自解压后的文件；sources jar 与 GitHub 上 tag `v2.12.0` 的同名文件做过抽样比对，内容一致。路径省略包前缀，`[C]` 指 `sdk-core` 的 `dev/restate/sdk/core/`，`[L]` 是其中的 `legacy/`（纯 Java 旧状态机），`[F]` 是只在二进制 jar 的 `META-INF/versions/23/` 里的 FFM 实现。

**部署形态决定了它与本项目的距离。** SDK 只是 endpoint：Restate Server 向它发起一次 HTTP/2 双向流（或一次 Lambda 请求），日志、状态、定时器、重试调度都在服务端。官方文档的说法是 "Separately, you need a Restate environment to coordinate their execution"。服务端是单个二进制 `restate-server`，持久日志是真值，RocksDB 是可重建的物化状态。

**驱动循环。** 每次尝试都先收齐 `StartMessage.known_entries` 条已记录的命令和通知，然后才启动 handler（`[C]RequestProcessorImpl.java:132-141`，`[L]WaitingReplayEntriesState.java:25-48`）。没有 Temporal 那种缓存命中的增量重放，每次恢复都是全量日志从头重跑用户代码。用户每调一个上下文方法，SDK 用 `CompletableFuture.supplyAsync(..., coreExecutor)` 把系统调用交给核心线程，用户线程在 `future.get()` 上等待（`[C]HandlerContextImpl.java:497-509`）。

**挂起机制是混合式的，与本设计的控制信号同构。**

- 用户代码按同步风格写，跑在虚拟线程上。默认执行器在 Java 21 及以上是 `newVirtualThreadPerTaskExecutor`，更低版本回退到缓存平台线程池（`sdk-api` 的 `HandlerRunner.java:403-416`，2.6.0 起）。
- 核心循环在 `WaitExternalProgress` 时把输出刷到网络，然后**直接返回**，核心线程还给事件循环（`[C]HandlerContextImpl.java:357-360`）。
- 真正的挂起靠异常展开用户调用栈：状态机在日志已到尾时 sneaky-throw 单例的 `AbortedExecutionException`，它的栈是空的，注释写着 "MUST NOT catch"（`AbortedExecutionException.java:11-24`，`[L]ProcessingState.java:80-87`）；用户线程的 `future.get()` 返回后再次抛出它，把栈展开（`DurableFutureImpl.java:132-138`）。
- 捕获点只有一处：`RequestProcessorImpl.onUserCodeResult` 识别出异常链里有它之后什么都不做（`[C]RequestProcessorImpl.java:233-234`）。文档反复要求用户不要捕获 `Throwable`。

**Java 版不取消用户线程。** `HandlerRunner` 收到了关闭流的钩子参数却没有使用，Kotlin 版在流关闭时 `job.cancel()`（`HandlerRunner.kt:194`）。后果是尝试被中止后，旧线程里正在跑的 LLM 调用会跑完，结果被丢弃，新尝试再执行一次同一个 `run`。服务端有纪元栅栏，"the processor rejects any events from superseded epochs"，所以正确性不受影响，受影响的是浪费的调用。

**记忆化与不匹配。** 按位置匹配：命令序号在 `Journal.commandTransition` 里自增，completion id 顺序分配（`[L]Journal.java:32-36`、`:60-70`）。重放时每处理一条命令就从队列头取一条已记录命令比对，比对内容随命令类型而不同：`Call` 比 name、service、handler、parameter、key、idempotency_key；`SetState` 比 name、key、value；`Run` 只比 name；`Sleep` 比 name 和 completion id，不比唤醒时间（`[L]CommandAccessor.java`）。类型或字段不一致抛 570，服务端对应的错误码是 RT0016，SDK 源码里搜不到后面这个码。SDK 不拦截用户代码的非确定性，只在重放时比对命令。

`Restate.run` 的闭包是惰性的：已重放时闭包根本不保存（`[C]HandlerContextImpl.java:214-225`）；未重放时也只有它的句柄出现在被 await 的集合里才会执行（`[L]RunState.java:23-33`）。在 `run` 里不能调用其它 Restate 操作，由 `INSIDE_RUN` 线程本地标志守卫。

**上下文靠线程本地获取。** 2.9 起 API 是全静态方法，内部 `Context.current()` 读 ThreadLocal（`Context.java:543-545`）；这个 ThreadLocal 只在执行用户方法的那一个线程上设置（`HandlerRunner.java:134-141`）。推断：用户自己起的线程里调不了任何 Restate 操作，要并行只能用 `runAsync` 加 `DurableFuture` 的组合子。`Restate`、`Context`、`DurableFuture` 的类注释都写着 "MUST NOT be accessed concurrently since it can lead to different orderings of user actions"。

**JDK 23 的真实原因。** README 说 "JDK >= 23 recommended, required for the latest Restate features"。原因不是 23 有什么独占的业务 API，而是核心状态机自 2.9.0 起换成了 Rust 的 `restate-sdk-shared-core`，经 FFM 调用，绑定类按 23 编译并放在多版本 jar 的 `META-INF/versions/23/` 下（构建脚本注明主代码 `--release 17`，FFM 覆盖层 `release = 23`）。JDK 21 及以下加载不到这些类，`StateMachineFactory` 告警后回退到已弃用的纯 Java 状态机（`[C]StateMachineFactory.java:85-111`）。日志加密、scope 与 limit key、在 handler 里读取入口幂等键只有新核心才有。jar 里只带了 Linux 与 macOS arm64 的原生库，没有 Windows，加载失败被捕获后同样回退（推断：Windows 上永远是旧状态机）。

**版本控制。** 每个版本是一个不可变的部署，向 Restate 注册；重试永远发回同一个部署，进行中的调用留在原部署，"no version compatibility logic is needed in your code"。要迁移进行中的调用，用 `pause` 加 `resume --deployment <new>`。改代码的安全线是：修 `run` 内部的 bug 安全，重排或增删 SDK 操作、改操作输入不安全。

**API 形态。** 注解加普通类：`@Service`、`@VirtualObject`、`@Workflow`、`@Handler`、`@Shared`；方法不带 `Context` 参数，返回值任意。Kotlin 用 `suspend` 函数与真正的协程挂起。SDK 的依赖相当重：`sdk-core` 依赖 Vert.x、protobuf-java、Jackson、OpenTelemetry API 与 Kotlin 标准库。

**对本设计的启示**（推断）：

1. 用"单例、空栈、只在一处识别"的异常展开调用栈来做挂起，是 JVM 上已被验证的做法。本设计的控制信号取同样的形状（设计文档 6.4 节）。
2. Restate 不取消用户线程，本设计取消并中断。两者都靠栅栏保证正确，区别在浪费的调用。
3. 上下文放线程本地，用户自起线程就用不了 API，但并行只能走 SDK 的组合子；本设计用显式参数，并行走 `parallel`，两者都禁止在自起线程里调步骤。
4. 多版本 jar 加运行时探测是在低基线上使用高版本能力的第二种现成做法，与 Temporal Java 的做法一致。

### 3.3 其它 JVM 持久化引擎

核查手段：Maven Central 的目录与元数据、pom、搜索索引，加官方文档的语言支持表。GitHub 的搜索接口只调了 4 次。时间是 2026-12-10。

| 项目 | Java 版本 | 坐标或仓库 | 最新版本 | 许可证 | 部署形态 |
|---|---|---|---|---|---|
| DBOS | 有 | `dev.dbos:transact`，另有 Spring Boot starter；`dbos-inc/dbos-transact-java`（251★） | 1.4.0（2026-12-01） | MIT | 嵌入式库，无独立服务，需要 PostgreSQL |
| Restate | 有 | `dev.restate:*`，见 3.2 节 | 2.12.0 | MIT（SDK）；BSL 1.1（服务端） | 需要 Restate Server |
| Resonate | 有 | `io.resonatehq:resonate-sdk-java` | 0.1.1（2026-06-25） | Apache-2.0 | 需要 Resonate 服务端 |
| Inngest | 有，Kotlin 优先 | `com.inngest:inngest` | 0.3.1（2026-11-13） | Apache-2.0 | 需要 Inngest 服务端 |
| Azure Durable Functions | 有，官方列为 Supported | `com.microsoft:durabletask-azure-functions`；`microsoft/durabletask-java` | 1.5.1 | 未核实 | Azure Functions 宿主加存储提供方 |
| LittleHorse | 有 | `io.littlehorse:littlehorse-client` | 1.3.2（2026-11-30） | Apache-2.0（client） | gRPC 客户端；服务端依赖 Kafka |
| Infinitic | 有 | `io.infinitic:*` | 0.18.4 | Commons Clause（MIT） | 库；持久化需要 Pulsar 加 MySQL、PostgreSQL 或 Redis |
| Hatchet | 未发现 | — | — | — | — |
| Trigger.dev | 未发现 | — | — | — | — |
| Absurd | 未发现 | — | — | — | — |

几点说明：

- **DBOS Java 是 JVM 上与本设计形态最接近的现成通用引擎。** 它是嵌入式的，没有独立服务，有 Spring 集成；官方编程指南写明 "DBOS also requires a PostgreSQL database"，pom 的运行时驱动只有 postgresql。它是"嵌入加外部数据库"，不是 SQLite 起步。本路没有读它的源码，它的步骤编号、恢复和确定性检查做法是下一步值得单独调研的对象。
- Go 调研 §5.2 记录的"DBOS 的 Agent 集成只有 Python 和 TypeScript"需要修正：Java 版 SDK 存在，只是同样没有 Agent 集成。
- Infinitic 能单进程跑，但持久化模式要外接 Pulsar 与数据库，定位是分布式编排。
- 三个"未发现"的依据是官方文档的语言列表、GitHub 组织内搜索和 Maven 检索，不排除有第三方或改名的 SDK。

**小结**（推断，限于本次核查范围）：在通用持久化引擎里，JVM 上没有"嵌入库、SQLite 起步"的现成品，最接近的是只支持 PostgreSQL 的 DBOS Java。这与 5.1 节的发现并不矛盾：那里列出的 Skipper、persistasaurus、AgentScope Durable 确实做到了"嵌入库加 SQLite"，但它们是 2026 年出现的工作流库或 Agent 框架，前者要求把工作流写成确定的类，后者挂在框架自己的 Agent 循环上，都不是供任意同步函数使用的通用持久化原语。

### 3.4 Java Agent 框架自带的运行时

项目清单、星标与许可证见 5.2 节和 5.4 节，本节只看机制：每个框架保存了什么、怎样恢复、等待时是否释放线程。事实来自解压后的 sources jar（文件与行号），推断单独标注。两个结论先摆在这里：带租约栅栏的实现已经有两家，所以"租约栅栏"在 Java 侧不能当作差异点；没有任何一家提供"普通同步函数加显式步骤，恢复时重跑用户代码并跳过已记录步骤"的形态。

#### 3.4.1 对照表

表 A：持久化单元、恢复、等待与变更检测。

| 框架 | 持久化单元与时机 | 恢复方式与重跑范围 | 等待是否释放线程 | 变更检测 |
|---|---|---|---|---|
| Spring AI 2.1.0 | session 追加事件（消息、压缩边界），每轮模型调用前后写 | 只有对话历史可恢复，没有步骤重放 | 没有挂起 API，工具确认等于把回复返回调用方 | 只有 `agentVersion` 会话标签，未见校验 |
| LangChain4j 1.24.1（agentic 1.24.1-beta34） | AiServices 按 memoryId 整表覆盖；Agentic 把根 scope 整体快照 | 同一 memoryId 重入，planner 续跑，已完成的 Agent 跳过 | 是，`SuspendedResponse` 抛异常释放线程 | 未见 |
| Google ADK Java 1.16.0 | session 事件流，每个输出事件写一次 | 需开启 resumable：按 `name@runId` 折叠事件，节点重跑或回放；默认不暂停 | 是，长运行调用即结束本轮 | 未见 |
| LangGraph4j 2.0.0-beta2 | 节点边界上的整份 state checkpoint | 把恢复值并入 state 后从 `nextNodeId` 重跑该节点 | 是，中断即结束生成器 | 未见 |
| Embabel 1.5.5 | AgentProcess 快照，默认在 `WAITING` 或结束时写 | 未命中运行时仓库时从快照恢复，planner 依据黑板重新规划 | 是，状态变 `WAITING` 后本轮返回 | 有 `@Agent(version)`，恢复不校验 |
| AgentScope Java 2.1.0-beta2 | Session、Thread、Turn、Run、Step、ModelCall；事件、checkpoint、outbox | 租约加纪元认领，提交带栅栏；恢复粒度由 harness 声明 | 是，`WAITING` 或 `PAUSED` 时调用可释放 | 有：harness、definition、state 三个版本，恢复时校验 |
| Spring AI Alibaba 2.1.0.1 | 图 checkpoint 加 blob 与 delta | 按 checkpoint id 或人工反馈恢复，子图可恢复 | 是，人工介入钩子中断即返回 | 只校验工具调用的名称与参数未变 |

表 B：人工介入、子 Agent、副作用与许可。

| 框架 | 人工介入与匹配方式 | 子 Agent 是否独立持久化 | 副作用与模型记忆化 | 许可 |
|---|---|---|---|---|
| Spring AI 2.1.0 | 工具确认；按调用 id，id 不唯一时按位置 | 无子 Agent 概念 | 重发请求会再执行工具；没有幂等键 | Apache-2.0 |
| LangChain4j | `SuspendedResponse`；按 `responseId` | 否，共享根 scope | 已开始的工具不被中断；没有调用级记录复用 | Apache-2.0 |
| Google ADK Java | `RequestInput`；按 `interruptId` | 否，共用一条 session 事件流 | 源码注明 best-effort、at-least-once | Apache-2.0 |
| LangGraph4j | `interruptBefore` 与 `interruptAfter`；按 checkpoint 位置，没有中断 id | 否，子图 saver 只记在 JVM 内存 | 被打断的节点从头重跑 | MIT |
| Embabel | `ConfirmationRequest` 与 `waitFor`；按 `awaitableId` | 是，子进程带 `parentId` | 快照写入有 CAS，恢复没有租约 | Apache-2.0 |
| AgentScope Java | `respond`、`respondTool`、`signal`、`pause`、`resume`；按 `interactionId` 或 `key` | 是，父子 Turn 一起记录 | 按执行方能力协商，无法证实时为 `UNKNOWN`；模型调用单独记录 | Apache-2.0 |
| Spring AI Alibaba | `HumanInTheLoopHook`；按工具调用键，必须全覆盖 | 未核对 | JDBC 执行租约 90 秒 | Apache-2.0 |

Semantic Kernel Java 1.5.0 和 Quarkus LangChain4j 2.0.0 只保存对话历史，没有运行级的恢复、挂起或编排原语，不列入表中。OpenAI Agents SDK 与 Microsoft Agent Framework 都没有 Java 版：Maven Central 的 `com/openai/` 目录下没有 agents 构件，`openai/openai-java` 的[第 451 号 issue](https://github.com/openai/openai-java/issues/451)仍是 Open 状态，贡献者的答复是 "we definitely want to bring the Agents SDK to Java … but no ETA"；Agent Framework 的 README 写明支持 ".NET and Python"。

#### 3.4.2 各框架的实现要点

**Spring AI 2.1.0：存储换成了事件日志，但仍然没有运行。** `ChatMemory` 整个接口被标为 `@Deprecated(since = "2.1.0", forRemoval = true)`，接替它的是 `spring-ai-session` 的 `SessionService`：事件只有 `MESSAGE` 和 `COMPACTION` 两种内建类型，JDBC 表是 `AI_SESSION` 与 `AI_SESSION_EVENT`，批量追加带乐观并发（`appendEvents(sessionId, events, expectedVersion)`）。`SessionMemoryAdvisor` 嵌在工具循环内层，每轮把请求和模型回复各追加一次。它自己写明分不清"被放弃的调用"和"另一个调用里还在跑的工具"，于是约定一个 session 同时只跑一个调用；重启后的补救方式是给上一轮没有结果的工具调用补一条占位消息 "No result was recorded for this tool call."。

**LangChain4j：核心仍是整表覆盖的 ChatMemory。** `ChatMemoryStore` 只有 `getMessages`、`updateMessages`、`deleteMessages`，每次写回全量。持久化能力在独立的实验模块 `langchain4j-agentic`：持久化单元是根 Agent 与子 Agent 共享的 `AgenticScope`，键是 `(agentId, memoryId)`，`save` 整体覆盖且没有 `expectedVersion` 参数。`SuspendedResponse` 的注释写明它 "checkpoints its state … and throws AgenticSystemSuspendedException, releasing the calling thread"。

**Google ADK Java：恢复是可选的，而且写明了是至少一次。** 两个开关默认都关，源码注释是 "the app never pauses"。开启后由 `ResumeScan` 把本次调用的事件折成 `RecoveredNode`，键为 `name@runId`，再决定每个节点是重跑还是回放已记录的输出。`ResumabilityConfig` 的注释是全文最直白的副作用声明："resume is best-effort and at-least-once, so a resuming tool must be idempotent and in-memory state is lost on resumption"。

**LangGraph4j：节点级 checkpoint，按位置恢复。** `Checkpoint` 只有 `id`、`state`、`nodeId`、`nextNodeId`、`savedAt`，没有图版本字段，`InterruptionMetadata` 也没有内建的中断 id。`langgraph4j-postgres-saver` 的 5 个 Java 文件里没有 `FOR UPDATE`、lease 或乐观版本，只在加载时检查同一 thread 未释放的记录是否超过一条。

**Embabel：有 CAS，没有租约。** 存储 SPI 是 `AgentProcessSnapshotStore.save(snapshot, expectedVersion)`，`expectedVersion` 非空表示 compare-and-set。但快照先写、运行时仓库后写，两者不是原子的；代码注释承认 "Two concurrent misses can both restore and save the same snapshot; the redundant save is harmless"。恢复按 Agent 名字绑定到当前注册的定义，`@Agent(version)` 不参与匹配。

**AgentScope Java 2.1 Durable：协议面最完整的一家。** README 仍标注 in development。值得逐条记下的机制：

- 认领与纪元：`turn.owner = owner; turn.epoch = ++s.thread.epoch`，认领结果分 `REUSED`、`STALE_DISPATCH`、`LEASE_HELD`、`WAITING`、`NOT_DUE`、`ACQUIRED` 六种。
- 提交带栅栏，一共四道检查：`"Turn stopped before model start"`、修订号 CAS 的 `"Revision changed"`、日志位置 CAS、提交回执摘要比对的 `"Commit content changed"`。
- 心跳用独立的线程池，注释说明发现任务的延迟不能挤占续租预算。
- 恢复粒度由 harness 声明，枚举是 `NONE`、`CHECKPOINT`、`TOOL_BOUNDARY`。
- 版本钉住：`ThreadBinding(harness, definitionVersion, stateVersion)`，不符时抛 `"Checkpoint binding/version mismatch"`；运行时找不到被钉住的版本时抛 `"Pinned Harness definition/state version is unavailable"`。
- 副作用：执行方声明 `Capabilities(idempotentStart, lookupByExecutionId, cancellation, output)`，恢复决策的注释是 "No exception or missing operation proves that an external effect did not happen"，无法证实时停在 `UNKNOWN`。
- 控制：十种控制命令统一封装成 `ControlCommand(turnId, requestId, kind, target, value, expectedRevision)`。

**Spring AI Alibaba graph-core：JDBC 执行租约。** `JdbcExecutionLease` 用随机的 `owner_token` 认领，租约 90 秒，每三分之一周期续租；写 checkpoint 的同一事务里 `SELECT … FOR UPDATE` 校验 token，失败抛 "has expired or been replaced"。人工介入恢复时会核对工具调用有没有变，名称或参数变了就抛 "Tool call '…' changed after review was requested"。这是所读框架里唯一一处"恢复时比对契约"的代码，范围只限于待审批的那一批工具调用。

#### 3.4.3 对照出来的空位

以下为推断，依据是上面的事实。

1. **"带租约栅栏的 Agent 运行时"在 Java 里已经不是空位。** AgentScope 2.1 Durable 有租约、纪元、带栅栏的提交和版本钉住，Spring AI Alibaba 的 JDBC saver 有执行租约和同事务校验。差异要到 API 形态和保证范围里找。
2. **"普通同步函数加显式步骤，按序号重放"的形态仍是空位。** 这些框架保存的是对话状态、图状态、Agent 进程快照、session 事件或 harness 的 checkpoint，没有一家让用户写任意同步函数、把模型和工具调用声明为步骤、恢复时重跑用户代码并在命中记录处跳过。
3. **版本钉住只有 AgentScope 做全。** 它钉住三个版本并在恢复时校验；Embabel 有版本注解但不参与恢复；Spring AI 只有标签；LangChain4j、ADK、LangGraph4j 未见检测。提示词或工具定义变更后的分级漂移策略，在所有对象里都没有成型的做法。最接近的是 Spring AI Alibaba 在人工介入恢复时比对工具调用，范围只限于待审批的那一批。
4. **"运行时给每个步骤派生稳定幂等键，并把结果未知显式暴露给用户代码"只有 AgentScope 接近。** 它按执行方能力协商并停在 `UNKNOWN`。其余框架停在"至少一次，请自行幂等"，或者用一条占位记录承认结果未知。
5. **等待释放线程是标配，差别在等待之后怎么回来。** 有租约的只有两家；Embabel 的快照有 CAS 但恢复没有租约；LangGraph4j 只有 JVM 内的锁；Spring AI 靠"一个 session 同时只跑一个调用"的约定；ADK 的串行化只在一个 Runner 进程内。
6. **人工介入的匹配分成两派。** 按 id 的占多数，LangGraph4j 只按 checkpoint 位置续跑。按位置恢复时，同一个节点里先后发起的两个等待无法区分。
7. **对话记忆正在向"追加事件日志加版本"靠拢。** Spring AI 2.1.0 换成了带版本 CAS 的事件日志，Quarkus LangChain4j 2.0.0 给整表写入加了延迟提交。本项目在存储形状上并不孤独，差异只在日志里记的是步骤结果还是消息。

### 3.5 JDBC 驱动与嵌入式存储

本节回答一个更窄的问题：把 Go 设计里的"SQLite 起步、PostgreSQL 扩展"搬到 JVM 上，驱动和库的实际情况允许怎么做。版本号是 2026-12-10 的 Maven Central 快照。带行号的事实来自解压后的 sources jar；标注"实测"的是本次在 sqlite-jdbc 3.49.1.0 与 3.55.0.0 上运行探针得到的结果。

#### 3.5.1 选型总表

| 领域 | 候选 | 最新版本 | 许可证 | 与本设计相关的要点 |
|---|---|---|---|---|
| 嵌入 SQL | `org.xerial:sqlite-jdbc` | 3.55.0.0 | Apache-2.0 | JNI，无 FFM 开关；每次调用全程持 monitor |
| 嵌入 SQL（纯 Java） | `com.h2database:h2` | 2.5.252 | MPL 2.0 / EPL 1.0 | MVStore 支持行级 `FOR UPDATE SKIP LOCKED`；不保证掉电后已提交事务不丢 |
| 嵌入 SQL | `org.hsqldb:hsqldb` | 2.7.4 | BSD 类 | 未见 `SKIP LOCKED` |
| 嵌入 SQL | `org.apache.derby:derby` | 10.17.1.0 | Apache-2.0 | 2025-10-10 退休，不再发版 |
| PG 驱动 | `org.postgresql:postgresql` | 42.7.15 | BSD-2-Clause | 42.6.0 起把 `synchronized` 换成 `ReentrantLock` |
| 连接池 | `com.zaxxer:HikariCP` | 7.1.0 | Apache-2.0 | 7.1.0 对虚拟线程改用 `parkNanos`；README 没有虚拟线程指引 |
| 迁移 | `org.flywaydb:flyway-core` | 13.13.0 | Apache-2.0 | 支持 PostgreSQL 12 到 18、SQLite 3.7 以上 |
| 迁移 | `org.liquibase:liquibase-core` | 5.0.5 | FSL-1.1-ALv2 | 不是 OSI 开源许可证 |
| JSON | `tools.jackson.core:jackson-databind` | 3.3.0 | Apache-2.0 | 包名改为 `tools.jackson.*`，注解包未变 |
| JSON | `com.fasterxml.jackson.core:jackson-databind` | 2.23.0 | Apache-2.0 | `RawValue`、`@JsonRawValue` |
| JCS | `com.apicatalog:titanium-jcs` | 3.0.0 | Apache-2.0 | 零依赖，2026-11 仍在更新 |
| UUIDv7 | `com.fasterxml.uuid:java-uuid-generator` | 5.2.0 | Apache-2.0 | `Generators.timeBasedEpochGenerator()` |
| UUIDv7 | JDK 内置 | 26 起 | — | `UUID.ofEpochMillis(long)` |
| 观测 | `io.opentelemetry:opentelemetry-api` | 1.68.0 | Apache-2.0 | Context 存 ThreadLocal |
| 观测 | `io.micrometer:micrometer-core` | 1.18.0 | Apache-2.0 | Observation API |
| 日志 | `org.slf4j:slf4j-api` | 2.0.20 | MIT | MDC 委托后端，后端基于 ThreadLocal |
| 日志 | `ch.qos.logback:logback-classic` | 1.6.8 | EPL-2.0 / LGPL-2.1 | 无虚拟线程兼容声明 |
| 测试 | `org.junit.jupiter:junit-jupiter` | 5.14.5 / 6.1.3 | EPL-2.0 | 6.0.0 GA 于 2025-09-30，Java 17 基线，坐标未变 |
| 测试 | `org.testcontainers:testcontainers-postgresql` | 2.0.5 | MIT | 2.x 改了工件名；必须 Docker |
| 测试 | `net.jqwik:jqwik` | 1.10.2 | EPL-2.0 | 属性测试 |
| 测试 | JMH 1.37、jcstress 0.16、Awaitility 4.4.0 | — | GPLv2+CE、GPLv2+CE、Apache-2.0 | JMH 与 jcstress 都停在 2023 年 |
| CLI | `info.picocli:picocli` | 4.7.7 | Apache-2.0 | 单文件框架 |
| 构建 | `maven-compiler-plugin` | 3.16.0（另有 4.0.0-beta-5） | Apache-2.0 | `--release` 上限由运行编译的 JDK 决定 |

#### 3.5.2 SQLite JDBC

**绑定方式与内置版本。** sqlite-jdbc 是 JNI 绑定，没有 FFM（Panama）开关：`SQLiteConfig.Pragma` 枚举里没有任何与绑定方式相关的项，`NativeDB.java` 的原生方法绝大多数是 `synchronized native`。3.55.0.0 内置 SQLite 3.55.0，编译时 `-DSQLITE_THREADSAFE=1`（串行模式）。实测 `SELECT sqlite_version()`：3.49.1.0 返回 3.49.1，3.55.0.0 返回 3.55.0。

**`setAutoCommit(false)` 实际发出的 BEGIN 是 DEFERRED。** `SQLiteConnectionConfig.java` 第 20 行默认 `TransactionMode.DEFERRED`，第 146 到 148 行的映射是 DEFERRED 对应 `"begin;"`、IMMEDIATE 对应 `"begin immediate;"`。`SQLiteConnection.java` 第 357 到 371 行的 `setAutoCommit(false)` 执行的就是这个前缀。更要紧的是第 445 到 452 行：`commit()` 先执行 `commit;`，然后**立刻重新执行一次事务前缀**，`rollback()`（第 456 到 463 行）同理。也就是说关闭自动提交后，连接在两条语句之间始终处于一个已开启的事务内。`TransactionMode.IMMEDIATE` 存在，但 `SQLiteConnection.setTransactionMode` 是 `protected`（第 178 到 180 行），应用只能通过 `SQLiteConfig.setTransactionMode(...)` 或 URL 参数 `transaction_mode=IMMEDIATE` 设置。

**显式 `BEGIN IMMEDIATE` 与 JDBC 事务 API 不能混用（实测）。** 连接保持 `autoCommit = true`，用语句执行 `BEGIN IMMEDIATE`，再调用 `Connection.commit()`：

| 写法 | 结果 |
|---|---|
| `autoCommit = true`，语句 `BEGIN IMMEDIATE`，然后 `Connection.commit()` | 抛 `SQLException: database in auto-commit mode`；事务仍然打开 |
| 同上，然后 `Connection.rollback()` | 抛同样的异常；要用语句 `ROLLBACK` 才能结束事务 |
| `autoCommit = true`，语句 `BEGIN IMMEDIATE` 到语句 `COMMIT` / `ROLLBACK` | 正常 |
| `setAutoCommit(false)`，`commit()`，`setAutoCommit(true)` | 正常，事务模式是 DEFERRED，提交后多一次空事务 |
| URL 带 `transaction_mode=IMMEDIATE`，再 `setAutoCommit(false)` | 连接可用，按源码路径发出的是 `begin immediate;` |

本仓库现有的 `SqliteStore.claimNext` 与 `withRun` 用的正是第一行那种写法，而 `createRun` 用的是第四行的写法，两套事务边界没有统一。这是设计文档第 8 章要固定的第一条 JDBC 规则。

**锁与虚拟线程。** sources jar 里共 133 处 `synchronized`。关键路径全程持锁：`DB.exec` 是 `final synchronized`（`DB.java` 第 188 行），`step` 是 `synchronized native`（`NativeDB.java` 第 194 行），语句执行外层还有 `synchronized (conn)`。JEP 444 规定 JDK 21 上虚拟线程在 `synchronized` 块内阻塞或执行 native 方法时会固定住载体线程；JEP 491（JDK 24）只解除了 `synchronized` 的固定，native 调用仍然固定。现有的 `SqliteStore` 还在每个公开方法上再加了一层 Store 级的 `synchronized`，等于两把监控器嵌套。

这件事的实际后果是实测出来的（2026-12-10，JDK 21.0.13、sqlite-jdbc 3.55.0.0、Windows 11）。把载体线程数设为 1（`-Djdk.virtualThreadScheduler.parallelism=1`）放大效果：线程 A 执行一个约 1.5 秒的操作，400 毫秒后启动一个什么都不做的虚拟线程 B，量 B 从启动到结束的等待时间，并用 JFR 记录 `jdk.VirtualThreadPinned` 事件。

| 场景 | A 耗时 | B 等待 | `jdk.VirtualThreadPinned` 事件数 |
|---|---|---|---|
| A 是虚拟线程，调 sqlite-jdbc 做一次耗时的查询 | 约 0.9 到 1.6 秒 | 476、1004 毫秒 | 0 |
| A 是平台线程，做同一个查询 | 同上 | 0 | 0 |
| A 是虚拟线程，sqlite-jdbc 在等另一个连接持有的写锁（`busy_timeout = 2000`） | 2.27 秒，以 `SQLITE_BUSY` 失败 | 1863、1864 毫秒 | 0 |
| A 是平台线程，同上 | 2.27 秒 | 0 | 0 |
| 对照：A 是虚拟线程，在 `synchronized` 块内 `Thread.sleep(1500)` | 1.5 秒 | 约 1100 毫秒 | 1 |
| 对照：A 是虚拟线程，`Thread.sleep(1500)` | 1.5 秒 | 0 | 0 |

三点结论。第一，虚拟线程上的 sqlite-jdbc 调用确实占住载体线程，B 的等待时间恰好等于 A 的剩余时间；换成平台线程，或者 A 只是可卸载的 `sleep`，B 都不受影响。第二，写锁等待期间载体线程同样被占，本仓库设的 `busy_timeout = 5000` 意味着最长 5 秒。第三，也是最容易被忽略的一点：**这种占用不产生 `jdk.VirtualThreadPinned` 事件**。该事件只在虚拟线程被固定而又试图卸载时触发，JNI 调用期间线程一直在 native 代码里运行或等待，从不尝试卸载。所以靠这个事件做告警发现不了 JDBC 占用载体线程的问题。恢复默认载体线程数后，所有场景里 B 的等待都回到 0 到 4 毫秒，只有对照组仍然记录到事件；风险出现在同时等数据库的虚拟线程数达到载体线程数的时候。

**WAL-reset 损坏 bug。** [SQLite 官方 WAL 文档](https://www.sqlite.org/wal.html)第 11 节记录：2026-03-03 发现并修复了一个可能导致数据库损坏的竞态，"likely present in all version of SQLite from 3.7.0 (2010-07-21) through 3.51.2 (2026-01-09). It is fixed in version 3.51.3 (2026-03-13) and later."，并回移到 3.44.6 和 3.50.7。触发条件是 "two or more database connections open on the same file, in separate threads or processes, and when those two connections attempt to write or checkpoint at the same instant"。官方同时说明发生率极低，"this is not an emergency"，但建议升级。本仓库当前的 sqlite-jdbc 3.49.1.0 内置的正是 3.49.1（实测），落在受影响区间。

**其它事实。** `:memory:` 受支持。同一文件上写事务同时只有一个，`BEGIN IMMEDIATE` 在别的连接持写事务时可能直接返回 `SQLITE_BUSY`。进程内多开连接不会提高写吞吐，只会增加 busy 等待。

#### 3.5.3 其它嵌入式存储

| 候选 | 事务 | 条件更新 | 唯一索引 | 无冲突认领 | 备注 |
|---|---|---|---|---|---|
| SQLite | 有 | 有 | 有 | 无 `SKIP LOCKED`，等价做法是 `BEGIN IMMEDIATE` 加条件更新 | 单写者 |
| H2 2.5.252 | 有 | 有 | 有 | 有，`FOR UPDATE [NOWAIT / WAIT n / SKIP LOCKED]`，MVStore 表为行锁 | [官方文档](https://h2database.com/html/advanced.html)明言不保证掉电后已提交事务不丢，"a bit more than one second of committed transactions may be lost"；一个库文件同一时刻只能被一个进程读写 |
| HSQLDB 2.7.4 | 有 | 有 | 有 | 未见 | 三种事务模型 |
| Derby | — | — | — | — | 已退休 |
| DuckDB JDBC 2.0.1.0 | 有 | 有 | 有 | 无 | [乐观并发](https://duckdb.org/docs/2.0/connect/concurrency.html)，两线程同时改同一行时后者得到 "Transaction conflict" |
| LMDB（lmdbjava 0.9.3）、MapDB 3.1.0 | 键值库 | 需自己实现 | 主键唯一 | 需自己实现 | 表达不了认领查询 |

H2 的 `SKIP LOCKED` 是在源码里核实的：`Parser.java` 第 2632 到 2660 行解析，`Select.java` 第 412 到 435 行逐行 `table.lockRow(...)`，`MVTable.java` 第 557 到 656 行实现行锁。推断：H2 可以当 PostgreSQL 认领语义的本地测试替身，但耐久性弱于 SQLite，崩溃恢复类测试仍要跑真 SQLite。纯 Java 的 SQLite 替代品不成熟：`io.roastedroot:sqlite4j` 3.54.1.0 把 SQLite 编译成 WASM 再转字节码，`SQLITE_THREADSAFE=0` 且不支持 WAL（此条来自搜索摘要，未打开原页）。

#### 3.5.4 PostgreSQL JDBC 与连接池

- pgjdbc 42.6.0 的变更记录写明 "refactor:(loom) replace the usages of synchronized with ReentrantLock [PR #2635]"。42.7.15 里 `ResourceLock extends ReentrantLock`，`PgConnection`、`PgStatement`、`PgResultSet`、`QueryExecutorBase` 都持有它；残留的 24 处 `synchronized` 在 `TypeInfoCache`、`LruCache` 这类内存缓存里。
- [PostgreSQL 14 文档](https://www.postgresql.org/docs/14/sql-select.html)对 `SKIP LOCKED` 的说明是 "can be used to avoid lock contention with multiple consumers accessing a queue-like table"。[`clock_timestamp()`](https://www.postgresql.org/docs/14/functions-datetime.html)在语句执行期间变化，而 `now()`、`CURRENT_TIMESTAMP`、`transaction_timestamp()` 取事务开始时间。推断：租约过期判断必须用 `clock_timestamp()`，否则长事务里时间会冻结。PostgreSQL 14 已被列入不受支持版本，当前受支持的是 15 到 19。
- HikariCP 7.1.0 的 `ConcurrentBag.java` 第 79 到 102 行用 `MethodHandles` 判断当前线程是否虚拟线程，第 216 到 237 行的 `requite()` 对虚拟线程走 `parkNanos`。它的 [wiki](https://github.com/brettwooldridge/HikariCP/wiki/About-Pool-Sizing)建议 "You want a small pool… and have the rest of the application threads blocked on the pool awaiting connections"，对长事务为主的系统则建议任务队列大小与池匹配。推断：持有租约、正在执行且需要连接的运行数不应超过池大小，等待中的运行既不占线程也不得占连接。

#### 3.5.5 迁移

- Flyway 13.13.0 是 Apache-2.0，[支持列表](https://documentation.red-gate.com/fd/supported-databases-for-flyway-143754067.html)含 PostgreSQL 12 到 18 和 SQLite 3.7 以上；SQLite 支持就在 `flyway-core` 里，PostgreSQL 需要另加 `flyway-database-postgresql`。[SQLite 限制](https://documentation.red-gate.com/fd/sqlite-277579331.html)：无并发迁移，迁移脚本内不能写事务语句。
- Liquibase 自 5.0 起改用 FSL-1.1-ALv2，[官方博客](https://www.liquibase.com/blog/liquibase-community-for-the-future-fsl)承认 "FSL does not technically meet the definition of open source"，每个版本发布满两年后转为 Apache-2.0。
- 自写迁移只需三件事：前向 SQL、校验和、互斥（SQLite 上用 `BEGIN IMMEDIATE`）。本仓库已有 `001_init.sql` 和 `SqliteStore.migrate()`。

#### 3.5.6 JSON

**Jackson 3 与 2。** 3.3.0 的包名是 `tools.jackson.*`，入口是 `JsonMapper.builder()`；注解仍在 `com.fasterxml.jackson.annotation`。两处默认值变了：`FAIL_ON_UNKNOWN_PROPERTIES` 在 2.x 是 true、3.x 是 false；`FAIL_ON_NULL_FOR_PRIMITIVES` 在 2.x 是 false、3.x 是 true。原始 JSON 原样嵌入用 `RawValue` 或 `@JsonRawValue`，两者都不校验原文合法性。把 JSON 绑定到 record 之后，"字段缺省"与"显式 null"无法区分：`@JsonSetter.nulls` 的说明写明它只管显式 null。树模型可以区分：`path("k").isMissingNode()` 是键不存在，`get("k").isNull()` 是键存在且为 null。浮点默认按 double 解析，要求无损往返要显式打开 `USE_BIG_DECIMAL_FOR_FLOATS`。

**RFC 8785 的 Java 实现。** RFC 附录只列出 `io.github.erdtman:java-json-canonicalization`，停在 2018 年的 1.1。`com.apicatalog:titanium-jcs` 3.0.0 在 2026-11 仍在更新，零依赖。推断：JCS 按 ECMAScript 规则输出数字，超过 2 的 53 次方的整数无法精确表示，不能直接拿来给事件载荷算摘要。

**跨语言摘要实测。** 本仓库两个原型都自己对 JSON 求规范化摘要：Go 原型 `journal/codec.go` 第 65 到 73 行在归一化数字后调用 `json.Marshal`，Java 原型 `journal/codec/JsonValue.java` 自己输出。用同一组输入分别驱动两者，结果如下（2026-12-10 实测，Go 1.25.5、JDK 21.0.13）：

| 输入 | Go `json.Marshal` | Java `JsonValue.canonical()` | 一致 |
|---|---|---|---|
| `{"a":1}`、`[1,2]`、`"x"` | 相同字节 | 相同字节 | 是 |
| `{"a":9007199254740993}` | 大整数保留 | 大整数保留 | 是 |
| `{"k":"a\bb"}`、`{"k":"a\fb"}` | `\b`、`\f` | `\b`、`\f` | 是 |
| `{"k":"<>&"}` | `{"k":"\u003c\u003e\u0026"}` | `{"k":"<>&"}` | 否 |
| `{"k":"\u2028"}` | 转义为 `\u2028` | 原样输出 | 否 |
| 对象键同时含 U+E000 与 U+1F600 | U+E000 在前 | U+1F600 在前 | 否 |
| `{"a":-0}`、`{"a":1.0}` | 原型把 `-0` 归一为 `0`，拒绝 `1.0` | 同左 | 是 |

三处不一致的来源：`json.Marshal` 默认做 HTML 安全转义并转义 U+2028 与 U+2029；键排序上 Go 按 UTF-8 字节序（即码点序），Java 的 `TreeMap` 按 UTF-16 码元序。RFC 8785 规定字符串里除 `"`、`\` 和控制字符外一律原样输出，对象键按 UTF-16 码元排序，所以 Java 实现在这两点上符合 RFC 8785，Go 原型不符合。两边的数字规则都是"只允许整数"，这是 RFC 8785 数字规则的子集外加超出双精度范围的整数。只要载荷的字符串里出现 `<`、`>`、`&`（提示词和 HTML 片段里很常见），两个原型对同一份输入就会算出不同的摘要。

**JDK 内置 JSON。** [JEP 540](https://openjdk.org/jeps/540)（Simple JSON API，孵化模块）进入 JDK 28，JDK 27 没有。以 JDK 21 或 25 为基线的库不能依赖它。

#### 3.5.7 UUIDv7

JDK 从 26 起才有 `UUID.ofEpochMillis(long)`，返回 UUIDv7，说明里要求调用方保证时间戳单调。`java-uuid-generator` 5.2.0 的 `Generators.timeBasedEpochGenerator()` 和 `uuid-creator` 6.1.1 的 `getTimeOrderedEpoch()` 都可用，后者另有 `getTimeOrderedEpochPlus1()` 保证同一毫秒内递增。推断：`UUID.compareTo` 的顺序问题未核实，需要严格时间序时应另存时间戳列。

#### 3.5.8 可观测性

- OpenTelemetry Java 1.68.0 的 `Context` 存在 ThreadLocal 里（`ThreadLocalContextStorage.java` 第 17 行）。官方文档说存储机制 "defaulting to thread local"。`Context.wrap(Runnable)` 和 `Context.taskWrapping(executor)` 用来跨线程传播，`Scope.close()` 必须在创建它的线程调用。系统属性 `io.opentelemetry.context.enableStrictContext` 会把错误的用法报出来。
- Micrometer 1.18.0 的 Observation API 一处埋点、多处输出，只有低基数标签进指标。
- SLF4J 2.0.x 最新稳定版是 2.0.20。MDC 由后端实现，Logback 1.6.8 的 `LogbackMDCAdapter` 用 `ThreadLocal<Map<String, String>>`，官方手册写明子线程不自动继承。Logback 没有虚拟线程兼容声明，只在 JDK 21 上把虚拟线程命名为 `virtual-<id>`；2026-05 发布的 `logback-scoped-mdc` 1.0.0-rc0 是 "ScopedValue-based MDC… for virtual threads… on Java 25+"。
- 推断：JDK 21 上 `run_id`、`trace_id` 这类上下文不会自动跟着虚拟线程走。运行时内部需要一处统一的任务包装，同时完成 MDC 复制与 `Context.wrap`。

#### 3.5.9 测试

- JUnit 6.0.0 于 2025-09-30 GA，Java 17 基线，Platform、Jupiter、Vintage 共用一个版本号；`org.junit.jupiter:junit-jupiter` 坐标未变。5.x 最新是 5.14.5，6.x 最新稳定版是 6.1.3。
- Testcontainers 2.x 把工件统一加前缀，PostgreSQL 模块是 `org.testcontainers:testcontainers-postgresql`（旧名 `postgresql` 停在 1.21.4），必须装 Docker。
- jqwik 1.10.2 做属性测试。JMH 1.37 和 jcstress 0.16 是 GPLv2 加 Classpath 例外，都停在 2023 年，但仍然可用。Awaitility 4.4.0 是 Apache-2.0。
- 子进程故障注入没有现成库。可行做法（推断）：`ProcessBuilder` 起子 JVM，用环境变量约定注入点，子进程到达注入点后 `Runtime.halt()`，它不执行 shutdown hook，最接近进程崩溃。

#### 3.5.10 CLI 与打包

picocli 4.7.7 是单文件框架，可以按源码内嵌。jlink 生成裁剪过的运行时镜像，jpackage 在其上打包，两者都不支持跨平台构建。AOT 缓存（[JEP 483](https://openjdk.org/jeps/483)，JDK 24；[JEP 514](https://openjdk.org/jeps/514)，JDK 25）只省去类的加载和链接，缓存与 JDK 版本及 classpath 绑定，JDK 21 上用不了。推断：对一个库而言，打包方式只属于 CLI 和示例应用，库本身以普通 jar 发布。

#### 3.5.11 构建与发布

Maven 当前版本是 3.10.2，4.0.0 仍是候选版，官方注明不适合生产。maven-compiler-plugin 稳定版 3.16.0，它只是把 `--release` 透传给 javac，而 javac 只接受"当前版本及其有限的之前几个版本"：用 JDK 21 运行编译，`--release` 的上限就是 21。推断：编译基线若定在 21 以上，本机和 CI 都必须先有对应的 JDK。JPMS 上，logback、Jackson 3、HikariCP、Parsson 的 sources jar 带 `module-info.java`，sqlite-jdbc、pgjdbc、picocli、Flyway 不带；本库可以先只在 MANIFEST 里声明 `Automatic-Module-Name`。

#### 3.5.12 对当前依赖的结论

以下为推断，依据是上面各小节的事实。

1. sqlite-jdbc 应从 3.49.1.0 升到 3.55.0.0，理由是 WAL-reset bug。
2. SQLite 的事务边界必须统一成一种写法，并保证任何异常路径都以回滚收尾；第 8 章给出选定的写法。
3. 对 SQLite，数据库调用不应直接跑在虚拟线程上，与 JDK 版本无关：每次调用都是 JNI，native 调用期间载体线程始终被占，JDK 21 上还叠加 `synchronized` 的固定。对 PostgreSQL，pgjdbc 42.6 以后是纯 Java 的套接字读写，JDK 24 起不再固定载体线程。
4. 自写的 JSON 编解码暂时保留：它已经解决了 Jackson 绑定到 record 后分不清缺省与 null 的问题，而且在字符串转义与键排序上符合 RFC 8785。需要与 Go 原型互通时，两边要用同一组黄金样例锁定线格式。
5. 自写的迁移保留。Liquibase 因许可证排除，Flyway 的增益主要在 CLI 与团队协作。
6. UUIDv7 在 JDK 21 上用 `java-uuid-generator`，升到 JDK 26 以后再换成内置实现。
7. 日志与追踪的上下文传播要在运行时内部统一包装一次。

## 4. 官方对 Agent 的指引（Java 侧）

Go 调研 §4 已经确认的通用规则这里不再重复：Agent 循环放在持久化代码里，每次模型调用和每次工具调用各成一个可记忆化单元；模型输出被记录，所以重放不会再调模型；等待人工输入不占 Worker。本节只写这些规则在 Java 侧落地成了什么，以及各家文档明确留给应用的部分。

### 4.1 Temporal 的 Java 侧 Agent 指引

**文档与样例的覆盖面。** [AI Cookbook](https://docs.temporal.io/ai/cookbook) 共 17 个配方，16 个 Python、1 个 TypeScript，没有 Java 版。[Durable AI 总览](https://docs.temporal.io/ai)的 "Agent framework integrations" 一栏里，Java 只有 Spring AI 一项；[2026-10-30 的集成 GA 公告](https://temporal.io/blog/ai-framework-integrations)的 GA 表里没有 Java。[samples-java](https://github.com/temporalio/samples-java)（265★）的 `springai` 目录下有 basic、mcp、multimodel、rag 四个样例，没有 OpenAI Agents 目录；Agent 需要的机制分散在 HelloSignal、HelloUpdate、HelloAwait、HelloChild、HelloPeriodic 这些通用样例里。

**两个官方插件，都是 Public Preview。**

| 插件 | 坐标 | 机制 | 限制 |
|---|---|---|---|
| [Spring AI 集成](https://docs.temporal.io/develop/java/integrations/spring-ai) | `io.temporal:spring-ai`（旧坐标 `io.temporal:temporal-spring-ai`） | `ActivityChatModel` 让每次模型调用都是一个 Activity，默认 "a 2-minute start-to-close timeout, 3 attempts"；工具按类型路由，同时标了 `@ActivityInterface` 和 `@Tool` 的接口当 Activity，`@SideEffectTool` 包进 `Workflow.sideEffect()`，普通 `@Tool` 直接在 workflow 线程执行；`ActivityMcpClient` 让远程 MCP 调用成为 Activity | 流式不支持；对话记忆是内存实现，重放时重建；内联媒体默认 1 MiB；要关掉模型厂商 SDK 自带的重试 |
| [Google ADK 集成](https://github.com/temporalio/ai-integrations/blob/main/java/google-adk) | `io.temporal:google-adk` | `TemporalModel` 把每次 `generateContent` 变成 Activity；`TemporalAdk.runnerBuilder()` 给 ADK 的 `Runner` 装上 Workflow 时钟、用 `Workflow.newRandom()` 播种的 id 源和 workflow 线程调度器 | 没有 Java 文档页；Continue-As-New 后会话为空，要先导出再导入 |

几点值得记下的细节：

- 插件把框架原有的客户端（Spring AI 的 `ChatClient`、ADK 的 `Runner`）原样搬进 Workflow，由插件按类型路由工具。[Spring AI 插件的 README](https://github.com/temporalio/ai-integrations/blob/main/java/spring-ai/README.md)写明 "CI tests Java 17 and 25; published bytecode targets Java 17"，并提醒这次发布改了 chat Activity 的载荷格式，"Keep in-flight workflows on their original workers until they finish"。
- 非确定性操作要显式声明。ADK 集成给 Runner 装 Workflow 时钟和确定性 id 源的原因写在 README 里：这样 ADK 生成多少 id 都不影响 Temporal 分给 Activity 和计时器的 id。Spring AI 插件把时间戳、UUID 这类便宜的非确定操作放进 `@SideEffectTool`。
- 审批仍然用通用原语手写：`Workflow.await(timeout, () -> decision != null)` 加一个 Signal handler。没有 Agent 级的审批步骤类型，也没有内置的审批超时策略。
- 模型答案已在历史里时，Workflow 侧的结构化输出转换失败会让 Workflow Task 一直重试。README 的原话是 "the model's answer is already in the history, so every retry fails the same way and the workflow stays running"。
- [Plugin guide](https://docs.temporal.io/develop/plugins-guide)建议每次重要改动都做重放测试；验证副作用是否干净的办法是把 Worker 缓存设为 0（`setWorkflowCacheSize(0)`），强制每次都从头重放。
- Temporal Java 生态里没有 OpenAI Agents 集成库，也没有独立的 MCP 集成库；MCP 持久化只作为上述两个插件的可选模块存在。

两个插件都要求 Temporal Server，不是嵌入库。Temporal 自己的 [Agent Harness](https://temporal.io/blog/temporal-agent-harness-durable-agent-infrastructure)（2026-08）目前只有 Python。

### 4.2 Restate 的 Java 侧 Agent 指引

Java 不在 Restate 的 Agent 专用路径上。[AI agents with Restate](https://docs.restate.dev/ai)给出三条路：Restate Harness、Agent SDK 集成、自建 harness。[Harness](https://docs.restate.dev/harness)只有 TypeScript；Agent SDK 集成只有 Vercel AI SDK、OpenAI Agents SDK、Google ADK、Pydantic AI、LangChain、LiteLLM；[HITL 模式页](https://docs.restate.dev/ai/patterns/human-in-the-loop)和 [Durable Agents 页](https://docs.restate.dev/ai/patterns/durable-agents)的代码标签里没有 Java。[restatedev/ai-examples](https://github.com/restatedev/ai-examples)（103★）也没有 Java 或 Kotlin 目录。

Java 开发者实际能拿到的是[集成指南](https://docs.restate.dev/ai/sdk-integrations/integration-guide)里的一句话和一张清单。那句话把 "LangChain4j (Java), Spring AI (Java)" 归为最适合集成的 LLM SDK，做法是 "Wrap LLM calls in `ctx.run()` blocks to make them durable and fault-tolerant"。清单列了九条要自己满足的要求，其中三条与运行时的编程模型直接相关：

- 挂起错误要原样抛出，"do not get ingested by the LLM but get re-raised"。模型循环里的 `catch (Exception e)` 是最常见的吞掉方式。
- 关掉框架原生的并行工具调用，改用 Restate 的并发原语。
- id、时间戳等非确定值要落库。

[Java 的外部事件文档](https://docs.restate.dev/develop/java/external-events)给出三种等待原语：`Restate.signal("approval", Boolean.class).await()`、`Restate.awakeable(...)`、工作流 promise。原话是 "All three survive retries and process restarts. When an invocation has nothing else to do while waiting, Restate can suspend it and resume it when the next result arrives."。两个注意点：在独占 handler 里等 awakeable 会把该对象的其他调用全部排队；长等待要自己叠加 durable timer 做超时。

### 4.3 Java Agent 框架的官方指引

**Spring AI 2.1.0：暂停是无状态的。** [Tool Call Confirmation](https://docs.spring.io/spring-ai/reference/api/tools/tool-call-confirmation.html)的核心一句是 "The loop keeps nothing while it waits. The pause is an ordinary response, and the resumption is an ordinary request."。流程是 `ToolCallingManager` 抛 `ToolCallConfirmationRequiredException`，这一轮的调用一个都不执行；应用读出等待决定的调用，收集 allow 或 deny，再续跑。文档明说框架不做的事：不认证审批人；"Prevent replays. Running the same decisions twice runs the tools twice."。[Session](https://docs.spring.io/spring-ai/reference/api/session/concepts.html)在 2.1.0 起是只追加的事件日志，"An event is appended once and never changed."，JDBC 实现支持 PostgreSQL、MySQL、MariaDB、SQL Server、H2。

**Spring AI Agent（孵化中）。** [2026-12-03 的公告](https://spring.io/blog/2026/12/03/spring-ai-agent-announcement)说它计划并入 Spring AI 3.0，"to be released in May 2027"。它的 [DESIGN.md](https://github.com/spring-projects-experimental/spring-ai-agent/blob/main/DESIGN.md)写明 `CheckpointFeature` 在每个节点之后保存检查点，"An interrupted run resumes from its last checkpoint, executing again the step that interrupted it"，运行的检查点在完成后删除。约束是图重新走边，所以边条件必须是纯函数；并行节点内部不存检查点，恢复时整体重跑。

**LangChain4j 1.24.1：恢复不是重放。** `langchain4j-agentic` 模块标为 experimental。[Agents 教程](https://docs.langchain4j.dev/tutorials/agents)说配置了 `AgenticScopeStore` 之后可以 "resume execution from where they left off after a crash or process restart"，机制是每次 Agent 调用后把 `AgenticScope` 存盘，并记下 planner 走到了哪一步。人工介入的写法是 HITL 步骤返回 `SuspendedResponse`，框架 "checkpoints the scope, throws `AgenticSystemSuspendedException`, and releases the calling thread"。两条原话界定了它的保证："Resuming is at-least-once"；"a resumed run is not a replay"。它还提醒，1.25.0 改变了存盘内容，升级可能让中断的调用无法恢复。

**Embabel 1.5.4：快照库是真值。** [Persistence](https://hub.embabel.com/reference/persistence)把持久化定位为 "a checkpointing mechanism for recovering processes that are parked for external input"。HITL 进程 "are not held in memory between requests. The snapshot store is the source of truth"。自述的限制有两条与本项目相关："Snapshot and runtime-repository writes are not transactional."；Agent 类名被用作恢复时的判别符，改名或移动类需要迁移。

**LangGraph4j 1.9.13：节点级检查点。** [langgraph4j/langgraph4j](https://github.com/langgraph4j/langgraph4j)（2.1k★，MIT）自带十种 saver，含 [SQLite saver](https://github.com/langgraph4j/langgraph4j/blob/main/langgraph4j-sqlite-saver/README.md)。图被中断时不释放 checkpoint 线程，留给恢复用；声明为 transient 的状态属性是进程内的，不能用来恢复。

**Google ADK Java 1.16.0：三项持久化能力都不含 Java。** [Session](https://adk.dev/sessions/session/)页上 Java 可用的 `InMemorySessionService` 写明 "Persistence: None. All conversation data is lost if the application restarts."；能落 SQLite、PostgreSQL、MySQL 的 `DatabaseSessionService` 只支持 Python 和 Go。[Resume stopped agents](https://adk.dev/runtime/resume/)只支持 Python 和 Kotlin，语义是工具 "may run more than once when resuming a workflow"，并要求 "Do not modify a stopped agent workflow before resuming it."。

**OpenAI Agents SDK 没有官方 Java 版。** [官方 SDK 页](https://developers.openai.com/api/docs/guides/agents/sdk)只列 TypeScript 和 Python；[openai-agents-python 第 115 号 issue](https://github.com/openai/openai-agents-python/issues/115)里 OpenAI 协作者的回答是 "It's not currently planned"，该 issue 已以 not planned 关闭。

### 4.4 与 Go 侧的差异

1. Temporal 对 Java 比对 Go 更上心：Go 只有 googleadk 一个集成，Java 有 Spring AI 和 Google ADK 两个，有文档页和样例目录。但两个插件都是把框架的客户端搬进 Workflow，代价是流式不支持、载荷格式随版本变化、在途运行要钉在原 Worker。
2. Restate 对两种语言都没有 Agent 专用文档。Java 的 SDK 在 JDK 23 及以上通过 FFM API 调用原生的 shared-core 状态机（见 3.2 节）。
3. Java 框架自带的检查点比 Go 生态密集得多，而且集中在 2026 年下半年落地（见 5.2 节）。它们的官方指引一致承认三条边界：恢复是至少一次；暂停的运行恢复后可能重调模型；审批人的认证与防重放不在框架内。
4. Go 调研 §4.5 的结论在 Java 侧同样成立，并且有了更直接的证据：各框架都要求把非确定性来源（时钟、随机 id、模型调用）显式隔离，只是隔离的手工程度不同。

## 5. Java 生态现状与创新性核查

星标数是 2026-12-10 的快照：仓库网页显示取整值，标注"API"的是同日 GitHub REST API 返回的精确计数。除写明读了专门文档页的条目外，本节的项目只读了 README，没有读源码，也没有运行。

### 5.1 独立的运行时或引擎库

| 仓库 | 星标 | 定位 | 持久化机制（README 或文档层面） | 许可证 |
|---|---|---|---|---|
| [airbnb/skipper](https://github.com/airbnb/skipper) | 130 | "Durable workflow execution for the JVM — a library, not a cluster."，坐标 `com.airbnb.skipper:skipper-core` | 工作流是确定性的 Java 或 Kotlin 类，重跑并跳过已存盘的步骤；"State is a snapshot, not an event log"；按租约从共享库认领；`waitUntil` 休眠等待 signal 或计时器，不占线程；自带嵌入式 SQLite，生产用 MySQL；带 saga 补偿和管理界面 | Apache-2.0 |
| [agentscope-ai/agentscope-java](https://github.com/agentscope-ai/agentscope-java) 的 `agentscope-durable` | 6.6k（整个仓库） | "an embeddable framework for running Agent tasks across client disconnects, application restarts, and execution-host replacement"；2.1 在研 | `SessionBackend` 负责 "Durable facts, atomic commits, idempotent receipts, leases/fencing and event replay"；本地默认 SQLite，多主机用 PostgreSQL；`submit` 按 requestId 幂等；未确认的执行记为 `UNKNOWN` | Apache-2.0 |
| [gunnarmorling/persistasaurus](https://github.com/gunnarmorling/persistasaurus) | 87（API） | "A minimal durable execution library for Java, based on SQLite." | `@Flow` 加 `@Step` 标注，方法调用记进 `execution_log`；`await()` 加 `resume()` 等外部信号；`@Step(delay = ...)` 用虚拟线程等待；构建要求 Java 25 | Apache-2.0 |
| [qwzhang01/agent4j](https://github.com/qwzhang01/agent4j) | 2（API） | 图运行时加检查点、调度器和沙箱 | 核心只依赖 JDK 17 和 Jackson；0.1.5 在 Maven Central | Apache-2.0 |
| [Red-322/loomvault](https://github.com/Red-322/loomvault) | 1（API） | YAML 定义的 DAG，带审批节点和预算账本 | 节点输出记进只追加的 journal；JDBC（PostgreSQL、H2）或内存 | Apache-2.0 |

两个最接近本项目的项目值得展开。

**Airbnb Skipper**（2026-08 创建，主语言 Kotlin）。[Introduction](https://skipper.airbnb.tech/docs/)自述 "a lightweight, embeddable workflow engine that brings durable execution to any JVM service"，并点名与 Temporal 的关系：想过用 Temporal 但不想运维集群的话，它以嵌入库的形式覆盖许多相同场景。它的[版本页](https://skipper.airbnb.tech/docs/versioning/)写明了记忆化键的做法：默认匹配是位置性的，"each action call is identified by its class, method, and an iteration counter"；两个可选原语是命名检查点和 `version(changeId, minVersion, maxVersion)` 版本门；版本门的范围强制（`enforce_version_gate_range`）默认关闭，范围外的版本只记 WARN 和指标，实例继续用已存的版本。改名工作流类、包或方法是破坏性变更。Java 侧的写法是 `@WorkflowMethod` 方法返回 `CompletableFuture`，Kotlin 侧是 `suspend fun`，都不是普通同步函数。它没有模型或工具专用的步骤类型，生产后端是 MySQL。

**AgentScope Durable**（`io.agentscope`，2.1 在研，README 自述 "This is a development source API"）。它是 Java 生态里协议面与本项目重叠度最高的实现，README 里的这几句几乎逐条对应本项目的设计：

| AgentScope Durable 的 README 原话 | 对应本项目的设计 |
|---|---|
| `SessionBackend`: "Durable facts, atomic commits, idempotent receipts, leases/fencing and event replay" | 日志为真值、带栅栏的事务、幂等回执、重放 |
| "Fencing rejects writes from an expired owner even if that process later reconnects." | 规则 F1、F6：旧纪元的写入一律拒绝 |
| "Durable retains an unconfirmed execution as `UNKNOWN` for further verification rather than inventing success or assuming it is safe to repeat." | `OutcomeUnknown`，见 Go 设计 §5.8 |
| "arbitrary external operations are not promised exactly-once execution" | 原则 P1：不承诺外部副作用恰好一次 |
| 工具恢复策略默认 `NEVER`，`Replay.SAFE` 需逐工具声明 | `ToolOptions.Idempotent`，未声明幂等不自动重试 |
| "An interrupted model request whose result was never committed may need another model invocation." | `LLM` 步骤在途崩溃后重调 |

它与本项目有两处根本不同。其一，恢复点由适配器决定："The AgentScope adapter reports tool-boundary recovery; it does not restore an arbitrary Java stack."；Agent 必须用 AgentScope 的 `ReActAgent` 或 `HarnessAgent` 构建。其二，兼容性靠版本字符串："Each host needs matching definition/state versions"，没有契约指纹。

### 5.2 框架自带的持久化

下表的项目不是独立运行时，这里列的是它们各自保存了什么、怎样恢复。

| 框架 | 星标 | 持久化机制 | 审批与恢复 |
|---|---|---|---|
| [Spring AI Agent](https://github.com/spring-projects-experimental/spring-ai-agent) 0.8.0 | 71 | 每个节点、每一轮工具调用后存检查点；内存或文件存储 | `interrupt` 加 `resumeResult`；中断那一步会重跑 |
| [spring-ai-alibaba](https://github.com/alibaba/spring-ai-alibaba) Graph Core 2.1.0.1 | 11.2k | [检查点](https://java2ai.com/en/docs/frameworks/graph-core/core/persistence/)存运行状态和续跑位置，按 `threadId` 查找；大 key 可外置到 BlobStore | `interruptBefore` 加 `thread.withResume()`；可 fork 分支 |
| [langgraph4j](https://github.com/langgraph4j/langgraph4j) 1.9.13（最后一个正式版，另有 2.0.0-beta2） | 2.1k | 节点级检查点，十种 saver，含 SQLite | 中断时不释放 checkpoint 线程 |
| [langchain4j](https://github.com/langchain4j/langchain4j) 的 `langchain4j-agentic` | 13.5k | `AgenticScopeStore`，每次 Agent 调用后存盘 | 抛 `AgenticSystemSuspendedException` 释放线程；至少一次 |
| [embabel-agent](https://github.com/embabel/embabel-agent) 1.5.5 | 4.6k | `AgentProcessSnapshotStore`，JDBC 或缓存 starter | 进程进 `WAITING`，恢复时重建黑板；写入不是事务性的 |
| [JetBrains/koog](https://github.com/JetBrains/koog) 1.4.0 | 4692（API） | [每个节点后存检查点](https://docs.koog.ai/features/agent-persistence/)，内存或文件；不可序列化的值被静默跳过 | 回滚到检查点，可配补偿工具 |
| [Atmosphere/atmosphere](https://github.com/Atmosphere/atmosphere) | 3843（API） | [Durable HITL](https://atmosphere.github.io/docs/tutorial/24-durable-hitl/)把完成事件写成快照，自带 `SqliteCheckpointStore` | 批准端点由应用自己写 |
| [datallmhub/agentflow4j](https://github.com/datallmhub/agentflow4j) | 146（API） | 每个节点成功后把整个 `AgentContext` 存进 `CheckpointStore` | "checkpoints at node boundaries, not within a node" |
| [Agentican/agentican-framework](https://github.com/Agentican/agentican-framework) | 11（API） | `WorkflowRunStore`，JPA 加 Postgres | 按 turn 边界恢复 |

共同点是：持久化单元都是节点或轮次，恢复方式都是从最后一个检查点继续并重跑被打断的节点，没有一个按步骤序号重放整段函数，也没有一个在恢复时校验代码契约是否变化。

### 5.3 需要外部服务的方案

- [diagridio/java-ai](https://github.com/diagridio/java-ai)（1★，API）：`io.diagrid:diagrid-spring-ai-starter` 把 Spring AI 的 `ChatClient.call()` 变成 Dapr Workflows。默认不去重："there is no dedup, no content hashing, and no reattach-by-content"。许可证是修改版 BSL 1.1。
- [conductor-oss/java-sdk](https://github.com/conductor-oss/java-sdk)（15★，API，Apache-2.0）：要求 Java 21 以上和一个 Conductor server，有 Google ADK、LangChain4j、LangGraph4j 的桥接。
- Temporal 的两个 Java 插件和 Restate 的 [sdk-java](https://github.com/restatedev/sdk-java)（61★）属于同一类，见第 4 节和 3.2 节。

### 5.4 主流框架星标快照

| 仓库 | 星标 | 许可证与版本 |
|---|---|---|
| [langchain4j/langchain4j](https://github.com/langchain4j/langchain4j) | 13.5k | Apache-2.0；1.24.1；Java 17 以上 |
| [alibaba/spring-ai-alibaba](https://github.com/alibaba/spring-ai-alibaba) | 11.2k | Apache-2.0；2.1.0.1，基于 Spring AI 2.1.0、Spring Boot 4.2.0 |
| [spring-projects/spring-ai](https://github.com/spring-projects/spring-ai) | 9.7k | Apache-2.0；2.1.0 |
| [agentscope-ai/agentscope-java](https://github.com/agentscope-ai/agentscope-java) | 6.6k | Apache-2.0；v2.0.5 |
| [embabel/embabel-agent](https://github.com/embabel/embabel-agent) | 4.6k | Apache-2.0；Maven 最新 1.5.5，文档站标 1.5.4 |
| [JetBrains/koog](https://github.com/JetBrains/koog) | 4692（API） | Apache-2.0；Kotlin；1.4.0 |
| [Atmosphere/atmosphere](https://github.com/Atmosphere/atmosphere) | 3843（API） | Apache-2.0；仓库描述自称 "Portable AI agent runtime for the JVM" |
| [langgraph4j/langgraph4j](https://github.com/langgraph4j/langgraph4j) | 2.1k | MIT；1.9.13（2026-12-09），另有 2.0.0-beta2 |
| [google/adk-java](https://github.com/google/adk-java) | 1.8k | Apache-2.0；1.16.0 |
| [spring-projects-experimental/spring-ai-agent](https://github.com/spring-projects-experimental/spring-ai-agent) | 71 | Apache-2.0；0.8.0；孵化中 |

5.1 节两个最接近本项目的项目，坐标补在这里：Skipper 是 `com.airbnb.skipper:skipper-core`；AgentScope 的 Java groupId 是 `io.agentscope`，原生集成的工件是 `agentscope-durable-adapter-harness-agentscope`，SQLite 与 PostgreSQL 后端在 `agentscope-extensions-durable-jdbc`，2.1.0-beta2 在 Maven Central 上，稳定线是 2.0.5。

### 5.5 核查结论

把 Go 调研 §5.2 的那个组合拆成六个条件，逐项对照最接近的几个项目。表内判断是推断，依据是各项目的 README 和文档。

| 条件 | AgentScope Durable | Skipper | persistasaurus | Spring AI Agent | LangChain4j agentic |
|---|---|---|---|---|---|
| a. 面向 Agent 的原语：计时器、阻塞式审批、记忆化的模型与工具调用、子 Agent | 部分 | 部分 | 否 | 部分 | 部分 |
| b. 嵌入库，无独立服务端 | 是 | 是 | 是 | 是 | 是 |
| c. SQLite 起步 | 是 | 是 | 是 | 否 | 未核实 |
| d. 用普通同步函数编写 | 否 | 否 | 是 | 否 | 否 |
| e. 代码漂移检测 | 否 | 部分 | 未见 | 否 | 否 |
| f. 租约与栅栏 | 是 | 有租约认领，栅栏细节未读 | 未见 | 未见 | 未见 |

条件 a、e 两列的"部分"含义不同。AgentScope Durable 有审批交互、steer 和持久子 Agent，README 未提独立计时器；Skipper 的 AI Agent 示例是并行子工作流加人工介入，有休眠与计时器，没有模型或工具专用的步骤类型。漂移检测上，Skipper 是位置匹配加可选的手动版本门，AgentScope 是要求版本字符串一致，都不是按步骤契约自动比对。

1. **没有找到同时满足全部六个条件的项目。** 最接近的两个，AgentScope Durable 和 Skipper，都不满足 d 和 e。
2. **"嵌入库加 SQLite 起步"在 Java 里已经不是空白。** Skipper 是 2026-08 创建的 Airbnb 项目，persistasaurus 有 87★，还有一组同类的作业式仓库。这与 Go 生态"独立运行时最大只有 12 星"的长尾局面不同，Go 调研 §5.2 的那条空位在 Java 里不能照搬。
3. **"面向 Agent 的持久化"是 2026 年下半年 Java 各框架的共同方向。** Spring AI Agent（计划 2027 年 5 月随 3.0 转正）、AgentScope 的 2.1 Durable、spring-ai-alibaba 2.1 的托管检查点、LangChain4j 的 recoverability 都在最近几个月落地，5.2 节列了九家框架自带的检查点。
4. **代码漂移检测在所有读过的材料里都没有自动实现。** 现有做法分三档：位置匹配加可选版本门、要求版本字符串一致、不处理并在文档里告诫。这是本项目相对最干净的一个差异点。
5. **"普通同步函数加 Agent 级步骤类型"是第二个差异点。** 现有方案要么是工作流类，要么是图，要么挂在框架自己的 Agent 循环上。
6. **两个需要正视的竞争风险。** 其一，Spring AI 3.0 会把节点级 `CheckpointFeature` 带进正式版，Spring 开发者默认就有检查点。其二，AgentScope Durable 在协议层面与本项目重叠度最高，差别只在同步函数写法和漂移检测，应当把它当作并行的参照实现，而不是当作不存在。
7. **各家文档一致承认的边界，可以直接写进本项目的边界说明：** 恢复是至少一次；暂停的运行恢复后可能重调模型；工具自身的幂等留给应用；审批人的认证与防重放不在运行时内。

### 5.6 另一种 Agent Runtime：沙箱

Go 调研 §5.3 区分了"持久化执行"和"沙箱隔离"两种 Agent Runtime。Java 平台在后者上的现状是一条硬约束：

- [Oracle JDK 24 Security Developer's Guide](https://docs.oracle.com/en/java/javase/24/security/security-manager-is-permanently-disabled.html)："As of JDK 24, the Security Manager is permanently disabled."。启动时用 `-Djava.security.manager` 启用会让 JVM 报错退出，运行时调用 `System.setSecurityManager` 抛 `UnsupportedOperationException`。对应 JEP 486。
- Oracle 给出的替代方向是容器、hypervisor 和操作系统机制；只想拦截 API 调用的话，改用源码改写、静态分析或类加载时的字节码改写。
- Java 生态的现成做法：AgentScope Java 的沙箱支持 "local subprocess / Docker / Kubernetes / E2B cloud sandbox"；[dylibso/chicory](https://github.com/dylibso/chicory)（1.2k★，Apache-2.0）是纯 JVM 的 WebAssembly 运行时，"zero native dependencies or JNI"，目标第一条是 "Be as safe as possible"。ClassLoader 隔离不是安全边界。

对本项目的含义：进程内没有基于权限的代码沙箱可用，不可信的 Agent 生成代码必须放到进程或容器之外。运行时不做沙箱不是取舍，而是平台事实。

### 5.7 检索边界

- 星标都是 2026-12-10 的快照。API 返回精确计数，仓库网页显示取整值，两类来源不混用。
- 只读了 README 的项目：AgentScope Durable（另由主调研者核对了一遍 README 原文）、Skipper（另读了 Introduction 与 Versioning 两页，同样由主调研者核对）、persistasaurus、agent4j、LoomVault、Conductor java-sdk、diagrid java-ai、Agentican、spring-ai-alibaba、Koog。
- 关键词：durable agent、agent runtime、durable execution、embedded SQLite、agent checkpoint、Spring AI durable、human-in-the-loop suspend resume checkpoint。只用了网页搜索加 GitHub 网页和搜索接口，没有用 GitHub 主题页或趋势页做系统枚举，所以"没有找到"是检索范围内的结论，不是"不存在"的证明。
- 所有持久化机制的描述止于 README 与文档，没有读源码验证，也没有下载或运行任何项目。

## 6. 可借鉴的机制清单

| 机制 | 出处 | 要点 | 本设计的取舍（指向设计文档的章节） |
|---|---|---|---|
| 单例、空栈的异常展开调用栈 | Restate Java（3.2 节） | 挂起时抛出，只在一个地方识别并忽略 | 采用，设计文档 6.4 节 |
| 用 `Error` 躲开 `catch (Exception)` | Temporal Java（3.1 节） | `DestroyWorkflowThreadError`、`UnsupportedVersion` 都继承 `Error` | 采用，设计文档 6.4 节 |
| 用户代码跑在虚拟线程上 | Restate Java 2.6.0 起（3.2 节） | 等待时阻塞在 future 上 | 采用，设计文档 6.2 节 |
| 独立的心跳线程池 | AgentScope Durable（3.4 节） | 发现任务的延迟不能挤占续租预算 | 调度循环独立跑在平台线程上，设计文档 6.1 节 |
| 不取消用户线程，结果丢弃 | Temporal Java、Restate Java（3.1 节、3.2 节） | 正确性靠栅栏，代价是浪费的调用 | 中断片段线程并在步骤入口兜底，设计文档 6.5 节 |
| 上下文放线程本地 | Restate Java（3.2 节） | 用户自起的线程用不了 API，并行只能走 SDK 组合子 | 显式参数，加上授权线程集合，设计文档 6.6 节、设计文档 6.7 节 |
| 命令队列按序匹配、不清空 | Temporal Java（3.1 节） | 缓存命中的增量任务也做校验 | 思想相同：每次命中都校验描述符，设计文档 5.3 节 |
| `readOnly` 标志 | Temporal Java（3.1 节） | 求值条件或执行 SideEffect 期间禁止改变状态 | 控制信号抛出后上下文关闭，设计文档 6.4 节 |
| 版本标记预读 | Temporal Java（3.1 节） | 标记提前载入，函数不必等到任务结束 | `PATCH_MARKER` 折叠成投影行，重放只读投影，设计文档 5.11 节 |
| 死锁检测，默认 1 秒 | Temporal Java（3.1 节） | 防止一个 run 卡死整个线程池 | 不需要：没有线程调度器；重放耗时用指标观察，设计文档 12.2 节 |
| 字节码静态检查器 | Temporal `temporal-workflowcheck`（3.1 节） | ASM 扫描违规调用，只报告 | v1.1 的可选项，设计文档 7.8 节 |
| 离线重放走非缓存通道 | Temporal `WorkflowReplayer`（3.1 节） | 全量历史，新建执行器，匹配全程执行 | `arctl runs replay --dry-run`，设计文档 5.11 节 |
| 多版本 jar 加运行时探测 | Temporal Java（`versions/21`）、Restate（`versions/23`） | 低基线之上放高版本的实现 | 基线 21，增强放 `versions/25`，设计文档 3.5 节 |
| 写状态时同事务校验租约 | Spring AI Alibaba（3.4 节） | 写 checkpoint 的同一事务里 `FOR UPDATE` 校验 token | 规则 F1，设计文档 5.6 节 |
| 版本钉住并在恢复时校验 | AgentScope Durable（3.4 节） | harness、definition、state 三个版本 | `acceptsVersions` 加契约指纹，设计文档 5.5 节、设计文档 5.11 节 |
| 能力协商与 `UNKNOWN` 状态 | AgentScope Durable（3.4 节） | 执行方声明能否幂等启动、能否按 id 查询 | 用幂等声明加 `OutcomeUnknown`，不要求工具实现能力接口，设计文档 5.8 节 |
| 等待时释放调用线程 | 全部框架（3.4 节） | 结束本轮，把线程还回去 | 采用，设计文档 6.2 节 |
| 追加事件加乐观并发的会话存储 | Spring AI 2.1（3.4 节） | 事件追加一次后不变，按版本号 CAS | 形态相近，印证"事件日志加版本"是 Java 生态接受的存储形状 |
| 位置匹配加可选的命名检查点与版本门 | Skipper（5.1 节） | 演进原语是可选的 | 描述符与补丁标记自动处理，设计文档 5.5 节、设计文档 5.11 节 |
| 快照而不是事件日志 | Skipper（5.1 节） | 状态是快照 | 日志为真值，投影可重建，设计文档 5.2 节 |
| 行级 `FOR UPDATE SKIP LOCKED` | H2（3.5.3 节） | MVStore 表支持行锁 | 可选的本地测试替身，崩溃恢复类测试仍跑真 SQLite，设计文档 13.1 节 |

## 7. 差异化定位建议

以下是调研结论转化为项目的建议，属于推断，不是任何一家文档的原话。

1. **有四个词不要当卖点。** "租约栅栏"在 Java 侧已有 AgentScope Durable 与 Spring AI Alibaba 两家；"嵌入库""SQLite 起步"有 Skipper、persistasaurus、AgentScope Durable；"等待不占线程"是所有框架的标配。拿它们做宣传，读者一对照就会发现不成立。
2. **差异点收窄到三条，都经得起对照。** 其一，任意同步函数加显式步骤：没有注解、没有工作流类、不绑定任何 Agent 框架，一个 lambda 就是一个 Agent。其二，契约指纹的漂移检测加离线重放：把"同一条路但契约变了"与"走了另一条路"分开，前者可按策略放行，后者一律失败，部署前能逐个运行验证。其三，每个步骤一个稳定幂等键，结果未知显式交给用户代码。三条合起来对应的是"为 Agent 而不是为工作流设计的持久化原语集"，这正是 Go 调研 §7 给出的定位，只是 Java 侧要用更窄的措辞。
3. **把 AgentScope Durable 当作并行的参照实现。** 它有 36 个操作、十种控制命令、Brain 与 Hands 分离、能力协商，范围比本设计大；本设计在"确定性重放"这一条上比它深。写设计文档和验收时逐条对照它的保证，凡是没有把握比它更好的地方就不要声称更好。
4. **对 Spring AI 的关系是"之下的一层"。** Spring AI 3.0 的 `CheckpointFeature` 是节点级检查点，恢复时重跑被打断的节点；本设计在它之下提供按步骤的重放与漂移检测。v1.1 可以评估让 Spring AI 的 `ChatClient` 成为一个 `LLM` 步骤的 provider，这是 Temporal 的 Spring AI 插件已经走通的方向（4.1 节）。
5. **与 Go 版共享协议与黄金样例，是单个 Java 项目没有的资产。** 事件、表、栅栏规则、幂等键在两个语言里是同一套，用同一组 JSON 样例验证。前提是先修掉 3.5.6 节实测出的两处不一致。
6. **边界声明可以直接采用各家文档承认的那几条。** 恢复是至少一次；暂停的运行恢复后可能重调模型；工具自身的幂等留给应用；审批人的认证与防重放不在运行时内（5.5 节）。写清楚比回避更有说服力。

## 8. 未核实项

- **读源码的范围。** Temporal Java 没有读 `WorkflowQueueImpl`、`WorkflowLockImpl`、`WorkflowSemaphoreImpl`、子工作流状态机与 Nexus 相关类；Restate 没有读 Rust 的 `restate-sdk-shared-core`，重放比对、挂起时机、`run` 的惰性执行都是按纯 Java 旧状态机和 FFM 封装推断的；AgentScope Durable 的 `TransactionalSessionBackend` 约 5150 行只读了约 100 行，步骤按序号命中的规则没有核实；DBOS Java 1.4.0 只查了坐标、许可证和依赖，没有读源码，是否支持 SQLite 没有确认。
- **只有文档证据的结论。** JDK 24 起 `jdk.VirtualThreadPinned` 的触发条件取自 JEP 491 的文本，"纯 native 执行期间不触发"只在 JDK 21 上实测过；HikariCP 7.1.0 含让出自旋的修复是按日期推断的；Restate 在 Windows 上永远使用旧状态机是从 jar 内容推断的；`UUID.compareTo` 的排序问题没有实测。
- **没有打开的原页。** 多个 GitHub issue 只看到搜索接口返回的标题与状态，正文未读：sqlite-jdbc 的 1136 与 369 号、HikariCP 的 1463、2293、2398 号、OpenTelemetry Java 的 8282 号；OpenJDK 的缺陷追踪页对抓取返回 403；Loom wiki 未能打开，JDK 是否会公开 continuation API 没有官方表态可引。
- **只读了 README 的项目。** AgentScope Durable、Skipper、persistasaurus、agent4j、LoomVault、Conductor Java SDK、Diagrid Java、Agentican、Koog 的持久化描述止于 README 与文档，没有读源码验证，也没有运行。
- **时间点。** 所有版本号是 2026-12-10 的 Maven Central 快照；所有星标是同日的网页或接口快照；Restate 2.12.0 的发布说明在抓取时尚未公布。
- **检索边界。** 生态核查只用了网页搜索、GitHub 网页与搜索接口，没有用主题页或趋势页做系统枚举。"没有找到""未发现"都是检索范围内的结论，不是"不存在"的证明。
- **实测环境。** 主调研者的四组实测只在 Windows 11、JDK 21.0.13（Temurin）、Go 1.25.5 上做过，其它操作系统与 JDK 没有测。
- **没有任何性能实测。** 文中出现的耗时数字，要么是各项目官方的说法，要么是 3.5.2 节为说明载体线程占用而量到的等待时间；没有任何一项是本设计运行时的吞吐或延迟基准。
