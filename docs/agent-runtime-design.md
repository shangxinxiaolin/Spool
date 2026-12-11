# Java Agent Runtime：详细设计

> 面向 LLM Agent 的持久化执行运行时，Java 实现。本文描述一个尚未完整实现的系统：它是实现的依据，不是实现的说明。文中所有性能数字都是目标值，所有工期都是估算。当前代码与本文的差距集中列在 14.1 节。
>
> 架构速览与交付范围见 [总体规格](agent-runtime-spec.md)；设计依据见 [Java 生态调研](../research/agent-runtime-survey.md)，本文用「调研 §x.y」引用它的章节。

## 目录

- 0 文档信息：0.1 状态与读者 · 0.2 变更记录 · 0.3 与 Go 版的关系 · 0.4 如何阅读本文
- 1 概述：1.1 背景与动机 · 1.2 目标 · 1.3 非目标 · 1.4 术语 · 1.5 设计原则
- 2 需求与场景：2.1 使用场景 · 2.2 功能需求 · 2.3 非功能需求 · 2.4 需求追溯
- 3 总体架构：3.1 架构图 · 3.2 包与依赖 · 3.3 一次运行的生命周期 · 3.4 部署形态 · 3.5 技术选型与语言基线
- 4 概念与数据模型：4.1 核心概念 · 4.2 实体关系 · 4.3 运行状态机 · 4.4 步骤状态机 · 4.5 标识、时间与编码
- 5 持久化执行协议：5.1 执行模型 · 5.2 事件日志 · 5.3 重放与记忆化 · 5.4 确定性规则 · 5.5 描述符校验与漂移策略 · 5.6 所有权、租约与栅栏 · 5.7 恢复流程 · 5.8 副作用与幂等三步协议 · 5.9 并发步骤 · 5.10 取消与超时 · 5.11 代码演进
- 6 Java 执行模型：6.1 三类线程 · 6.2 运行片段与虚拟线程 · 6.3 存储执行器 · 6.4 控制信号 · 6.5 取消与中断 · 6.6 并发步骤 · 6.7 上下文传递 · 6.8 关闭与排空 · 6.9 诊断
- 7 Agent 层与编程接口：7.1 编程模型 · 7.2 步骤类型 · 7.3 API 参考 · 7.4 错误与重试 · 7.5 子 Agent · 7.6 长运行与续接 · 7.7 流式输出 · 7.8 编程约束检查清单
- 8 存储设计：8.1 存储抽象 · 8.2 表结构 · 8.3 SQLite 事务与 JDBC 边界 · 8.4 PostgreSQL 事务 · 8.5 载荷上限与大对象 · 8.6 迁移 · 8.7 保留与归档 · 8.8 备份与恢复
- 9 调度与并发：9.1 队列与认领 · 9.2 定时器与截止 · 9.3 重试退避 · 9.4 并发限制 · 9.5 优先级与公平性 · 9.6 关闭与排空
- 10 可靠性与运维：10.1 故障模式 · 10.2 SLO 与容量目标 · 10.3 升级与回滚 · 10.4 运行手册
- 11 安全：11.1 信任边界 · 11.2 数据保护 · 11.3 访问控制与审计 · 11.4 多租户 · 11.5 供应链
- 12 可观测性与调试：12.1 监听器接口 · 12.2 指标 · 12.3 日志与追踪 · 12.4 JFR · 12.5 告警 · 12.6 调试工具
- 13 测试与验收：13.1 测试策略 · 13.2 场景契约 · 13.3 故障注入矩阵 · 13.4 基准测试 · 13.5 验收清单 · 13.6 荆棘滚轮
- 14 实施计划与风险：14.1 实现状态 · 14.2 里程碑 · 14.3 风险登记册 · 14.4 开放问题
- 15 附录：15.1 设计取舍来源对照 · 15.2 与 Go 版的差异对照 · 15.3 参考资料

## 0. 文档信息

### 0.1 状态与读者

- 文档状态：v1.1（设计基线，未评审）。SQLite 单进程的核心运行时已按本文实现并有自动化测试，逐项状态与实现差异见 14.1 节；文中其余数字仍是目标值，不是测量结果。
- 描述对象：实现中的系统。本文是实现的依据；实现与文字不一致之处记录在 14.1 节，以那里为准。
- 适用范围：v1.0。标注"v1.1"的内容不在交付范围内。
- 读者：实现者；评审者（后端或 AI 应用方向的工程师）；想在十分钟内了解设计取舍的阅读者。
- 前置阅读：[Java 生态调研](../research/agent-runtime-survey.md)。本文用「调研 §x.y」引用它的章节，用"本设计新增"标记调研中没有先例的决策。

### 0.2 变更记录

| 版本 | 日期 | 变更内容 | 作者 |
|---|---|---|---|
| v1.0 | 2026-12-10 | 首版。依据 Java 生态调研重新设计：协议与 Go 版同源并在本文完整定义；新增第 6 章 Java 执行模型；编译基线定为 Java 21 | 项目作者 |
| v1.1 | 2026-12-10 | 实现核心运行时后同步文字：handler 在独立虚拟线程上运行；取消与放弃分开；并发块内的重试延后挂起；重放校验输入摘要；挂起运行的结束写入；API 命名以实现为准；迁移 002 与 003；规范化数字规则放宽到十进制小数；14.1 节改写为实现状态 | 项目作者 |

本文尚未经过独立评审。评审记录在评审后补入。

### 0.3 与 Go 版的关系

Go 版先于 Java 版完成了设计和两轮评审（Go 详细设计在 `go/docs/` 下，与本仓库并列，不在本仓库里）。Java 版与它的关系有三条。

1. **协议同源。** 事件类型、表结构、运行与步骤状态机、栅栏规则 F1 到 F6、幂等键格式、描述符结构，两个版本完全一致。两边各自实现，用同一组语言无关的 JSON 黄金样例验证（见 13.1 节）。
2. **本文自洽。** 协议在第 4、5 章完整定义，Java 的读者不需要去读 Go 文档。
3. **差异集中在执行模型和 API 形态。** 线程、取消、异常、JDBC 事务边界这些 Java 特有的内容在第 6 章，逐项差异列在附录 15.2。

两版不承诺共用同一个数据库文件。需要互操作时，以 13.1 节的黄金样例和存储一致性套件为准。

### 0.4 如何阅读本文

| 你是谁 | 建议读法 | 预计用时 |
|---|---|---|
| 想快速了解它是什么 | 第 1 章、第 3 章、15.2 节 | 15 分钟 |
| 实现者 | 第 4 到 9 章逐字读，第 13 章作为验收依据，14.1 节作为起点 | 2 小时 |
| 评审者 | 第 5、6 章优先，其次是第 8、9、13 章 | 1 小时 |
| 运维或安全评审 | 第 10、11、12 章 | 30 分钟 |

阅读约定：

- 「见 x.y 节」指向本文的章节号。「调研 §x.y」指向调研文档的章节。
- 标有"目标值"的数字是设计目标，需要基准测试验证（见 13.4 节）。标有"估算"的工期不是承诺。
- 代码块是示意，用来说明接口形状与协议步骤。标注"现有"的代码与仓库一致，其余不是可编译的最终代码。
- 表结构、事件名、列名在本文、Go 版和两个原型的代码中保持一致，不得改写。

## 1. 概述

### 1.1 背景与动机

LLM Agent 的典型形态是一个循环：调用模型，模型决定调用哪个工具，执行工具，把结果交回模型，直到任务完成。这个循环有三个特点，使它难以直接写在一个普通线程里：

1. 慢且长。一次模型调用需要数秒到数十秒，复杂任务要跑上百步。中间如果需要人工审批，等待可能是几小时到几天。
2. 有副作用。工具调用会改变外部世界，例如发邮件、下单、写数据库；模型调用本身要花钱。
3. 会被打断。进程崩溃、部署重启、机器宕机、网络断开，都会在任意两步之间发生。

没有持久化时，被打断的运行只有两种结局：从头再来，重复花钱并重复副作用；或者放弃，丢掉全部中间状态。

Java 生态在 2026 年下半年密集地补上了这一课，但补的方式有共同点（调研 §3.4、§5.5）。Spring AI Alibaba、LangGraph4j 保存的是图的节点状态；LangChain4j 的 Agentic 模块、Embabel 保存的是 Agent 进程或作用域的快照；Spring AI 2.1 的工具确认把暂停做成一次普通的响应返回；AgentScope 的 2.1 Durable 和 Airbnb 的 Skipper 是最接近持久化执行引擎的两个，前者必须挂在 AgentScope 自己的 Agent 循环上、恢复点由适配器声明，后者要求把工作流写成确定的类、存储是快照而不是事件日志。Temporal 与 Restate 的 Java SDK 机制最完整，但都需要独立的服务端。

这些方案没有一种允许开发者写这样一个函数：它是普通的同步 Java 代码，把模型调用、工具调用、子 Agent、人工审批写成显式的步骤，进程在任何两步之间死掉都能从断点继续，而且代码或提示词变了之后重放会显式报错而不是悄悄走偏。最后一个条件在调研读过的所有 Java 材料里都没有自动实现（调研 §5.5）。

所以需要一个嵌入 JVM 的持久化执行库：从一个 SQLite 文件起步，用虚拟线程承载执行，用事件日志记录每一步，在重放时检测代码漂移。

### 1.2 目标

| 编号 | 目标 | 达成标志 | 设计章节 |
|---|---|---|---|
| G1 | 崩溃后可恢复 | JVM 在任意步骤之间被杀，运行在租约过期后被接管，并从断点继续 | 5.7、9.1 |
| G2 | 副作用不静默重复 | 已有回执的步骤在重放时不再执行；没有回执的步骤按幂等策略重试或报告结果未知 | 5.3、5.8 |
| G3 | 等待不占线程 | 等待定时器、信号、审批的运行是 `SUSPENDED` 状态，进程里没有它的虚拟线程 | 5.1、6.2 |
| G4 | 人工审批是一等步骤 | 审批请求持久化，决定带审批人与理由，超时有过期结果，全程可审计 | 7.2、9.2 |
| G5 | 代码漂移可见 | 模型、提示词、工具定义变化后，旧运行在重放时报错或告警，而不是静默走偏 | 5.5、5.11 |
| G6 | 嵌入 JVM，可横向扩展 | 宿主 JVM 加本地 SQLite 即可运行；换成 PostgreSQL 后多个进程共享负载 | 3.4、第 8 章 |
| G7 | 可验证 | 能离线重放校验确定性，能在子 JVM 里注入崩溃，能用基准对照目标值 | 第 13 章 |
| G8 | 朴素的使用方式 | Agent 是普通同步函数，不需要注解、不需要工作流类、不绑定任何 Agent 框架或 Spring；编译基线 Java 21 | 7.1、3.5 |

### 1.3 非目标

明确不做的事，和不做的原因：

- 不做沙箱隔离。JDK 24 起 Security Manager 被永久禁用（JEP 486），进程内没有基于权限的代码沙箱可用，隔离只能靠进程、容器或操作系统（调研 §5.6）。
- 不做模型路由、评测、提示词管理。这些属于模型网关或评测平台。
- 不是通用的工作流编排引擎。没有可视化编排，不为任意 DAG 执行做优化。
- 不承诺外部副作用恰好一次。原因见 1.5 节的原则 P1。
- v1 不提供 HTTP 管理服务和 Web 控制台。控制面是进程内的 `Runtime.Client` 与命令行工具 `arctl`。
- 不允许在 Agent 函数里自起线程并发调用步骤。并发只能通过 `RunContext.parallel`，原因见 5.4 节规则 D5。
- v1 不实现多租户的强制隔离，只保留 `namespace` 列（见 11.4 节）。
- 不提供内置的确定性随机数。需要随机性时由工具步骤产生并记录。
- 不承诺 Java 版与 Go 版共用数据库文件（见 0.3 节）。

### 1.4 术语

下表只给一句话解释，规范定义在 4.1 节。

| 术语 | 一句话解释 |
|---|---|
| 运行（Run） | 一次 Agent 函数的完整持久化执行 |
| 步骤（Step） | Agent 函数对步骤 API 的一次调用，按调用顺序编号 |
| 事件日志（Journal） | 每个运行的只追加记录，是唯一真值 |
| 投影（Projection） | 由事件日志派生、可重建的步骤结果表 |
| 描述符与指纹 | 步骤的种类、名称和代码契约的哈希 |
| 漂移（Drift） | 重放时看到的描述符与记录不一致 |
| 纪元与租约 | 工作进程对运行的所有权凭证及其有效期 |
| 挂起（Suspend） | 等待时结束执行片段并释放虚拟线程 |
| 重放（Replay） | 重新执行 Agent 函数，已记录的步骤直接返回结果 |
| 幂等键 | 传给工具的稳定键值，格式为 `{run_id}/{step_seq}` |
| 续接（Continue-As-New） | 用新输入开启后继运行并结束当前运行 |
| 执行片段 | 从认领一个运行到它挂起或结束之间，在一个虚拟线程上的一次执行 |
| 控制信号 | 挂起、取消、续接三种不属于业务失败的控制流 |
| 载体线程 | 虚拟线程当时所运行的平台线程 |

### 1.5 设计原则

每条原则说明三件事：含义，带来的保证，付出的代价。

**P1 显式保证。** 普通恢复以已提交历史完整为前提。有回执的步骤不再执行；只有意图而无回执时，幂等工具以原键重试，非幂等工具不自动补发，向 Agent 函数报告 `OutcomeUnknown`。意图不证明请求已发出，外部生效次数可能为零；回执缺失也不证明请求未生效。只有与回执同事务的数据库写入能随回执原子提交。数据库回退到旧快照不属于普通恢复，见 8.8 节。

**P2 日志为真值。** 事件日志只追加、不修改；其他数据都是可重建的投影。保证：任何运行都可以从日志完整重建，可以离线重放校验，可以审计。代价：每个执行型步骤多写一次意图，存储占用随步数线性增长（见 8.7 节）。

**P3 等待不占线程。** 等待定时器、信号、审批时，执行片段结束，虚拟线程退出，不保留栈。保证：一个进程可以同时挂起任意多个运行，不受线程数限制。代价：Agent 函数必须能从头重跑，步骤之间的纯计算必须廉价（见 5.4 节规则 D4）。虚拟线程只让执行中的阻塞变便宜，不让等待变便宜：一个挂起的虚拟线程不占载体线程，但栈还在堆上（调研 §2.3.2）。

**P4 漂移必须可见。** 每个步骤记录描述符与指纹，重放时不一致就按策略报错或告警。保证：代码变更不会让进行中的运行悄悄走上一条不同的路径。代价：上线后修改模型、提示词或工具定义需要走版本流程（见 5.11 节）。

**P5 以数据库时钟为准。** 租约、定时器、截止时间全部用数据库时间比较。保证：多台机器时钟不一致时，租约不会误判过期，定时器不会重复触发。代价：每个事务多取一次数据库时间；定时器精度受扫描间隔限制。

**P6 嵌入宿主 JVM 起步。** 默认使用本地 SQLite 文件；PostgreSQL 用于多个进程横向扩展。保证：开发、测试和小规模部署不需要独立数据库服务。代价：SQLite 是单写者，多进程部署必须换 PostgreSQL（见 8.3 节）。

**P7 平台能力要配得上才用。** 只依赖编译基线上的 final 特性，预览特性不进发布物；JVM 管不了的边界（JNI、线程本地变量）由运行时的结构约束兜底，而不是指望它们表现良好。保证：换 JDK 版本不改变正确性。代价：并发步骤和上下文传播要自己写一小段代码，不能用 `StructuredTaskScope` 或 ScopedValue 的继承（调研 §2.3.3、§2.3.4）。

**本章要点**

- 要解决的问题：Agent 循环慢、有副作用、会被打断；Java 生态的现有方案要么绑定框架或工作流形态，要么需要服务端，而且都不检测代码漂移。
- 八个目标：崩溃可恢复、副作用不静默重复、等待不占线程、人工审批一等、代码漂移可见、嵌入 JVM 可扩展、可验证、使用方式朴素。
- 七条原则各自给出了保证与代价。P7 是 Java 版新增的：只用 final 特性，用结构约束补平台管不了的边界。

## 2. 需求与场景

本章给出运行时要支撑的使用场景、带编号的功能与非功能需求，以及需求到设计章节和验收场景的追溯关系。编号 `FR-n`、`NFR-n`、`S-nn` 只在本章和 13.2 节定义，其他章节引用它们；编号与含义与 Go 版一致，便于两个版本对照。所有性能数字都是目标值，目前没有任何一项被测量过。

### 2.1 使用场景

`U-n` 是场景编号，13.2 节的验证场景 `S-nn` 覆盖这些场景中的每一个中断点。

| 编号 | 场景 | 参与者 | 中断或等待 | 预期行为 |
|---|---|---|---|---|
| U-1 | 客服退款需人工审批 | 客服 Agent、退款工具、值班审批人 | 金额超过阈值，运行在审批步骤上等待数小时，期间进程重启 | 运行处于 `SUSPENDED` 且没有它的虚拟线程；决定到达后从审批步骤之后继续，此前的模型调用不重复 |
| U-2 | 研究 Agent 与子 Agent | 主 Agent、三个子 Agent、检索工具 | 子 Agent 运行期间父进程崩溃 | 父运行恢复后挂接到已记录的 `child_run_id`，不创建第二个子运行；子运行终态后父步骤继续 |
| U-3 | 定时回访跨越发布 | 回访 Agent、定时器扫描器、部署负责人 | `sleep` 8 小时，期间应用重新部署 | 运行保持 `SUSPENDED`；定时器到点后由新代码重放并续跑；代码已变时由 `DriftPolicy` 决定结果 |
| U-4 | 工具调用中崩溃 | Agent、非幂等的支付工具、业务数据库 | 支付请求已发出，回执提交前 JVM 被强制终止 | 重放时步骤处于 `scheduled`；非幂等工具报告 `OutcomeUnknown`，Agent 以只读查询对账后继续；幂等工具以同一幂等键重试 |
| U-5 | 升级后的漂移检测 | 开发者、新版本模型、等待中的运行 | 等待期间的部署更换了模型版本或工具版本 | 重放命中已记录步骤时指纹不一致；默认策略下运行以 `Drift` 结束，不会静默地用新代码继续旧运行 |
| U-6 | 并行步骤中取消 | Agent、三个并行工具分支、调用方 | 分支执行期间调用方调用 `Client.cancel` | 分支线程被中断，后续步骤调用抛出 `Cancelled`，运行终态为 `CANCELLED`，已完成分支的回执保留 |
| U-7 | 晚高峰的嵌入式部署 | 宿主服务、数百个运行、共享的 JDBC 驱动 | 大量运行同时等数据库 | 等数据库的不占载体线程，心跳和扫描不被 Agent 执行拖慢，没有运行因为调度饥饿而丢租约 |

### 2.2 功能需求

验收要点只写可观察的结果，具体判定条件见 13.2 节。

| 编号 | 需求 | 验收要点 |
|---|---|---|
| FR-1 | 持久化启动：`Runtime.start` 在一个事务内写入 `runs` 行与幂等键 | 相同 `(namespace, agent_type, idempotency_key)` 的重复启动返回同一个 `run_id` |
| FR-2 | 日志为真值：步骤意图与回执只以追加事件记录，`step_results` 是可重建的投影；载荷超过 `maxPayloadBytes` 以 `Validation` 失败 | 任意时刻 `fold(events) == projection`；超限载荷不被写入 |
| FR-3 | 重放不重执行：重放时 `succeeded` 步骤直接返回记录输出，`failed` 步骤抛出记录的错误 | 恢复后 handler 与模型调用计数不增加 |
| FR-4 | 执行型步骤先记意图，再以 `{run_id}/{step_seq}` 调用，最后写回执 | 允许的重试携带原键；一次成功尝试两个写事务（目标值） |
| FR-5 | 结果未知：非幂等 `TOOL` 或 `EFFECT` 在回执缺失时不自动重试 | Agent 函数收到 `OutcomeUnknown`，handler 不被调用第二次 |
| FR-6 | 描述符与漂移校验：每次命中记录时校验 kind、name 与指纹「本设计新增，缺口见调研 §5.5」 | kind 或 name 不一致性失败；指纹不一致按 `DriftPolicy` 处理 |
| FR-7 | 定时器：`sleep`、`sleepUntil` 写入 `timers`，等待期间运行 `SUSPENDED` | 等待期间没有该运行的虚拟线程，到点后自动恢复 |
| FR-8 | 信号：`Client.signal` 写入 `signals` 收件箱，`waitForSignal` 消费匹配的信号，可带超时 | 运行挂起时到达的信号不丢失；同一信号只被消费一次 |
| FR-9 | 审批：`approval` 步骤阻塞到 `Client.approve` 或 `reject`，决定含 actor 与 reason | 决定不可篡改；到期时结果为 `Expired` |
| FR-10 | 子 Agent：`subAgent` 创建子运行，子运行行与 `CHILD_STARTED` 同事务提交 | 崩溃后不产生第二个子运行；子运行终态唤醒父步骤 |
| FR-11 | 并发步骤：`parallel` 在规划期按声明顺序为分支步骤分配 `step_seq` | 分支内不允许等待步骤；`failFast` 下首个错误取消兄弟分支 |
| FR-12 | 取消：`Client.cancel` 追加 `RUN_CANCEL_REQUESTED`，执行器中断片段线程 | 后续步骤调用抛出 `Cancelled`；运行终态 `CANCELLED`；级联到子运行 |
| FR-13 | 超时：`RunOptions.timeout` 由扫描器以 `RUN_FAILED`（`Timeout`）结束；步骤级超时约束 handler | 超时运行不再被认领；步骤超时产生 `Timeout` 错误 |
| FR-14 | 续接：`continueAsNew` 以新输入开启后继运行 | 当前运行 `CONTINUED`，后继运行 `PENDING` 且 `continued_from_run_id` 指向当前运行 |
| FR-15 | 版本钉住与补丁标记：运行记录 `agent_version`，worker 只认领已注册版本；`ctx.patch` 记录一次性分支 | 未注册版本的运行保持 `PENDING`；`PATCH_MARKER` 只写一次 |
| FR-16 | 重试与持久退避：仅 `Transient` 与 `Timeout` 可重试，退避以 `timers` 行持久化 | 默认 3 次尝试、1 秒起、倍数 2.0、上限 30 秒、全抖动；重启不丢失重试计划 |
| FR-17 | 所有权、租约与栅栏：认领使 `owner_epoch` 加一，执行器写入经 `withRun` 校验 | 租约过期后旧进程的写入抛 `LeaseLostException`；接管时追加 `RUN_RECOVERED` |
| FR-18 | 双存储实现：`Store` 有 SQLite 与 PostgreSQL 两个实现 | 一致性套件在两种方言上全部通过 |
| FR-19 | 控制面客户端：`Client` 提供查询、等待、事件、发信号、审批、取消、列表 | 控制面写入不需要租约，且不改写已有回执与执行型步骤的结果 |
| FR-20 | CLI：`arctl` 提供 runs、timers、approvals 子命令以及 `replay --dry-run`、`migrate`、`bench` | 每条命令的退出码可判定，输出可被脚本解析 |
| FR-21 | 指标、日志与事件：`ar_` 前缀指标、结构化日志键值、进程内监听器接口 | 日志含 `run_id`、`step_seq`、`owner_epoch`；指标标签不含 `run_id` |

### 2.3 非功能需求

| 编号 | 类别 | 需求 | 度量方式 |
|---|---|---|---|
| NFR-1 | 可靠性 | 任何单点崩溃后运行都能到达终态，已记录的意图不丢失 | 13.3 节故障注入矩阵逐行通过 |
| NFR-2 | 可靠性 | 运行最终完成率不低于 99.9%（目标值，不含业务错误导致的 `FAILED`） | 随机终止子 JVM 下的运行终态统计 |
| NFR-3 | 可靠性 | 进程崩溃后运行在 45 秒内被接管（目标值，默认参数） | 崩溃到 `RUN_RECOVERED` 的时间差 |
| NFR-4 | 性能 | 步骤开销（不含 handler）p99 不高于 10 毫秒（SQLite 本地磁盘）、20 毫秒（PostgreSQL 同机房）（目标值） | 基准 B-1 |
| NFR-5 | 性能 | 写放大：每个执行型步骤恰好两个写事务（目标值） | 基准 B-1 的事务计数 |
| NFR-6 | 性能 | 唤醒延迟 p99 不高于 2 倍轮询间隔；定时器路径以扫描间隔加轮询间隔为界（目标值） | 基准 B-4 |
| NFR-7 | 性能 | 重放开销每个已记录步骤不高于 1 毫秒；10,000 步历史的恢复 p99 不高于 2 秒（目标值） | 基准 B-2 |
| NFR-8 | 性能 | 吞吐不低于 100 步每秒每进程（目标值，SQLite，不计 handler 耗时） | 基准 B-3 |
| NFR-9 | 资源 | 等待不占资源：挂起的运行没有虚拟线程，也不占数据库连接 | 10,000 个挂起运行下统计线程数与连接数 |
| NFR-10 | 可观测性 | 指标、日志、追踪覆盖运行与步骤两个层级，能定位到具体步骤 | 指标名清单核对，日志键值断言 |
| NFR-11 | 安全 | 信任边界：Agent 代码与 handler 是进程内可信代码，数据库是信任锚，密钥不进入载荷 | 代码审查与载荷、日志扫描 |
| NFR-12 | 安全 | 可选静态加密：`Cipher` 以 AES-256-GCM 加密载荷，标识类字段保持明文 | 开启后载荷列不可读，标识列仍可查询 |
| NFR-13 | 安全 | 审计：`events` 只追加；审批决定、`RUN_RECOVERED`、`RUN_CANCEL_REQUESTED` 可追溯 | 对 `events` 的 UPDATE 或 DELETE 被拒绝（PostgreSQL） |
| NFR-14 | 兼容性 | 编译基线 Java 21，在 JDK 21 到 27 上运行；不使用预览特性 | CI 的多 JDK 矩阵；字节码扫描无预览标记 |
| NFR-15 | 兼容性 | 迁移只前滚，旧数据可升级；`kind` 与 `name` 不可变 | 迁移测试与新旧版本重放测试 |
| NFR-16 | 可运维性 | 收到停止信号后停止认领并在 `drainTimeout`（默认 30 秒）内排空，其余运行在租约过期后恢复 | 关闭测试 |
| NFR-17 | 可运维性 | 保留与归档只处理终态运行，不破坏 `fold(events) == projection` | 归档后的重放校验 |
| NFR-18 | 资源 | 数据库调用不占载体线程：同时等数据库的虚拟线程数不影响其它虚拟线程的调度 | 载体线程数为 1 的放大测试，见 S-46 |

### 2.4 需求追溯

每条需求至少对应一个验收场景；场景编号定义在 13.2 节。

| 需求 | 设计章节 | 验收场景 |
|---|---|---|
| FR-1 | 8.1、9.1 | S-13 |
| FR-2 | 5.2、第 8 章 | S-14、S-28 |
| FR-3 | 5.3 | S-01 |
| FR-4 | 5.8 | S-02 |
| FR-5 | 5.8 | S-15、S-41、S-42 |
| FR-6 | 5.5 | S-01、S-25、S-26 |
| FR-7 | 5.1、9.2 | S-03 |
| FR-8 | 5.10、7.3 | S-04、S-17 |
| FR-9 | 5.10、7.3 | S-05、S-16 |
| FR-10 | 7.5 | S-06 |
| FR-11 | 5.9、6.6 | S-07、S-20 |
| FR-12 | 5.10、6.5 | S-18 |
| FR-13 | 5.10 | S-16、S-19 |
| FR-14 | 7.6 | S-09 |
| FR-15 | 5.11 | S-21、S-27 |
| FR-16 | 9.3 | S-08 |
| FR-17 | 5.6 | S-22、S-23、S-24、S-43、S-44 |
| FR-18 | 8.1 | S-31 |
| FR-19 | 7.3 | S-10 |
| FR-20 | 12.6 | S-11 |
| FR-21 | 第 12 章 | S-12 |
| NFR-1、NFR-2 | 5.7、10.1 | S-29、S-44、S-45 |
| NFR-3 | 5.6、9.1 | S-23 |
| NFR-4、NFR-5 | 8.3、10.2 | S-34 |
| NFR-6 | 9.2 | S-37 |
| NFR-7 | 5.3 | S-35 |
| NFR-8 | 10.2 | S-36 |
| NFR-9 | 5.1、6.2 | S-03、S-38 |
| NFR-10 | 第 12 章 | S-12 |
| NFR-11、NFR-13 | 11.1、11.3 | S-39 |
| NFR-12 | 11.2 | S-40 |
| NFR-14 | 3.5 | S-47 |
| NFR-15 | 5.11、8.6 | S-32、S-33 |
| NFR-16 | 6.8 | S-30 |
| NFR-17 | 8.7 | S-28、S-32 |
| NFR-18 | 6.3 | S-46 |

**本章要点**

- 七个使用场景，比 Go 版多了 U-7：晚高峰时大量运行同时等数据库。它来自 Java 平台的实测事实（调研 §3.5.2）。
- 21 条功能需求与 Go 版逐条对应；18 条非功能需求比 Go 版多了 NFR-18。
- S-46、S-47 是 Java 版新增的验收场景，其余场景编号沿用。

## 3. 总体架构

### 3.1 架构图

```mermaid
flowchart LR
    User[应用调用方或审批方]
    subgraph JVM[宿主 JVM]
        API[Runtime / Client / 注册表]
        Sched[调度循环：认领、心跳、扫描]
        Exec[执行器与重放]
        Agent[应用提供的同步 Agent 函数]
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
    API --> Store
    Sched -->|认领、续期、扫描| Store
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

图中箭头表示调用或数据访问。`Agent → RunContext → 执行器` 是一次函数执行中的回调。三条结构性的决定：

- **执行器与存储之间没有缓存层。** 每个步骤的意图与回执都直接写数据库（P2）。这让"已确认的回执"有明确的含义：它已经在数据库里提交。
- **Agent 函数只能通过 `RunContext` 与外界交互。** `RunContext` 背后是执行器，执行器负责记日志、校验描述符、决定是执行还是返回已记录的结果。Agent 函数自己没有任何持久化能力，这是确定性规则能够成立的根本原因（见 5.4 节）。
- **虚拟线程不直接执行 SQL。** 运行片段跑在虚拟线程上，SQL 投递给存储执行器上的平台线程。原因在 6.3 节：JDBC 驱动在调用期间会占住载体线程，JDK 版本再新也不会改变这一点。

### 3.2 包与依赖

公开包是 `api`、`journal`、`store` 与 `llm`，内部实现放在 `internal` 下，按职责再分子包。

| 包 | 职责 | 明确不做的事 | 现状 |
|---|---|---|---|
| `api`、`api.config`、`api.step`、`api.control`、`api.error` | `Runtime`、`RunContext`、选项记录、`Worker`、`Client`，以及错误与控制信号类型 | 不直接访问数据库 | 已实现 |
| `journal.event`、`journal.payload`、`journal.codec`、`journal.projection` | 事件信封、载荷、错误、摘要与 `Journal.fold` 及其行转移 | 不依赖 SQL、调度或模型适配器 | 已实现 |
| `store`、`store.model`、`store.wait`、`store.error` | `Store` 是数据库边界；`Tx` 仅在回调期间有效 | 不包含业务语义 | 已实现 |
| `store.jdbc` | 两种方言共用的存储内核：`JdbcStore` 把 `Store` 契约整个写一遍，`Session` 约定工作怎样跑在数据库上，`JdbcTx` 提供语句以及行锁、时钟、JSON 参数的钩子；`run`、`wait`、`journal` 子包是协议的全部语句 | 不包含方言特有的事务、加锁与迁移脚本 | 已实现 |
| `store.sqlite` | SQLite 方言：一条连接的 `SqliteSession`、用语句开合事务的 `SqliteTx`、迁移 001 到 003 | — | 已实现 |
| `store.postgres` | PostgreSQL 方言：HikariCP 连接池上的 `PostgresSession`、`FOR UPDATE` 与 `clock_timestamp()` 的 `PostgresTx`、迁移 001 到 003 | — | 已实现 |
| `store.conformance`（测试源码） | `Store` 契约套件，每种后端通过一个子类跑同一组用例 | 不进入发布 jar | 已实现 |
| `internal.executor` 及其 `step`、`handler`、`parallel`、`support` 子包 | 一个运行片段：步骤编号、重放、描述符校验、挂起与终结；各步骤种类、handler 线程、并发块 | 不做认领与定时，不直接执行 SQL | 已实现 |
| `internal.sched`、`internal.worker` | 认领循环、心跳、回收、定时器与截止扫描；`Worker` 接口的实现 | 不解释 Agent 代码 | 已实现 |
| `internal.client`、`internal.runtime`、`internal.registry` | 控制面、运行时装配、已注册代码的登记 | — | 已实现 |
| `internal.db`、`internal.id` | 存储执行器；UUIDv7 | — | 已实现 |
| `llm` | `Provider` 接口 | 不做路由、评测与提示词管理 | 接口已有，适配器未开始 |
| `testing` | 崩溃注入钩子、子 JVM 工具、副作用台账、假模型 | 不进入发布 jar | 未开始 |
| `arctl` | 运维命令行 | 不是常驻服务 | 未开始 |

依赖只能从边缘指向核心：

```text
arctl ──► api ──► store ──► journal          llm（不依赖项目内任何包）
          │        ▲
          ▼        │
   internal.executor ──► internal.sched ──► store
```

`journal` 不依赖项目内其它包；`store` 只依赖 `journal`；执行器依赖 `api` 与 `store`，调度器依赖 `store`。`testing` 只出现在测试的依赖里。与 Go 版相比少了一个独立的 `step` 包：Java 的步骤 API 就是 `RunContext` 接口上的方法，Agent 函数把它原样传给每个步骤调用，不需要包级函数加 context 参数的组合。

### 3.3 一次运行的生命周期

下图是一个包含"调用模型"和"等待人工审批"两种步骤的运行，从创建到完成的全过程。重点看第二次执行：步骤 1 直接返回了已记录的输出，没有再调用模型。

```mermaid
sequenceDiagram
    participant A as 应用
    participant W as 调度循环
    participant E as 执行器
    participant D as 存储执行器
    participant S as Store
    participant M as 模型服务
    participant H as 审批人
    A->>S: start，写入 runs，状态 PENDING
    W->>S: claimNext，状态 RUNNING，纪元加一
    W->>E: 提交运行片段（虚拟线程）
    E->>D: 读取同一快照的运行与步骤投影
    D->>S: loadJournal
    E->>E: 从头调用 Agent，按调用序号匹配步骤
    E->>S: 意图事务 追加 STEP_SCHEDULED 步骤 1
    E->>M: 事务外调用模型
    M-->>E: 模型输出
    E->>S: 回执事务 追加 STEP_COMPLETED 步骤 1
    E->>S: 挂起事务 追加 STEP_SCHEDULED 与 STEP_WAITING 步骤 2，运行置 SUSPENDED
    E-->>E: 控制信号展开栈，虚拟线程结束，归还名额
    H->>S: client.approve 记录决定
    S->>S: 解决事务 追加 APPROVAL_RESOLVED 与 STEP_RESUMED，运行置 PENDING
    W->>S: claimNext，再次认领
    W->>E: 提交新的运行片段
    E->>E: 重放，步骤 1 直接返回已记录输出
    E->>E: 步骤 2 返回审批决定，继续执行
    E->>S: 终态事务 追加 RUN_COMPLETED，状态 COMPLETED
```

逐步说明：

1. **创建。** 应用调用 `Runtime.start`，在一个事务里写入 `runs` 行，状态为 `PENDING`。传了幂等键时，唯一索引保证重复启动只返回已有的运行。
2. **认领。** 调度循环调用 `claimNext`，把运行从 `PENDING` 改为 `RUNNING`，`owner_epoch` 加一，写入租约。首次认领同时追加 `RUN_STARTED`。
3. **执行。** 执行器读一次投影，然后调用 Agent 函数。每个新步骤先写意图（`STEP_SCHEDULED`），执行 handler，再写回执（`STEP_COMPLETED` 或 `STEP_FAILED`）。handler 在虚拟线程上直接执行；SQL 都经存储执行器。
4. **挂起。** 遇到还没有结果的等待型步骤时，执行器在同一个事务里写 `STEP_WAITING` 并把运行置为 `SUSPENDED`，然后抛出控制信号 `Suspended`。信号展开 Agent 函数的调用栈，`finally` 块照常执行；执行器在片段边界接住它，结束虚拟线程、归还运行名额。
5. **唤醒。** 控制面写入解决记录。图里是 `approve`：一个事务内追加 `APPROVAL_RESOLVED` 与 `STEP_RESUMED`，把该步骤置为 `succeeded`，运行改回 `PENDING`。
6. **再认领。** 调度循环再次认领这个运行，纪元再加一，并追加 `RUN_RECOVERED`。只有首次认领写 `RUN_STARTED`；之后每次认领，无论是等待被唤醒还是租约过期后的接管，都写 `RUN_RECOVERED`。
7. **重放续跑。** 执行器又从头调用 Agent 函数。步骤 1 已有回执，直接返回已记录的输出，不调用模型；步骤 2 返回审批决定；函数继续执行后面的新步骤。
8. **终结。** 函数正常返回，执行器在一个事务内追加 `RUN_COMPLETED`，把运行置为 `COMPLETED`。

如果 JVM 在第 3 步中途崩溃，运行会停留在 `RUNNING`。租约到期后，回收器把它改回 `PENDING`；下一个认领它的进程追加 `RUN_RECOVERED` 并接管（见 5.7 节）。

### 3.4 部署形态

| 形态 | 组成 | 适用场景 | 限制 |
|---|---|---|---|
| 嵌入式单进程 | 应用、运行时、SQLite 在同一个 JVM 里 | 单机服务，开发环境，持续集成，边缘部署 | SQLite 是单写者，建议只运行一个 worker 进程（见 8.3 节） |
| Java 应用多副本 | 同一个应用运行在多个 JVM 里，共享一个 PostgreSQL | 生产环境，需要横向扩展与高可用 | 认领依赖 `FOR UPDATE SKIP LOCKED` |
| 控制面与 worker 分离 | API 服务只调用 `Client`，worker 只执行，二者共享数据库，`arctl` 直连数据库 | 控制面在 worker 之外的服务里，或由多人共用运维 | 控制面的认证授权由应用自己负责（见 11.3 节） |

三种形态用同一套代码和同一份日志格式，区别只在 `Options` 里选哪个 `Store`。运行时本身不启动 HTTP 服务，不监听端口。

### 3.5 技术选型与语言基线

| 领域 | 选择 | 状态与理由 |
|---|---|---|
| 语言与编译基线 | Java 21，`--release 21`，Maven | 调研结论（调研 §2.3.8）：库的基线决定用户能用的最低 JVM，21 是支持到 2031 年的 LTS；25 独有的能力对这个运行时大多用不上 |
| 运行时 JDK | 21 到 27 | 在 21 上编译，在全部受支持的 JDK 上运行（NFR-14） |
| 并发 | JDK 虚拟线程（JEP 444）、平台线程池、`java.util.concurrent` | 不用 `StructuredTaskScope` 与 ScopedValue 的继承，它们在 27 及之前是预览，或者只经预览 API 生效（调研 §2.3.3、§2.3.4） |
| 嵌入式存储 | SQLite，Xerial `sqlite-jdbc` | 当前依赖；升到 3.55.0.0（14.1 节） |
| 多 worker 存储 | PostgreSQL，pgJDBC 42.7.13 与 HikariCP 7.1.0 | 已实现；42.6 起已做虚拟线程适配（调研 §3.5.4） |
| JSON | 自写的 `journal.codec`，零依赖 | 它在字符串转义与键排序上符合 RFC 8785，并且区分缺字段与显式 null（调研 §3.5.6） |
| 载荷、摘要与时间 | `Instant`（毫秒精度）、规范化 JSON 的 SHA-256 | 跨语言只对齐线格式（4.5 节） |
| 日志 | SLF4J API | 核心唯一的运行时依赖；不绑定日志实现 |
| 指标与追踪 | 进程内监听器接口，可选的 Micrometer 与 OpenTelemetry 桥接 | 核心不绑定可观测性框架（第 12 章） |
| 模型接入 | `llm.Provider` 接口与一个 OpenAI 兼容适配器 | 不绑定模型厂商 SDK |
| 测试 | JUnit Jupiter、jqwik、JMH、jcstress、子 JVM | 见 13.1 节 |
| CLI | Picocli | 普通 jar 即可运行，jlink 可选 |

选 Java 21 而不是 25 的四条理由，逐条对应调研里的事实：

1. 本项目是嵌入宿主应用的库。Spring Boot 3 与 4 的大部分用户在 21 上，抬到 25 就放弃了 21 到 24 的用户。
2. 25 独有的能力在这里用不上。ScopedValue 的绑定只被子线程经 `StructuredTaskScope` 继承，而后者是预览；用 `Thread.ofVirtual().start()` 起的并发分支拿不到绑定，上下文仍然要显式传参。JEP 491 解除的是 `synchronized` 的固定，对全 JNI 的 sqlite-jdbc 无效。
3. 结构化并发在 27 及之前全是预览，28 才转正。无论基线选哪个都不能依赖。
4. AOT 缓存与 Compact Object Headers 是运行时选项，在 21 上编译的代码放到 24 以上的 JVM 里同样受益。

要给新 JDK 加增强时（例如用 `@Contextual` 标注 JFR 事件），用多版本 jar 或独立工件，不抬高整体基线。Temporal Java SDK 的主 jar 基线是 Java 8，把 JDK 21 的虚拟线程实现放在 `META-INF/versions/21/` 下，是同样的做法（调研 §3.1）。

**本章要点**

- 三层结构：宿主 JVM（库的形态，无独立服务端）、存储（唯一真值）、外部系统。
- 执行器与存储之间没有缓存层；Agent 函数只能通过 `RunContext` 与外界交互；虚拟线程不直接执行 SQL。
- 生命周期八步：创建、认领、执行、挂起、唤醒、再认领、重放续跑、终结。挂起靠控制信号展开栈。
- 编译基线 Java 21，运行时支持 21 到 27，预览特性不进发布物。

## 4. 概念与数据模型

本章定义全文使用的概念、它们之间的关系，以及运行与步骤两个状态机。事件类型的逐条定义见 5.2 节，执行协议见 5.1 节；本章只固定术语和不变量。

### 4.1 核心概念

下表是规范定义。标识符与列名在各章、各表、各接口中保持一致，不得改写。

| 概念 | 标识符 | 规范定义 |
|---|---|---|
| 运行 | `Run` / `run_id` | 一次 Agent 函数从首次执行到进入终态的完整持久化执行，是所有权、事件日志和状态机的单位 |
| 步骤 | `Step` / `step_seq` | Agent 函数对步骤 API 的一次调用；`step_seq` 是确定调用顺序中的序号，从 1 起，等待类步骤和时钟步骤也占用编号 |
| 事件 | `Event` / `(run_id, seq)` | 日志中的一条只追加记录，`seq` 从 1 起单调递增，提交后不可修改 |
| 事件日志 | `Journal` | 某个运行按 `seq` 排序的事件序列，是该运行的唯一真值（P2） |
| 投影 | `Projection` | 由日志折叠派生、可重建的数据，即 `step_results` 表；满足不变量 `fold(events) == projection` |
| 描述符 | `Descriptor` | 三元组 `{kind, name, fingerprint}`，随意图记录，重放命中记录时逐项比对 |
| 指纹 | `fingerprint` | 步骤代码契约字段规范化 JSON 的 SHA-256 十六进制串，构成见 5.5 节 |
| 漂移 | `Drift` | 重放命中记录时指纹与记录不一致；按 `DriftPolicy` 处理，默认报错而不是静默继续（P4） |
| 纪元 | `owner_epoch` | 运行行上的栅栏令牌，每次认领加一；执行器的每次写入都必须携带并匹配当前纪元 |
| 租约 | `lease_until` | worker 持有运行的时间窗，按数据库时钟计算，靠心跳续期；过期后运行可被再次认领（P5） |
| worker | `Worker` / `owner_id` | 执行运行的进程；一个运行在同一时刻至多被一个 worker 持有 |
| 执行片段 | — | 从认领一个运行到它挂起或结束之间，在一个虚拟线程上的一次执行；不跨挂起存活 |
| 控制信号 | `ControlSignal` | 挂起、取消、续接三种控制流，用 `Error` 的子类展开调用栈（6.4 节）；不是失败 |
| 信号 | `Signal` / `signals` | 外部发给某个运行、按名字匹配的命名消息，可缓冲；它是输入而不是命令，因此不破坏确定性 |
| 定时器 | `Timer` / `timers` | 到点唤醒运行的持久定时器；`kind` 取 `sleep`、`wait_timeout`、`approval_deadline`、`retry` 之一 |
| 审批 | `Approval` / `approvals` | 需要人工决定并阻塞到决定的步骤；决定连同 `actor` 与 `reason` 落盘，落盘后不可修改 |
| 子 Agent | `SUB_AGENT` | 以子运行形式执行的步骤；子运行用 `parent_run_id` 指向父运行，父步骤以 `wait_kind = child` 等待 |
| 挂起 | `SUSPENDED` | 等待类步骤没有可用解决时运行进入的状态；此时没有它的执行片段，也不持有租约（P3） |
| 重放 | `Replay` | 重新执行 Agent 函数；已有记录的步骤直接喂入记录结果，不执行 handler |
| 幂等键 | `idempotency_key` | 字符串 `{run_id}/{step_seq}`，随意图落盘，供 handler 与下游去重 |
| 结果未知 | `OutcomeUnknown` | 意图已记录、回执缺失且步骤不可安全重试时，抛给 Agent 函数的步骤错误 |
| 补丁标记 | `PATCH_MARKER` | 代码演进时的一次性分支标记；新代码首次求值时追加，此后重放读取记录值 |
| 续接 | `CONTINUED` | 以新输入开启后继运行并结束当前运行的操作，也是当前运行因此进入的终态 |
| 恢复 | `Recovery` | 崩溃或租约过期后，由另一个 worker 认领运行并从头重放 |
| 命名空间 | `namespace` | 多租户隔离键，参与启动去重；v1 只使用 `default` |

概念之间的关系可以归纳为四条：

- 运行是容器：一个运行拥有一条事件日志、一份投影，以及属于自己的信号、定时器和审批行。
- 日志是因，投影是果：每个步骤在投影中至多一行，主键 `(run_id, step_seq)`；执行路径只读投影，事件只在追加时写。
- 所有权是带期限的许可：worker 凭租约持有运行，凭纪元证明自己是当前所有者；两者都记录在运行行上，租约会过期，纪元只增不减。
- 等待是状态的替身：信号、定时器、审批和子运行都通过 `wait_kind` 与 `waiter_id` 挂在同一个等待步骤上，解决时走同一条解决事务，见 5.10 节。

设计理由：步骤主键只用调用顺序，不含行号或调用深度（Go 调研 §3.2 的 DBOS 做法）。它保证相同的调用顺序总能命中同一行，实现简单且可重放；代价是重排步骤会被判为漂移或不确定性，必须用补丁标记过渡，见 5.11 节。Java 里尤其不能用行号或源文件名做键：JIT、字节码增强工具和不同编译器都可能改变它们。

### 4.2 实体关系

七个表的存储契约见 8.2 节。下图只画主键、外键和基数。

```mermaid
erDiagram
    runs {
        text run_id PK
        text parent_run_id FK
        text continued_from_run_id FK
    }
    events {
        text run_id PK, FK
        bigint seq PK
    }
    step_results {
        text run_id PK, FK
        int step_seq PK
    }
    schema_migrations {
        int version PK
    }
    runs |o--o{ runs : parent_run_id
    runs |o--o| runs : continued_from_run_id
    runs ||--o{ events : run_id
    runs ||--o{ step_results : run_id
    runs ||--o{ signals : run_id
    runs ||--o{ timers : run_id
    runs ||--o{ approvals : run_id
```

- `events` 与 `step_results` 是运行的两种视角：前者是只追加的真值，后者是可重建的投影。`step_results.step_seq` 不设外键，投影行与事件行靠事务保证一致，由 `arctl runs verify` 核对。
- `signals`、`timers`、`approvals` 是收件箱与等待表。`timers.step_seq` 与 `approvals.step_seq` 指向发起等待的步骤；`signals.consumed_step_seq` 在被消费前为空。
- 自引用有三列：`parent_run_id` 指向父运行，`root_run_id` 指向链条的根，`continued_from_run_id` 指向前驱运行。后继运行的行由续接事务插入。
- `schema_migrations` 与业务表没有外键，只记录模式版本，见 8.6 节。

Java 侧的模型是 `store.model.Run`（`runs` 行）、`journal.projection.StepResult`（投影行）、`store.model.Projection`（运行加按 `step_seq` 索引的投影）以及 `store.wait` 下的 `Signal`、`Timer`、`Approval`。可空的列用 Java 的 `null` 表示，记录下来的 JSON `null` 是四个字符的文本 `"null"`，两者在 `StepResult` 的 Javadoc 里已经写明，是整个存储层的约定。

### 4.3 运行状态机

`runs.status` 有七个取值，其中 `COMPLETED`、`FAILED`、`CANCELLED`、`CONTINUED` 是终态，终态没有出边。状态只在事务内改变，并且总是伴随一个运行级事件；例外是创建运行和回收租约。

```mermaid
stateDiagram-v2
    [*] --> PENDING
    PENDING --> RUNNING : claimNext
    RUNNING --> SUSPENDED : 等待或重试退避
    RUNNING --> PENDING : 回收过期租约
    SUSPENDED --> PENDING : 等待解决或取消唤醒
    SUSPENDED --> FAILED : 截止扫描
    RUNNING --> COMPLETED : RUN_COMPLETED
    RUNNING --> FAILED : RUN_FAILED
    RUNNING --> CANCELLED : RUN_CANCELLED
    RUNNING --> CONTINUED : RUN_CONTINUED
    COMPLETED --> [*]
    FAILED --> [*]
    CANCELLED --> [*]
    CONTINUED --> [*]
```

| 当前状态 | 目标状态 | 触发者 | 触发条件 | 是否单独事务 |
|---|---|---|---|---|
| 无 | `PENDING` | 控制面 | `Runtime.start` 插入运行行，`owner_epoch` 与 `attempt` 为 0；幂等键命中唯一索引时返回已有运行 | 是 |
| `PENDING` | `RUNNING` | worker | `claimNext`：`wakeup_at <= db_now()` 且版本已注册；纪元加一，`attempt` 加一 | 是，F4 原子认领 |
| `RUNNING` | `SUSPENDED` | 执行器 | 等待类步骤没有可用解决；或重放时遇到尚未解决的等待步骤；或可重试的步骤失败，与 `STEP_FAILED` 及 `retry` 定时器同事务 | 否，并入对应的事务 |
| `RUNNING` | `PENDING` | 回收器 | `lease_until <= db_now()` | 是 |
| `SUSPENDED` | `PENDING` | 控制面或扫描器 | 等待被解决，与 `STEP_RESUMED` 同事务并置 `wakeup_at = db_now()`；或挂起期间被请求取消 | 否 |
| `SUSPENDED` | `FAILED` | 扫描器 | `deadline_at <= db_now()`，追加 `RUN_FAILED`，错误种类为 `Timeout` | 是 |
| `PENDING` | `FAILED` | 扫描器 | 从未被认领的运行 `deadline_at <= db_now()` | 是 |
| `PENDING` | `CANCELLED` | 控制面 | 从未被认领（`attempt = 0`）的运行被请求取消 | 是 |
| `RUNNING` | `COMPLETED` | 执行器 | 函数正常返回且调用数不小于已记录的最大 `step_seq` | 是，带栅栏 |
| `RUNNING` | `FAILED` | 执行器或扫描器 | 函数抛出其它异常，含 `Nondeterministic` 与 `Drift`；或运行截止 | 是，带栅栏 |
| `RUNNING` | `CANCELLED` | 执行器 | 控制信号 `Cancelled` 展开到执行器，或在取消请求后函数正常返回而输出被丢弃 | 是，带栅栏 |
| `RUNNING` | `CONTINUED` | 执行器 | 控制信号 `ContinueAsNew` 展开到执行器 | 是，带栅栏 |

三点说明：

- 认领事务追加的运行级事件由是否首次认领决定：首次追加 `RUN_STARTED`，此后每次追加 `RUN_RECOVERED`，载荷取自运行行的前任所有者与新旧纪元。回收器不追加事件，它只把行放回可认领状态。
- 终态写入都经过 F1 的栅栏校验，所以过期的所有者无法把运行写成终态。扫描器写 `RUN_FAILED` 时不持租约，依靠 `status` 的条件更新与执行器互斥。
- 子运行进入终态的事务同时解决父步骤，并在父运行处于 `SUSPENDED` 时将其置为 `PENDING`：两个动作同事务提交但条件不同。只要父运行处于非终态，就带 `WHERE state = 'waiting'` 条件把父步骤置为 `succeeded` 并追加 `STEP_RESUMED`；随后仅当父运行 `status = 'SUSPENDED'` 时才把父运行置为 `PENDING`。父运行已进入终态时两步都是空操作，子运行自己的终态写入不受影响（见 7.5 节）。这个事务会改动两个运行行，加锁顺序固定为先子后父。

设计理由：等待中的运行必须离开 `RUNNING`，否则回收器会把一个没有所有者的运行当成租约过期去接管。把 `SUSPENDED` 设为独立状态后，回收器的条件只是 `status = 'RUNNING'`，不需要区分"所有者已释放"和"所有者已死"；代价是每次等待多两次状态写入，这是 P3 换来的开销。

### 4.4 步骤状态机

`step_results.state` 有四个取值。`scheduled` 表示意图已记录而回执缺失，`waiting` 表示等待解决，`succeeded` 与 `failed` 是终态。它描述步骤在投影中的状态，与运行状态彼此独立：一个 `RUNNING` 的运行可以同时有多个 `scheduled` 的步骤，见 5.9 节。

```mermaid
stateDiagram-v2
    [*] --> scheduled : STEP_SCHEDULED
    scheduled --> succeeded : STEP_COMPLETED
    scheduled --> waiting : STEP_WAITING 或可重试的 STEP_FAILED
    scheduled --> failed : 终态 STEP_FAILED
    waiting --> scheduled : 重试的 STEP_SCHEDULED
    waiting --> succeeded : STEP_RESUMED
    succeeded --> [*]
    failed --> [*]
```

| 当前状态 | 目标状态 | 触发者 | 触发条件 | 是否单独事务 |
|---|---|---|---|---|
| 无 | `scheduled` | 执行器 | 意图事务：追加 `STEP_SCHEDULED`（`attempt = 1`），投影写入描述符、`attempt = 1` 与幂等键 | 是，执行型步骤；等待类步骤在同一事务内继续转移 |
| `scheduled` | `succeeded` | 执行器 | 回执事务：handler 成功，追加 `STEP_COMPLETED` 并写入输出 | 是，带栅栏 |
| `scheduled` | `waiting` | 执行器 | 等待类步骤没有可用解决：创建定时器或审批行，追加 `STEP_WAITING`；或可重试的执行型步骤失败：追加 `STEP_FAILED`（含 `next_attempt_at`），创建 `kind = retry` 的定时器，投影记 `wait_kind = 'retry'`，并把运行置为 `SUSPENDED` | 等待类与意图同事务；重试失败为单独带栅栏事务 |
| `scheduled` | `failed` | 执行器 | 追加 `STEP_FAILED`（`next_attempt_at` 为空），且错误不可重试或尝试已耗尽 | 是，带栅栏 |
| `waiting` | `scheduled` | 执行器 | `retry` 定时器到点后（投影 `wait_kind = 'retry_ready'`），重试意图事务追加新一轮 `STEP_SCHEDULED`（`attempt` 加一） | 是，带栅栏 |
| `waiting` | `succeeded` | 控制面、扫描器或子运行终态事务 | 解决事务：追加 `STEP_RESUMED`，输出为解决内容，先到者胜出 | 是 |
| `scheduled` | `succeeded` | 执行器 | 首次到达等待类步骤时已有匹配且未消费的信号，与 `STEP_SCHEDULED` 同事务消费并追加 `STEP_RESUMED` | 是，带栅栏 |

三点说明：

- 重放时投影的读法只有一条规则：`succeeded` 返回记录的输出，`failed` 抛出记录的错误，`waiting` 在 `wait_kind = 'retry_ready'` 时进入下一轮重试意图事务、其余情况挂起，`scheduled` 一律表示某次尝试已写意图而回执缺失、按 5.8 节的在途策略处理。
- `succeeded` 对等待类步骤的含义是"已有解决"。超时、拒绝、子运行失败同样是解决，载荷携带结果或错误信息，由步骤 API 解释成返回值或异常；因此状态机不需要为负向结果增加 `waiting -> failed` 边。
- 运行进入终态后投影冻结。被取消的运行可以带着 `scheduled` 或 `waiting` 的步骤进入 `CANCELLED`，这些行不再改变，也不会被再次执行。

设计理由：`scheduled` 与 `waiting` 必须分开，且重试退避归入 `waiting`。前者恒表示"本次尝试已经开始、handler 可能已执行过"，恢复时按 5.8 节决定重试还是报告结果未知；后者表示"尚未开始下一次执行"，既能防止退避未到点就被误执行，也能让非幂等工具在第二次尝试中途崩溃时同样准确地进入结果未知。

### 4.5 标识、时间与编码约定

**标识。** `run_id`、`signal_id`、`timer_id`、`approval_id` 都是 UUIDv7，由运行时在 Java 侧生成，数据库不生成。UUIDv7 的高位是毫秒时间，新行总是追加在索引右端，`(run_id, seq)` 这类主键不会产生随机位置的页分裂；代价是标识符可被读出创建时间，以及调用方重试时需要自行复用同一个 `signal_id`。JDK 26 才内置 `UUID.ofEpochMillis`（调研 §3.5.7），Java 21 上由运行时按 RFC 9562 自己生成：48 位毫秒时间戳加 74 位随机位，同一毫秒内用计数器保证单调。标识在两种数据库中都存为 `TEXT`：`Runtime.start` 允许调用方自己给 `id`，测试与外部系统会用不是 UUID 的名字，存成 `uuid` 等于收紧公共 API。文本键比 16 字节的 `uuid` 长，对一个按 `run_id` 逐行访问的负载可以接受。

**时间。** 一律使用 UTC，精度为毫秒，Java 模型里是截断到毫秒的 `Instant`。比较与到期判断全部取数据库时钟（F5），worker 的时钟只用于日志和指标。SQLite 的时间列是整数 epoch 毫秒，数据库时钟取 `CAST(unixepoch('subsec') * 1000 AS INTEGER)`（需要 SQLite 3.42 及以上）；PostgreSQL 取 `TRUNC(EXTRACT(EPOCH FROM clock_timestamp()) * 1000)::BIGINT`。事件载荷里的时间字段是 RFC 3339 文本。

**编码。** 载荷一律是 JSON，以 UTF-8 存放。摘要使用的规范化 JSON 有三条规则：

1. 对象键按 UTF-16 码元升序，没有无意义的空白。
2. 字符串里只转义 `"`、`\` 和 U+0000 到 U+001F 的控制字符，其中 `\b`、`\t`、`\n`、`\f`、`\r` 用短转义，其余用小写的 `\u00xx`；其它字符原样输出。`<`、`>`、`&`、U+2028 不做额外转义。
3. 整数原样保留，`-0` 归一化为 `0`，超出双精度精确范围的整数也不经浮点；其他数字写成不带指数、不带末尾零的十进制小数，`1.50`、`1.5e0` 与 `1.5` 都是 `1.5`。

前两条与 RFC 8785 一致；第三条不采用 RFC 8785 按 IEEE 754 重排数值的做法，因为业务载荷里本来就有 `12.5` 这样的十进制小数，而用十进制文本直接归一，Go 与 Java 不经浮点就得到同一结果。把规则写死是因为它必须跨语言：实测 Go 的 `encoding/json` 默认会把 `<>&` 转成 `\u003c` 这样的形式、转义 U+2028、并按码点而不是码元给键排序，同一个输入在两种语言里会算出不同的摘要（调研 §3.5.6）。提示词里出现 `<` 和 `>` 是常事，所以这不是边角情况。两个原型都要服从同一组黄金样例。

**摘要。** `input_digest`、指纹以及并行步骤的契约哈希都对规范化 JSON 求 SHA-256，以小写十六进制存储，长度固定为 64。

**缺字段与显式 null。** 步骤输入、输出、信号载荷和等待解决值是 JSON 值，不能二次编码为字符串。载荷对象里"字段缺省"与"字段显式为 JSON `null`"必须可区分：自写的 `journal.codec.JsonValue` 把两者分开建模，`Json.decode` 也只在键存在时才给 record 组件赋值。换成 Jackson 时要留意，JSON 绑定到 record 之后这两者就无法区分了（调研 §3.5.6）。

**大小。** 单个内联载荷上限为 `maxPayloadBytes`，默认 1 MiB，按 UTF-8 字节计。超限在提交前以 `Validation` 拒绝，不截断，见 8.5 节。

**本章要点**

- 日志是唯一真值，投影可以由 `fold(events)` 完整重建；执行路径只读投影。
- 步骤主键是调用顺序 `(run_id, step_seq)`；描述符 `{kind, name, fingerprint}` 让代码漂移在重放时可见。
- 运行有七个状态、四个终态；步骤有四个状态；`scheduled` 与 `waiting` 的区别决定了崩溃后是重试还是继续等待。
- 标识用 UUIDv7，时间用数据库时钟的整数毫秒，摘要用三条规定明确的规范化 JSON。规范化的字符串与排序规则取自 RFC 8785，因为 Go 原型默认的输出与它不一致。

## 5. 持久化执行协议

本章定义运行怎样执行、怎样记录、怎样重放，以及崩溃之后怎样恢复。协议的核心只有一句：Agent 函数每次执行都从头跑到尾，已有记录结果的步骤直接返回记录值，没有记录的步骤先写意图再执行。日志是唯一真值（P2），投影由日志派生，租约与纪元保证同一时刻只有一个 worker 能写。

本章讨论已提交历史完整的普通恢复。执行意图、外部生效、回执提交是三个不同的事实（P1）；文中性能数字都是目标值。

### 5.1 执行模型

**进程模型。** 一个正在执行的运行对应一个执行片段，片段跑在一个虚拟线程上，由持有租约的 worker 在认领之后提交。运行进入挂起或终态时片段结束，虚拟线程退出，不保留栈。等待可以持续数天，期间运行不占任何线程（P3），成本只是数据库里的一行。

**步骤计数器与重放喂入。** 每次执行从 `Store.loadJournal` 的一次读取开始，取得投影后调用 Agent 函数。函数每调用一次步骤 API，本次执行的计数器加一，计数值 `k` 就是这次调用的 `step_seq`；等待型步骤和隐式的时钟步骤同样占号。计数器只属于本次执行，不落盘，因为调用顺序由函数的代码决定。第 `k` 次调用先看投影里有没有 `step_seq = k` 的记录：有记录就按状态处理（见 5.3 节），没有记录就是新领地，先写意图再执行。热路径上只读投影，不解析事件。

下图是一次典型经历：首次执行完成一个 `LLM` 步骤，在审批步骤上挂起；审批人做出决定后，另一个 worker 接管，重放时第 1 步直接命中，不调用模型。

```mermaid
sequenceDiagram
    participant A as worker A
    participant DB as 日志与投影
    participant M as 模型服务
    participant U as 审批人
    participant B as worker B
    A->>DB: loadJournal 读取投影
    A->>DB: 意图事务 追加 STEP_SCHEDULED step 1
    A->>M: 调用模型
    M-->>A: 模型输出
    A->>DB: 回执事务 追加 STEP_COMPLETED step 1
    A->>DB: 意图事务 追加 STEP_SCHEDULED step 2
    A->>DB: 挂起事务 追加 STEP_WAITING 与审批行 运行置 SUSPENDED
    Note over A: 控制信号展开栈 虚拟线程结束
    U->>DB: client.approve 记录决定
    DB->>DB: 解决事务 追加 STEP_RESUMED 运行置 PENDING
    B->>DB: 认领 追加 RUN_RECOVERED 纪元加一
    Note over B: step 1 命中投影 直接返回记录的输出 不调用模型
    B->>DB: step 2 命中 返回审批决定 继续新的步骤
```

**与图式和超级步模型的对照。** 图式编排引擎先定义节点和边，通常按超级步执行：每一轮里符合条件的节点并行运行，各拿一份状态副本，轮次结束后按固定顺序合并写入，并在轮末保存快照作为恢复点。本设计走另一条路，原因有两条。其一，快照只能恢复状态，不能恢复副作用：一轮进行到一半时进程被杀，回到快照后这一轮的节点会重新调用模型和工具，所以以副作用为主的系统仍然要逐步记录结果，Temporal 和 Restate 都是这样做的；本设计从一开始就只记结果。其二，快照要求状态是显式的、可序列化的数据，Agent 就得写成状态对象加节点函数；写成普通方法，循环、分支和局部变量都是语言自带的，代价是恢复要重放。两者对并行的态度是一致的，都不让并行的步骤共享可变状态：图式靠副本加合并，本设计靠单一写入者，handler 之间没有共享状态，`parallel` 的结果按声明顺序回到片段线程（5.9 节）。所以一次执行的步骤及其依赖事后可以画成有向无环图，但运行时既不预先定义这张图，也不靠它调度。

**设计理由。** 选择"从头重放加记忆化"而不是"把函数的执行状态存下来"：JDK 没有公开的 continuation API，`jdk.internal.vm.Continuation` 只限定导出给 JDK 内部模块（调研 §2.3.4），所以 Java 无法序列化或捕获一个线程的栈；而重放让恢复只依赖日志，任何 worker 都能接管任何一个运行。代价是每次恢复都要重跑函数，所以步骤之间的代码必须廉价（D4），历史很长时用续接控制重放长度（见 7.6 节）。执行开始只读一次投影，让每个步骤的代价与历史长度无关：每个执行型步骤恰好两个写事务（目标值）；步骤开销 p99 不高于 10 毫秒（SQLite 本地磁盘）与 20 毫秒（PostgreSQL 同机房），均为目标值；重放时每个已记录步骤不高于 1 毫秒，10,000 步历史的恢复 p99 不高于 2 秒（目标值）。

### 5.2 事件日志

事件日志是某个运行的事件序列，是唯一真值。全部 17 种事件如下，名称固定。`writer_epoch` 一列写"纪元"表示执行器事件带认领时得到的 `owner_epoch`。

| type | step_seq | writer_epoch | payload | 写入时机 |
|---|---|---|---|---|
| `RUN_STARTED` | 无 | 纪元 | agent_type, agent_version | 运行首次被认领 |
| `RUN_RECOVERED` | 无 | 纪元 | from_epoch, to_epoch, previous_owner | 首次之后的每一次认领 |
| `STEP_SCHEDULED` | n | 纪元 | kind, name, fingerprint, input_digest, idempotency_key, attempt | handler 执行之前（含重试到点后的新一轮尝试），即意图 |
| `STEP_COMPLETED` | n | 纪元 | output | handler 成功之后，即回执 |
| `STEP_FAILED` | n | 纪元 | error{kind, code, message}, attempt, next_attempt_at | 每一次失败的尝试之后 |
| `STEP_WAITING` | n | 纪元 | wait_kind, waiter_id, deadline_at | 等待型步骤首次到达且没有可用的解决 |
| `STEP_RESUMED` | n | 0，或执行器的纪元 | resolution，即信号载荷、定时器、审批决定或子运行结果 | 等待被解决 |
| `SIGNAL_RECEIVED` | 无 | 0 | signal_id, name, payload | 信号被收件箱接受 |
| `TIMER_FIRED` | n | 0 | timer_id, kind, fire_at | 到点的定时器被处理 |
| `APPROVAL_RESOLVED` | 无 | 0 | approval_id, outcome, actor, reason | 审批决定被接受 |
| `CHILD_STARTED` | n | 纪元 | child_run_id | 与插入子运行行同一事务 |
| `PATCH_MARKER` | n | 纪元 | patch_id, value | 新代码首次求值 `ctx.patch` |
| `RUN_COMPLETED` | 无 | 纪元 | output | 终态成功 |
| `RUN_FAILED` | 无 | 纪元或 0 | error{kind, code, message} | 终态失败，运行截止时 kind 为 `Timeout` |
| `RUN_CANCEL_REQUESTED` | 无 | 0 | actor, reason | `Client.cancel` |
| `RUN_CANCELLED` | 无 | 纪元 | reason | 终态取消 |
| `RUN_CONTINUED` | 无 | 纪元 | successor_run_id | 终态续接 |

**顺序与纪元。** `seq` 在每个运行内从 1 起单调递增，由追加事务在锁住运行行之后分配，取该运行当前最大 `seq` 加一。追加事务都先锁运行行，所以 `seq` 的顺序就是提交顺序，同一运行的日志是全序的。控制面与扫描器写入的事件 `writer_epoch = 0`，执行器写入的事件带认领时得到的 `owner_epoch`，同一运行里执行器事件的纪元只增不减。读日志时据此就能分清谁写的、在谁的任期内写的。

**不可变，且与投影恒等。** 事件提交后不允许 UPDATE 或 DELETE，纠正错误靠追加新事件，不靠改写旧事件。`Journal.fold` 是纯函数，输入一个运行按提交顺序排好的事件序列，输出投影；`step_results` 只是它的缓存。更新投影与追加事件总在同一事务里提交，所以 `fold(events) == projection` 恒等，`arctl runs verify` 核对这一不变量，投影损坏时清空后重新折叠即可重建。`Journal.fold` 对任何违反都让整次折叠失败，包括混入别的运行的事件、序号不连续、纪元倒退、运行终态之后还有事件；用损坏日志的前缀折叠出一个投影会把损坏藏起来。

**从不写入日志的内容。** 心跳与租约续期、回收器释放过期租约（接管由认领事务里的 `RUN_RECOVERED` 体现）、重放时的记忆化命中、步骤之间的纯计算、没有发现任何到期项的轮询与扫描。这些都不改变步骤结果，不写日志既缩小了体积，也让"每个执行型步骤恰好两个写事务"成立（目标值）。

**线格式。** 协议字段用 `snake_case`。`STEP_SCHEDULED` 的 `kind`、`name`、`fingerprint` 是载荷顶层的三个键，不嵌套在 `descriptor` 对象里。可选字段缺省时省略键，例如终态失败的 `STEP_FAILED` 没有 `next_attempt_at` 和 `timer_id`。这两条要与 Go 原型互相读取时就显得要紧：Go 的 `encoding/json` 对嵌入的结构体输出扁平键，而且会静默丢弃嵌套的 `descriptor`（调研时实测）；Java 版按扁平形状实现。步骤输入与输出、信号载荷和等待的解决值都是原样嵌入的 JSON 值，不编码成字符串；信号结束等待时 `STEP_RESUMED.resolution` 是信封 `{signal_id, payload}`，步骤 API 据此区分"收到了一个载荷"与"超时"。事件载荷里的时间字段是 RFC 3339 文本，两个原型的解码器都要接受带小数秒和不带小数秒两种形式。

### 5.3 重放与记忆化

记忆化规则只取决于投影里该步骤的状态。`failed` 是步骤的终态，只在重试耗尽或错误不可重试时写入；可重试的失败在等待下一次尝试期间步骤处于 `waiting`（`wait_kind = 'retry'`），定时器到点后变为 `wait_kind = 'retry_ready'`，进入新一轮意图事务后才回到 `scheduled`（见 4.4 节、9.3 节）。

| 投影状态 | 含义 | 重放时的动作 | handler 是否执行 |
|---|---|---|---|
| `succeeded` | 已有成功回执或已有等待解决 | 校验描述符，返回 `output`（等待类步骤由步骤 API 解释为返回值或异常） | 否 |
| `failed` | 终态失败，不再重试 | 校验描述符，抛出记录的错误 | 否 |
| `waiting`（`wait_kind != 'retry_ready'`） | 等待尚未解决（含重试退避未到期） | 挂起 | 否 |
| `waiting`（`wait_kind == 'retry_ready'`） | 重试定时器已到期，新一轮尝试尚未开始 | 校验描述符，写新一轮意图事务（`attempt + 1`，`state = scheduled`）并执行 handler | 是 |
| `scheduled` | 某次尝试的意图已记录，没有回执 | 按在途策略处理，见 5.8 节 | 取决于种类 |
| 无记录 | 新领地 | 写意图（`attempt = 1`），然后执行 | 是 |

```text
execute(run):                                   // claimNext 之后由持有租约的 worker 在一个虚拟线程上调用
  proj  = store.loadJournal(run.id)             // 投影，只读一次
  calls = 0                                     // 本次执行的步骤计数器，不落盘
  try:
    for each step API call made by the agent function:
      calls++; k = calls                        // 第 k 次调用的 step_seq 就是 k
      rec = proj[k]
      if rec exists:                            // 已有记录：重放
        verify descriptor                       // kind、name、指纹策略，见 5.5 节
        if rec.state == succeeded: return rec.output
        if rec.state == failed:    throw rec.error
        if rec.state == waiting:
          if rec.wait_kind == "retry_ready":    // 重试退避已到期，开启新一轮尝试
            tx1 (fenced): append STEP_SCHEDULED(attempt = rec.attempt + 1);
                   upsert projection[k] = scheduled(attempt = rec.attempt + 1, wait_kind = NULL)
            run handler(ctx with key, attempt = rec.attempt + 1)
                  -> tx2 (fenced): STEP_COMPLETED or STEP_FAILED; update projection
          else:
            throw Suspended                     // 等待尚未解决（含 retry 退避未到期）
        if rec.state == scheduled: in-flight intent   // 在途意图，见 5.8 节
      else:                                     // 新领地
        tx1 (fenced): append STEP_SCHEDULED(attempt = 1); upsert projection[k] = scheduled
        switch kind:
          LLM / TOOL / EFFECT: run handler(ctx with key, attempt = 1)
                                  -> tx2 (fenced): STEP_COMPLETED or STEP_FAILED; update projection
          SUB_AGENT:            tx1 also inserts the child run row and appends CHILD_STARTED;
                                  tx1 appends STEP_WAITING, sets run SUSPENDED; then throw Suspended
          TIMER / SIGNAL_WAIT / APPROVAL:
                                  inside tx1 under the run row lock, if a resolution is already
                                  available (an unconsumed matching signal):
                                    consume it -> STEP_RESUMED, succeeded -> return it
                                  else tx1: create the timer/approval row, append STEP_WAITING,
                                    set run SUSPENDED -> throw Suspended
    agent function returned normally:
      if cancel_requested:  tx (fenced): RUN_CANCELLED, status CANCELLED   // 输出被丢弃
      elif waits_created:   tx (fenced): RUN_FAILED(Nondeterministic, suspend_swallowed)
      elif calls < max recorded step_seq: tx (fenced): RUN_FAILED(Nondeterministic)
      else:                 tx (fenced): RUN_COMPLETED, status COMPLETED
  catch ControlSignal signal:                   // 6.4 节：控制信号在片段边界被接住
    Suspended:      // 本次执行已经把运行置为 SUSPENDED；什么也不用写
      return
    Cancelled:      tx (fenced): append RUN_CANCELLED, status CANCELLED; return
    ContinueAsNew:  tx: check parent_run_id IS NULL (else Validation error);
                         read cancel_requested first; if set, RUN_CANCELLED and no successor;
                         else insert successor run, append RUN_CONTINUED, status CONTINUED
  catch StepException | RuntimeException e:    // 业务失败：不是控制信号
    tx (fenced): append RUN_FAILED(Permanent 或 e.kind, code), status FAILED
```

**吞掉挂起的判定。** 如果函数正常返回，而本次执行创建过 `waiting` 步骤，运行以错误种类 `Nondeterministic`、代码 `suspend_swallowed` 失败，这是编程错误（D6）。这时运行已经是 `SUSPENDED`，普通的栅栏只放行 `RUNNING`，所以这次结束写入走 `Store.withSuspendedRun`：它要求运行仍是本片段纪元下的 `SUSPENDED`，也就是被挂起之后没有人碰过它；如果等待在此期间已被解决、运行已被重新认领，条件不成立，这次写入放弃，运行按正常路径继续。如果函数在取消请求之后正常返回，输出被丢弃，运行以 `CANCELLED` 结束。函数正常返回而调用的步骤数少于已记录的最大 `step_seq`，同样按 `Nondeterministic` 失败。

**重放遇到尚未解决的等待。** 首次执行在创建等待的同一事务里就把运行置为 `SUSPENDED`，所以"挂起"总是已经落库。重放时遇到仍在等待的步骤则不同：运行此刻是 `RUNNING`，执行器先在一个锁住运行行的事务里复查目标步骤是否仍在等待，是就把自己置为 `SUSPENDED` 再抛出控制信号；如果等待在它重放的途中已经被解决，就重新读取投影再重放一次。这消除了"决定已到、运行却又挂起、无人再唤醒"的空隙。

**设计理由。** 选择"投影状态驱动"而不是"回放事件流"：投影是按 `step_seq` 取值的表，一次读取就能喂完整个重放，代价是必须维护投影与日志恒等。把 `failed` 留给终态，是为了让重放的分支只有四个，重试逻辑不出现在重放路径上。

### 5.4 确定性规则

运行时不在进程内隔离 Agent 代码，工具 handler 与 Agent 函数都是可信的进程内代码，运行时不做沙箱。因此确定性不靠拦截，靠"写明规则，能检测的在重放时检测，不能检测的交给评审"：能检测的是 D2、D6 和间接的 D7；D1、D3、D4、D5 发生时不检测，它们若改变了步骤调用序列，会在之后某次重放表现为 `Nondeterministic`，否则永远沉默，所以 7.8 节的编程约束检查清单是这些规则唯一的执行手段。Temporal Java SDK 的处境相同：它的运行时同样不拦截 `Thread.sleep` 或 `System.currentTimeMillis`，而是提供一个独立的字节码静态检查器（调研 §3.1）；本设计把同样的工具列为 v1.1 的可选项。

| 规则 | 要求 | 违反示例 | 运行时如何处理 |
|---|---|---|---|
| D1 | Agent 函数只通过步骤 API 产生副作用 | 函数里直接用 HTTP 客户端发请求，或写静态字段 | 不检测。重放会再发一次，日志里没有任何痕迹 |
| D2 | 相同输入与相同已记录结果下，步骤的种类、名称与顺序一致 | 在两个步骤之间插入一次新的 `ctx.tool` 调用 | 重放时第 k 个记录与新调用对不上，按 `Nondeterministic` 失败 |
| D3 | 不直接读取时间、随机数、环境变量、文件、网络或全局可变状态 | 用 `Instant.now()` 或 `System.nanoTime()` 决定走哪个分支 | 不检测。两次执行走了不同分支时表现为 D2，走了相同分支则无法发现 |
| D4 | 步骤之间的纯计算廉价且无副作用 | 在步骤之间跑一个本地的重量级推理库 | 不检测。代价是每次重放重新付出这段时间 |
| D5 | 不自起线程，不用 `CompletableFuture`、执行器、锁；并发只用 `ctx.parallel` | 在 `CompletableFuture.supplyAsync` 里调用 `ctx.tool` | 不检测。步骤 API 会拒绝非片段线程上的调用（6.6 节），争用还可能让 `step_seq` 与调用顺序错位 |
| D6 | 不吞掉控制信号 | `catch (Throwable t)` 之后照常返回一个结果 | 检测。吞掉挂起使运行以 `suspend_swallowed` 失败；吞掉取消则输出被丢弃，运行仍以 `CANCELLED` 结束 |
| D7 | 步骤的 `kind` 与 `name` 上线后不得修改，契约变化必须换 `name` 或提升版本 | 给工具改名 | 间接检测。旧运行重放时 kind 或 name 对不上，按 `Nondeterministic` 失败；换 `name` 须与 5.11 节的版本钉住一起做 |

Java 版比 Go 版多一条容易被忽视的来源：集合的迭代顺序。用 `HashMap` 或 `HashSet` 的迭代结果决定步骤调用顺序，在两次执行之间通常是稳定的，但一旦 key 的哈希分布随实现细节变化，步骤顺序就会错位。需要按集合元素发起步骤时，先排序成一个 `List`，或者改用 `TreeMap`、`LinkedHashMap`。这归在 D3 的"全局可变状态"之外，属于代码评审要盯的地方。

### 5.5 描述符校验与漂移策略

每个步骤在记录意图时写下描述符 `{kind, name, fingerprint}`，指纹是步骤代码契约的 SHA-256 十六进制串，对下表字段的规范化 JSON 计算（规则见 4.5 节），同样的契约在任何机器、任何语言上得到同一个哈希。

| 步骤种类 | 参与指纹的字段 |
|---|---|
| `LLM` | provider、model、钉住的 model_version、system 与 prompt 模板哈希、工具 schema 哈希、生成参数 |
| `TOOL` | 工具 name、tool version（来自 `ToolOptions.version`，必填）、输入 schema 哈希 |
| `SUB_AGENT` | 子 agent_type、子 agent 版本、输入 schema 哈希 |
| `EFFECT` | name、声明的版本串、输出 schema 哈希（有的话） |
| 等待型步骤与时钟步骤 | 常量串 |

**校验顺序。** 每次记忆化命中都按固定顺序校验：(1) kind 不一致，按 `Nondeterministic` 失败；(2) name 不一致，按 `Nondeterministic` 失败；(3) 输入摘要与意图记录的 `input_digest` 不一致，按 `Nondeterministic` 失败，代码 `input_mismatch`；(4) 指纹不一致，按 `DriftPolicy` 处理；(5) 函数正常返回时调用的步骤数少于已记录的最大 `step_seq`，按 `Nondeterministic` 失败。第 (3) 条的理由是：记录的结果属于另一个输入，重放它等于回答另一个问题；而且折叠对重试意图本来就要求摘要一致，执行器不校验就会写出让折叠失败的意图。前两种意味着代码走的已经不是同一条路，重放记录的结果没有意义，所以不归策略管；只有指纹不一致才是"同一条路、契约变了"。漂移只在记忆化命中时才有意义：步骤第一次执行时只是记下当前描述符。`DriftPolicy` 按 agent 类型配置，可按运行覆盖。

| 策略 | 行为 | 适用 |
|---|---|---|
| `FAIL` | 默认。运行以 `FAILED` 结束，错误种类 `Drift` | 契约变化会改变结果含义的步骤 |
| `WARN` | 记指标 `ar_drift_detected_total{policy}` 与日志，重放记录的输出 | 可接受旧结果的变化 |
| `ALLOW` | 对 `name` 或模型的 glob 列表，匹配到的漂移重放记录的输出 | 已知无害的一批变化 |

| 例子 | 变化 | 旧运行被新代码重放时的结果 |
|---|---|---|
| 模型补丁升级 | `model_version` 换成新的补丁版本，指纹变化 | `FAIL` 下运行以 `Drift` 失败；对 `LLM` 配 `WARN` 则返回已记录的模型输出，不调用新模型；尚未记录的后续 `LLM` 调用直接用新模型并记下新描述符 |
| 工具 schema 变化 | 输入 schema 哈希变化 | 默认 `FAIL`：旧输出按旧 schema 产生，重放它可能让后续步骤读到不存在的字段 |
| prompt 文本修改 | 模板哈希变化 | 旧输出仍是对旧 prompt 的合法回答，通常配 `WARN` |

**`Drift` 失败之后。** `FAILED` 是终态，运行不会被自动重跑。先用 `arctl runs get` 与 `arctl runs events` 找到报漂移的步骤和前后两份描述符，判断变化是否无害：无害则把策略改成 `WARN` 或 `ALLOW`，有害则部署兼容的代码。两种情况都先在离线用 `arctl runs replay --dry-run` 重放这份日志，确认不再报错，再以相同的输入发起新的运行。以相同输入重启会得到新的 `run_id`，幂等键随之改变：旧运行里已经执行过的非幂等步骤会被再次调用，下游只能按业务键去重，所以重启之前必须先评估已经产生的副作用；v1 不提供携带旧回执的分叉（v1.1 计划提供 `arctl runs fork`）。

**设计理由。** 漂移默认失败而不是默认重放（P4），保证是"代码变了之后不会悄悄用旧结果续跑"，代价是频繁改 prompt 的团队要显式配置 `WARN` 或 `ALLOW`；策略做成按步骤种类和 `name` 可配，是因为模型补丁升级与工具 schema 变化的风险完全不同，一个全局开关必然在一边过严、另一边过松。这是本设计相对 Java 生态现有方案最干净的一个差异点：调研读过的框架里，只有 Spring AI Alibaba 在人工介入恢复时比对过待审批工具调用的名称与参数（调研 §3.4）。

### 5.6 所有权、租约与栅栏

一个运行在同一时刻最多被一个 worker 持有。持有靠租约，租约靠心跳续期；旧所有者即使从长时间停顿中醒来继续写，也会因为纪元已过期而被拒绝。六条规则如下。

| 规则 | 内容 |
|---|---|
| F1 | 执行器写入先锁运行行，再以锁后数据库时间 `t` 校验 `owner_epoch`、`owner_id`、`status = 'RUNNING'` 和 `lease_until > t`。任何一项不符即回滚并抛 `LeaseLostException`。已准入的短事务可持锁提交，即使提交时刚过期；下一笔事务必须重新准入 |
| F2 | 控制面写入（信号、审批决定、取消请求）与子运行终态对父步骤的解决不需要租约，以 `writer_epoch = 0` 追加事件，不改写已有回执与执行型步骤的结果，也不改动运行的所有权；它们可以在运行非终态时做一次带条件的解决（把仍处于 `waiting` 的步骤置为 `succeeded`），并仅在运行处于 `SUSPENDED` 时将其置为 `PENDING`。在 PostgreSQL 上，它们与执行器的写入一样先锁运行行再读状态与时钟（8.4 节） |
| F3 | 租约续期是带栅栏的条件更新；条件更新影响零行才算租约丢失，此时立即停止该运行并中断它的片段线程；存储错误（连接失败、`SQLITE_BUSY`）不算，在租约到期之前持续重试续期。停止时 handler 已经拿到结果，仍然尝试一次带栅栏的回执事务，被拒绝才丢弃 |
| F4 | 认领是一条原子语句或 `BEGIN IMMEDIATE` 事务：`owner_epoch = owner_epoch + 1`，写入 `lease_until`，`attempt + 1` |
| F5 | 租约写入和心跳在 PostgreSQL 行锁取得后单独读取 `clock_timestamp()`；不用可能早于等锁结束时间的事务起点 `now()`。SQLite 在 `BEGIN IMMEDIATE` 成功后读取数据库时钟。本次准入和续期使用同一读数；等于截止时间即过期 |
| F6 | 失权后的新写入一律拒绝。拒绝回执不会撤销已发出的请求；幂等工具按原键去重，非幂等工具按 P1 对账 |

默认参数：租约 30 秒，心跳每 10 秒，回收器每 5 秒。认领按单个队列执行，只选 `PENDING` 且 `wakeup_at` 不晚于数据库当前时间的运行，且 `(agent_type, agent_version)` 是本 worker 注册过的；常规批次按 `priority DESC, created_at ASC` 排序，防饥饿周期按 `created_at ASC` 排序（见 9.1 节、9.5 节）。两种方言的认领事务都在提交前为每条认领到的运行追加对应事件；执行器此后的每次写入都走 `Store.withRun`。排队与并发限制见 9.1 节和 9.4 节。

```sql
WITH cand AS (   -- PostgreSQL: 单队列批量认领；$1 queue_name, $2 registered (type,ver) pairs, $3 limit, $4 owner_id, $5 lease ttl
  SELECT run_id, owner_id AS prev_owner, owner_epoch AS from_epoch, attempt AS prev_attempt FROM runs
  WHERE status = 'PENDING' AND wakeup_at <= clock_timestamp() AND queue_name = $1
    AND (agent_type, agent_version) IN ( ... )
  ORDER BY priority DESC, created_at ASC FOR UPDATE SKIP LOCKED LIMIT $3
)
UPDATE runs r SET status = 'RUNNING', owner_id = $4, owner_epoch = r.owner_epoch + 1,
  attempt = r.attempt + 1, lease_until = clock_timestamp() + $5, heartbeat_at = clock_timestamp(),
  updated_at = clock_timestamp()
FROM cand WHERE r.run_id = cand.run_id
RETURNING r.run_id, cand.from_epoch, cand.prev_owner AS previous_owner, r.owner_epoch AS to_epoch, r.attempt;
```

```sql
BEGIN IMMEDIATE;   -- SQLite: 唯一的写者直到 COMMIT；db_now() 指 CAST(unixepoch('subsec') * 1000 AS INTEGER)
SELECT run_id, owner_id, owner_epoch, attempt FROM runs
WHERE status = 'PENDING' AND wakeup_at <= db_now() AND queue_name = ?
  AND (agent_type, agent_version) IN ( (?, ?) )
ORDER BY priority DESC, created_at ASC LIMIT ?;
UPDATE runs SET status = 'RUNNING', owner_id = ?, owner_epoch = owner_epoch + 1,
  attempt = attempt + 1, lease_until = db_now() + ?, heartbeat_at = db_now(), updated_at = db_now()
WHERE run_id IN ( ... ) AND status = 'PENDING';
-- 同一事务内为每个认领到的运行追加 RUN_STARTED 或 RUN_RECOVERED
COMMIT;
```

```sql
-- 带栅栏的写入，两种方言同形：$1 run_id, $2 owner_epoch, $3 owner_id
BEGIN;            -- SQLite 用 BEGIN IMMEDIATE
SELECT ... FROM runs WHERE run_id = $1 FOR UPDATE;   -- SQLite 由 BEGIN IMMEDIATE 保证独占
:t := db_now();   -- 锁后读取数据库时钟
UPDATE runs SET updated_at = :t
WHERE run_id = $1 AND owner_epoch = $2 AND owner_id = $3 AND status = 'RUNNING' AND lease_until > :t;
-- 影响零行：ROLLBACK 并抛 LeaseLostException；否则运行行保持锁定直到 COMMIT
INSERT INTO events (run_id, seq, type, step_seq, payload, writer_epoch, created_at)
VALUES ($1, (SELECT COALESCE(MAX(seq), 0) + 1 FROM events WHERE run_id = $1), $4, $5, $6, $2, :t);
COMMIT;           -- UpsertStepResult、CreateTimer、CreateApproval、SetRunStatus 都在同一事务内
-- 心跳：自己的事务里锁同一行，再按同样的方式取 :t
UPDATE runs SET lease_until = :t + $4, heartbeat_at = :t
WHERE run_id = $1 AND owner_epoch = $2 AND owner_id = $3 AND status = 'RUNNING' AND lease_until > :t;
-- 影响零行：回滚，LeaseLostException；绝不给已过期的租约续期，即使回收器还没运行
-- 回收器：无领导，每个 worker 都可以执行，由谓词决定
UPDATE runs SET status = 'PENDING', wakeup_at = db_now() WHERE status = 'RUNNING' AND lease_until <= db_now();
```

**时钟偏移。** 所有需要比较时间的判断，包括租约是否过期、`wakeup_at` 与 `fire_at` 是否到点、`deadline_at` 与 `next_attempt_at` 是否到期，都在数据库事务内用数据库时钟完成，比较与写入看到的是同一个时钟（P5）。worker 的时钟只决定"下一次心跳隔多久发"，偏移只改变它何时去问数据库，不改变数据库的判定。时钟偏慢的 worker 可能自以为租约仍然有效，但它随后的第一笔带栅栏的写入就会被拒绝，所以时钟偏移只浪费工作量，不破坏正确性。事件的 `created_at` 也取同一读数，不用 JVM 的时钟。

**租约在步骤中途丢失。** handler 执行期间租约可能过期：心跳连续失败（F3），或者回收器已把运行放回 `PENDING` 并被别的 worker 认领。worker 立即取消该运行的片段线程并中断它，不再启动新的 handler；handler 返回后，回执事务因纪元或 `owner_id` 不匹配被拒绝，结果丢弃。步骤在投影里停留在 `scheduled`，由新的所有者按 5.8 节的在途策略处理。不响应中断的 handler 仍可能在外部把副作用做完，这是至少一次语义的固有代价，由幂等键兜底（F6）。

**设计理由。** 租约加心跳，对比只有栅栏令牌的做法（Go 调研 §3.2 里 DBOS 的做法），保证是 worker 崩溃后运行在有限时间内被接管，按默认参数推算不超过租约 30 秒加回收周期 5 秒加一次轮询间隔，目标值是 45 秒内；代价是每个运行每 10 秒一次写，以及被误判为死亡的 worker 会多做一次重放，但栅栏保证它不会写成。AgentScope 的 Durable 同样把心跳放在独立的线程池里，理由是发现任务的延迟不能挤占续租预算（调研 §3.4）；本设计让心跳与扫描都跑在平台线程上，见 6.1 节。

### 5.7 恢复流程

接管按固定顺序发生，不需要人工介入：回收器把租约过期的运行置回 `PENDING`；任意 worker 认领它，纪元加一、`attempt` 加一并追加 `RUN_RECOVERED`；读取投影后从函数第一行开始重放，已有回执的步骤直接返回记录值；遇到 `scheduled` 的步骤按 5.8 节的在途策略处理；进入新领地后正常执行，直到完成、失败、挂起或续接。旧所有者不参与接管，它苏醒后的第一笔写入会被栅栏拒绝。首次执行与恢复走同一个 `execute`，没有单独的恢复代码路径，所以每次重放都在检验恢复；代价是接管时间与历史长度成正比。下表的崩溃点都可以用 `KillPoint` 在子 JVM 里注入，"崩溃时的持久状态"一列是崩溃瞬间已经提交的数据。

| 注入点 | 崩溃时的持久状态 | 新所有者的动作 | 依赖的保证 |
|---|---|---|---|
| 执行型步骤的意图事务提交前 | 该步骤没有任何记录 | 重放越过已记录的步骤，把它当新步骤重新写意图并执行 | 事务原子性；意图先于执行 |
| 意图事务提交后、handler 启动前 | 步骤 `scheduled`，没有回执 | 按 5.8 节在途策略：带同一个幂等键重新执行，或报告 `OutcomeUnknown` | 幂等键 `{run_id}/{step_seq}` 稳定 |
| handler 已产生外部副作用、回执事务提交前 | 同上一行 | 同上一行，外部副作用可能发生第二次 | 下游按幂等键去重；至少一次（P1） |
| 回执事务提交后、函数继续执行前 | 步骤 `succeeded` 或 `failed`，回执已有 | 重放命中，直接返回输出或错误，不执行 handler | 记忆化（5.3 节） |
| 等待步骤的挂起事务提交前 | 没有 `STEP_WAITING`，运行仍 `RUNNING`，租约过期 | 接管后重新到达该等待：有未消费的匹配信号就直接消费，否则重新挂起 | 挂起是一个事务 |
| 等待步骤的挂起事务提交后 | 步骤 `waiting`，运行 `SUSPENDED`，定时器或审批行已存在 | 无需接管，没有租约会过期；解决事务把运行置 `PENDING`，下一次执行在该步骤拿到解决载荷 | 等待不占线程（P3） |
| 定时器到点、解决事务提交前 | 步骤仍 `waiting`，定时器仍 `pending` | 扫描器下一轮重新处理，`TIMER_FIRED` 与解决同事务提交 | 条件更新 `WHERE state = 'waiting'`，重复处理是空操作 |
| `SUB_AGENT` 的意图事务提交前 | 没有父步骤记录，没有子运行 | 重放时把它当新步骤，重新创建子运行 | 子运行行与 `CHILD_STARTED` 同事务 |
| `SUB_AGENT` 的意图事务提交后 | 父步骤 `waiting`，子运行已存在 | 不创建第二个子运行，附着到已记录的 `child_run_id`，子运行结束时父步骤被解决 | 同上 |
| 两次尝试之间的重试等待中 | 步骤 `waiting`（`wait_kind = 'retry'`），`retry` 定时器存在 | 定时器到点后置 `wait_kind = 'retry_ready'` 并唤醒运行，重放时写新一轮意图事务再执行 | 退避持久化在 `timers`（见 9.3 节） |
| 运行的结束事务提交前 | 全部步骤有回执，运行仍 `RUNNING`，租约过期 | 接管后整段重放命中，重新执行结束事务 | 结束事务带栅栏（F1） |

### 5.8 副作用与幂等三步协议

1. 记录意图：`STEP_SCHEDULED` 连同幂等键 `{run_id}/{step_seq}` 先落盘提交。
2. 以幂等键执行：handler 通过 `StepContext.idempotencyKey()` 拿到同一个键，供下游去重。
3. 记录回执：`STEP_COMPLETED` 或 `STEP_FAILED`。

幂等键是字符串 `{run_id}/{step_seq}`，由运行标识和步骤序号拼成，不含任何来自 handler 或输入的内容。它随意图一起落盘，重试、接管、重放都不改变它：同一个步骤的每一次尝试拿到的都是同一个键，不同步骤的键必然不同。下游按这个键去重，就把"至少执行一次"收敛成"结果只生效一次"。第 1 步与第 3 步之间崩溃，步骤停留在 `scheduled` 而没有回执，下一次重放按下表处理。对账本身也必须是步骤，否则会违反 D1 与 D3：典型写法是用一个只读且声明为幂等的工具查询上一次调用的结果，见下面的示意。

| 步骤种类 | 崩溃留下的状态 | 重放时的处理 |
|---|---|---|
| `LLM` | `scheduled`，没有回执 | 用同一个键重新调用模型；模型调用没有外部副作用，重复只是费用 |
| `EFFECT` 声明为幂等 | 同上 | 用同一个键重新执行函数体 |
| `EFFECT` 未声明为幂等 | 同上 | 不重试，向 Agent 函数抛出 `OutcomeUnknown`，由它对账 |
| `TOOL` 声明为幂等 | 同上 | 用同一个键重新执行，由下游去重 |
| `TOOL` 未声明为幂等 | 同上 | 不重试，向 Agent 函数抛出 `OutcomeUnknown`，由它对账 |
| `SUB_AGENT` | `waiting`，`child_run_id` 已记录 | 绝不创建第二个子运行，附着到已记录的 `child_run_id` 等待其结束 |
| 任意种类，可重试失败且退避已到期 | `waiting`（`wait_kind = 'retry_ready'`） | 不属于在途崩溃：先写新一轮 `STEP_SCHEDULED`（`attempt + 1`），再以同一个幂等键执行下一次尝试；若该轮执行中途再崩溃，状态已是 `scheduled`，按前五行处理 |

```java
// 示意：意图已记录、回执缺失、不可安全重试时，先对账再决定
String charge;
try {
    charge = ctx.tool("payment.charge", request);          // 未声明幂等的工具
} catch (StepException e) {
    if (e.kind() != ErrorKind.OUTCOME_UNKNOWN) {
        throw e;                                           // 其它步骤错误原样上抛
    }
    charge = ctx.tool("payment.lookup", request);          // 对账步骤：只读、幂等
}
```

**`TxEffect`（计划于 M4）。** 恰好一次只对一种副作用成立：通过 `ctx.txEffect` 写入同一个数据库的数据。它的函数体拿到 `Tx`，与回执在同一个事务里提交，写入与回执要么都在，要么都不在。**设计理由**：选择"把幂等交给下游"而不是"由运行时记录外部系统的状态"，保证是协议对任何外部系统都成立，不要求它们支持事务；代价是非幂等工具在崩溃后需要作者自己写对账逻辑，所以高风险的写入应优先用 `TxEffect`，否则就声明为幂等。AgentScope Durable 走的是另一条路：按执行方声明的能力协商能否重发（调研 §3.4）；本设计不要求工具实现任何能力接口。

### 5.9 并发步骤

**规划。** `ctx.parallel` 自己不占 `step_seq`，占号的是各分支里的步骤。每个分支在规划时就声明它要执行的执行型步骤（`LLM`、`TOOL`、`EFFECT` 或 `SUB_AGENT`）及其输入，`step_seq` 按声明顺序分配，第一个分支最小。全部 `STEP_SCHEDULED` 意图在一个带栅栏的事务里追加；意图只带 `input_digest`，重放时靠它校验各分支的输入没有变，所以分支内每个步骤的输入在进入块时就必须确定，依赖兄弟分支结果的调用放在 `parallel` 之后，作为普通步骤调用。等待型步骤不允许出现在分支里，规划阶段直接拒绝，不写任何事件。

**执行。** 意图提交之后，各分支在各自的虚拟线程里执行，并发度受 `stepConcurrency` 约束（默认 8）；每个回执单独一个带栅栏的事务。结果按分支回填，与完成顺序无关，所以无论谁先完成，函数拿到的输入都一样。`SUB_AGENT` 分支的意图事务同时插入子运行行并追加 `CHILD_STARTED`，父运行随即以 `wait_kind = child` 挂起，因此 v1 不允许 `SUB_AGENT` 与执行型步骤出现在同一个 `parallel` 里，规划期拒绝（原因见 8.3 节：子运行创建必须与父运行 `SUSPENDED` 同事务提交，而执行型分支的回执要求父运行仍是 `RUNNING`）；每个子运行的结束事务解决各自的父步骤，父运行每次被唤醒后重放，直到所有分支都有回执。

**`failFast`。** 默认开启：第一个失败的回执提交之后，运行时中断其余分支的线程，之后不再为这一块写回执；已完成的兄弟保留回执，被打断的停留在 `scheduled`。`parallel` 等全部分支线程退出后，抛出失败步骤里 `step_seq` 最小的那个错误。关闭 `failFast` 时所有分支都跑到有回执为止，抛出规则相同。

**分支的重试。** 分支的可重试失败同样进入 `waiting`（`wait_kind = 'retry'`）并建立 `retry` 定时器，但失败回执事务不把运行置为 `SUSPENDED`：兄弟分支还要继续写回执，而栅栏只放行 `RUNNING`。全部分支都有回执之后，执行器在一个锁住运行行的事务里复查仍在退避中的分支：还有未到期的就让运行 `SUSPENDED`，等那一定时器到点再唤醒；都已就绪（`retry_ready`）就为它们写新一轮意图并执行。`failFast` 只被终态失败触发：可重试的失败不打断兄弟分支，否则被打断的非幂等分支会停在 `scheduled`，下次重放按在途策略变成 `OutcomeUnknown`，这不是重试应有的代价。v1 的分支只能是 `LLM`、`TOOL` 与 `EFFECT`；`Branch` 没有子 Agent 的构造方式，`SUB_AGENT` 分支留到后续版本。

**重放与崩溃。** 重放时逐个分支按 5.3 节的规则命中。块里已有失败回执且 `failFast` 开启时，块的结果已经定了：直接抛出那个错误，`scheduled` 的兄弟不再执行；`failFast` 关闭时继续执行 `scheduled` 的兄弟，按 5.8 节的在途策略处理，直到全部有回执。崩溃发生在意图事务提交之前，什么都没有记录，接管后整块重新规划；发生在之后，新所有者按上面的重放规则继续，已完成的分支不会重跑。

**不留线程。** `parallel` 返回之前等待全部分支线程退出，被取消的分支也一样。所以运行挂起或结束时不存在仍在运行的后台线程，前提是 handler 响应中断；handler 不响应时运行时不会无限等待它：中断之后运行时放弃这次执行，迟到的写入被栅栏拒绝，这个线程由 handler 自己负责退出。线程上的具体做法在 6.6 节。

例子：两个分支各自声明一个工具步骤，汇总放在块外。

| step_seq | 位置 | 步骤 |
|---|---|---|
| 5 | 分支 A | `TOOL` `search.web`，输入是查询词 |
| 6 | 分支 B | `TOOL` `search.images`，输入是同一个查询词 |
| 7 | `parallel` 之后的普通调用 | `LLM` 汇总两个结果 |

第 5、6 步并发执行，第 7 步在两者都有回执后才执行。若第 6 步失败而第 5 步仍在执行：第 5 步的线程被中断并停留在 `scheduled`，`parallel` 抛出第 6 步的错误，之后任何一次重放都得到同样的结果。**设计理由**：编号在规划时按声明顺序分配，而不是按完成顺序分配，保证是重放与调度无关，同一份日志在任何并发度下得到同样的结果；代价是所有意图必须提前写好，被打断的分支还会留下一条永远没有回执的 `scheduled` 记录，它无害，因为块的结果已经由失败回执决定。

### 5.10 取消与超时

**协作式取消。** JVM 不能强杀线程，取消是协作式的。`Client.cancel` 是控制面写入（F2），不需要租约：一个事务内追加 `RUN_CANCEL_REQUESTED`（`writer_epoch = 0`，带 actor 与 reason），置 `cancel_requested`；运行处于 `PENDING` 或 `SUSPENDED` 时，同一事务把它置为 `PENDING` 并把 `wakeup_at` 设为当前时间，让它尽快被认领。

**传播。** 持有该运行的 worker 通过两条路径得知请求：调用发生在同一进程时，提交后立即通知本地的执行器；来自其他进程的请求（例如 `arctl runs cancel`）在下一次带栅栏的写入或下一次心跳时被读出，默认上界是 10 秒。得知之后运行时做两件事：取消该运行的片段（6.5 节），并中断它的虚拟线程。之后的步骤调用一律抛出控制信号 `Cancelled`，函数必须让它原样传播；函数无视它继续循环调用步骤，是 D6 一类的编程错误。

**取消挂起中的运行。** 挂起的运行没有线程，也没有租约，所以取消请求把它唤醒。认领它的 worker 在第一次步骤调用之前就读到 `cancel_requested`，每个步骤调用都抛出 `Cancelled`，函数传播出来后运行以 `CANCELLED` 结束。

```mermaid
sequenceDiagram
    participant C as 调用方
    participant DB as 日志与投影
    participant W as worker
    participant H as 外部工具
    W->>H: handler 执行中
    C->>DB: Client.cancel 追加 RUN_CANCEL_REQUESTED
    DB-->>W: 下一次带栅栏的写入带回 cancel_requested
    W-->>W: 取消运行并中断片段线程
    H-->>W: handler 以异常返回
    W-->>W: 后续步骤调用抛出 Cancelled
    W->>DB: 结束事务 追加 RUN_CANCELLED 状态置 CANCELLED
    Note over DB: 同一事务 取消未决的定时器与审批 级联到子运行
```

**结束。** 结束事务带栅栏（F1）：追加 `RUN_CANCELLED`，状态置 `CANCELLED`，把该运行未决的定时器与审批置为 `cancelled`，并把取消请求级联给子运行。这些要么全部提交，要么全部不提交，所以不会出现运行已取消而定时器仍然到点唤醒它的状态。

**步骤超时。** `ToolOptions.timeout`（或 LLM 调用、`EffectOptions` 的超时）限定 handler 的时间上限。到点时 handler 的线程被中断，这次尝试以错误种类 `Timeout` 失败，追加 `STEP_FAILED` 并按重试策略决定是否再试（`LLM` 与幂等工具默认可重试，未声明幂等的工具默认不重试，见 7.4 节、9.3 节）。超时只是发出了中断，并不保证外部调用已经停止：不响应中断的 handler 仍可能把副作用做完，所以对未声明幂等的工具若显式开启了超时重试，工具作者必须自行保证重试安全。

**运行超时。** `RunOptions.timeout` 在创建运行时写入 `deadline_at`。扫描器发现已超过截止时间且尚未结束的运行，在一个锁住运行行并要求状态不是终态的事务里追加 `RUN_FAILED`（kind 为 `Timeout`）并把状态置 `FAILED`，同一事务内把该运行未决的定时器与审批置为 `cancelled`，并把结束级联给未终态的子运行；运行若正在执行，同进程的扫描器在提交后取消它的片段，其他进程的执行器在下一次带栅栏的写入时发现状态已变而停止。挂起中的运行同样会被截止，不需要先唤醒它。

下面几种竞态都由一个锁住运行行的事务裁决，不需要额外的协调。

| 竞态 | 双方各自的写入 | 裁决方式 | 结果 |
|---|---|---|---|
| 取消对完成 | 执行器想写 `RUN_COMPLETED`，控制面写了 `RUN_CANCEL_REQUESTED` | 结束事务在锁住的运行行上读 `cancel_requested`，请求先提交则丢弃输出，改写 `RUN_CANCELLED` | 只有一个终态 |
| 取消对续接 | 执行器想写 `RUN_CONTINUED`，控制面写了 `RUN_CANCEL_REQUESTED` | 同上：结束事务先读 `cancel_requested`，为真则不创建后继，改写 `RUN_CANCELLED` | 只有一个终态，不留未被取消的后继 |
| 取消对租约丢失 | 旧所有者想写 `RUN_CANCELLED`，新所有者已在重放 | 旧纪元的结束事务被栅栏拒绝；新所有者读到 `cancel_requested` 后同样以 `CANCELLED` 结束 | 结果与没有崩溃时相同 |
| 取消对运行截止 | 执行器想写 `RUN_CANCELLED`，扫描器想写 `RUN_FAILED` | 两个事务都锁运行行并要求状态不是终态，先提交者胜，后到者影响零行后放弃 | `CANCELLED` 或 `FAILED`，不会都有 |
| 定时器对信号 | 超时定时器到点，同名信号到达 | 都做条件更新 `WHERE state = 'waiting'` 且运行非终态，先提交者解决步骤并在运行处于 `SUSPENDED` 时唤醒，后到者是空操作 | 步骤只有一个结果 |
| 审批决定对审批截止 | 审批人做出决定，`deadline_at` 到点 | 同上，决定与 `Expired` 只有一个成立 | 审批状态唯一 |
| 回执对取消 | handler 在取消请求之后返回成功 | 回执事务只受纪元与状态保护，回执可以提交；执行器一旦观察到取消就不再写回执 | 运行仍以 `CANCELLED` 结束 |

**执行器这一侧的顺序。** 取消一旦被片段在锁下看到，除了取消本身它不再写任何东西：回执、意图和新的等待都让位，handler 已返回的输出丢弃。完成、失败与续接三种结束都由取消胜出：结束事务先读 `cancel_requested`，为真就写 `RUN_CANCELLED`，不发布输出，也不创建后继，哪怕函数吞掉了取消信号之后才返回。认领一个被唤醒的挂起运行时，片段在读投影那一刻就读到标志，不必先走到某个步骤。与之相对的是"放弃"：worker 关闭时排空超时，或心跳发现租约丢失，片段同样被中断，但不写任何结束事件，运行停在原处，由接管者续跑。关闭一个 worker 从不取消它的运行。

**信号由谁唤醒。** 挂起在 `SIGNAL_WAIT` 步骤上的运行没有线程，唤醒它的只能是信号本身。`addSignal` 在一个锁住运行行的事务里插入收件箱行并追加 `SIGNAL_RECEIVED`；如果运行处于 `SUSPENDED`，并且有一个名称匹配、`wait_kind = signal` 的 `waiting` 步骤，同一事务内消费它：置 `consumed_step_seq`，追加 `STEP_RESUMED`（`writer_epoch = 0`），步骤置为 `succeeded`，运行置为 `PENDING` 且 `wakeup_at = now`。执行器到达 `SIGNAL_WAIT` 步骤时对收件箱的检查在意图事务内、持有运行行锁时进行（见 5.3 节），所以不会出现"信号已到、步骤随后才进入等待、却无人唤醒"的空隙。这是一次带条件的解决，不属于 F2 禁止的改写。

**从未被认领的运行被取消。** `CANCELLED` 通常由执行器写出。从未被认领的运行（`attempt = 0`）可能永远等不到注册了对应版本的 worker，所以 `requestCancel` 对它在同一个事务内直接追加 `RUN_CANCELLED`（`writer_epoch = 0`）、把运行置为 `CANCELLED`，并取消其未决的定时器与审批。对已经是终态的运行，`Client.cancel` 不写任何事件，只返回它的终态。

与等待相关的唤醒延迟，目标值是 p99 不高于 2 倍轮询间隔：信号只受轮询间隔约束，定时器还要加上 1 秒的扫描间隔，所以定时器的上界是扫描间隔加轮询间隔（见 9.2 节）。

**设计理由。** 所有终态转移都经过一个锁住运行行的事务：保证是一个运行只有一个终态事件和一个终态状态，即使控制面、扫描器与执行器同时动手；代价是每次结束都要锁运行行，跨进程取消的生效时间以心跳间隔为上界而不是零。

### 5.11 代码演进

重放要求"重放旧运行的代码与产生这些记录的代码兼容"。兼容与否不能靠运气，本设计用三层手段：版本钉住决定哪份代码重放哪个运行，补丁标记让新代码在旧运行上仍走旧路径，离线重放在部署之前把不兼容找出来。

**版本钉住。** `RegisterOptions.version` 是这份代码的版本，`acceptsVersions` 是它能重放的版本列表。运行在创建时记下 `agent_version`，认领只选列表里有的版本（见 9.1 节）。把旧版本写进 `acceptsVersions`，等于作者声明"新代码重放旧历史是安全的"，例如只增加了由补丁标记守卫的步骤；不写进去，旧运行就只会被仍在运行旧代码的进程认领，新旧两份代码同时在线，直到旧运行排空。

**补丁标记。** `ctx.patch(patchId)` 按位置求值：位置 `k` 上已记录同一 `patch_id` 的 `PATCH_MARKER`，返回 true，这是重放命中；位置 `k` 上没有任何记录，属于新领地，追加 `PATCH_MARKER`（占一个 `step_seq`）并返回 true。补丁标记在投影里是一行 `step_results`：`kind` 为 `EFFECT`，`name` 为 `sys.patch`，`state` 为 `succeeded`，`output` 为布尔值，指纹为常量；`fold` 把 `PATCH_MARKER` 事件折叠成这一行，所以重放时 `ctx.patch` 只读投影，不解析事件；位置 `k` 上记录的是别的步骤，说明这个运行在旧代码下已经走过这里，返回 false 且不占用编号。它来自 Temporal 的 `getVersion` 标记与 DBOS 的 `patch`（Go 调研 §3.1、§3.2）。Temporal Java 只提供 `getVersion(changeId, min, max)`，没有单独的补丁 API（调研 §3.1）。用法是把新增的步骤调用放进标记守卫的分支：

```java
// 示意：新路径只对新运行和已带有这个标记的运行生效
if (ctx.patch("add-summary")) {
    summary = ctx.llm(summarizeCall(request));
}
```

**移除标记。** 补丁永久保留会让代码堆满分支。移除分两步，顺序不能反：先确认既没有带该标记的运行、也没有早于这个补丁的运行仍在运行；再删掉 `ctx.patch` 调用和旧路径。顺序反了，旧运行会在新代码上遇到"第 k 个记录是标记而调用是步骤"的错位，按 `Nondeterministic` 失败。

**离线重放检查。** `arctl runs replay --dry-run` 用新代码重放一个已记录运行的日志：喂入已记录的结果，不执行 handler，不写任何数据，报告 kind、name 与指纹的不一致。做法与 Temporal Java 的 `WorkflowReplayer` 相同：新建执行器、全量历史、让确定性匹配全程执行（调研 §3.1）。发布前取在途运行的样本，优先选挂起最久与步骤最多的，用新 jar 逐个离线重放，全部通过才部署。

**迁移步骤。** 把在途运行从旧版本迁到新版本，顺序如下。

1. 提升代码版本；新增行为用 `ctx.patch` 守卫；不改已有步骤的 kind 与 name；契约变化提升工具版本或换 `name`。
2. 用 `arctl runs replay --dry-run` 对在途运行做离线重放，直到没有错误。
3. 以新的版本部署。兼容时把旧版本写进 `acceptsVersions`；不兼容时保留旧代码的进程，或在离线重放通过后用 `arctl runs migrate` 把在途运行重新钉到新版本。
4. 观察指标 `ar_drift_detected_total` 与 `Nondeterministic` 失败。新版本出问题时下线新进程：未被迁移的运行由旧代码继续处理，已迁移的运行需要旧代码的 `acceptsVersions` 包含新版本才能接回。
5. 旧版本的运行排空后下线旧代码，再按上面的顺序移除补丁标记。

| 变更 | 旧运行能否重放 | 处理方式 | 由谁发现 |
|---|---|---|---|
| 修改步骤之间的纯计算 | 能，调用顺序不变 | 无需处理 | 不检测 |
| 在函数末尾追加步骤 | 能，追加的是新领地 | 无需处理 | 不需要 |
| 修改 prompt 文本 | 能，但 `LLM` 步骤命中时报漂移 | 按需要配 `WARN` | 指纹（5.5 节） |
| 升级模型或模型版本 | 同上 | 同上，或对模型配 `ALLOW` | 指纹（5.5 节） |
| 修改工具输入 schema 或提升工具版本 | 能，但命中时报漂移 | 默认 `FAIL`；旧运行钉在旧版本，或离线重放通过后迁移 | 指纹（5.5 节） |
| 修改重试与超时选项 | 能，这些选项不进指纹 | 无需处理，只影响之后的尝试 | 不检测 |
| 在已有步骤之间插入或删除步骤 | 不能 | 用 `ctx.patch` 守卫，旧运行走旧路径 | kind、name 或编号对不上 |
| 交换步骤顺序 | 不能 | 同上，或把旧运行钉在旧版本 | 同上 |
| 修改步骤的 name 或 kind | 不能 | 钉在旧版本直到排空，或等旧运行结束后再上线 | `Nondeterministic` |
| 改并发度或 `failFast` | 能，选项不进指纹 | 只影响崩溃落在块中间的运行 | 不检测 |
| 改表结构 | 与重放无关 | 用 `arctl migrate` 显式执行 | 见 8.6 节 |

代码迁移只改 `runs.agent_version` 这一个值，不动事件与投影；表结构迁移由 `arctl migrate` 显式执行，worker 启动时从不隐式迁移，两者的顺序要求见 8.6 节与 10.3 节。

**设计理由。** 选择显式的版本钉住，而不是"永远用最新代码重放"（LangGraph 的做法，Go 调研 §2.1）：保证是一个运行只会被作者声明过兼容的代码重放；代价是长等待让旧代码必须在线到运行排空为止，作者还要在一段时间内维护补丁标记。

**本章要点**

- 一个运行在执行时只占一个虚拟线程，挂起时不占任何资源；每次执行从头重放，命中投影的步骤不执行 handler。
- 日志是唯一真值：17 种事件只追加、不可变，`fold(events) == projection`；心跳、重放命中和纯计算从不写入日志。
- 每个执行型步骤三个动作：先写意图，再以 `{run_id}/{step_seq}` 为幂等键执行，最后写回执；崩溃在中间时按种类决定重试还是 `OutcomeUnknown`。
- 租约、递增纪元与带栅栏的事务保证单所有者：迟到的写入一律丢弃，所有时间比较用数据库时钟。
- 代码演进必须显式：`acceptsVersions` 决定哪份代码重放哪个运行，`ctx.patch` 守卫新增步骤，`arctl runs replay --dry-run` 在部署前验证。

## 6. Java 执行模型

第 5 章定义的协议与语言无关。本章定义它在 JVM 上怎样落地：哪些代码跑在哪种线程上，挂起怎样展开栈，取消怎样传到 handler，上下文怎样传递。Go 版把这些内容分散在各章里，Java 版单独成章，因为这里的每一条都对应一个 Java 平台的硬约束，而且是现有代码问题最集中的地方。

### 6.1 三类线程

进程里的线程分三类，各自有自己的来源和上限，互不借用。

| 类别 | 线程类型 | 数量 | 跑什么 | 不能做的事 |
|---|---|---|---|---|
| Agent 执行片段 | 虚拟线程，每片段一个 | 最多 `concurrency` 个（默认 32） | Agent 函数、步骤 API 的调用侧；该运行唯一的写入者 | 直接执行 SQL |
| handler | 虚拟线程，每个执行型步骤一个 | 最多 `concurrency × stepConcurrency` 个 | 工具、effect 与模型调用的函数体 | 调用步骤 API；写数据库 |
| 存储执行器 | 平台线程 | SQLite 1 个；PostgreSQL 等于连接池大小 | 所有来自片段与 `Client` 的 `Store` 调用 | 执行 Agent 代码；在同一事务回调里再发起存储调用 |
| 调度循环 | 平台线程，每个循环一个 | 认领、心跳、定时器扫描、截止扫描、回收、监视，共 6 个；另有步骤超时的闹钟线程 | 认领、续期、扫描 | 执行 Agent 代码 |

调度循环直接调用 `Store`：它们本来就在平台线程上，不需要再绕一次执行器。经过存储执行器的只有两类调用方：Agent 执行片段，以及应用线程上的 `Client`。应用线程可能是虚拟线程，所以 `Client` 不设例外。

**设计理由。** 三类线程分开的原因是一条实测事实：在 JDK 21 上，虚拟线程里的 sqlite-jdbc 调用会占住载体线程，直到 native 调用返回；写锁等待期间同样占住，本仓库设的 `busy_timeout = 5000` 意味着最长 5 秒。把载体线程数设为 1 来放大，一个无关的虚拟线程会被饿死恰好那么久，而 `jdk.VirtualThreadPinned` 事件计数为 0，因为线程在 native 代码里从不尝试卸载（调研 §3.5.2）。换成平台线程做同样的事，或者让虚拟线程只是 `Thread.sleep`，延迟都是 0。JDK 24 的 JEP 491 解除了 `synchronized` 的固定，对全 JNI 的 sqlite-jdbc 无效。所以"虚拟线程不直接执行 SQL"在 Java 21 上是正确性措施：载体线程被占满时，认领、心跳和扫描如果也跑在虚拟线程上就会迟到，迟到的心跳会让一个活着的 worker 丢掉租约。

### 6.2 运行片段与虚拟线程

**名额。** 一个进程同时存在的片段数不超过 `WorkerOptions.concurrency`。名额在认领之前取得，认领不到运行就归还；取不到名额时不认领，所以不存在"已认领却排在内存里等线程"的运行。

**提交。** 认领成功后，调度循环为每个运行提交一个片段。片段是一个新的虚拟线程，线程名 `ar-run-` 加 `run_id` 的前 8 位，便于在线程转储里认出来。它从 5.3 节的 `execute` 开始，到下列五种结局之一结束：

| 结局 | 触发 | 片段退出前做的事 |
|---|---|---|
| 终态 | 函数正常返回，或抛出业务异常 | 带栅栏的终态事务 |
| 挂起 | 控制信号 `Suspended` | 无，运行已经是 `SUSPENDED` |
| 取消 | 控制信号 `Cancelled` | 带栅栏的 `RUN_CANCELLED` 事务 |
| 续接 | 控制信号 `ContinueAsNew` | 带栅栏的续接事务 |
| 失权 | `LeaseLostException` | 无，不写结束事件；运行留在 `RUNNING` 等租约过期 |

片段结束后虚拟线程退出，栈随之回收，名额归还。唤醒后的运行在新的虚拟线程上重放。挂起的运行在进程里既没有线程也没有栈，这与"挂起一个虚拟线程让它 park"有本质区别：park 的虚拟线程不占载体线程，但栈和线程本地变量还在堆上（调研 §2.3.2）。

**被放弃的片段。** 片段在 6.5 节的情况下会被运行时放弃：取消或失权之后，handler 不响应中断，运行时等满 `interruptGrace` 就不再等它，直接归还名额。这时进程里会多一个运行时已不再追踪的线程，它迟早会在下一次步骤调用或回执事务处停下：步骤 API 拒绝已取消的上下文，回执事务被栅栏拒绝。这种线程的数量记在指标 `ar_abandoned_fragments_total` 里，它持续增长说明有 handler 吞掉了中断。

**设计理由。** 每片段一个新虚拟线程，而不是像 Temporal Java 那样给一个运行配一组由调度器推进的 workflow 线程（调研 §3.1）：本设计只需要一条执行流，确定性由"从头重放加记忆化"保证，不需要线程调度器，也就没有让出、唤醒和死锁检测这套协议。代价是并发步骤的分支线程要由 `parallel` 自己管理（6.6 节）。

### 6.3 存储执行器

`StoreExecutor` 把 `Store` 的每个方法包装成"投递到平台线程、返回 `CompletableFuture`"。调用方得到 future 之后 `get()` 等待，虚拟线程在这一步 park 并卸载载体线程，所以等数据库的片段不占任何平台线程，只占名额。

| 后端 | 平台线程数 | 说明 |
|---|---|---|
| SQLite | 1 | `SqliteStore` 只有一条连接，所有访问本来就要串行；一个线程就够了 |
| PostgreSQL | 等于连接池大小，即 `Store.ioParallelism()` | 每个线程同一时刻持有一条连接。调度循环直接调用 `Store`，与执行器线程共用同一个连接池；一个事务只持有连接几毫秒 |

三条规则：

- **等待中的运行不占连接。** 片段结束即归还，`SUSPENDED` 的运行没有任何线程和连接。
- **一个运行同一时刻只借一条连接。** `withRun` 的回调里拿到的 `Tx` 绑定当前事务所在的线程与连接。
- **事务回调里不得再发起存储调用。** 包括嵌套的 `withRun`，也包括看似无害的 `loadJournal`。在单线程的 SQLite 执行器上，嵌套提交会让回调等一个永远排不到的自己。`Tx` 上没有提供任何读取方法，正是为了让这条规则在类型层面就成立；运行时在回调入口登记"事务进行中"，同一线程再次投递存储调用时直接抛 `IllegalStateException`。一致性套件有一条用例专门验证它。

调度循环不经过存储执行器，所以回收器和认领循环的写事务与片段的写事务在 SQLite 上仍然由 `BEGIN IMMEDIATE` 串行化，这是数据库的事，与线程模型无关。

**设计理由。** 连接池大小的官方建议是"小而固定的池，让其余线程排队"，并且任务队列要与池匹配（调研 §3.5.4）。把线程数、池大小和需要连接的并发数对齐，三者取同一个值，就没有排队，也没有死锁公式的用武之地。HikariCP 要用 7.1.0 及以上，之前的版本在虚拟线程负载下让出自旋会占满全部载体线程（调研 §3.5.4）。

### 6.4 控制信号

挂起、取消、续接不是业务失败，业务代码不应该处理它们，所以它们不走 `Exception` 体系。

```java
// 设计：三个控制信号，都是 Error 的子类，不带栈轨迹
public sealed abstract class ControlSignal extends Error permits Suspended, Cancelled, ContinueAsNew { }
```

- 它们继承 `Error` 而不是 `RuntimeException`，为的是躲开 Agent 函数和 handler 里常见的 `catch (Exception e)`。Temporal Java SDK 在同样的位置做了同样的选择：结束线程的 `DestroyWorkflowThreadError`、版本不支持的 `UnsupportedVersion` 都继承 `Error`，SideEffect 的异常也被包成 `Error` 再抛，注释写明用意是让应用代码不会误捕获（调研 §3.1）。Restate 的集成指南对 Java 开发者的要求也是"挂起错误要原样抛出，不能被 LLM 吞掉"（调研 §4.2）。
- 构造时不填充栈轨迹。控制信号是正常的控制流，一次挂起展开几十层栈再填充轨迹是纯浪费；需要定位时用日志里已经有的 `run_id` 与 `step_seq`。
- 用 `sealed` 是为了让执行器必须穷举三种情况，编译器会在漏掉一种时报错。

**挂起怎样发生。** 步骤 API 发现等待没有可用的解决时，在一个带栅栏的事务里写 `STEP_WAITING`、创建定时器或审批行、把运行置为 `SUSPENDED`；事务提交之后才抛出 `Suspended`。提交之前抛出会让运行停在 `RUNNING` 而没有任何等待记录，白白等一个租约周期。

**在片段边界接住。** 执行器调用 Agent 函数的那一层 `catch (ControlSignal signal)`，用模式匹配分三种情况处理（5.3 节的伪码）。Agent 函数与 handler 不需要也不应该捕获它。

**`finally` 与 try-with-resources 照常执行。** 异常展开栈的好处是用户代码的资源清理不会漏掉。清理代码里如果再调用步骤 API，得到的是 `IllegalStateException`：`RunContext` 在控制信号抛出的那一刻就进入关闭状态，之后的任何步骤调用都被拒绝，否则清理代码可能在一个已经挂起的运行上写出新的步骤。

**吞掉的检测。** 能吞掉 `Error` 的只有 `catch (Throwable t)`。运行时不试图拦截这种写法，而是检测后果：本次执行创建过等待而函数正常返回，运行以 `Nondeterministic`、`suspend_swallowed` 失败；取消请求之后函数正常返回，输出被丢弃，运行以 `CANCELLED` 结束。

**为什么不用返回值。** Java 的步骤方法返回的是 JSON 文本，返回值表达不了三种控制流；用返回 `null` 表示挂起，会被当成"输出为空"继续往下走，而且一层的疏忽就会把挂起吞掉。Go 版能用 `err == ErrSuspended` 是因为它有多值返回，Java 没有这个选项。

**实现。** 三个控制信号在 `api.error.control` 包：`ControlSignal` 是密封抽象类，继承 `Error`，不填充栈轨迹；`Suspended`、`Cancelled`、`ContinueAsNew` 是它的全部子类。handler 或 Agent 函数自己抛出的控制信号不当作运行时的控制流：`Suspended` 与没有取消请求的 `Cancelled` 使运行以 `Permanent`、`unhandled` 失败，`ContinueAsNew` 按 `ctx.continueAsNew` 的前置条件校验后照常处理。

### 6.5 取消与中断

每个运行有一个 `Cancellation` 对象，持有片段线程的引用和一个 `volatile boolean cancelled`。取消它的时候做两件事，顺序不能反：

1. 置位 `cancelled`。之后片段上的每一次步骤 API 调用都先检查这个标志，置位就抛出 `Cancelled`。这一步不依赖线程是否响应中断。
2. `Thread.interrupt()`。如果片段正阻塞在 `Thread.sleep`、`LockSupport.park` 或阻塞式 socket 读写上，虚拟线程会被唤醒：`sleep` 清除中断标志并抛 `InterruptedException`，`park` 直接返回，socket 读写抛 `ClosedByInterruptException` 一类的异常（调研 §2.3.2）。等在存储执行器 future 上的片段也是靠这一步醒来的。

中断只是加速，正确性靠第 1 步。平台给了四类阻塞点，其中等待 monitor 不响应中断（`synchronized` 块里的 `wait` 不会被中断唤醒），所以一个在 `synchronized` 里阻塞的 handler 只能等到它自己出来，然后在下一次步骤调用处发现取消。

| 情形 | 运行时的动作 | 结果 |
|---|---|---|
| handler 传播了 `InterruptedException` 或同类异常 | 步骤 API 在异常处理路径上先查 `cancelled`，已取消就抛 `Cancelled` 而不是记一次失败 | 运行以 `CANCELLED` 结束 |
| handler 吞掉中断并正常返回 | 步骤 API 在入口处查到 `cancelled`，抛 `Cancelled`；handler 的输出丢弃 | 同上 |
| handler 一直不返回 | 等满 `interruptGrace`（默认 5 秒）后放弃这个片段，归还名额 | 运行由取消路径以 `CANCELLED` 结束；残留线程记入 `ar_abandoned_fragments_total` |
| 租约丢失 | 与取消相同的两步，外加不再启动新的 handler | 不写结束事件，运行等租约过期后被接管 |

**步骤超时**用的是同一套机制：handler 开始前记下单调时钟，到点对 handler 的线程置超时标志并中断。之后 handler 的异常被归类为 `Timeout`，而不是 `Permanent`。计时用的是 JVM 的单调时钟，它只决定何时发出中断，不进入任何持久状态；持久的是 `Timeout` 这个错误种类。这符合 P5：进入日志的时间都来自数据库时钟，而超时中断的时刻本来就不是需要重放的事实。

**handler 有自己的线程。** 每个执行型步骤的 handler 跑在片段为它启动的一个虚拟线程上（`ar-handler-<run_id 前 8 位>-<step_seq>`，并发步骤是 `ar-branch-<run_id 前 8 位>-<序号>`），片段线程仍是该运行唯一的写入者。这样做的理由是放弃：取消、失权或超时之后，handler 不响应中断时，等满 `interruptGrace` 的是片段，它随后自己去写 `RUN_CANCELLED` 或超时回执，被放弃的线程不再被追踪。若 handler 占用的是片段线程本身，写结束就得交给另一个线程，还要提防它晚归。片段等待 handler 不用轮询：它阻塞在一个闭锁上，取消与失权靠中断叫醒它，超时则由闹钟线程在到点时中断 handler、在到点加宽限之时放开闭锁。代价是每个执行型步骤多一个虚拟线程的启停，以及 handler 里的 `Thread.currentThread()` 与 Agent 函数不是同一个：上下文要靠参数传，不靠线程本地变量，这与 6.7 节一致。

**设计理由。** 不像 Temporal 的 Activity 那样要求 handler 主动调用心跳才能发现取消（调研 §3.1）：本设计的 handler 是普通函数，没有可以约定轮询的入口，所以运行时自己中断线程，并在步骤 API 的边界上兜底。AgentScope Durable、LangChain4j 都选择了不中断正在执行的工具（调研 §3.4）；本设计中断线程，因为不中断意味着取消一个跑了一半的循环要等到它自己结束。

### 6.6 并发步骤

`ctx.parallel` 的分支由运行时自己起线程，每分支一个虚拟线程，线程名 `ar-branch-` 加 `run_id` 前 8 位加分支序号。并发度用 `Semaphore` 限制在 `stepConcurrency`（默认 8）以内。分支里能调用的只有执行型步骤，等待型步骤在规划期就被拒绝。

分支线程不是片段线程，所以 6.7 节"步骤 API 只认片段线程"的规则要给它们留一个口子：`RunContext` 背后的执行状态维护着一个授权线程集合，进入 `parallel` 时把当前分支的线程加进去，分支结束时移除。不在集合里的线程调用步骤 API 抛 `IllegalStateException`。这是规则 D5 在运行时唯一能检测的部分：用户自起的线程拿到 `RunContext` 之后调不了任何步骤，除非把它交给 `parallel`。Go 版做不到这一点，因为 goroutine 没有身份。

片段线程在 `parallel` 返回之前等全部分支结束：各分支结束时把自己放进一个完成队列，片段线程逐个取出、在自己线程上写回执，等待期间它阻塞在队列上并卸载载体。`failFast` 开启时，第一个失败的回执提交之后，运行时对其余分支执行 6.5 节的两步取消，然后等它们退出；不响应中断的分支同样适用 `interruptGrace`，超时后 `parallel` 不再等它，这一支的回执由片段按超时或中断写出。并发度也由片段掌握：最多同时启动 `stepConcurrency` 个分支，一个分支结束或被放弃，下一个才启动，被放弃的分支不会一直占着名额。

**设计理由。** 不用 `StructuredTaskScope`：它在 JDK 27 及之前全是预览，API 在 25、26、27 三版连续变形，28 才转正，预览特性的 class 文件绑定单一版本，不能随库分发（调研 §2.3.3）。自己用 `Thread.ofVirtual()`、`Future` 和 `Semaphore` 搭，代码不到一百行，换来的是在 Java 21 到 27 上行为一致。

### 6.7 上下文传递

`RunContext` 是 Agent 函数的第一个参数，Agent 代码把它原样传给每个步骤调用。运行时不把运行上下文放进 `ThreadLocal`、`InheritableThreadLocal` 或 ScopedValue，有三个原因：

- 每个片段是一个新虚拟线程，线程本地的生命周期与片段相同，看似合适，但并发步骤的分支线程是另外的线程，线程本地不会自动跟过去。
- ScopedValue 的绑定只被子线程经 `StructuredTaskScope` 继承，用 `Thread.ofVirtual().start()` 起的分支拿不到（调研 §2.3.4）；而且在 Java 21 上它还是预览。
- JEP 444 明确提醒虚拟线程上线程本地变量的代价，并建议不要用它在线程间缓存昂贵资源（调研 §2.3.2）。

显式参数让"这次步骤调用属于哪个运行"在调用点上可见，也让 `parallel` 把上下文交给分支这件事变成一行代码。日志与追踪需要的 `run_id`、`step_seq`、`owner_epoch` 同样显式：运行时在片段与分支入口把它们作为键值放进日志事件，不依赖 MDC。MDC 由日志后端用线程本地实现，子线程不自动继承（调研 §3.5.8）。

### 6.8 关闭与排空

`Runtime.close()` 或 `Worker.close()` 按以下顺序关闭：

1. 停止新工作入口。认领循环、四个扫描器同时停止，不再领取新的运行，也不再发起新的扫描事务。认领数量从不超过空闲名额，所以不存在已认领却尚未开始的运行。
2. 排空。等正在执行的片段结束，最长 `drainTimeout`，默认 30 秒。排空期间心跳继续，这些运行的租约不会过期。
3. 中断。排空超时后仍有片段在执行，对它们执行 6.5 节的两步取消，再等最长 `interruptGrace`。这些未完成的运行停留在 `RUNNING`，租约在最后一次心跳之后的 `LeaseTTL` 内过期，由其它 worker 的回收器释放。
4. 关闭存储执行器与 `Store`。此刻不再有片段，可以安全关闭连接。

运行时不注册 JVM 关闭钩子。一个库不替宿主决定关闭流程；宿主在自己的关闭逻辑里调用 `close()`。排空的实现数着正在执行的片段：每个片段结束时从 worker 的在途表里除名，表空即排空完成；认领的名额也从这张表扣除。只构建、从未运行过的 worker 没有可排空的东西，`Runtime.close()` 不为它等待。

单 worker 的 SQLite 部署里，第 3 步之后没有人接管，直到进程重新启动；worker 启动时立即运行一次回收器，若停机时长已超过剩余租约则立即回收接管，若进程在几秒内快速重启、旧运行的 `lease_until` 尚未到期，则仍需等待剩余租约到期。

### 6.9 诊断

- **线程命名**：`ar-run-<id>`、`ar-branch-<id>-<n>`、`ar-db-<n>`、`ar-sched-<loop>`。`jcmd <pid> Thread.dump_to_file -format=json <file>` 在 JDK 21 上就有，用它导出全部线程，按名字前缀就能数出片段数、分支数和存储线程数（调研 §2.3.2）。不要解析它的 JSON 结构，格式在 25 到 27 之间一直在变。
- **JFR**：运行时定义自己的事件类（12.4 节），`ar.RunStarted` 到 `ar.RunTerminated` 之间可以按 `run_id` 串起一次片段的全部步骤。载体线程的行为则看 JVM 自己的事件。
- **不要指望 `jdk.VirtualThreadPinned` 发现 JDBC 占用**。前面说过，native 调用期间它不触发。要知道有多少片段在等数据库，看 `ar_store_wait_seconds` 这类运行时自己的指标。

**本章要点**

- 三类线程：片段跑虚拟线程，SQL 跑存储执行器上的平台线程，调度循环跑平台线程。虚拟线程不直接执行 SQL，因为在 JDK 21 上 JDBC 调用会占住载体线程，而且 JFR 看不见。
- 每个执行片段一个虚拟线程，五种结局，结束即归还名额；挂起的运行没有线程也没有栈。
- 控制信号是 `Error` 的子类，不带栈轨迹，在片段边界被接住；步骤 API 在信号抛出后进入关闭状态。
- 取消分两步：先置标志（步骤 API 入口检查），再中断线程（加速）；等满 `interruptGrace` 就放弃。
- 并发步骤自己管理分支线程，不用 `StructuredTaskScope`；只有授权线程能调用步骤 API。
- 上下文显式传参，不进线程本地；运行时不注册关闭钩子。

## 7. Agent 层与编程接口

### 7.1 编程模型

Agent 函数是一个普通的同步 Java 方法，签名是 `String run(RunContext ctx, String input)`，用 `Runtime.register` 按 `agent_type` 注册。现有代码里的 `Agent` 就是一个这样的函数式接口：

```java
// 现有：io.github.shangxinxiaolin.spool.api.Agent
@FunctionalInterface
public interface Agent {
    String run(RunContext ctx, String input);
}
```

它读起来是顺序代码，实际含义是一份可重放的脚本：运行每次被 worker 执行（首次启动、等待被解决、崩溃后接管）都从方法第一行重新运行，步骤 API 遇到已有记录时直接返回记录的结果，不执行 handler。没有注解，没有工作流类，不需要让 Agent 类实现任何接口：一个 lambda 就是一个 Agent。

方法里可以有循环、分支和保存在局部变量里的状态，这正是它和"调用一次、循环、返回"的函数运行器的区别所在。循环每转一圈产生新的步骤，步骤号只增不减；状态在重放时由已记录的步骤结果原样重建，所以运行时既不保存调用栈，也不需要一个显式的状态对象。与外界的三类交互都走步骤：读环境是工具或模型调用，等环境是定时器、信号和审批，改环境是工具或 effect。

**设计理由**（用重放代替恢复调用栈）：保证是 Agent 代码不需要线程调度器或可序列化的栈，可以用普通调试器单步，输入输出只需是 JSON 文本；代价是每次唤醒都要重跑方法开头的纯计算，历史越长重放越久，所以有 D1 到 D7 的约束（见 7.8 节）、5.3 节的记忆化和 7.6 节的续接。

**输入输出是 JSON 文本。** 步骤的输入与输出、Agent 函数的输入与输出都是 `String`，内容是 JSON。这是有意的取舍：

- 事件日志里保存的就是 JSON 文本，API 不做额外的对象映射，用户给什么就记什么。
- 运行时不需要绑定任何 JSON 库。Java 生态里 Jackson 2 与 3 并存，注解包相同但包名和默认值都不同（调研 §3.5.6），库替用户选一个就会与宿主的选择冲突。
- 需要类型安全的用户在应用侧做转换，或者使用可选的类型化层：`Codec<T>` 接口加几个泛型重载，由用户自己用任意 JSON 库实现。

应用的接入顺序：

```java
// 装配、注册、启动 worker、发起一次运行。这段代码由测试 QuickStartTest 原样运行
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

注册必须在 `Worker.run` 之前完成，因为 worker 只认领自己注册过的 `(agent_type, agent_version)`（见 9.1 节）。

模型输出不确定是预期内的：LLM 步骤的输出被记录为步骤结果，重放时返回当时的记录，所以依赖模型输出的分支在重放时走同一条路。下面是一个示意性的 Agent 函数，依次使用 LLM、审批和工具三种步骤：

```java
// Triage: draft a risk summary with the model, then create a ticket.
// Rules: pass ctx unchanged; let control signals and step errors propagate.
static String run(RunContext ctx, String input) throws ControlSignal {
    Draft draft = Draft.fromJson(ctx.llm(draftCall(input)));          // step 1: LLM

    if ("high".equals(draft.risk())) {                               // depends on model output, same on replay
        ApprovalOutcome decision = ctx.approval(new ApprovalRequest( // step 2: APPROVAL
                "Create high-risk ticket", draft.summary(), draft.toJson(), Duration.ofHours(24), List.of()));
        if (decision != ApprovalOutcome.APPROVED) {                  // Rejected, Expired or Cancelled
            return "{\"ticket\":null}";                              // no ticket, the run completes normally
        }
    }

    String ticket = ctx.tool("ticket.create", newTicketInput(input, draft)); // step 3: TOOL
    return "{\"ticket_id\":" + ticketField(ticket) + "}";
}
```

首次执行时三个步骤都是新领地：步骤 2 没有可用的决定，运行时在写 `STEP_WAITING` 的同一事务把运行置为 `SUSPENDED`，`ctx.approval` 抛出 `Suspended`，方法展开，虚拟线程结束。审批人调用 `Client.approve` 后，解决事务追加 `STEP_RESUMED` 并把运行置为 `PENDING`，worker 认领后从头重跑方法，步骤 1 和步骤 2 命中记录直接返回，只有步骤 3 真正执行。任一步骤抛出 `StepException` 而方法不捕获时，运行以 `FAILED` 结束，已完成的步骤保留回执。

### 7.2 步骤类型

| 步骤类型 | `RunContext` 方法 | 是否执行 handler | 记录的事件 | 是否挂起 | 默认幂等性 | 典型用途 |
|---|---|---|---|---|---|---|
| `LLM` | `llm` | 是，调用 `llm.Provider` | `STEP_SCHEDULED`，`STEP_COMPLETED` 或 `STEP_FAILED` | 否 | 可安全重试，输出只记录一次 | 模型推理、结构化输出、选择工具 |
| `TOOL` | `tool` | 是，调用 `ToolHandler` | 同上 | 否 | 不幂等，除非声明 `ToolOptions.idempotent` | 调用外部 API、检索、执行代码 |
| `EFFECT` | `effect` | 是，调用 `EffectHandler` | 同上 | 否 | 不幂等，除非声明 `EffectOptions.idempotent` | 进程内的外部读写，例如发邮件 |
| `SUB_AGENT` | `subAgent` | 否，由子运行执行 | `STEP_SCHEDULED` 与 `CHILD_STARTED` 同事务，然后 `STEP_WAITING`，子运行结束后 `STEP_RESUMED` | 是 | 天然幂等，子运行只创建一次 | 委派、分层 Agent、隔离上下文 |
| `TIMER` | `sleep`、`sleepUntil` | 否 | `STEP_SCHEDULED`、`STEP_WAITING`，到点后 `STEP_RESUMED` | 是 | 无副作用，不适用 | 延时、轮询间隔、定时唤醒 |
| `SIGNAL_WAIT` | `waitForSignal` | 否 | 同 `TIMER`；到达时已有未消费的信号，则在同一事务追加 `STEP_SCHEDULED` 与 `STEP_RESUMED` | 是，已有信号时否 | 无副作用，不适用 | 等外部事件、异步回调、人工输入 |
| `APPROVAL` | `approval` | 否 | 同 `TIMER`，决定后 `STEP_RESUMED` | 是 | 无副作用，不适用 | 人工审批门禁 |
| `sys.clock`（隐式） | `now` | 是，一种 `EFFECT` | 同 `LLM` | 否 | 幂等，只读 | 读取当前时间 |

步骤分两类：执行型（`LLM`、`TOOL`、`EFFECT`、`SUB_AGENT`）有 handler，日志先记意图再记回执；等待型（`TIMER`、`SIGNAL_WAIT`、`APPROVAL`）阻塞到解决结果被记录，不进入 `failed`，也不参与重试，超时对它们是一种解决结果。任何一次步骤 API 调用都按调用顺序占用一个 `step_seq`，等待型步骤和时钟步骤也不例外。另有三个容易混淆的名字：`parallel` 不是步骤类型，本身不占用 `step_seq`，各分支里的步骤在规划时按声明顺序取得编号（见 5.9 节）；`txEffect` 是 `EFFECT` 的特例，函数体与回执同事务提交（计划于 M4）；重试不是步骤类型，失败后的退避是一行 kind 为 `retry` 的定时器（见 9.3 节）。

### 7.3 API 参考

运行时与控制面（包 `api`）：

| 名称 | 说明 |
|---|---|
| `Runtime.create(Options)` | 创建运行时。数据库的 schema 版本与构建携带的不一致时拒绝启动；迁移是调用方的显式步骤 |
| `Options` | `store`、`defaultStepRetry`、`defaultDriftPolicy`、`maxPayloadBytes`、`recordStepInput`、`leaseTtl`、`heartbeatInterval`、`pollInterval`、`timerPollInterval`、`interruptGrace`；默认值与 5.6 节、9.1 节一致。可选的 `tokenSink`、`listener`、`cipher` 随流式输出、监听器与加密一起提供，当前版本没有 |
| `Runtime.register(agentType, agent, RegisterOptions)` | 注册一个 `agent_type` 的 Agent 函数 |
| `RegisterOptions` | `version`（必填）、`acceptsVersions`、`queue`、`defaultRetry`、`defaultDriftPolicy` |
| `Runtime.registerTool(name, handler, ToolOptions)` | 注册工具 handler，供 `ctx.tool` 按 `name` 调用 |
| `ToolOptions` | `version`（必填，进入指纹）、`idempotent`、`timeout`、`retry`、`requireApproval` |
| `Runtime.registerProvider(Provider)` | 注册模型提供方，供 `LlmCall.provider` 按名引用 |
| `StepContext` | handler 收到的上下文：`runId()`、`stepSeq()`、`idempotencyKey()`、`attempt()` |
| `ToolHandler`、`EffectHandler` | `String handle(StepContext ctx, String input)`，输入输出是 JSON 文本 |
| `Runtime.start(RunOptions)` | 创建一次运行，初始状态 `PENDING`，返回 `RunHandle` |
| `RunOptions` | `agentType`（必填）、`input`、`id`、`idempotencyKey`、`sessionId`、`timeout`、`maxSteps`、`maxTokens`、`priority`、`metadata` |
| `RunHandle` | `id()` 与 `get()` |
| `Runtime.newWorker(WorkerOptions)` | 创建 worker。它随 `run()` 才开始认领，不在创建时启动 |
| `WorkerOptions` | `id`（必填）、`concurrency`、`stepConcurrency`、`queues`、`drainTimeout` |
| `Worker.run()`、`Worker.close()` | `run()` 在调用线程上阻塞到停止并排空，该线程须是平台线程；`close()` 请求停止并立即返回 |
| `Runtime.Client` | 控制面，下列方法都不需要租约 |
| `Client.get`、`Client.await` | 读取运行；`await` 阻塞到运行进入终态或超时，调用方超时不取消运行 |
| `Client.events(runId, afterSeq, limit)` | 按 `afterSeq` 之后读取事件，支持断点 |
| `Client.listRuns(RunFilter)`、`Client.listPendingApprovals(limit)`、`Client.listPendingTimers(runId)` | 列出运行、等待中的审批与运行尚未触发的定时器 |
| `Client.signal(runId, signalId, name, payload)` | 发送命名信号；重试时复用同一个 `signalId` |
| `Client.cancel(runId, actor, reason)` | 请求取消运行 |
| `Client.approve`、`Client.reject` | 记录审批决定，带 actor 与 reason |

步骤 API（`RunContext` 上的方法，都不带 `throws` 子句，业务失败抛 `StepException`，控制流抛 `ControlSignal`）：

| 名称 | 说明 |
|---|---|
| `String llm(LlmCall call)` | 执行一次模型调用并记忆化输出 |
| `String tool(String name, String input)` | 调用已注册的工具；工具配置了 `requireApproval` 时，执行前自动插入 `APPROVAL` 步骤并等待批准 |
| `String effect(String name, EffectHandler handler, EffectOptions options)` | 执行一段进程内副作用 |
| `void txEffect(String name, TxEffect action)` | 函数体拿到 `Tx`，与回执同事务提交（计划于 M4） |
| `void sleep(Duration d)`、`void sleepUntil(Instant t)` | 持久延时 |
| `String waitForSignal(String name, WaitOptions options)` | 等待命名信号，可带超时；返回信号载荷，超时抛 `StepException`（kind 为 `Timeout`，code 为 `wait_timeout`） |
| `ApprovalOutcome approval(ApprovalRequest request)` | 等待人工审批 |
| `String subAgent(String agentType, String input, SubAgentOptions options)` | 以子运行执行另一个 Agent |
| `<T> List<T> parallel(ParallelOptions options, Branch... branches)` | 并发执行多个分支，结果按声明顺序回填 |
| `Instant now()` | 隐式 `EFFECT` 步骤 `sys.clock`：读一次数据库时间并记录，重放返回记录值 |
| `boolean patch(String patchId)` | 代码演进用的一次性分支标记，首次求值记录 `PATCH_MARKER`（见 5.11 节） |
| `void continueAsNew(String newInput)` | 请求以新输入开启后继运行，抛出 `ContinueAsNew`，必须让它传播 |
| `String runId()` | 返回当前 `run_id` |
| `boolean isReplaying()` | 当前片段是否处于重放阶段，只用于去重副作用，业务逻辑不得依赖 |

`RunContext` 上除 `txEffect` 外的方法均已实现；上表定义行为，具体签名以实现为准。

辅助类型（包 `api.error` 与 `llm`）：

| 名称 | 说明 |
|---|---|
| `ControlSignal`、`Suspended`、`Cancelled`、`ContinueAsNew` | 控制信号，`Error` 的子类，必须原样传播（6.4 节） |
| `StepException` | 步骤或运行的失败，带 `kind()` 与 `code()`，与 `STEP_FAILED` 载荷的 `error{kind, code, message}` 对应 |
| `ErrorKind` | 八种错误种类，线上取值与 Go 版一致 |
| `RetryPolicy` | `maxAttempts`、`initialInterval`、`backoffCoefficient`、`maxInterval` |
| `DriftPolicy` | `mode`（`FAIL`、`WARN`、`ALLOW`）与 `allow` 列表 |
| `StoreException`、`LeaseLostException`、`RunNotFoundException` | 存储层异常，后两者是前者的子类型语义，Agent 代码不处理 |
| `llm.Provider` | `String name()`、`String complete(LlmRequest request)`；由应用实现，OpenAI 兼容适配器尚未提供 |
| `llm.TokenSink` | 计划中的令牌流接收接口，由 `Options.tokenSink` 注入（见 7.7 节）；当前版本没有 |

### 7.4 错误与重试

步骤失败时，运行时先判定错误种类，再按种类、幂等性与重试策略决定是安排重试，还是把错误交给 Agent 代码。种类共八种，默认只有 `Transient` 和 `Timeout` 可重试（且对未声明幂等的 `TOOL` 与 `EFFECT`，`Timeout` 默认不重试，避免外部副作用在超时后仍在执行而静默重复）。

| 错误种类 | 是否可重试 | 典型来源 | Agent 代码应如何处理 |
|---|---|---|---|
| `Transient` | 是（默认） | 限流、5xx、连接失败等瞬时故障，由 LLM 适配器或 handler 报告 | 重试耗尽后上抛，或走备选分支 |
| `Permanent` | 否 | 业务错误、认证失败；handler 抛出的未分类异常或 `Error` | 能补救则走备选分支，否则上抛 |
| `Validation` | 否 | 输入或输出不满足 schema；载荷超过 `maxPayloadBytes`；子运行调用 `continueAsNew`；超过 `maxSteps` 或 `maxTokens`（`budget_exceeded`） | 当作编程错误或硬预算熔断，修正后发起新的运行 |
| `Timeout` | 是（`LLM` 及幂等的 `TOOL`、`EFFECT` 默认；非幂等默认否） | 步骤级超时到期；等待信号超时；子运行超时 | 重试耗尽后上抛，按需调整超时 |
| `Cancelled` | 否 | 取消请求到达 | 不会抛给 Agent 代码，步骤 API 这时抛的是控制信号 |
| `Nondeterministic` | 否 | 重放时种类、名称或步骤数量与记录不一致；吞掉挂起 | 按 7.8 节的检查清单修正代码 |
| `Drift` | 否 | 指纹不一致且漂移策略为 `FAIL` | 上抛；部署兼容代码或修改策略后发起新的运行 |
| `OutcomeUnknown` | 否 | 非幂等 `TOOL` 或 `EFFECT` 的意图已记录而回执缺失 | 先用只读步骤对账，不得直接重试原步骤 |

**异常怎样归类。** handler 向运行时交回三种东西：

| handler 抛出 | 运行时的归类 |
|---|---|
| `StepException` | 用它自带的 kind 与 code |
| `InterruptedException`、`ClosedByInterruptException`，且运行已被取消或步骤已超时 | 取消：控制信号 `Cancelled`；超时：`Timeout`（6.5 节） |
| `InterruptedException`，既没取消也没超时 | `Transient`，code 为 `interrupted` |
| 其它 `RuntimeException` | `Permanent`，code 为 `unhandled` |
| `Error`（控制信号除外） | `Permanent`，code 为 `error.` 加类的简单名；`OutOfMemoryError` 例外，见下 |

Agent 函数顶层未被捕获的 `Error` 在片段边界被接住，运行时尽力写一次带栅栏的 `RUN_FAILED`（kind 为 `Permanent`，code 为 `error.` 加类名），写不进去就让运行留在 `RUNNING` 等待接管，接管后重放会在同一步再失败一次；然后把这个 `Error` 交给线程的未捕获异常处理器并结束片段。`OutOfMemoryError` 不做任何包装：写终态事务本身可能分配内存失败，运行时直接让它传播。

步骤 API 交给 Agent 代码的失败分三类：

- 控制信号：`Suspended`、`Cancelled`、`ContinueAsNew`。它们不是失败，必须原样传播。
- 重放错误：`Nondeterministic`、`Drift`。运行已无法继续，原样上抛，运行以 `FAILED` 结束。
- 未决意图与 handler 的最终错误：都是 `StepException`，用 `kind()` 与 `code()` 区分。

Agent 代码按失败原因分支时依据 `kind()` 与 `code()`：重放时错误由日志重建，handler 在异常里附加的任何对象（自定义的异常类、原因链）都不会被保留。运行时自己定义的异常子类（例如 `OutcomeUnknownException`）与种类一一对应，重放时按种类重建同一个子类，所以对它们用 `instanceof` 是安全的；对 handler 自定义的异常类型用 `instanceof` 则不安全，首次执行与重放会得到不同的结果。

```java
// 示意：Agent 代码对各类失败的典型处理
String result;
try {
    result = ctx.tool("search", query);
} catch (OutcomeUnknownException e) {           // 运行时定义的子类，重放时按 kind 重建
    result = reconcile(ctx, query);             // read-only steps first, then decide
} catch (StepException e) {
    if (e.kind() == ErrorKind.TRANSIENT) {
        result = fromCache(query);              // fallback branch; same branch on replay
    } else {
        throw e;                                // the run ends FAILED with this error
    }
}
```

重试策略是 `RetryPolicy`，四个字段：`maxAttempts`（含首次在内的总尝试次数上限，默认 3）、`initialInterval`（默认 1 秒）、`backoffCoefficient`（默认 2.0）、`maxInterval`（默认 30 秒）。取值优先级是步骤级（`ToolOptions.retry`、`EffectOptions.retry`）高于 Agent 级（`RegisterOptions.defaultRetry`），再高于运行时级（`Options.defaultStepRetry`），空值逐项回退；`LLM` 步骤没有步骤级策略，使用后两级。`maxAttempts` 为 1 表示不重试。

**默认策略是为短暂抖动设的。** 3 次尝试、最长 30 秒的退避，撑不过一次持续几分钟的限流：策略耗尽后运行以 `FAILED` 结束，已完成的步骤留在日志里，却不能从这个断点续跑，重新发起是一次从头开始的运行（缺口见 14.1 节）。面对可以预见的限流有两种写法，都不需要改运行时：按限流的节奏配置策略，例如 10 次尝试、退避上限 1 分钟，退避等待是持久的，进程重启也不丢；或者在 Agent 代码里捕获 `Transient` 错误，`ctx.sleep` 之后再试。把限流识别成 `Transient` 是模型适配器的职责。两种结局各有栅栏把关，见 13.6 节的 G-04 与 G-05。

重试退避、持久化 `retry` 定时器与重放唤醒的完整机制定义在 9.3 节。从 Agent 代码视角只需掌握两点：安排重试期间步骤转入 `waiting`（`wait_kind = 'retry'`）、运行置为 `SUSPENDED`，步骤 API 这时抛出的是 `Suspended`；重试耗尽或遇到不可重试错误时，步骤置为 `failed`、`StepException` 抛给 Agent 代码，运行保持 `RUNNING`，此后每次重放该步骤都抛出同一个错误。运行级没有自动重试：`FAILED` 是终态，重新发起是一次新的运行。

**设计理由**（重试走持久定时器，耗尽后把错误交给 Agent 代码）：保证是退避期间运行不占线程（P3），进程重启或长时间退避不会丢失重试，每次尝试都有 `STEP_FAILED` 可审计；代价是每次重试多出一次定时器触发、一次重新认领、一次完整重放和一次新一轮意图事务，尝试之间的间隔受定时器扫描间隔加轮询间隔约束。

### 7.5 子 Agent

`ctx.subAgent(agentType, input, options)` 把另一个已注册的 Agent 函数作为一次独立的运行来执行。父运行到达这个调用时，运行时在一个带栅栏的意图事务里完成五件事：追加 `STEP_SCHEDULED`（kind 为 `SUB_AGENT`，指纹含子 `agent_type`、子 Agent 版本和输入 schema 哈希）；生成 `child_run_id` 并插入子运行行，状态 `PENDING`，`parent_run_id` 指向父运行，`root_run_id` 指向最外层的运行；追加 `CHILD_STARTED`，载荷为 `child_run_id`；追加 `STEP_WAITING`，`wait_kind = child`，`waiter_id = child_run_id`，并把父步骤置为 `waiting`；把父运行置为 `SUSPENDED`。事务提交后步骤 API 抛出 `Suspended`，Agent 函数展开，父运行不再占线程。子运行从此是一次普通的运行：有自己的日志、租约、重试和等待，可以被任何注册了对应 `(agent_type, agent_version)` 的 worker 认领，也可以再启动下一层子 Agent。它进入子 Agent 所注册的队列，继承父运行的 `session_id`、优先级与 `max_steps`、`max_tokens`，不继承幂等键与 `metadata`。v1 不允许子运行（`parent_run_id IS NOT NULL`）调用 `continueAsNew`（见 7.6 节），因此子运行只能以 `COMPLETED`、`FAILED` 或 `CANCELLED` 结束。

```mermaid
flowchart TD
  A["父运行调用 ctx.subAgent"] --> B["意图事务：STEP_SCHEDULED、子运行行、CHILD_STARTED、STEP_WAITING、父运行 SUSPENDED"]
  B --> C["步骤 API 抛出 Suspended，父运行不占线程"]
  C --> D["子运行被任一 worker 认领并执行"]
  D --> E["子运行终态事务：RUN_COMPLETED"]
  D --> F["子运行终态事务：RUN_FAILED 或 RUN_CANCELLED"]
  E --> G["同一事务（先子后父）：STEP_RESUMED 含输出、父步骤 succeeded；父运行若 SUSPENDED 则置 PENDING"]
  F --> H["同一事务（先子后父）：STEP_RESUMED 含错误、父步骤 succeeded；父运行若 SUSPENDED 则置 PENDING"]
  G --> I["父运行被重新认领并重放，ctx.subAgent 返回子输出"]
  H --> J["父运行被重新认领并重放，ctx.subAgent 抛出子错误"]
```

子运行结束时，它的终态事务在锁住子运行行并写完自己的结束事件和状态之后，再锁父运行行（始终遵守先子后父的锁序，见 8.3 节）并执行两步解耦的条件更新（对父日志的写入 `writer_epoch` 为 0，不需要父运行的租约）：

1. 解决父步骤：只要父运行处于非终态且父步骤仍为 `waiting`，追加 `STEP_RESUMED`（载荷携带子运行终态、`output` 或 `error`），并把父步骤置为 `succeeded`。
2. 唤醒父运行：仅当父运行 `status = 'SUSPENDED'` 时，将其置为 `PENDING` 且 `wakeup_at = db_now()`。

父运行已进入终态时两步都是空操作。两步解耦确保了在 `parallel` 并发多个 `SUB_AGENT` 时，即使某个子运行恰好在父运行短暂处于 `RUNNING` 重放期间完成，父步骤也能被正常解决，而不会破坏正在执行的父运行或丢失唤醒（父运行随后若尝试把自己置回 `SUSPENDED`，挂起事务在持锁下会复检目标步骤状态，发现已解决则继续执行，见 5.3 节）。父运行被认领时追加 `RUN_RECOVERED`，从头重放，到该步骤时命中记录：`ctx.subAgent` 读取 `STEP_RESUMED` 的载荷，子运行为 `COMPLETED` 时返回子输出，为 `FAILED` 或 `CANCELLED` 时抛出对应的子错误，不再创建子运行。

子运行的失败原样交给父运行的 Agent 代码：错误种类、代码和消息都与子运行结束时的 `RUN_FAILED` 一致，例如子运行超过 `SubAgentOptions.timeout` 时种类为 `Timeout`。运行时不自动重试失败的子运行：`FAILED` 是子运行的终态，父步骤已记录该结果，每次重放都抛出同一个错误。需要再试一次的 Agent 代码应发起新的 `ctx.subAgent` 调用，那是一个新的步骤和一个新的子运行。

崩溃不会孤儿化或重复创建子运行。父 worker 在意图事务提交前崩溃，什么都没有记录，重放时该步骤是新领地，照常创建子运行；提交后崩溃，重放时该步骤是 `waiting`，`waiter_id` 里记着 `child_run_id`：子运行尚未结束就再次挂起，已经结束就直接返回结果。子运行的 worker 崩溃则按普通的租约过期处理（见 5.7 节），父运行不受影响。

`SubAgentOptions.timeout` 写入子运行的 `deadline_at`，由截止扫描器处理：超时的子运行以 `RUN_FAILED`（kind 为 `Timeout`）结束，并在同一事务内按上述逻辑解决父步骤（见 9.2 节）。父运行被取消，或因运行级超时被结束时，它的结束事务按 `run_id` 排序锁住全部直接未终态子运行行后，将取消级联给每个直接子运行：对从未被认领（`attempt = 0`）的子运行，在同一事务内直接追加 `RUN_CANCELLED`（`writer_epoch = 0`）并置为 `CANCELLED`；对已被认领过（`attempt > 0`）的子运行，追加 `RUN_CANCEL_REQUESTED`、置 `cancel_requested`，若其处于 `SUSPENDED` 则置为 `PENDING` 且 `wakeup_at = db_now()`。正在执行的子运行在下一次带栅栏的写入或心跳时察觉（默认 10 秒内），步骤 API 抛出 `Cancelled`，子运行以 `RUN_CANCELLED` 结束。级联在每个事务中只向下一层传递，由子运行自己的结束事务继续向孙运行级联，以保持单层、无死锁的锁序。

**设计理由**（子 Agent 是独立的运行，而不是进程内的函数调用）：保证是子运行有自己的日志、租约和恢复流程，父运行等待期间不占线程（P3），崩溃不会孤儿化或重复创建子运行，子运行的输出和错误都能用 `arctl runs get` 查看；代价是子运行结束后父运行要完整重放一次才能取回结果，父子之间通过数据库事务而不是内存传值，子输出的大小受 `maxPayloadBytes` 约束，失败的子运行不会被自动重试。

### 7.6 长运行与续接

运行的成本随已记录步骤的数量增长：每次被重新认领，Agent 函数都要从头重放一遍。目标值是每个已记录步骤的命中开销不高于 1 毫秒，10,000 步历史的恢复 p99 不高于 2 秒（见 13.4 节）。

`maxEventsPerRun` 是软上限，默认 100,000：超过时运行时只升指标，用来发现失控的运行，不会让运行失败。为防止 LLM 陷入无限工具调用循环造成费用失控，`RunOptions` 提供两个硬预算上限：`maxSteps`（最大步骤数）与 `maxTokens`（累计模型输入输出 Token 上限）。任一硬上限触发时，执行器终止当前运行，追加 `RUN_FAILED`（错误种类 `Validation`、代码 `budget_exceeded`），不重试；需要可控继续的长循环应通过 `ctx.continueAsNew` 显式分段。当前版本只强制 `maxSteps`：`maxTokens` 已随运行记录（迁移 003），但 `Provider` 接口还不报告用量，等它报告之后再强制。

`ctx.continueAsNew(newInput)` 用于顶层运行的无界循环：Agent 函数在合适的时机调用它，它抛出的 `ContinueAsNew` 必须一路传播到执行器。调用时先校验两项前置条件：若当前运行是子运行（`parent_run_id IS NOT NULL`），v1 不允许子运行续接（避免父步骤 `waiter_id` 跨运行改绑的复杂度），抛出 `StepException`（kind 为 `Validation`，code 为 `continue_as_new_in_child`）；若序列化后的 `newInput` 超过 `maxPayloadBytes`，抛出 `PayloadTooLargeException`。前置校验通过后，执行器的结束事务在一个事务内完成三件事：

1. 创建后继运行，状态 `PENDING`，输入为 `newInput`，`continued_from_run_id` 指向当前运行；继承当前运行的 `agent_type`、`agent_version`、`queue_name`、`namespace`、`session_id`、`priority` 与 `metadata`；`idempotency_key` 置为空（避免命中唯一索引冲突）；原运行若设置了 `RunOptions.timeout`，后继运行从当前时刻起按原超时时长重新计算 `deadline_at`。
2. 追加 `RUN_CONTINUED`，载荷为 `successor_run_id`。
3. 把当前运行置为终态 `CONTINUED`。

三者同事务提交，所以崩溃不会产生两个后继，也不会出现没有后继的 `CONTINUED`。

续接与其他结束方式的竞争由同一个带栅栏的结束事务裁决：

- 取消。结束事务在锁住的运行行上读到 `cancel_requested` 为真时，不创建后继，当前运行以 `CANCELLED` 结束。
- 运行级截止时间。截止扫描器先提交，当前运行已是 `FAILED`，结束事务因状态不再是 `RUNNING` 被栅栏拒绝，不创建后继。
- 租约丢失。结束事务被栅栏拒绝，什么都不写；接管者重放时会再次到达同一个 `ctx.continueAsNew` 调用。

`CONTINUED` 是终态：当前运行的投影从此冻结，不再被认领或重放。`Client.await` 等待旧 `run_id` 时，在运行进入 `CONTINUED` 后立即返回该终态（不自动跟随后继运行），调用方如需等待后继结果，应从 `RUN_CONTINUED` 事件取 `successor_run_id` 继续等待。后继运行是一次全新的运行，有自己的日志、租约与重试。需要查看整条链路时，沿 `continued_from_run_id` 回溯。

多轮会话的建议做法：每一轮对话是一次独立的运行，`RunOptions.sessionId` 相同，上一轮的输出由应用并入下一轮的输入。这样单次运行的历史长度等于一轮对话的步数，不需要续接。只有在单个顶层运行内部循环时，例如持续监控或长研究任务，才用续接。

**设计理由**（用新运行而不是压缩历史来控制长度）：保证是日志永远只追加，不需要"快照加截断"这类会破坏 `fold(events) == projection` 的操作；代价是跨续接的状态只能通过 `newInput` 传递，受 `maxPayloadBytes` 约束，调用方要靠 `sessionId` 或 `continued_from_run_id` 自己把链路串起来。

### 7.7 流式输出

流式输出分三条通道，只有结果与事件流是持久化的。结果与事件流已实现；令牌流还没有，它依赖 `Provider` 以流的方式返回增量。

**令牌流**（尚未实现）。运行时通过 `Options.tokenSink` 向外推送令牌流，避免在 `LlmCall` 里混入函数字段。它是尽力而为的：令牌只在步骤首次执行时产生，不写事件日志，重放时不会重放；worker 在步骤中途崩溃，已推送的令牌就丢了；恢复后这个 `LLM` 步骤重新执行，因为模型调用可以安全重试，令牌会重新生成一遍。下游要把令牌流当作可替换的草稿，按 `run_id` 与 `step_seq` 识别同一次步骤，后到的版本覆盖先前的版本。`TokenSink` 的实现在片段线程上被调用，不得阻塞。

**结果。** 模型调用结束后，结构化的最终结果作为 `STEP_COMPLETED` 的输出写入日志。这是重放时返回给 Agent 函数的东西，也是 `Client.get` 最终读到的运行输出的来源。

**事件流。** `Client.events(runId, afterSeq)` 从 `afterSeq` 之后读取该运行的事件日志，只包含持久化事件，不包含 LLM 令牌；v1 用 `Options.pollInterval` 周期轮询，读到该运行的任意终态事件后调用方自行结束。需要向用户展示进度的界面应订阅事件流：事件是持久化的，断线后可按 `seq` 续传；重放本身不产生事件，不会出现重复的进度条目。跟踪日志尾部的阻塞式 `Client.stream` 留到 v1.1。

**设计理由**（令牌不写日志，结果与事件写日志）：保证是最终结果持久且可重放，令牌路径没有额外的写事务，不拖慢步骤；代价是令牌可能丢失或重复，界面层与跨进程转发必须由应用自行处理，运行时不承诺令牌流的完整性。

### 7.8 编程约束检查清单

下表把 5.4 节的确定性规则（D1 到 D7）与三条 API 使用约束（C1 到 C3）翻译成可逐条核对的做法。运行时只能检测其中一部分；标为"否"的行靠代码评审和这张清单把关。

| 约束 | 违反时的现象 | 运行时是否检测 | 修正方法 |
|---|---|---|---|
| D1 只通过步骤 API 产生副作用 | 直接发请求、写文件、改静态字段；重放时副作用重复执行，日志里却没有记录 | 否 | 把调用包进 `ctx.tool`、`ctx.effect` 或 `ctx.txEffect` |
| D2 步骤的种类、名称与顺序可以重放 | 旧运行在新代码上重放时出现插步、删步、换序、改名或步骤数变少 | 是，按 `Nondeterministic` 失败 | 用 `ctx.patch` 标记一次性分支，或提升版本并让旧运行留在旧版本 |
| D3 不直接读时间、随机数、环境变量、文件、网络 | 重放时走了不同分支，稍后表现为步骤顺序或种类不一致 | 否，只捕获后续的不一致 | 时间用 `ctx.now`；随机性、配置与外部数据通过步骤取得 |
| D4 步骤之间只有廉价的无副作用计算 | 每次唤醒的重放时间变长 | 否 | 把重计算移进 `EFFECT` 步骤，让结果可记忆化 |
| D5 不自起线程，不用 `CompletableFuture`、执行器、锁 | 自起线程里的步骤调用抛 `IllegalStateException`；绕过检查的争用可能让步骤编号错乱 | 部分：非授权线程调用步骤 API 会被拒绝 | 用 `ctx.parallel` |
| D6 不吞掉控制信号 | `catch (Throwable t)` 后照常返回：吞掉挂起使运行以 `suspend_swallowed` 失败；吞掉取消则输出被丢弃 | 是 | 不要捕获 `Throwable`；需要捕获时先 `if (t instanceof ControlSignal) throw (ControlSignal) t;` |
| D7 `kind` 与 `name` 一经上线不改 | 旧运行重放时按 `Nondeterministic` 失败 | 是 | 契约变化时换 `name` 或提升版本号，旧运行钉在旧版本 |
| C1 把 `ctx` 原样传给步骤 API，不派生超时或取消 | 用自己包了一层的上下文调用步骤，行为没有定义 | 否 | 步骤级超时用 `ToolOptions.timeout`、`EffectOptions.timeout`，运行级超时用 `RunOptions.timeout` |
| C2 分支只依据记录下来的字段 | 对 handler 自定义的异常类用 `instanceof`，首次执行与重放的结果不同 | 否 | 只依据 `kind()` 与 `code()` 分支，或只对运行时定义的异常子类用 `instanceof` |
| C3 输入输出是合法的 JSON 文本且不超过 `maxPayloadBytes` | 调度或启动时抛 `Validation` 错误，载荷过大时抛 `PayloadTooLargeException` | 是 | 拆分载荷，或按 8.5 节处理大对象；多轮对话上下文默认只存摘要 |

上线前的两道机械检查能拦住大部分问题：重放确定性测试用旧日志跑新代码（见 13.1 节），发布前对在途运行执行 `arctl runs replay --dry-run`（见 5.11 节）。v1.1 计划再提供一个可选的静态检查器：按 Temporal Java `temporal-workflowcheck` 的做法，用字节码扫描找出 Agent 函数及其可达代码里对 `Instant.now`、`System.nanoTime`、`Thread.sleep`、`Executors`、`CompletableFuture` 的直接调用（调研 §3.1）。它只报告、不阻断，因为误报需要人来判断。

**本章要点**

- Agent 函数是普通的同步 Java 方法，靠重放而不是恢复调用栈来续跑；输入输出是 JSON 文本，运行时不绑定 JSON 库。
- 八种步骤类型里四种执行 handler，三种只等待；每次调用占用一个 `step_seq`。步骤 API 就是 `RunContext` 上的方法。
- 控制信号必须原样传播；handler 的最终错误按 `kind()` 与 `code()` 分支；重放时只保留种类、代码和消息。
- 重试走持久定时器：退避期间步骤处于 `waiting`、运行处于 `SUSPENDED`，不占线程；非幂等工具默认不重试 `Timeout`。
- 子 Agent 是独立的运行（v1 禁止子运行续接），父步骤解决与父运行唤醒解耦；顶层无界循环用续接；令牌流不持久化，结果与事件流持久化。

## 8. 存储设计

存储层把 5.1 节的协议落到 SQLite 或 PostgreSQL 上。两种方言共用同一个接口和同一套一致性测试，差别只在 8.3 节与 8.4 节列出的类型与加锁手段上。

### 8.1 存储抽象

`Store` 是运行时与数据库之间的唯一边界。现有接口的方法名是固定的，参数与返回类型以实现为准：

```java
// io.github.shangxinxiaolin.spool.store.Store（节选）
public interface Store extends AutoCloseable {
    void migrate();                                              // 8.6 节，显式调用
    int schemaVersion();                                         // 0 表示空库
    int supportedSchemaVersion();                                // 本构建携带的版本
    Run createRun(Run run);                                      // 插入 PENDING 行，幂等键冲突返回已有运行
    Run getRun(String runId);
    Instant clock();                                             // 数据库时钟
    List<Run> listRuns(RunFilter filter);
    List<Run> claimNext(ClaimQuery query);                       // F4，按单队列批量认领
    void heartbeat(String runId, String ownerId, long epoch, Duration ttl);   // F3
    Projection loadJournal(String runId);                        // 一次读取
    List<Event> listEvents(String runId, long afterSeq, int limit);
    void withRun(String runId, String ownerId, long epoch, TxAction action);           // F1
    void withSuspendedRun(String runId, String ownerId, long epoch, TxAction action); // 见下
    void addSignal(String runId, Signal signal);                 // 控制面，writer_epoch = 0
    boolean resolveApproval(String runId, String approvalId, Decision decision);
    void requestCancel(String runId, String actor, String reason);
    int fireDueTimers(int limit);                                // 到期判断用数据库时钟
    int enforceDeadlines(int limit);
    int releaseExpiredLeases(int limit);
    List<Approval> listPendingApprovals(int limit);
    List<Timer> listPendingTimers(String runId);
}
```

`Tx` 上有 `now()`、`run()`、`append`、`step(int)`、`upsertStepResult`、`createTimer`、`createApproval`、`findUnconsumedSignal`、`consumeSignal`、`createChildRun`、`insertRun`、`suspend`、`complete`、`fail`、`cancel`、`continueAsNew`。它刻意没有任何需要再访问数据库的读取方法。

接口的几条约定：

- **`withRun` 是执行器写入的唯一入口。** 它锁定运行行后按 F1 与 F5 校验所有者、纪元、状态及租约有效期；不满足则抛 `LeaseLostException`，不进入回调。回调抛出异常也整体回滚。唯一的例外是 `withSuspendedRun`：挂起它的那个片段在函数吞掉挂起信号时，仍然可以结束这个运行，条件是所有者与纪元不变且状态为 `SUSPENDED`（见 5.3 节）。
- **`Tx` 只在回调期间有效。** 回调返回或抛出时，实现必须把句柄置为失效；之后再调用它的任何方法抛 `IllegalStateException`。这条约定要由实现强制，不能只写在 Javadoc 里：失效的句柄如果还能写，就等于绕过了栅栏。
- **`addSignal`、`resolveApproval`、`requestCancel` 不需要租约**，追加的事件 `writer_epoch = 0`，并且不改写已有回执与执行型步骤的结果（F2）；它们对等待中步骤的带条件解决不在此列（见 5.10 节）。
- **`loadJournal` 是执行开始时的唯一一次读**：在同一个一致性快照里取回运行行与全部 `step_results` 行，不解析事件。
- **到期类方法不接收 worker 的时间**，SQL 内部使用数据库时钟。
- **回调内不得再调用 `Store`**（6.3 节）。

一致性测试套件 `StoreConformance` 位于测试源码的 `store.conformance` 包，`SqliteStoreTest` 与 `PostgresStoreTest` 各继承它一次，于是同一组用例在两种方言上各跑一遍。它只通过 `Store` 接口访问后端，覆盖：行的插入、默认值与幂等键；JSON 文本原样往返；不是 JSON 的内容被拒；认领、排序与 `RUN_STARTED` / `RUN_RECOVERED`；挂起之后只有挂起它的所有者能结束运行；租约回收与纪元递增；心跳不给过期的租约续期；栅栏拒绝过期的所有者且不运行回调；回执与事件同一事务提交，回调抛出则全部回滚；`Tx` 句柄在回调之外失效；定时器到点后解决等待并唤醒运行。

只有在多个事务真正交错时才会暴露的性质，放在 PostgreSQL 专属的 `PostgresStoreConcurrencyTest` 里。SQLite 上一次只有一个写事务，这些结论在那里是构造出来的，不是测出来的：多 worker 并发认领不共享运行（S-22）；信号投递与等待创建同时发生，运行不会挂在信号旁边，去掉投递时的行锁第一轮就复现；子运行结束与父运行取消同时发生，两个事务都完成；心跳与回收同时碰上一个到期的租约，恰好一方得手；两个进程同时迁移，后者等前者。运行时的端到端场景另通过 `-Dspool.test.store=postgres` 在 PostgreSQL 上再跑一遍（13.1 节）。任何一方的实现都必须通过整套测试才算符合契约。

| 能力 | SQLite | PostgreSQL |
|---|---|---|
| 版本要求 | 3.42 及以上（`unixepoch('subsec')`），开 WAL | 14 及以上，生产用受支持版本；数据库编码必须是 `UTF8` |
| JSON 列 | `TEXT`，存 JSON 文本，带 `json_valid` 检查 | `JSON`：同样校验合法性，但原样保存文本 |
| JSON 参数 | `?` | `?::json`，文本参数由服务器按 JSON 读入 |
| 布尔列 | `INTEGER`，取 0 或 1 | `BOOLEAN` |
| 时间戳 | `INTEGER`，UTC epoch 毫秒 | `BIGINT`，UTC epoch 毫秒 |
| 数据库时钟 | `CAST(unixepoch('subsec') * 1000 AS INTEGER)` | 截断到毫秒的 `clock_timestamp()` |
| 行锁 | 没有 `FOR UPDATE`，靠 `BEGIN IMMEDIATE` 的库级写锁 | `SELECT ... FOR UPDATE` |
| 并发认领 | 串行，一次一个 worker | `FOR UPDATE SKIP LOCKED`，多 worker 并行 |
| 迁移互斥 | `BEGIN IMMEDIATE` | 事务级咨询锁 |
| 连接 | 进程内一条 | HikariCP 连接池 |
| 通知 | 无，只有轮询 | `LISTEN` 与 `NOTIFY`，v1.1 优化 |
| 适用部署 | 单进程，单 worker | 多 worker 横向扩展 |

**设计理由。** 让两种方言共用一个接口和一套一致性测试，保证协议只写一遍，PostgreSQL 路径不会悄悄拥有不同的语义；代价是接口只能取两种方言能力的交集，例如 SQLite 上认领必须退化成整库串行，这是 P6 的直接后果。实现时协议代码也只写了一遍：`store.jdbc` 的内核只通过 `Session` 与 `JdbcTx` 上的几个钩子接触方言，`store.sqlite` 与 `store.postgres` 各自只剩事务、加锁、时钟与脚本。与 v1.0 的表格有三处不同：Go 设计的 PostgreSQL 时间戳是 `TIMESTAMPTZ`，本版两种方言统一用整数毫秒，与现有 `001_init.sql` 和 Go 原型的实际做法一致，省掉一层时区换算；JSON 列用 `json` 而不是 `jsonb`，因为重放要把步骤输出原样还给 Agent 代码，而 `jsonb` 读回时会重排键、去掉空白、改写数字；标识列用 `TEXT` 而不是 `uuid`，因为公共 API 接受调用方给的任意 `id`。

### 8.2 表结构

列名以存储契约为准，可以增加列，不能改名。权威的 DDL 是 `src/main/resources/io/github/shangxinxiaolin/spool/store/sqlite/001_init.sql`（现有）；PostgreSQL 的 DDL 与它逐表对应，类型按 8.1 节的表替换。脚本在 `store/postgres/migrations/`，与 SQLite 的三个版本一一成对；`PairedMigrationsTest` 检查两边的版本号与文件名相同，防止一方言落后。

| 表 | 列 | 职责 |
|---|---|---|
| `schema_migrations` | version, name, applied_at | 已应用的前向迁移 |
| `runs` | run_id, namespace, agent_type, agent_version, status, queue_name, session_id, parent_run_id, root_run_id, continued_from_run_id, input, output, error, idempotency_key, priority, attempt, owner_id, owner_epoch, lease_until, heartbeat_at, wakeup_at, deadline_at, cancel_requested, metadata, created_at, updated_at, finished_at | 运行身份、输入、固定的 Agent 版本、调度、租约、截止与最终结果 |
| `events` | run_id, seq, type, step_seq, payload, writer_epoch, created_at | 按 `(run_id, seq)` 的只追加历史 |
| `step_results` | run_id, step_seq, kind, name, fingerprint, state, attempt, idempotency_key, input_digest, input, output, error, wait_kind, waiter_id, child_run_id, patch_id, started_at, finished_at | 按 `(run_id, step_seq)` 的完整步骤投影 |
| `signals` | run_id, signal_id, name, payload, consumed_step_seq, created_at | 信号收件箱，主键 `(run_id, signal_id)` |
| `timers` | run_id, timer_id, step_seq, kind, fire_at, state, created_at, fired_at | 待触发的定时器 |
| `approvals` | run_id, approval_id, step_seq, request, deadline_at, state, actor, reason, decided_at, created_at | 审批请求与不可变的决定 |

`step_results` 比现有的 DDL 多三列：`input_digest`（步骤输入的摘要）、`child_run_id`（子运行标识）、`patch_id`（补丁标记的标识）。`StepResult` 记录已经带着这三个字段，`Journal.fold` 也在产生它们，只是表里没有列可放，所以现在的实现读出来是 `null` 或空串，折叠恒等式无法逐字段成立。`002_projection_columns.sql` 补上它们（14.1 节）。

索引与查询的对应关系如下，每个索引只服务一种访问路径：

| 索引 | 服务的查询 |
|---|---|
| `runs_claim_idx (queue_name, priority DESC, created_at ASC) WHERE status = 'PENDING'` | 认领：谓词与排序都与索引一致，不必每次认领都排序 |
| `runs_idempotency_idx (namespace, agent_type, idempotency_key) WHERE idempotency_key IS NOT NULL`（唯一） | 启动去重：同一命名空间、同一 `agent_type` 下，一个幂等键只对应一个运行 |
| `runs_lease_idx (lease_until) WHERE status = 'RUNNING'` | 回收器：只扫描非终态的行 |
| `runs_deadline_idx (deadline_at) WHERE deadline_at IS NOT NULL AND status IN (...)` | 截止扫描器 |
| `runs_parent_idx (parent_run_id)`、`runs_continued_idx (continued_from_run_id)` | 取消向子运行级联，沿续接链查找历史 |
| `signals_unconsumed_idx (run_id, name) WHERE consumed_step_seq IS NULL` | 找未消费的信号 |
| `timers_due_idx (fire_at) WHERE state = 'pending'` | 找到期的定时器 |
| `approvals_pending_idx (state, deadline_at) WHERE state = 'pending'` | 列出待审批与到期的审批 |

设计理由：外键在两种方言里都保留，使手工删除不可能留下孤儿行；代价是删除必须按 8.7 节的顺序进行。SQLite 每个连接要执行 `PRAGMA foreign_keys = ON` 才会生效，现有的 `SqliteStore.open` 已经这样做。

### 8.3 SQLite 事务与 JDBC 边界

SQLite 是单写者。写事务统一用 `BEGIN IMMEDIATE`，在第一条语句之前就取得写锁，避免先读后写时在升级锁的过程中失败。每个连接固定设置四项：`busy_timeout = 5000`、`journal_mode = WAL`、`synchronous = NORMAL`、`foreign_keys = ON`。

**连接。** 一个 `SqliteStore` 持有一条连接，由存储执行器上的那一个线程独占（6.3 节）。连接始终保持 `autoCommit = true`。

**事务边界只有一种写法。** 事务用 SQL 语句开启和结束，不混用 JDBC 的事务 API：

```java
// 设计：SQLite 事务的唯一写法。连接保持 autoCommit = true。
try (SqliteTx tx = SqliteTx.beginImmediate(connection)) {   // 执行 BEGIN IMMEDIATE
    Run locked = tx.lockRun(runId);                          // F1 与 F5 的校验在锁后进行
    tx.checkOwnership(locked, ownerId, epoch);
    tx.appendEvents(events);
    tx.upsertStepResult(stepSeq, result);
    tx.setRunStatus(status);
    tx.commit();                                             // 执行 COMMIT
}                                                            // 任何未提交的路径都执行 ROLLBACK
```

这条规则来自实测（调研 §3.5.2）：Xerial 驱动的 `setAutoCommit(false)` 默认发出的是 `begin;`（DEFERRED），而且 `commit()` 之后会立刻重开一个事务；在 `autoCommit = true` 的连接上先执行 `BEGIN IMMEDIATE` 再调用 `Connection.commit()` 或 `rollback()`，驱动抛 `database in auto-commit mode`，事务留在连接上没有结束。仓库现有的 `SqliteStore` 恰好两种写法都有：`createRun` 用的是前一种，`claimNext` 与 `withRun` 用的是后一种，后者在有候选运行时必然失败（14.1 节）。用语句写事务把模式显式地放在代码里，也避开了"提交后自动重开"的隐式行为；代价是绕过了 JDBC 的事务 API，连接池和代理驱动看不到事务状态，这对一条直连的本地连接无所谓。

**`Tx` 的生命周期。** `SqliteTx` 在构造时登记自己，`commit()`、`rollback()` 和 `close()` 都把它标记为失效并从连接上注销；`Tx` 接口的所有方法先检查这个标记。于是 8.1 节"回调外失效"的约定由类型和执行路径共同保证。

**驱动版本。** 使用 sqlite-jdbc 3.55.0.0 及以上。仓库现在的 3.49.1.0 内置 SQLite 3.49.1，落在官方公布的 WAL-reset 损坏 bug 范围内（3.7.0 到 3.51.2，3.51.3 修复；触发条件是同一文件上有两个以上连接同时写或 checkpoint）（调研 §3.5.2）。升级不能替代架构上的约束，所以仍然规定：SQLite 部署里同一个数据库文件同一时刻只有一个写进程；`arctl` 在 worker 运行期间只以只读方式打开它（`?mode=ro`），需要写入的命令要求 worker 已停止。

| 操作 | 同一事务内包含的写入 | 并发保护手段 |
|---|---|---|
| 认领 | `runs` 行置 `RUNNING`，纪元与 `attempt` 加一，写 `lease_until`；追加 `RUN_STARTED` 或 `RUN_RECOVERED` | `BEGIN IMMEDIATE` |
| 步骤意图 | 追加 `STEP_SCHEDULED`；`step_results` 行置 `scheduled` | 锁运行行并校验纪元（F1） |
| 步骤回执 | 追加 `STEP_COMPLETED` 或 `STEP_FAILED`；更新投影行；可重试失败时把步骤置 `waiting`、创建 `retry` 定时器并把运行置 `SUSPENDED` | 同上；投影更新带 `state = 'scheduled'` 条件 |
| 等待创建 | 定时器或审批行；`STEP_SCHEDULED` 与 `STEP_WAITING`；步骤置 `waiting`；运行置 `SUSPENDED` | 与步骤意图同一事务 |
| 信号接收 | `signals` 行；追加 `SIGNAL_RECEIVED`，`writer_epoch = 0` | 不需要租约；主键去重 |
| 信号消费 | 置 `consumed_step_seq`；追加 `STEP_RESUMED`；步骤置 `succeeded`；运行置 `PENDING` | 条件更新 `consumed_step_seq IS NULL` 与 `state = 'waiting'`，输者为空操作 |
| 审批解决 | `approvals` 行写入结果、`actor`、`reason`；追加 `APPROVAL_RESOLVED` 与 `STEP_RESUMED`；步骤与运行同信号消费 | 条件更新 `state = 'pending'` |
| 子运行创建 | 插入子运行行；追加 `CHILD_STARTED`、`STEP_SCHEDULED` 与 `STEP_WAITING`；父步骤置 `waiting`，父运行置 `SUSPENDED` | 锁父运行行并校验纪元；先父后子加锁 |
| 终态转移 | 追加四个终态事件之一；`runs` 行置终态与 `finished_at`，清空租约；取消时把未决定定时器与审批置 `cancelled` | 锁运行行并校验纪元；解决父步骤时先子后父 |

**回滚也要显式。** 驱动在 `autoCommit = true` 时拒绝 `rollback()`，所以任何异常路径上的回滚都是执行 `ROLLBACK` 语句，由 `SqliteTx.close()` 负责。一个没有结束的写事务会让整个数据库停在写锁上，这是最不能泄漏的资源。

设计理由：写放大被固定为每个执行型步骤两个写事务，意图一个，回执一个。合并成事务内执行 handler 能减少一次提交，但会把数据库锁的持有时间拉长到 handler 的耗时，LLM 调用可能长达数十秒，这期间同一运行的所有控制面写入都会被阻塞；两个事务的代价是崩溃后可能留下 `scheduled` 而没有回执，由 5.8 节的在途策略承担。

### 8.4 PostgreSQL 事务

PostgreSQL 使用默认的 `READ COMMITTED`，不提高隔离级别。并发正确性不依赖快照，而依赖三件事：

- **先锁后读。** 每一个写事务，不论持有租约与否，第一条语句都是锁住它要处理的运行行（`SELECT ... FOR UPDATE`），随后才读状态、决定写什么。SQLite 上这条纪律是免费的：`BEGIN IMMEDIATE` 已经把别的写者挡在外面。在 PostgreSQL 上省掉它就会出错：投递信号的事务若不加锁地读到运行还是 `RUNNING`，就不去唤醒它，而运行此刻正在另一个事务里决定挂起，结果是运行停在 `SUSPENDED`，信号躺在收件箱里。
- **条件更新。** 每条 UPDATE 都带 `owner_epoch`、`owner_id`、`status` 或 `state` 的谓词。`FOR UPDATE` 等到锁之后读到的是最新提交的行，谓词因此不会落在过时的状态上。
- **认领与回收不排队。** 认领用 `FOR UPDATE SKIP LOCKED` 选出并锁住候选，再用一条 `UPDATE ... RETURNING` 完成认领，多个 worker 因此可以同时认领而互相不等待，见 9.1 节；回收器同样跳过正被别的事务持有的行，留给下一轮。

读事务用 `REPEATABLE READ READ ONLY`。`READ COMMITTED` 下每条语句各取一个快照，`loadJournal` 的两条语句，运行行与全部步骤行，就不再来自同一时刻。

**死锁与重试。** 跨运行的事务没有统一的锁序：父运行取消时先持有父行再去改子行，子运行结束时先持有子行再去改父步骤与父行，两者同时发生就会互相等待；截止扫描与级联取消之间也有同样的反转。实现不为这些路径规定全序，而是由 `PostgresSession` 兜底：数据库以 SQLSTATE 类 `40`（死锁 `40P01`、无法串行化 `40001`）丢弃事务时，整个事务重来，最多四次。代价是偶尔多等一个 `deadlock_timeout`（默认 1 秒）；好处是各事务保持简单，而且不必证明已经找全了所有的锁序反转。它能成立是因为事务内的工作只经由它的 `Tx` 落笔，`Store.withRun` 的契约因此写明：回调可能被运行不止一次。不做重试时结果仍然正确，只是输掉死锁的那个运行要等租约过期后才被接管。

驱动是 pgjdbc 42.7 及以上，连接池是 HikariCP 7.1.0 及以上，两者都已做虚拟线程适配（调研 §3.5.4）。即便如此，来自片段的调用仍然经存储执行器：一方面保持两种后端的线程模型一致，另一方面 JDK 21 上 pgjdbc 残留的 `synchronized` 仍然存在。JDBC 的事务 API 在这条路径上照常使用（`setAutoCommit(false)` 加 `commit()`），因为经过连接池的连接本来就该这样管理。

租约与到期判断用 `clock_timestamp()`，不用 `now()`：后者取事务开始时间，在等锁之后可能已经过时（F5）。`PostgresTx` 在每次等到行锁之后丢弃已读的时钟，下一次 `dbNow()` 重新读取；同一事务里此后的时间戳与比较都用这一个读数，直到下一次等锁。

### 8.5 载荷上限与大对象

内联载荷上限由 `Options.maxPayloadBytes` 配置，默认 1 MiB，按序列化后的 UTF-8 字节数计，目的是防止单个步骤的输入或输出把 `events` 与 `step_results` 撑大，拖慢 `loadJournal` 的那一次读取。上限只约束 `runs.input/output/error`、`step_results.output/error`、`events.payload` 以及信号的 `payload`，不约束 `metadata`。

**防止多轮对话的平方级存储膨胀。** 在典型的多轮 Agent 循环中，每轮 `llm` 都会传入不断增长的完整对话历史。若每一步都把全量 `input` 写进 `step_results.input`，既产生平方级的写放大，也很快触发 1 MiB 上限。因此默认配置（`recordStepInput = false`）下，`STEP_SCHEDULED` 只写入 `input_digest`，`step_results.input` 保持空；重放时由 Agent 代码自然构造输入，不需要从投影读取输入，只需要回填 `output` 与 `error`。仅在调试排查且显式开启 `recordStepInput = true` 时才写入全量输入，此时受 `maxPayloadBytes` 约束。

校验位置有五处，都在写入之前：`Runtime.start` 检查运行输入，`continueAsNew` 检查后继输入，步骤 API 入口检查步骤输入（开启 `recordStepInput` 时），回执事务之前检查 handler 的输出，`addSignal` 之前检查信号载荷。校验失败时不会写任何事件，步骤 API 抛出 `PayloadTooLargeException`（kind 为 `Validation`），它不可重试，运行因此以 `FAILED` 结束，而不是留下一行超限的数据。拒绝而不是截断，因为截断后的输出对重放没有意义。

**两种转义在边界上拒绝。** JSON 允许 `\u0000` 转义和不成对的代理项转义，PostgreSQL 的 `json` 类型却都不接受。这样的输出若放行到回执事务，步骤在那个后端上永远拿不到回执，运行会被反复重放。所以 `RawJson` 对两者一律抛出 `IllegalArgumentException`，上层按 `Validation` 失败处理；SQLite 部署因此同样拒绝它们，两种后端的差别不外露给 Agent 代码。

更大的内容走 v1.1 的对象存储：handler 自己把内容写到对象存储，再以内联载荷记录引用。

### 8.6 迁移

模式版本记录在 `schema_migrations(version, name, applied_at)`，`version` 是单调递增的整数，与迁移文件名的前缀一致。迁移文件按方言分目录，作为资源打进 jar：`store/sqlite/001_init.sql`、`store/sqlite/002_projection_columns.sql`、`store/postgres/001_init.sql`，运行时用 `getResourceAsStream` 读取，jar 之外不需要任何文件。

规则有三条：

- **只向前迁移**：没有 down 脚本，回滚靠备份与 8.8 节的恢复流程。回滚脚本无法还原迁移期间新写入的数据。
- **展开与收缩**：改列分三步，先增加新列并双写，再回填历史行，最后在后续版本删除旧列。删除至少留出一个发布周期。存储契约本身也遵守这一条：只增加列，不改名。
- **显式执行**：迁移只由 `Store.migrate()` 或 `arctl migrate` 触发，worker 启动时不做迁移。启动时只做检查：读取 `schema_migrations` 的最大版本，低于 jar 支持的最低版本或高于它知道的最高版本，都拒绝启动并打印需要的命令。

`migrate()` 的实现要求：每个文件记录 SHA-256 校验和，已应用的文件校验和不符时拒绝执行并报出是哪一个文件；整个迁移过程在一个事务里完成，两个进程同时迁移时后者等前者提交，然后发现版本已到，直接返回；已经处于最新版本时是空操作。SQLite 的事务是 `BEGIN IMMEDIATE`，它本身就是那把锁；PostgreSQL 没有等价的整库写锁，迁移事务开头取一把事务级咨询锁（`pg_advisory_xact_lock`），效果相同。校验和按把换行统一为 LF 之后的内容计算，Windows 上检出与 Linux 上检出打包出同一份脚本。

每个迁移文件在 SQLite 与 PostgreSQL 下的版本号成对出现，`PairedMigrationsTest` 检查两边的版本号与文件名相同，防止一方言落后。

### 8.7 保留与归档

默认保留 30 天，从运行的 `finished_at` 起算，可按部署配置；只在终态上生效。没有 `finished_at` 的行永远不删，包括 `PENDING`、`RUNNING` 与 `SUSPENDED` 的运行。30 天是默认值而不是测得的结论。

清理由 `arctl prune` 显式执行，不设后台任务。顺序由外键和引用方向决定：

1. 选出候选：终态且 `finished_at` 早于保留期的运行，并且没有其他运行行的 `parent_run_id`、`root_run_id` 或 `continued_from_run_id` 指向它。
2. 导出：把该运行的事件、投影和运行行写成 NDJSON 文件，落盘成功后才继续。
3. 删除子表：依次删除 `approvals`、`timers`、`signals`、`step_results`、`events` 中该运行的行。
4. 删除运行行。

子运行先于父运行、后继运行先于前驱运行被删除，这个顺序由第 1 步的引用检查保证。每次只处理一个运行，一个运行一个事务。永远不删除的数据有三类：`schema_migrations`；非终态运行及其全部附属行；导出文件本身。

设计理由：先导出再删除，是因为日志是唯一真值，删除后无法从别处重建；代价是清理的耗时取决于导出速度。按引用顺序删除而不使用级联删除，是为了让每个事务的大小可控。

### 8.8 备份与恢复

SQLite 使用 `VACUUM INTO` 或备份接口，在不停写的情况下得到一致的数据库文件副本；WAL 模式下直接复制文件会漏掉仍在 WAL 日志里、尚未写回主文件的内容，所以不采用。备份周期与保留份数由部署方配置。

PostgreSQL 使用持续归档加时间点恢复。两种方式都要求 `schema_migrations` 与业务数据在同一个备份里，否则恢复后无法判断模式版本。

恢复步骤：

1. 停止全部 worker，防止有进程在恢复期间写入。
2. 用最近的备份恢复数据库；PostgreSQL 恢复到选定的时间点。
3. 执行 `arctl migrate`，把模式推进到 jar 支持的版本。
4. 保持 worker 和外部提交入口停止。校验恢复库，并用调用方记录和下游业务账本核对回退窗口；不能只枚举恢复库中的运行，因为窗口内新建的运行也可能全部丢失。
5. 若快照早于步骤意图，运行时会把该步骤当作新步骤，不会报告结果未知。按业务单号核实已退款、未退款或仍在途；已有退款必须阻止重发，无法确认的不得放行。确认安全后才恢复处理和提交入口。`arctl runs verify` 不能代替外部对账。

快照仍保留运行和意图时，还要区分两种情况：快照之后提交的租约全部过期，恢复后所有 `RUNNING` 的行都会被回收器放回 `PENDING`，再被认领并重放；快照之后提交的回执丢失，对应的 `scheduled` 步骤按 5.8 节的策略处理。

`synchronous = NORMAL` 下主机断电可能丢失提交；若怀疑历史回退，按上述流程处理。使用 `FULL` 提升断电持久性，但不能消除主动恢复旧备份造成的回退风险。

**本章要点**

- 两种方言共用 `Store`、`Tx` 与 `store.conformance`，协议代码也只写了一份；时间戳统一为整数毫秒。
- 每个写事务先锁运行行，再读数据库时钟；在 PostgreSQL 上省掉这一步，信号会留在收件箱里而运行一直挂着。
- PostgreSQL 上被数据库丢弃的事务整个重来，所以事务内的工作只经由它的 `Tx` 落笔。
- SQLite 的事务边界只有一种写法：连接保持 `autoCommit = true`，用语句开启和结束事务，任何路径都显式回滚；`Tx` 句柄在回调结束后失效由实现强制。
- 每个执行型步骤恰好两个写事务；等待创建、信号消费、审批解决、子运行创建与终态转移各自整体原子。
- `step_results` 要补三列才能让折叠恒等式逐字段成立；迁移带校验和、显式执行、重复执行是空操作。
- 载荷超限即拒绝；清理先导出再按引用顺序删除；恢复较旧快照后由回收器与在途策略收敛。

## 9. 调度与并发

调度循环是 6.1 节里的第三类线程：认领循环、心跳、定时器扫描、截止扫描、回收，各自一个平台线程。它们互不通信，全部通过 `Store` 的条件更新协调，因此不需要领导节点，任何一个 worker 退出都不影响其余 worker 继续工作。

### 9.1 队列与认领

队列不是单独的表。队列就是 `runs` 里 `status = 'PENDING'`、`wakeup_at` 已到点、带有某个 `queue_name` 的行。`RegisterOptions.queue` 决定一种 `agent_type` 的新运行进入哪个队列，默认 `default`；`WorkerOptions.queues` 决定一个 worker 从哪些队列认领。

认领按单个队列逐一执行，每次对队列 `q` 调用 `claimNext(ClaimQuery{queue: q, limit: budget, oldestFirst, versions, ownerId, leaseTtl})`：

1. **计算预算。** 若本进程已无空闲名额（`concurrency` 减去正在执行的片段数），直接跳过；否则预算取"本进程剩余名额"，v1 不做队列级上限（v1.1 评估）。预算为零就不认领。
2. **选出候选。** `status = 'PENDING'`、`wakeup_at <= 数据库时间`、`queue_name = q`、`(agent_type, agent_version)` 在本进程注册的版本对里（`version` 加上 `acceptsVersions`）。常规认领按 `priority DESC, created_at ASC` 排序，防饥饿周期按 `created_at ASC` 排序（见 9.5 节），取 `budget` 条。运行因此固定在启动它的代码版本上，未被任何 worker 注册的版本对应的运行保持 `PENDING`，不占资源。
3. **认领。** `status` 改为 `RUNNING`，`owner_id` 写本进程，`owner_epoch` 加一，`attempt` 加一，写入 `lease_until` 与 `heartbeat_at`。
4. **记事件。** 首次认领（`attempt` 从 0 变为 1）追加 `RUN_STARTED`；之后的每次认领追加 `RUN_RECOVERED`，载荷里的 `from_epoch` 与 `previous_owner` 取更新前的旧值。

PostgreSQL 的认领是一个事务三步（5.6 节的 SQL）：选出并锁住一批候选，被其他 worker 锁住的行直接跳过；一条更新语句完成认领；为每个返回的运行追加事件。SQLite 没有 `BEGIN IMMEDIATE` 之外的锁，用它在事务开始时就取得写锁，统计、选行、更新、记事件天然串行。

所有时间比较都用数据库时间（F5），worker 的时钟只用来决定下一次轮询何时发生。轮询间隔由 `Options.pollInterval` 设定，默认 250 毫秒，并且不作退避：认领满一批时立刻再认领一次，其余情况（没有空闲名额、队列为空、批次未满）等一个间隔。退避会让一个被信号唤醒的运行多等到 1 秒，与 5.10 节的唤醒延迟目标冲突，而一次空认领只是一次走索引的查询。

SQLite 是单写者：同一时刻只有一个写事务能进行。正确性不受影响，因为栅栏校验发生在取得写锁之后，读到的一定是最新状态；受影响的是吞吐。所以 SQLite 部署建议只运行一个 worker，需要多个 worker 时换 PostgreSQL（P6）。

**设计理由**（队列就是运行表上的一个状态，按单队列批量认领）：保证是认领、入队、去重、恢复共用同一张表和同一套条件更新；常规认领的排序顺序直接命中 `runs_claim_idx`，避免在深队列上重复排序。代价是每个轮询周期要对配置的每个队列各发一次认领查询。

### 9.2 定时器与截止

定时器是 `timers` 表里的行，由定时器扫描器到点触发。

| kind | 创建时机 | 到点动作 |
|---|---|---|
| `sleep` | `sleep`、`sleepUntil` 首次到达 | 解决对应的等待步骤（`STEP_RESUMED`、`succeeded`）；运行处于 `SUSPENDED` 时置 `PENDING` |
| `wait_timeout` | `waitForSignal` 带超时 | 若步骤仍在 `waiting`，以超时错误解决它；已被信号解决则不做任何事 |
| `approval_deadline` | `approval` 带超时 | 若审批仍为 `pending`，置为 `expired`、追加 `APPROVAL_RESOLVED`（`outcome = Expired`、`actor = "system"`、`reason = "timeout"`），并以 `Expired` 解决等待步骤 |
| `retry` | 可重试的步骤失败 | 若步骤仍为 `waiting` 且 `wait_kind = 'retry'`，将其置为 `wait_kind = 'retry_ready'`（不追加 `STEP_RESUMED`）；运行处于 `SUSPENDED` 时置 `PENDING` |

状态只有三种：`pending`、`fired`、`cancelled`。扫描器每 `timerPollInterval` 运行一次，默认 1 秒，每次调用 `fireDueTimers`，处理一批到期的定时器（默认最多 100 条）。为避免多 worker 争抢同一批行并杜绝与取消、截止事务的死锁，每条定时器的处理事务严格遵守**先锁 `runs` 行、再更新 `timers` 行**的锁序：

- PostgreSQL 侧先不加锁地读出一批到期的定时器，再逐条在各自的事务里处理：事务的第一条语句用 `SELECT ... FOR UPDATE` 锁住定时器所属的 `runs` 行，等正在取消这个运行、正在结束它或另一个扫描器的那个事务放手；随后把定时器从 `pending` 条件更新为 `fired`，影响零行就跳过。锁序始终是先 `runs` 后 `timers`。SQLite 侧直接由 `BEGIN IMMEDIATE` 串行化。
- 取得 `runs` 行锁后按固定顺序做五件事：检查 `runs.status`，若运行已进入终态，直接把该定时器置为 `cancelled` 后提交（绝不复活终态运行）；条件更新 `timers` 从 `pending` 改为 `fired`（影响零行则跳过）；追加 `TIMER_FIRED`（带 `step_seq` 与 `kind`）；执行上表的到点动作（均带 `WHERE state = 'waiting'` 条件）；仅当上一步确实生效且 `runs.status = 'SUSPENDED'` 时，才将运行置为 `PENDING` 且 `wakeup_at = db_now()`。

定时器精度等于扫描间隔加认领轮询间隔：到点之后先等扫描器发现，再等认领循环取走。目标值是定时器路径的唤醒延迟 p99 不高于扫描间隔加轮询间隔，默认参数下为 1.25 秒；信号路径不经过扫描器，目标值是 p99 不高于 2 倍轮询间隔。

停机后的积压：停机期间到点的定时器在恢复后按 `fire_at` 的顺序处理，单个 worker 每秒最多一批 100 条。被唤醒的运行进入认领队列，受 9.4 节的并发限制约束，不会一次性压满 worker。

定时器的取消：运行进入终态时，结束事务把该运行所有 `pending` 的定时器置为 `cancelled`；信号先于超时到达时对应的 `wait_timeout` 定时器被置为 `cancelled`；审批提前被决定时对应的 `approval_deadline` 定时器被置为 `cancelled`。扫描器只处理 `pending`。

**截止扫描器**与定时器扫描器同频运行，调用 `enforceDeadlines`：对 `deadline_at <= db_now()` 的非终态运行，在单个事务内按固定锁序（若存在未终态直接子运行，先按 `run_id` 排序锁住直接子运行；再锁当前运行；若当前运行自身是子运行，最后锁父运行）完成四件事：追加 `RUN_FAILED`（`writer_epoch = 0`，错误种类 `Timeout`）并把当前运行置为 `FAILED`；取消当前运行所有未决的定时器与审批；将取消级联给未终态的直接子运行（规则与 7.5 节一致）；若当前运行本身是子运行，按 7.5 节的两步解耦规则解决父步骤并在父运行处于 `SUSPENDED` 时唤醒父运行。正在执行该运行的 worker 在下一次带栅栏的写入时发现状态已变，随即取消它的片段。

**设计理由**（定时器落在表里，由扫描器按 `runs` 到 `timers` 的锁序触发）：保证是定时器与运行存在同一个数据库里，和运行的状态变更放进同一个事务，崩溃不丢定时器且不存在死锁；代价是精度受扫描间隔限制，并且每个 worker 都要参与扫描。

### 9.3 重试退避

可重试的错误种类只有 `Transient` 和 `Timeout`（且未声明幂等的 `TOOL` 与 `EFFECT` 默认不重试 `Timeout`，除非在步骤级 `Retry` 显式开启，见 7.4 节）。第 `n` 次尝试（`n` 从 1 起）失败后，若 `n < maxAttempts` 且错误允许重试，运行时按以下步骤安排下一次尝试：

1. **计算退避。** 基准间隔是 `min(initialInterval × backoffCoefficient^(n-1), maxInterval)`，实际延迟在 `[0, 基准)` 内均匀随机抽取（全抖动）。随机值只抽取一次并固化为定时器的 `fire_at`，扫描和重放都不会重新抽取。默认参数下前两次退避基准分别是 1 秒和 2 秒。
2. **挂起等待退避。** 失败回执事务（带栅栏）在同一事务内追加 `STEP_FAILED`（载荷 `attempt = n`、`next_attempt_at = fire_at`）、把投影更新为 `state = 'waiting'`、`wait_kind = 'retry'`、`waiter_id = timer_id`、`error`，插入一行 `kind = 'retry'` 的 `timers`、把运行置为 `SUSPENDED`。步骤 API 这时抛出的是控制信号 `Suspended`，退避期间运行不占线程，进程重启也不会丢失重试计划。
3. **定时器就绪与唤醒。** `retry` 定时器到点后，`fireDueTimers` 追加 `TIMER_FIRED`（带 `step_seq` 与 `kind = 'retry'`），把投影该步骤更新为 `wait_kind = 'retry_ready'`，并在运行处于 `SUSPENDED` 时将其置为 `PENDING`。若运行在定时器到点前被提前重放，投影仍为 `wait_kind = 'retry'`，执行器直接挂起，不会绕过退避。
4. **新一轮意图与执行。** worker 认领运行并追加 `RUN_RECOVERED` 后从头重放；到达该步骤时看到 `state = 'waiting'` 且 `wait_kind = 'retry_ready'`，即执行新一轮带栅栏的意图事务：追加 `STEP_SCHEDULED`（`attempt = n + 1`），把投影更新为 `state = 'scheduled'`、`attempt = n + 1`、`wait_kind` 与 `waiter_id` 为空，然后以同一幂等键 `{run_id}/{step_seq}` 和 `StepContext.attempt() == n + 1` 执行 handler。若本次执行中途崩溃，步骤状态已为 `scheduled`，恢复时统一按 5.8 节在途策略处理。

并发块里的第 2 步不挂起运行，等全部分支都有回执之后再统一复查并挂起，见 5.9 节。

尝试计数统一约定：`step_results.attempt`（从 1 起）与 `STEP_SCHEDULED`、`STEP_FAILED` 载荷中的 `attempt`、以及 `StepContext.attempt()` 三者含义完全一致，均为"当前已调度的尝试序号"。当 `n == maxAttempts` 或错误不可重试时，失败回执事务追加 `next_attempt_at` 为空的 `STEP_FAILED` 并把步骤置为 `failed`，运行保持 `RUNNING`，错误交还 Agent 代码。

全抖动的用处：大量运行同时遇到同一个下游故障时，它们的重试时刻会分散在整个退避区间里，而不是在同一时刻一起重试、把刚刚恢复的下游再次压垮。代价是单次重试的等待时间不可预测。

**设计理由**（退避走 `waiting` 与 `retry_ready` 加新一轮 `STEP_SCHEDULED`）：保证是退避期间不占资源、未到期不被绕过、第 2 次及以后尝试中途崩溃仍能严格执行结果未知的保护，且每次尝试都有完整的意图与失败审计轨迹；代价是每次重试多出一次定时器触发、一次重新认领、一次重放和一次意图写事务。

### 9.4 并发限制

三道限制，各自在不同位置生效：

| 限制 | 位置 | 默认值 | 约束的对象 |
|---|---|---|---|
| `WorkerOptions.concurrency` | 执行器的运行名额（信号量） | 32 | 本 worker 同时处于 `RUNNING` 的运行数，每个运行占一个虚拟线程和一个名额 |
| `WorkerOptions.stepConcurrency` | 单个运行内的步骤并行度上限 | 8 | 单个运行内 `parallel` 同时执行的分支 handler 数 |
| PostgreSQL 连接池 | `maximumPoolSize` | 等于 `concurrency` | 本 worker 同时借出的连接数 |

前两道是进程内的，简单且精确；把 `stepConcurrency` 界定在单个运行内，保证多运行并发执行时不会因为某几个大 `parallel` 运行而让同进程内其他运行干等信号量、白占租约与心跳。第三道来自 6.3 节：池大小与需要连接的并发数取同一个值，等待中的运行不占连接。队列级上限（`queueLimits`）留到 v1.1：它需要在认领事务里统计该队列当前 `RUNNING` 的数量，而 `READ COMMITTED` 下多个 worker 可能同时看到"还差一个名额"，瞬时超出一个批次。

在途 handler 数的理论上限是 `concurrency × stepConcurrency`，默认 256；它们都在虚拟线程上，其中等数据库的那部分不占平台线程。

### 9.5 优先级与公平性

`RunOptions.priority` 是 32 位整数，默认 0，数值越大越先被认领；优先级相同的按 `created_at` 先后。常规认领的排序直接在 `runs_claim_idx` 上完成。

饥饿风险：只要高优先级运行持续到来，低优先级运行就可能永远排不到。缓解措施是按 worker 维护一个周期性的防饥饿计数：每累计 `N` 次常规认领槽位（默认 `N = 8`），下一次认领切为先进先出模式（`ClaimQuery.oldestFirst = true`，按 `created_at ASC` 忽略 `priority` 选取候选）。这样即使 worker 处于满载稳态（每次只空出一个名额），高优先级任务仍享有约 87.5% 的调度份额，同时最老的低优先级运行总能以有界步长向前推进。计数是进程内的，多个 worker 各自计数，效果叠加。

### 9.6 关闭与排空

关闭顺序在 6.8 节已经定义，这里只列与调度有关的部分。收到停止请求时，认领循环与四个扫描器同时停止，不再领取新的运行，也不再发起新的扫描事务；然后限时排空，超时后中断剩余片段。被放弃的运行停留在 `RUNNING`，租约在最后一次心跳之后的 `leaseTTL` 内过期，由其他 worker 的回收器在 5 秒内释放，再被认领时追加 `RUN_RECOVERED`。

**本章要点**

- 队列就是 `runs` 表上的一种状态；认领按单队列批量执行，PostgreSQL 用 `FOR UPDATE SKIP LOCKED`，SQLite 用 `BEGIN IMMEDIATE`。
- 首次认领追加 `RUN_STARTED`，之后每次认领追加 `RUN_RECOVERED`；未被注册版本的运行保持 `PENDING`。
- 四种定时器都由扫描器按先 `runs` 后 `timers` 的锁序触发，绝不复活终态运行；精度等于扫描间隔加轮询间隔（默认 1.25 秒）。
- 重试退避固化在 `timers` 里，到点置 `retry_ready` 后再写新一轮意图事务；全抖动避免重试洪峰。
- 并发限制分两道进程内的加一道连接池；优先级加每 8 个槽位一次先进先出防饥饿。

## 10. 可靠性与运维

本章回答三个问题：哪些故障是设计内可以承受的，它们的代价是什么；用什么数字判断系统是否健康；出问题时按什么步骤处置。所有数字均为目标值，没有任何一项已被测量。

### 10.1 故障模式

运行时的可靠性来自四个机制的组合：每个状态变更都是一个事务、每个事务都带栅栏校验（见 5.6 节）、每个副作用都先记录意图再执行（见 5.8 节）、等待不占用资源（P3）。下表逐个故障说明这四个机制留下什么保证。

| 故障 | 检测方式 | 影响 | 缓解措施 | 仍然成立的保证 |
|---|---|---|---|---|
| 步骤执行中 JVM 崩溃或被杀 | 心跳停止，`lease_until` 过期后由回收器释放 | 该运行停顿至接管完成；该步骤可能重复执行 | 租约 30 秒，回收器每 5 秒；三步幂等协议 | 日志无半写状态；已记录意图的步骤不会静默丢失；回执只接受一次 |
| JVM 长时间停顿（Full GC、宿主挂起） | 停顿结束后心跳发现租约已过期，抛 `LeaseLostException` | 运行被别的 worker 接管；停顿期间的 handler 调用已经发出 | 控制堆大小与停顿时间；缩短 handler 的外部调用 | 栅栏拒绝停顿进程醒来后的写入（F1、F6） |
| 数据库不可达 | 存储调用抛 `StoreException`；心跳续期持续报错，租约到期后仍不成功（F3） | 租约到期之前数据库恢复，运行照常继续；到期仍未恢复则运行停止，数据库恢复后按租约过期接管 | 连接重试；数据库与 worker 同机 | 已提交事件不丢失；未提交事务整体回滚 |
| PostgreSQL 主备切换 | 连接被重置；切换后 `arctl runs verify` 报不一致 | 异步复制下最后若干事务丢失，等同于数据库倒退几秒 | 使用同步复制；切换后重启 worker 并执行校验 | 日志是连续一致的前缀 |
| 租约续期失败 | 条件更新影响零行，抛 `LeaseLostException`；`ar_lease_lost_total` 上升 | worker 立即停止该运行并中断它的片段 | 心跳 10 秒对租约 30 秒；接管写出 `RUN_RECOVERED` | 任一时刻只有一个纪元能写入；迟到写入被丢弃 |
| 载体线程被占满 | `ar_store_wait_seconds` 升高；心跳迟到 | 若心跳与扫描跑在虚拟线程上会丢租约 | 三类线程分开（6.1 节）；SQL 只在存储执行器上执行 | 结构上不可能发生 |
| handler 不响应中断 | `ar_abandoned_fragments_total` 持续增长 | 进程里残留运行时不再追踪的线程 | `interruptGrace` 后放弃；评审 handler 的中断处理 | 残留线程的迟到写入被栅栏拒绝 |
| 时钟偏移 | 日志时间戳与数据库时间差异明显 | worker 之间的时钟差不再影响判定 | F5 全部使用数据库时间 | 租约、定时器、截止时间只在单一时钟下比较 |
| 磁盘写满 | 写事务失败，SQLite 返回 `SQLITE_FULL` | 需要持久化的操作全部失败；心跳失败导致运行让出 | 磁盘用量告警；保留策略 | 写失败的事务整体回滚；腾出空间后自动恢复 |
| 载荷超限 | 写入前校验，抛 `PayloadTooLargeException` | 该步骤失败且不重试 | 大对象外置（8.5 节） | 单条事件大小有上界，加载投影的成本可控 |
| 总是失败的步骤（毒步骤） | 连续 `STEP_FAILED`，`attempt` 达到上限；`ar_step_attempts_total` 偏高 | 仅该运行失败；重试退避期间运行处于 `SUSPENDED` | 持久化退避；运行级超时兜底；`Client.cancel` | 失败被完整记录；重试有上限；其他运行不受影响 |
| 检测到漂移 | 记忆化命中时指纹不一致；`ar_drift_detected_total` 上升 | 默认策略下运行 `FAILED` | 发布前离线重放检查；`ctx.patch`；换名或提升版本 | 不会让新旧代码的结果静默混入同一条日志（P4） |
| 审批始终无人回应 | `approvals` 行停留在 `pending`；`arctl approvals list` 可见 | 运行长期 `SUSPENDED`，不占线程 | `ApprovalRequest.timeout`；运行级超时；人工巡检 | 审批决定不可篡改；挂起不消耗资源 |
| 停机后定时器积压 | `timers` 中大量 `pending` 且已到期；`ar_timers_fired_total` 激增 | 大量运行同时被唤醒，形成认领高峰 | 扫描器每秒一批、每批 100 条；并发限制 | 定时器不丢失；一个定时器只被处理一次 |
| SQLite 锁冲突（`SQLITE_BUSY`） | 存储调用抛异常；`ar_store_op_duration_seconds` 升高 | 写事务等待；心跳被阻塞过久会续期失败 | `busy_timeout` 5000；单 worker 部署；多写入方改用 PostgreSQL | 锁冲突发生在 `BEGIN IMMEDIATE` 处，栅栏校验基于最新状态 |
| 信号重复投递 | `signals` 主键 `(run_id, signal_id)` 拒绝第二条 | 调用方重试时复用同一个 `signal_id` 即无影响 | 收件箱去重；消费是带条件的更新 | 一条信号至多被一个步骤消费 |
| 恢复旧备份 | 操作者已知回退点，系统不能据此推断外部状态 | 回退点之后的意图、回执、信号与决定可能丢失 | 按 8.8 节隔离入口与 worker，完成外部对账再放行 | 日志前缀一致不证明退款未发生 |

幂等工具的重复尝试依赖下游按原键去重；不能去重的工具在普通恢复中遇到只有意图而无回执时，报告结果未知，不自动补发。若连意图也因灾备回退丢失，只能由外部对账识别。

**设计理由**：毒步骤和漂移都只终止所在的运行，不让整个进程退出。保证是一个坏运行不能拖垮同进程的其他运行；代价是坏运行会占用重试上限次数的执行名额，需要运行手册 R7 人工终止。

### 10.2 SLO 与容量目标

以下全部是目标值，有待实测，验证它们的是 `arctl bench` 与第 13.4 节的基准。接管时间的 45 秒来自默认参数：剩余租约最多 30 秒，回收器 5 秒，轮询间隔 0.25 秒。

| 指标 | 目标值 | 测量口径 |
|---|---|---|
| 步骤开销（不含 handler） | p99 不高于 10 毫秒（SQLite 本地磁盘）、20 毫秒（PostgreSQL 同机房） | 意图事务加回执事务的耗时 |
| 写放大 | 每个执行型步骤恰好 2 个写事务 | 意图 1 个，回执 1 个 |
| 唤醒延迟 | 信号 p99 不高于 2 倍轮询间隔；定时器不高于扫描间隔加轮询间隔 | 从解决落库到开始重放 |
| 重放开销 | 每个已记录步骤不高于 1 毫秒；10,000 步历史 p99 不高于 2 秒 | `loadJournal` 加记忆化命中 |
| 吞吐 | 不低于 100 步每秒每进程（SQLite，不含 handler 耗时） | 执行型步骤 |
| 接管时间 | 崩溃后 45 秒内被接管（默认参数） | 写出 `RUN_RECOVERED` 的时刻 |
| 运行最终完成率 | 不低于 99.9%（不含业务错误导致的 `FAILED`） | 终止运行中非失败运行的占比 |
| 等待资源占用 | 10,000 个挂起运行时，进程线程数与数据库连接数不随之增长 | 线程转储与连接池统计 |

容量估算按以下步骤进行，其中的示例是估算：

1. 统计单个运行的结构：执行型步骤数 E、等待型步骤数 W、重新认领次数 R、控制面写入数 C。
2. 写事务数 = 认领 (1 + R) + 执行型 2E + 等待型 2W + 终止 1 + C。并发步骤的意图合并为一个事务，实际略少。
3. 心跳写入 = 并发运行数除以心跳间隔（10 秒）。心跳不进日志，但占用数据库写入能力。
4. 存储 = 运行数乘以事件数再乘以平均载荷大小，单条载荷以 `maxPayloadBytes` 为上界。
5. 线程 = 调度循环 5 个平台线程，加存储执行器 1 个（SQLite）或等于连接池大小（PostgreSQL），加至多 `concurrency` 个虚拟线程，再加至多 `concurrency × stepConcurrency` 个分支虚拟线程。虚拟线程的栈在堆上，按每个几十到几百 KB 估。
6. 与数据库的可持续提交速率比较。目标吞吐 100 步每秒对应约 200 写事务每秒。

示例：每个运行 25 个执行型步骤，每天 10,000 个运行，平均 64 个运行在执行。写事务 10,000 × (1 + 2 × 25 + 1) = 520,000 次每天，约 6 次每秒；心跳 64 / 10 = 6.4 次每秒；合计约 13 次每秒，远低于 200 次每秒。线程方面 64 个片段远低于默认名额 32 时的上限，说明名额才是第一道约束。

在信任这些数字之前必须实测：

- handler 耗时在真实步骤中的占比，目标值全部不含 handler。
- 载荷大小分布，决定 `loadJournal` 成本和存储量。
- `synchronous = FULL` 下的提交速率，以及 PostgreSQL 队列深度较大时 `claimNext` 的延迟。
- 长历史运行的重放时间，以及 JIT 预热对前若干次重放的影响。JVM 在预热前解释执行，重放开销的基准要预热后运行。
- 大量运行同时到期时的接管时间。

### 10.3 升级与回滚

升级涉及三样东西：jar、Agent 代码版本、数据库模式。三者的规则不同，共同保证一个运行不会被未声明兼容的代码重放。

- 首次认领时 `RUN_STARTED` 记录 `agent_version`，认领只选取 `(agent_type, agent_version)` 与本 worker 注册内容匹配的运行（见 9.1 节）。运行因此固定在启动它的版本上。
- 新 jar 用 `acceptsVersions` 声明它能重放哪些旧版本的运行，按精确版本号匹配。声明之前必须通过离线重放检查。
- 没有任何 worker 接受的版本，其运行停留在 `PENDING` 或 `SUSPENDED`，不占资源，用 `arctl runs list` 可见。
- 模型版本同样要钉住：`LLM` 的指纹包含 `model_version`，换模型等于改代码，记忆化命中时报漂移。

发布分五步：

| 步骤 | 操作 | 通过条件 |
|---|---|---|
| 预检 | 对全部在途运行执行 `arctl runs replay --dry-run` | 没有 `Nondeterministic` 与 `Drift` |
| 迁移 | 用新版本的 `arctl migrate` 显式应用模式迁移 | `arctl runs verify` 通过 |
| 灰度 | 新 jar 以独立进程启动，`WorkerOptions.queues` 只包含灰度队列 | 灰度队列的失败率与租约丢失恢复正常 |
| 全量 | 旧 jar 停止认领并排空（`drainTimeout` 默认 30 秒），新 jar 接手在途运行 | 旧版本的在途运行数归零 |
| 收缩 | 确认没有进程再读旧结构后，在下一次发布执行收缩型迁移 | 全量步骤完成一个发布周期 |

新 jar 注册 Agent 类型时用 `RegisterOptions.queue` 指向灰度队列，经它启动的新运行落入该队列，其余流量仍走旧 jar；在途运行固定在旧版本上，继续由旧 jar 执行。全量阶段有两种接手方式：把旧版本列入 `acceptsVersions` 直接认领，或先通过离线重放检查，再用 `arctl runs migrate` 把在途运行的 `agent_version` 改写为新版本。

- 模式演进分扩展与收缩两段。扩展只做加法：新表、可空列、新索引；只加列不改名；`events` 的列不变。
- 扩展与使用分两次发布。发布 N 只扩展模式，代码不读不写新结构；发布 N+1 才使用。这样 N+1 出错时可以回滚到 N。
- 收缩在下一次发布进行，前提是没有运行中的 jar 再读旧结构。
- 每个 jar 内嵌它所知的最高模式版本。启动时若数据库的模式版本更高，拒绝启动并报错。
- 回滚目标必须是认识当前模式的 jar。模式只能前进，回到更早的模式只能恢复备份。
- 代码回滚同样受版本钉住约束。在更高版本上执行过步骤的运行，回滚后先用 `arctl runs replay --dry-run` 确认旧代码能重放。
- JDK 升级独立于 jar 升级。本设计只用 final 特性，换 JDK 不改变正确性；仍然建议在 CI 的多 JDK 矩阵里跑完一致性套件再换（NFR-14）。

### 10.4 运行手册

每份手册分症状、诊断、处置、注意事项四步。诊断只使用 `arctl` 与指标，处置不直接修改 `runs` 与 `events`。

- **R1 运行卡住不动**
  - 症状：`Client.await` 长时间不返回；状态长期停在 `PENDING`、`RUNNING` 或 `SUSPENDED`。
  - 诊断：`arctl runs get <run_id>` 看 `status`、`owner_id`、`lease_until`、`wakeup_at`、`cancel_requested`；`arctl runs events <run_id>` 看最后一条事件；`SUSPENDED` 时用 `arctl timers list` 和 `arctl approvals list` 确认在等什么；`arctl runs replay --dry-run <run_id>` 排除重放错误。
  - 处置：等审批的交审批人处理；`PENDING` 且无人认领的，核对是否有 worker 注册了对应的 `(agent_type, agent_version)` 与队列；`RUNNING` 且租约已过期的，按 R3 检查回收器与存储；确认要终止的用 `arctl runs cancel <run_id>`。
  - 注意事项：不要直接修改 `runs.status` 或 `events`；取消不可逆；终态运行不能原地重启。
- **R2 漂移失败**
  - 症状：运行 `FAILED`，错误种类 `Drift`；`ar_drift_detected_total{policy="fail"}` 上升，通常紧随一次发布。
  - 诊断：`arctl runs events <run_id>` 读该步骤 `STEP_SCHEDULED` 中的 `name` 与 `fingerprint`，与当前代码生成的描述符比较，定位变化的字段；`arctl runs replay --dry-run` 列出其他会漂移的在途运行。
  - 处置：暂停发布，回滚 jar，或从 `acceptsVersions` 中去掉旧版本；修复代码使描述符一致，或确认无害后把该 Agent 的 `DriftPolicy` 改为 `ALLOW` 并列出匹配模式；已 `FAILED` 的运行是终态，修复后以相同输入发起新运行。
  - 注意事项：新运行有新的 `run_id`，幂等键随之改变，下游需按业务键去重；不要为了消除告警全局改成 `ALLOW`；漂移只在记忆化命中时出现，预检要覆盖全部在途运行。
- **R3 租约抖动**
  - 症状：`ar_lease_lost_total` 持续上升；`attempt` 持续增加而事件日志没有新进展。
  - 诊断：`arctl runs list` 找 `attempt` 偏高的运行；`arctl runs events <run_id>` 中若相邻两条 `RUN_RECOVERED` 之间没有任何步骤事件，说明每次接管都没有进展；`RUN_RECOVERED` 的 `from_epoch`、`previous_owner` 指出争用双方；`ar_store_op_duration_seconds` 判断是否存储变慢使心跳无法确认；JVM 长时间停顿看 GC 日志。
  - 处置：存储慢的，解决数据库瓶颈或锁冲突（见 10.1 节）；进程资源紧张的，降低 `concurrency`；必要时调大 `leaseTtl` 或缩短 `heartbeatInterval`。
  - 注意事项：栅栏保证抖动不写坏数据，代价只是重复执行；调大 `leaseTtl` 会同比延长接管时间；正常唤醒后的重放同样追加 `RUN_RECOVERED`，单看事件数量不能判定抖动。
- **R4 定时器积压**
  - 症状：`ar_wakeup_latency_seconds{reason}` 升高；`arctl timers list` 中大量已到期的 `pending` 行。
  - 诊断：`arctl timers list` 看最早的 `fire_at`，确定延迟了多久；`ar_timers_fired_total` 的速率若贴近每秒 100 个，说明扫描器满负荷；核对是否刚经历过停机。
  - 处置：停机造成的积压由扫描器自行消化；持续积压的增加 worker（PostgreSQL）；下游被瞬时压垮的，临时降低 `concurrency`。
  - 注意事项：不要手工把 `timers` 行改成 `fired`，`TIMER_FIRED` 与解决在同一事务，手工改动会使投影与日志不一致；秒级抖动不是故障。
- **R5 数据库恢复**
  - 症状：数据损坏、误删或主库不可用，需要从备份恢复。
  - 诊断：确认备份时间点；恢复后在只读状态下执行 `arctl runs verify`；`arctl runs list` 统计非终态运行。
  - 处置：停止全部 worker；按 8.8 节恢复；执行 `arctl runs verify`；与外部系统核对备份之后发生的副作用；再启动 worker。
  - 注意事项：备份之后的信号、审批决定和取消请求全部丢失，需由调用方重发；已在外部完成的动作会重做，下游必须按幂等键去重。
- **R6 磁盘写满**
  - 症状：写事务失败，SQLite 返回 `SQLITE_FULL`；`ar_lease_lost_total` 上升。
  - 诊断：检查数据库所在磁盘的用量；用 `arctl runs events` 找出占用空间的大载荷来源；核对是否执行过 `arctl prune`。
  - 处置：先腾出空间；空间恢复后 worker 自动接管，不需要修补数据；事后执行保留与归档，把大对象外置。
  - 注意事项：不要删除数据库文件，也不要直接从 `events` 删行。
- **R7 毒步骤运行**
  - 症状：单个运行反复失败；`ar_step_attempts_total` 上升而完成数不增长；`arctl runs events <run_id>` 中连续出现 `STEP_FAILED`。
  - 诊断：从 `STEP_FAILED` 读 `error{kind, code, message}`、`attempt` 与 `next_attempt_at`；`Transient` 指向依赖故障，`Permanent` 与 `Validation` 指向代码或输入问题。
  - 处置：依赖故障的，恢复依赖后按持久化退避自动续跑；代码或输入问题的，用 `arctl runs cancel <run_id>` 终止，修复后以修正后的输入发起新运行。
  - 注意事项：毒运行只影响自身，退避期间不占线程，但每次重试都要重新认领并完整重放；重试耗尽属于业务失败，不计入完成率。
- **R8 残留片段线程**
  - 症状：`ar_abandoned_fragments_total` 持续增长；线程转储里 `ar-run-` 前缀的线程数超过 `concurrency`。
  - 诊断：`jcmd <pid> Thread.dump_to_file -format=json <file>`，按线程名列出残留片段，再从 `arctl runs get` 查对应运行的最后事件，定位是哪个 handler 没有返回。
  - 处置：该 handler 所属的步骤通常会以 `scheduled` 留在投影里，由接管者按在途策略处理；修复 handler 使其响应中断，或在 `ToolOptions` 里给它声明超时。
  - 注意事项：残留线程不占名额，也不占数据库连接；它是否已经在外部生效，取决于 handler 自己，按结果未知的规则对账。

**本章要点**

- 栅栏约束运行时数据库的写入，不撤回已发出的外部请求；结果未知需对账。
- 目标值以每步骤的预算表示，接管时间 45 秒由默认租约与回收周期推导，全部有待实测。
- 运行固定在启动它的 `agent_version` 上；模式迁移显式应用，旧 jar 面对更新的模式拒绝启动；JDK 升级独立于 jar 升级。
- 八份运行手册共用一条纪律：只用 `arctl` 与 `Client` 操作，不直接修改 `runs` 与 `events`。

## 11. 安全

运行时在 v1 的安全立场是一个明确的取舍：不做沙箱，不做认证，把力气放在三件事上，即信任边界写清楚、内容数据可以加密、审计记录不能修改。

### 11.1 信任边界

```mermaid
flowchart LR
  subgraph P["受信任：嵌入应用进程"]
    A["Agent 函数与工具 handler"]
    R["runtime"]
  end
  J["信任锚：数据库"]
  L["模型提供方"]
  T["工具目标"]
  A -->|"只经步骤 API"| R
  R -->|"带栅栏的事务"| J
  L -->|"不受信任的响应"| A
  T -->|"不受信任的结果"| A
```

- **受信任的进程内代码**：Agent 函数、工具 handler、模型适配器与运行时本身。它们共享进程的全部权限，包括内存、文件、网络、数据库连接和解密密钥。运行时不沙箱它们，也沙箱不了：Security Manager 自 JDK 24 起被永久禁用（JEP 486），进程内没有基于权限的代码隔离（调研 §5.6）。
- **信任锚**：数据库。日志、投影、租约、栅栏与审计记录都以数据库为准（P2），拿到数据库写权限等于拿到运行时的全部能力。
- **不受信任的输入**：模型提供方的响应、工具目标的返回、信号载荷与运行输入。它们可能携带提示注入、畸形结构或超大数据，运行时只把它们当作载荷保存，不解释其内容。

需要保护的资产：事件日志与投影中的业务数据，数据库口令、模型密钥与 `Cipher` 密钥，审批与取消的决定权，审计记录的完整性，以及进程所在主机的资源。

| 访问级别 | 可以做到 | 做不到 | 对策 |
|---|---|---|---|
| 只控制外部输入 | 用恶意内容诱导 Agent 调用危险工具；返回超大载荷 | 直接写入日志；绕过描述符校验 | 高风险动作用 `approval`；`maxPayloadBytes`；提示词把外部内容当数据 |
| 能调用 `Client` | 用伪造输入启动运行；发信号；请求取消 | 改写已有回执、事件或运行的所有权（F2） | 嵌入应用在 `Client` 之前认证并校验输入 |
| 只读数据库 | 读到全部载荷、信号与审批内容 | 写入任何状态 | 启用 `Cipher`；最小权限的只读角色 |
| 能写数据库 | 伪造事件、审批决定与租约，一切保证失效 | 无 | 凭证隔离与数据库审计；用 `arctl runs verify` 事后发现 |
| 能在进程内执行代码 | 读出内存中的密钥与凭证；任意网络访问 | 无 | 供应链审查（见 11.5 节）；不可信逻辑放到进程外经 `TOOL` 调用 |

**设计理由**：不做沙箱，保证是没有跨进程开销，步骤 API 是普通的方法调用；代价是 Agent 代码与工具 handler 必须像依赖库一样被审查，运行时对进程内的恶意代码没有防御能力。需要执行不可信代码（例如模型生成的代码）时，把它放进容器或 WASM 运行时，作为 `TOOL` 调用。

### 11.2 数据保护

- 可选的静态加密：`Options.cipher` 传入实现即启用，为空则明文存储。算法固定为 AES-256-GCM，用 JDK 自带的 `javax.crypto`，每条记录独立加密。
- 加密范围：`events.payload` 与 `step_results` 的 `input`、`output`。保存同类内容的 `runs.input`、`runs.output`、`signals.payload`、`approvals.request` 一并加密。
- 明文范围：标识符、名称、种类、指纹、状态与全部时间戳。错误对象随载荷一起加密，因为错误消息可能带有载荷片段。
- 记录格式：密钥 id、12 字节随机 nonce、密文与认证标签。附加认证数据取表名、主键与列名，密文被复制到别的行时解密失败。
- 大小校验针对加密前的明文，`maxPayloadBytes` 的行为与是否加密无关。
- 密钥来源：环境变量或密钥管理服务，永不写进载荷、日志或 `metadata`。
- 密钥轮换：记录前缀带密钥 id，轮换后新记录用新密钥，旧密钥保留到对应数据按保留策略删除。v1 不提供批量重加密。
- 轮换的硬约束：单个密钥加密的记录数不超过 2 的 32 次方，这是 AES-GCM 使用随机 nonce 时的调用次数上限。
- 密钥丢失等于数据不可读。密钥与数据库分开备份，恢复数据库时必须同时恢复那段时间用过的全部密钥。
- 载荷里放什么：密钥与口令用引用传递，例如环境变量名，由 handler 在执行时解析。工具声明与输出都会进入日志。
- 个人数据能不放就不放；必须放的受保留策略约束，因为事件不能修改或删除。不要把个人数据写进明文列。
- JFR 事件与日志键值里只放标识与大小，不放载荷内容。

**设计理由**：只加密内容列，不用整库加密。保证是两种方言共用一套代码，查询与运维工具不依赖密钥；代价是每次记忆化命中多一次解密，重放开销的目标值要在开启加密后重新测量。

### 11.3 访问控制与审计

v1 没有内置的主体模型。`Client` 是进程内 API，拿到它就能发信号、审批、取消和读取，对最终用户的认证与授权是嵌入应用的责任。`arctl` 则以数据库凭证作为唯一凭据，权限等于运行时本身。

| 操作 | 谁可以做 | 运行时记录什么 | 嵌入应用必须做什么 |
|---|---|---|---|
| `Client.signal` | 运行的所有者或授权的服务 | `SIGNAL_RECEIVED` 与载荷 | 认证调用方，校验载荷结构，重试时复用同一个 `signalId` |
| `Client.cancel` | 运行的所有者或运维 | `RUN_CANCEL_REQUESTED`，含 actor 与 reason | 认证调用方，填入真实操作者 |
| `Client.approve` | 具备审批角色的人 | `APPROVAL_RESOLVED`，含 outcome、actor、reason | 校验 actor 有权审批；v1 运行时不强制 |
| 读取类方法 | 运行的所有者、运维 | 不检查 | 不把 `Client` 直接暴露给终端用户 |
| `arctl` 全部命令 | 持有数据库凭证的运维 | 不检查 | 使用单独的数据库角色，开启数据库审计 |

审计记录与它的边界：

- `events` 提交后不能更新或删除（P2）。所有权变化看 `RUN_RECOVERED`，取消请求看 `RUN_CANCEL_REQUESTED`，信号看 `SIGNAL_RECEIVED`，副作用看 `STEP_SCHEDULED` 与对应回执。
- 审批的审计记录是 `APPROVAL_RESOLVED` 事件与 `approvals` 行上的 actor、reason、decided_at。决定只被接受一次，条件是状态仍为 `pending`，之后不可更改；到期记为 `Expired`。
- 强制手段：PostgreSQL 上运行时角色对 `events` 只授予 `INSERT` 与 `SELECT`，清理作业使用单独角色。SQLite 没有权限系统，只靠代码约束。
- 粒度：心跳不进日志，审计记录的是所有权变化，不是每次续约。
- 局限：拿到数据库写权限的人可以伪造任何记录。审计的可信度等于数据库的可信度，v1 不提供哈希链一类的防篡改机制。

**设计理由**：审计放在事件日志而不是单独的审计表，保证是审计与状态变化在同一事务提交；代价是审计的保留期与运行的保留期绑定。Spring AI 的文档明说它不认证审批人也不防重放（调研 §4.3），本设计同样把认证留给应用，但把"一个审批只接受一个决定"做进了存储层。

### 11.4 多租户

`runs.namespace` 列已预留。v1 只写入单一命名空间 `default`，没有按命名空间过滤的语义。现在留列是为了之后启用时不需要迁移。v1 的租户隔离只能在运行时之外实现：每个租户一个部署实例。v1.1 有两种方案：每租户一个数据库，或者按 `namespace` 列做行级过滤；若选行级过滤，过滤条件只能写在 `store` 层的一处，并由 `store.conformance` 在两种方言上覆盖。

邻居噪声的限制在 v1 与 v1.1 都适用：

- `concurrency` 与 `stepConcurrency` 限制单个进程的并发，租户通过 `RegisterOptions.queue` 映射到队列。
- `maxPayloadBytes` 限制单行大小，保留策略限制总量。
- `RunOptions.priority` 由调用方给出，嵌入应用必须归一化，不能让终端用户自行设值，否则高优先级运行会饿死其他运行。

### 11.5 供应链

- **最小依赖**：运行时的直接依赖是 `org.slf4j:slf4j-api`、`org.xerial:sqlite-jdbc`、`org.postgresql:postgresql`（42.7.13，BSD-2-Clause）与 `com.zaxxer:HikariCP`（7.1.0，Apache-2.0）；测试另有 `org.testcontainers:testcontainers-postgresql`（2.0.5，MIT）。两个后端在同一个 jar 里，只用 SQLite 的应用会多带 pgjdbc 与 HikariCP，拆成多模块留到准备发布时。每个直接依赖记入依赖清单并写明理由与许可证。工具 handler 引入的依赖同样适用，因为它们在进程内运行。
- **版本钉住**：`pom.xml` 随仓库提交，发布构建不允许 `SNAPSHOT` 依赖与 `dependencyManagement` 之外的版本覆盖。Maven Central 上发布的 pom 记录全部依赖版本，相当于内嵌的依赖清单。
- **漏洞扫描**：每次合并请求与每日定时任务各运行一次依赖与 JDK 的漏洞扫描，存在可达且已有修复版本的漏洞时阻断发布。JDK 本身也在扫描范围内：旧补丁版本的 JDK 可能带着已知漏洞。
- **发布溯源**：在 CI 中构建，记录 JDK 与全部依赖版本，产物附 SHA-256 校验文件与签名。`arctl` 与运行时库同源构建。
- **默认无遥测**：运行时不收集使用数据。出站连接只有数据库、模型提供方、工具目标，以及运维配置的指标与追踪端点；未配置时不监听端口。
- **预览特性**：发布物里不得出现 `--enable-preview` 编译的类。CI 用字节码扫描核对 class 文件的主版本号不超过 65（Java 21）。

**本章要点**

- Agent 代码与工具 handler 是受信任的进程内代码，运行时不沙箱也沙箱不了；数据库是信任锚；模型与工具返回的内容是不受信任的输入。
- 静态加密只覆盖内容列，标识与状态保持明文；密钥来自环境或密钥管理服务，永不放进载荷。
- v1 不做认证，嵌入应用负责；审批决定只被接受一次做进了存储层。
- 运行时依赖只有四个，各有明确用途：日志门面、两个 JDBC 驱动、一个连接池；默认无遥测；发布物不含预览特性。

## 12. 可观测性与调试

可观测性不参与正确性：事件日志是唯一真值（P2），指标、日志与追踪全部丢失也不改变任何运行的结果。它们只回答两个问题：系统现在是否健康，这个运行为什么表现如此。以下均为设计，尚无任何一项被实现或测量。

### 12.1 监听器接口

与 Go 版直接接受 OpenTelemetry 的 `Tracer` 不同，Java 版的核心不依赖任何可观测性框架。运行时定义一个进程内的监听器接口，`Options.listener` 传入实现，运行时在固定的位置回调它：

```java
// 设计：进程内的结构化事件回调。实现在运行时内部的线程上被调用，不得阻塞，不得抛出异常。
public interface Listener {
    default void onRunEvent(RunEvent event) { }    // 认领、恢复、挂起、终结、续接、租约丢失
    default void onStepEvent(StepEvent event) { }  // 意图、回执、记忆化命中、漂移
    default void onStoreEvent(StoreEvent event) { } // 每次存储调用的方法名、结果、耗时
}
```

事件对象只带标识、种类、错误种类和耗时，不带载荷内容。指标、日志、追踪和 JFR 都是这个接口的消费者：运行时自己附带一个内置实现，把事件转成 12.2 节的指标与 12.3 节的日志；Micrometer 与 OpenTelemetry 的桥接作为可选工件发布。这样核心不绑定框架，Spring Boot 应用也能把事件接到自己的观测栈上。

设计理由：接口是运行时自己的，保证是核心零可观测性依赖、事件形状由协议决定而不随框架变化；代价是要为每个想支持的框架写一个桥接，而桥接本身可能漏掉某个事件，所以事件清单是一致性测试的一部分。

### 12.2 指标

| 指标 | 类型 | 标签 | 用途 |
|---|---|---|---|
| `ar_runs_total{status}` | 计数 | `status`：终止状态 | 完成率目标值；失败与取消的趋势 |
| `ar_run_duration_seconds` | 直方图 | 无 | 运行从创建到终止的总时长，含等待时间 |
| `ar_step_duration_seconds{kind}` | 直方图 | `kind`：步骤种类 | handler 耗时分布 |
| `ar_step_attempts_total{kind}` | 计数 | `kind`：步骤种类 | 尝试数与步骤数之比即重试率 |
| `ar_replays_total` | 计数 | 无 | 非首次执行的次数，反映恢复与唤醒的频率 |
| `ar_drift_detected_total{policy}` | 计数 | `policy`：`fail`、`warn`、`allow` | 发布后漂移的数量 |
| `ar_lease_lost_total` | 计数 | 无 | 租约丢失，持续增长即抖动 |
| `ar_queue_depth{queue,status}` | 仪表 | `queue`、`status` | 各队列的积压与在途数量 |
| `ar_wakeup_latency_seconds{reason}` | 直方图 | `reason`：`timer`、`signal`、`approval`、`child` | 唤醒延迟目标值 |
| `ar_store_op_duration_seconds{op}` | 直方图 | `op`：存储方法名 | 数据库健康，锁冲突表现为耗时上升 |
| `ar_timers_fired_total` | 计数 | 无 | 定时器吞吐，贴近上限说明扫描器满负荷 |
| `ar_fragments_active` | 仪表 | 无 | 正在执行的片段数，应不超过 `concurrency` |
| `ar_store_wait_seconds` | 直方图 | 无 | 片段等待存储执行器的时间，它升高说明数据库是瓶颈 |
| `ar_abandoned_fragments_total` | 计数 | 无 | 被放弃的片段线程，持续增长说明有 handler 吞掉了中断 |

- 标签纪律：`run_id` 永远不出现在指标标签里，`step_seq`、`session_id`、`idempotency_key` 同理。标签只能取自有限集合。
- 指标不携带载荷内容。
- 唤醒延迟在数据库一侧计算起点：定时器取 `fire_at`，信号取 `SIGNAL_RECEIVED` 的时间，审批取 `APPROVAL_RESOLVED` 的时间，子 Agent 取子运行终止的时间。这样延迟不依赖 worker 的时钟（P5）。
- 指标由嵌入应用在运维指定的端点暴露，未配置时不暴露。
- JVM 层面的指标（堆、GC、载体线程池）由宿主的 JVM 指标方案提供，运行时不重复采集。

设计理由：指标固定为 14 个，标签集合有界。保证是基数恒定，长期存储的成本可预测；代价是单个运行的诊断不能依靠指标，要用日志、JFR 与 `arctl`。

### 12.3 日志与追踪

运行时用 SLF4J 记日志，核心的唯一依赖。日志上下文显式地作为键值写进每条事件，不依赖 MDC：`run_id`、`step_seq`、`owner_epoch`、`agent_type`、`attempt`；与具体运行无关的日志（如认领循环）只带 `owner_id`。在虚拟线程上每片段复制一次 MDC 是可以做到的，但那要求运行时替用户决定日志后端，显式键值把选择留给用户。

| 级别 | 记录内容 |
|---|---|
| ERROR | 存储操作失败，运行以 `FAILED` 终止 |
| WARN | `LeaseLostException`，`OutcomeUnknown`，`WARN` 与 `ALLOW` 策略下放行的漂移，被放弃的片段 |
| INFO | 运行的生命周期事件：认领、恢复、挂起、终止 |
| DEBUG | 逐步骤的细节，包括记忆化命中；生产环境默认关闭 |

- 重放的日志量：记忆化命中不逐条记录。
- 一次片段结束时输出一条汇总日志，包含重放的步数、新执行的步数、耗时与漂移次数。10,000 步历史的重放默认只产生一条日志。
- 日志不输出载荷内容，只输出载荷大小或 `input_digest`。

追踪通过监听器桥接到 OpenTelemetry，只有两种跨度：

| 跨度 | 何时创建 | 属性 |
|---|---|---|
| `ar.run` | 每次执行一个片段，从加载投影到函数返回 | `run_id`、`agent_type`、`agent_version`、`owner_id`、`owner_epoch`、`attempt`、是否为重放、结束状态、错误种类 |
| `ar.step` | handler 真正执行时；等待型步骤在首次记录等待时 | `run_id`、`step_seq`、`kind`、`name`、`fingerprint`、`attempt`、结束状态、错误种类与代码 |

- 记忆化命中不创建 `ar.step`，只在 `ar.run` 的属性里累计命中次数。
- 追踪上下文不持久化。首次执行延续 `Runtime.start` 调用方的追踪，之后的每次重放各自开始一条追踪，靠 `run_id` 属性检索串联。
- 并发步骤的分支线程由运行时包装，OpenTelemetry 的 `Context` 存在 ThreadLocal 里，不会自动跟到新线程（调研 §3.5.8）；桥接实现要在起分支时 `Context.wrap`，核心不为此负责。
- 采样由嵌入应用配置的 SDK 决定，运行时自身不采样。

设计理由：三种信号带同一组标识。保证是一个问题可以先由指标发现，再在追踪里看耗时，最后用 `arctl runs events` 还原事实；代价是标识在三处重复，并且追踪不跨重放连续。

### 12.4 JFR

运行时定义自己的 JFR 事件类，继承 `jdk.jfr.Event`。这个基类的用法在 JDK 21 到 27 的 API 文档里完全一致（调研 §2.3.5），所以事件类用 `--release 21` 编译即可在全部受支持的 JDK 上使用。

| 事件 | 记录的字段 | 用途 |
|---|---|---|
| `ar.RunFragment` | `runId`、`agentType`、`ownerEpoch`、`attempt`、`replayedSteps`、`executedSteps`、`outcome`、`drifts` | 一次片段从开始到结束，带 duration |
| `ar.StepExecuted` | `runId`、`stepSeq`、`kind`、`name`、`attempt`、`errorKind` | handler 真正执行的步骤，带 duration |
| `ar.StoreCall` | `operation`、`outcome`、`bytes` | 每次存储调用的耗时与写出字节 |

三个用法：

- **把运行时事件和 JVM 事件对上。** 同一次录制里，`ar.StepExecuted` 旁边就是 GC、锁竞争、I/O 事件，按线程和时间对齐，可以直接看出一个慢步骤是慢在 handler 还是慢在数据库。
- **核对线程模型。** 录制里的 `jdk.VirtualThreadStart` 与 `jdk.VirtualThreadEnd` 默认关闭，需要时打开，配合线程名前缀数出片段数与分支数。
- **不要用 `jdk.VirtualThreadPinned` 判断 JDBC 占用。** native 调用期间它不触发（调研 §3.5.2）。要知道有多少片段在等数据库，看 `ar.StoreCall` 的 duration 与 `ar_store_wait_seconds`。

事件类只记录标识与计数，不记录载荷。JFR 的开销由 `shouldCommit()` 控制：没有录制时事件不提交，热路径上只多一次布尔判断。JDK 25 新增的 `@Contextual` 注解可以让 `jfr print` 在 JVM 事件旁显示 `run_id`，它放在多版本 jar 的 `META-INF/versions/25/` 下，不抬高基线。

### 12.5 告警

| 告警 | 触发条件 | 严重级别 | 运行手册 |
|---|---|---|---|
| 待认领运行积压 | `ar_queue_depth{queue,status="PENDING"}` 持续 15 分钟高于 worker 并发总量 | 警告 | R4 |
| 唤醒延迟超标 | `ar_wakeup_latency_seconds{reason}` 的 p99 持续 10 分钟超过目标值 | 警告 | R4 |
| 租约丢失持续发生 | `ar_lease_lost_total` 连续 5 分钟增长 | 严重 | R3 |
| 存储变慢 | `ar_store_op_duration_seconds{op}` 的 p99 持续 5 分钟超过步骤开销目标值的两倍 | 严重 | R3 |
| 数据库不可达 | `ar_store_op_duration_seconds` 没有新样本，日志持续出现存储异常 | 紧急 | R3 |
| 过期租约未回收 | `runs` 中为 `RUNNING` 且 `lease_until` 早于数据库时间超过 10 秒的行数大于零 | 严重 | R1 |
| 运行失败率上升 | `ar_runs_total{status}` 中失败的占比在 1 小时窗口内超过 0.1% | 警告 | R7 |
| 发布后出现漂移 | `ar_drift_detected_total{policy="fail"}` 在发布之后有增量 | 严重 | R2 |
| 磁盘剩余空间不足 | 数据库所在磁盘的剩余空间低于运维设定的阈值 | 严重 | R6 |
| 定时器扫描器满负荷 | `ar_timers_fired_total` 的速率持续 10 分钟贴近每秒 100 个 | 警告 | R4 |
| 审批长期无人处理 | `arctl approvals list` 中有超过业务时限的 `pending` 审批 | 提示 | R1 |
| 残留片段线程 | `ar_abandoned_fragments_total` 持续增长 | 警告 | R8 |
| 片段数超过名额 | `ar_fragments_active` 大于 `concurrency` | 严重 | R8 |

阈值都是初始值（估算），要在 `arctl bench` 与试运行之后调整。每条告警都对应一份运行手册。

### 12.6 调试工具

`arctl` 直接读数据库，不依赖运行中的进程。在 SQLite 部署里它以只读方式打开数据库（8.3 节），需要写入的命令要求 worker 已停止。

| 命令 | 作用 | 输出 |
|---|---|---|
| `arctl runs list` | 列出运行，可按状态与 Agent 类型筛选 | 运行摘要：状态、`attempt`、`owner_id` |
| `arctl runs get <run_id>` | 查看单个运行 | `runs` 行的全部字段 |
| `arctl runs events <run_id>` | 按序号输出事件日志 | 逐条事件的 `seq`、类型、`step_seq`、`writer_epoch`、时间与载荷 |
| `arctl runs cancel <run_id>` | 请求取消 | 请求是否被接受 |
| `arctl runs signal <run_id>` | 向运行发送信号 | 信号是否进入收件箱 |
| `arctl runs verify` | 校验 `fold(events)` 与投影一致 | 不一致的运行及其差异 |
| `arctl runs replay --dry-run <run_id>` | 用当前代码离线重放，不写数据库 | 是否通过，报错的位置与种类 |
| `arctl runs migrate` | 把在途运行钉到新的 `agent_version` | 被改写的运行数 |
| `arctl timers list` | 列出定时器 | 状态与到期时间 |
| `arctl approvals list` | 列出审批 | 审批请求、审批人、截止时间 |
| `arctl approvals decide` | 做出审批决定，记录 actor 与 reason | 决定是否被接受 |
| `arctl migrate` | 显式应用模式迁移 | 已应用的迁移版本 |
| `arctl prune` | 按保留期导出并删除终态运行 | 导出文件与删除的运行数 |
| `arctl bench` | 运行基准测试 | 10.2 节各目标值的实测结果 |

- **离线重放检查**：`arctl runs replay --dry-run <run_id>` 加载一个运行的投影，用当前 jar 的代码重新执行 Agent 函数。已有记录结果的步骤直接返回记录值，不调用任何 handler，不写数据库。它需要应用提供 Agent 的注册方式，所以以应用的 classpath 运行，而不是一个独立的 jar。
- 它的用途有三个：发布前预检（见 10.3 节），排查 `Nondeterministic` 与 `Drift`，验证补丁标记是否按预期生效。
- 局限：漂移只在记忆化命中时出现，首次执行的步骤不会报错；Agent 函数违反 D3 的行为在离线环境中的表现可能与线上不同。
- **跟踪日志尾部**：`arctl runs events <run_id>` 可以反复执行，每次从上次读到的最大 `seq` 之后看新增事件。`writer_epoch` 为 0 的事件来自控制面，其余来自执行器。
- 典型路径：指标发现异常，用 `arctl runs list` 定位运行，用 `arctl runs get` 看所有权与租约，用 `arctl runs events` 看最后几条事件；状态为 `SUSPENDED` 时用 `arctl timers list` 或 `arctl approvals list` 确认在等什么；仍无法解释时用 `arctl runs replay --dry-run`；怀疑线程问题时用 `jcmd <pid> Thread.dump_to_file` 或开一次 JFR 录制。
- 开启静态加密后，`arctl` 显示载荷明文需要 `Cipher` 的密钥。

**本章要点**

- 核心不依赖可观测性框架：一个进程内的监听器接口，14 个 `ar_` 指标与日志都由内置实现产生，Micrometer 与 OpenTelemetry 的桥接是可选工件。
- 日志上下文是显式键值，不依赖 MDC；标签只取有限集合，`run_id` 永远不做标签。
- JFR 事件把运行时步骤和 JVM 事件放在同一条时间线上；`jdk.VirtualThreadPinned` 发现不了 JDBC 占用。
- 每条告警对应 10.4 节的一份运行手册，阈值都是待调整的初始值。

## 13. 测试与验收

本章定义运行时在发布前必须通过的检查：测试层级、带编号的场景契约、故障注入矩阵、基准，以及 v1.0 的验收清单。所有阈值都是目标值；本章只规定如何验证，不声称任何一项已经通过。

### 13.1 测试策略

| 层级 | 测试对象 | 方法 | 通过标准 |
|---|---|---|---|
| 单元测试 | `journal` 编解码与 `fold`、描述符与指纹计算、退避计算 | JUnit 参数化用例 | 全部通过；覆盖率阈值作为 CI 门禁，数值在 M1 确定 |
| 黄金样例 | 事件与投影的线格式、规范化摘要 | 一组语言无关的 JSON 样例，Go 与 Java 两个原型各跑一遍 | 两个原型对同一样例算出相同的摘要、折叠出相同的投影 |
| 存储一致性套件 | `Store` 的全部方法 | 同一套用例分别运行 SQLite 与 PostgreSQL | 两种方言结果一致 |
| 投影属性测试 | `fold(events) == projection` | jqwik 随机生成事件序列，含崩溃后的残留状态 | 折叠结果与 `step_results` 逐字段一致 |
| 重放确定性测试 | Agent 函数与步骤记忆化 | 同一日志重放多次，并用新 jar 重放旧日志 | 输出逐字节一致，handler 调用计数为 0 |
| 并发压力测试 | 认领、心跳、栅栏、信号消费 | jcstress 在多线程下反复执行 | 没有出现两个所有者、重复消费或丢失更新 |
| 故障注入 | 两次持久状态变更之间的每个间隙，以及租约到期到回收器释放之间的间隙 | `KillPoint` 加子 JVM | 13.3 节矩阵逐行通过 |
| 多 JDK 矩阵 | 全部上述测试 | JDK 21、25、27 各跑一遍 | 结果一致；字节码扫描确认没有预览特性 |
| soak 测试 | 长时间混合负载 | 启动、等待、取消、崩溃注入交替进行 | 线程数与堆内存无单调增长 |
| 基准测试 | 步骤开销、重放、吞吐、唤醒、接管 | JMH 加固定负载 | 达到 13.4 节列出的目标值 |

跨进程的崩溃目前有一道真实的用例（13.6 节 G-01）：启动一个子 JVM，在步骤执行中把它强杀，由另一个进程接管。13.3 节矩阵其余各行的 `KillPoint` 注入还没有开始，那些场景仍在进程内模拟，做法是直接写入崩溃后会留下的状态。

**黄金样例。** 一组放在仓库里的 JSON 文件：每个样例是一个运行的事件序列和期望得到的步骤投影，外加一批"JSON 值与期望摘要"的对照。Go 版与 Java 版各自用自己的实现跑这组样例。它锁定的正是调研时实测出的差异：`STEP_SCHEDULED` 的描述符是顶层三个键；规范化 JSON 对 `<>&`、U+2028 和增补平面字符的键怎么处理（调研 §3.5.6）。样例由两版共同维护，任何一方想改线格式都要先改样例。

**故障注入用子 JVM 而不是进程内抛异常。** 只有进程真正消失，JDBC 连接里未提交的事务、缓冲区和线程池才不会替运行时收拾残局，崩溃时的持久状态才与生产一致。钩子在发布 jar 里是一次原子读加一次空判断。

```java
// 设计：package io.github.shangxinxiaolin.spool.testing。KillPoint 埋在两次持久状态变更之间。
// 生产进程中 sink 为 null，调用是空操作；子 JVM 模式下命中目标注入点时直接 Runtime.halt()。
public final class KillPoint {
    private static final AtomicReference<Consumer<String>> SINK = new AtomicReference<>();

    public static void hit(String name) {
        Consumer<String> sink = SINK.get();
        if (sink != null) {
            sink.accept(name);
        }
    }
}
```

子 JVM 的终止用 `Runtime.halt()`：它不执行关闭钩子，也不运行 finalizer，是不依赖操作系统的"进程崩溃"。需要模拟更粗暴的终止时，父进程用 `ProcessHandle.destroyForcibly()`。父进程缩短 `leaseTtl`、`heartbeatInterval` 与轮询间隔，使接管在秒级完成，测试不依赖真实时间等待。父进程通过环境变量把目标注入点传给子 JVM。

两个 `lease.*` 场景需要"进程冻结而不是终止"（旧所有者活着但不写入）。Java 没有跨平台的 SIGSTOP，替代做法是在子 JVM 内让目标片段线程在注入点无限 park，父进程通过一个文件信号唤醒它。语义等价：旧所有者存活、持有旧的纪元、之后又恢复写入。

**副作用台账。** 凡是通过条件里有"副作用次数"的用例，计数只以副作用台账为准。台账运行在被测运行时之外：测试父 JVM 里的一个 HTTP 服务，用自己的存储，与被测运行时的数据库无关，也不导入运行时的任何包。它只追加。每次调用记一行：自增的 `seq`、副作用名、调用方给的运行标识、幂等键（没有就留空）、`took_effect`（带键且该键已出现过的调用记为未生效）。

| CI 作业 | 内容 | 阻塞合并 |
|---|---|---|
| lint | `-Xlint:all -Werror`（现有 pom 已开）、格式检查、字节码扫描（class 主版本不超过 65） | 是 |
| unit | `mvn test`，JDK 21 | 是 |
| golden | 黄金样例 | 是 |
| conformance | `mvn test` 一条命令：`Store` 契约套件与 PostgreSQL 专属的并发用例，加上运行时场景在两种后端上各跑一遍（`runtime-on-postgres` 执行）。PostgreSQL 由 Testcontainers 提供，需要 Docker；或由 `SPOOL_TEST_POSTGRES_URL` 指定。本机没有时跳过，`CI` 环境下跳过即失败 | 是 |
| gauntlet | 13.6 节的荆棘滚轮，标记为 `gauntlet` 的测试；包含在 `mvn test` 里，两种后端各跑一遍 | 是，任何一道失败即不合格 |
| jdk-matrix | unit 与 conformance 的 SQLite 部分，JDK 25 与 27 | 是 |
| determinism | 重放确定性测试与属性测试，固定随机种子的回归集 | 是 |
| fault | 13.3 节矩阵，每个注入点一个用例 | 是 |
| stress | jcstress 认领与栅栏 | 每夜 |
| bench | 13.4 节 B-1 到 B-4，与目标值比对 | 超阈值时阻塞 |
| soak | 每夜固定时长，发布前一次 24 小时 | 发布前阻塞 |

### 13.2 场景契约

每条通过条件都是二元可判定的；验证方式一列取值为 13.1 节的层级名称。S-01 到 S-45 与 Go 版的编号和含义一致，S-46、S-47 是 Java 版新增。

| 编号 | 类型 | 场景 | 通过条件 | 需求 | 验证方式 |
|---|---|---|---|---|---|
| S-01 | 正常 | 含 3 个步骤的运行完成后再次重放 | handler 调用计数为 0，返回输出与首次逐字节一致 | FR-3、FR-6 | 重放确定性测试 |
| S-02 | 正常 | 幂等工具步骤在回执前崩溃后重试 | 重试调用的幂等键等于 `{run_id}/{step_seq}`，台账按键去重后生效的记录只有 1 条 | FR-4 | 故障注入 |
| S-03 | 正常 | `sleep` 等待 60 秒 | 等待期间运行状态为 `SUSPENDED`，线程转储里没有该运行的片段线程，到点后进入 `COMPLETED` | FR-7、NFR-9 | 集成测试 |
| S-04 | 正常 | 运行挂起等待名为 `reviewed` 的信号，随后 `Client.signal` | 步骤返回该信号载荷，`signals` 行被标记为已消费，再次重放不重复消费 | FR-8 | 集成测试 |
| S-05 | 正常 | 审批人调用 `Client.approve` | 步骤返回 `APPROVED`，`approvals` 行记录 actor 与 reason，运行到达 `COMPLETED` | FR-9 | 集成测试 |
| S-06 | 正常 | 父运行调用 `ctx.subAgent` | 子运行行与 `CHILD_STARTED` 在同一事务提交，父步骤输出等于子运行 output | FR-10 | 集成测试 |
| S-07 | 正常 | `ctx.parallel` 执行 3 个工具分支 | 三个分支步骤的 `step_seq` 等于声明顺序，回执均为 `succeeded` | FR-11 | 集成测试 |
| S-08 | 正常 | `Transient` 错误两次后第三次成功 | 步骤最终 `succeeded`，`attempt` 为 3，每次重试间隔大于 0 且不超过 `min(30 s, 1 s × 2^(n-1))`，以数据库时间戳测量 | FR-16 | 集成测试 |
| S-09 | 正常 | 长运行调用 `ctx.continueAsNew` | 当前运行 `CONTINUED`，后继运行 `PENDING` 且 `continued_from_run_id` 指向当前运行 | FR-14 | 集成测试 |
| S-10 | 正常 | `Client` 的查询、等待、事件、列表方法 | 返回的运行状态、事件序列与数据库内容一致 | FR-19 | 集成测试 |
| S-11 | 正常 | `arctl runs get` 与 `arctl runs replay --dry-run` | 退出码为 0，输出包含 `run_id` 与全部事件类型 | FR-20 | CLI 子进程测试 |
| S-12 | 正常 | 一次完整运行后的可观测性输出 | `ar_runs_total` 增加且不含 `run_id` 标签，监听器收到 `ar.run` 与 `ar.step` 两种跨度事件，日志含 `run_id`、`step_seq`、`owner_epoch` | FR-21、NFR-10 | 可观测性断言 |
| S-13 | 边界 | 相同幂等键调用 `start` 两次 | 两次返回同一 `run_id`，`runs` 表只有一行 | FR-1 | 集成测试 |
| S-14 | 边界 | 步骤输出超过 `maxPayloadBytes` | 步骤以 `Validation` 失败并抛 `PayloadTooLargeException`，超限载荷未写入事件 | FR-2 | 单元测试 |
| S-15 | 边界 | 非幂等 `TOOL` 在回执前崩溃 | 重放时 Agent 函数收到 `OutcomeUnknown`，工具调用计数保持 1 | FR-5 | 故障注入 |
| S-16 | 边界 | 审批到期无人处理 | 步骤返回 `EXPIRED`，`approvals` 行状态为 `expired` | FR-9、FR-13 | 集成测试 |
| S-17 | 边界 | 信号与等待超时几乎同时到期 | 事件日志只有一条 `STEP_RESUMED`，另一个解决是空操作 | FR-8 | 集成测试 |
| S-18 | 边界 | 取消后 Agent 函数继续调用步骤 | 该调用抛出 `Cancelled`，运行终态 `CANCELLED`，事件含 `RUN_CANCELLED` | FR-12 | 集成测试 |
| S-19 | 边界 | 运行超过 `RunOptions.timeout` | 扫描器写入 `RUN_FAILED`，error kind 为 `Timeout`，片段线程被中断 | FR-13 | 集成测试 |
| S-20 | 边界 | `ctx.parallel` 分支内调用 `sleep` | 规划期抛出错误，未写入任何 `STEP_SCHEDULED` | FR-11 | 单元测试 |
| S-21 | 边界 | worker 未注册运行对应的 `agent_version` | 运行保持 `PENDING` 不被认领；注册后一个轮询间隔内被认领 | FR-15 | 集成测试 |
| S-22 | 边界 | 两个 worker 同时认领同一批 `PENDING` 运行 | 每个运行只有一条 `RUN_STARTED`，`owner_epoch` 为 1 | FR-17 | 存储一致性套件 |
| S-23 | 回归 | handler 执行中终止子 JVM | 45 秒内（目标值）另一 worker 追加 `RUN_RECOVERED` 且 `owner_epoch` 加一，运行到达正确终态 | FR-17、NFR-3 | 故障注入 |
| S-24 | 回归 | 租约过期且回收器释放后，旧 worker 追加事件 | 事务回滚并抛 `LeaseLostException`，`events` 中没有旧纪元的新事件 | FR-17 | 故障注入 |
| S-25 | 回归 | 模型版本变更后重放挂起运行 | 默认策略下运行 `FAILED` 且 error kind 为 `Drift`；`ALLOW` 列表命中时回放记录输出 | FR-6 | 重放确定性测试 |
| S-26 | 回归 | 重放时步骤顺序改变，或吞掉 `Suspended` | 运行 `FAILED`，error kind 为 `Nondeterministic`，code 为 `suspend_swallowed` 或顺序错误码 | FR-6 | 重放确定性测试 |
| S-27 | 回归 | 新代码通过 `ctx.patch` 改变步骤序列 | `PATCH_MARKER` 只写一次，重放按记录值走同一分支 | FR-15 | 重放确定性测试 |
| S-28 | 回归 | 随机事件序列含崩溃残留后折叠 | `fold(events)` 与 `step_results` 逐字段一致 | FR-2、NFR-17 | 投影属性测试 |
| S-29 | 回归 | 随机时刻终止子 JVM 的一批运行 | 全部运行到达终态，重复副作用仅限幂等键可去重的范围，完成率不低于 99.9%（目标值） | NFR-1、NFR-2 | 故障注入 |
| S-30 | 回归 | 关闭 worker 时存在在途运行与挂起运行 | 停止认领；`drainTimeout` 内完成的运行终态正确，其余在租约过期后被接管 | NFR-16 | 集成测试 |
| S-31 | 回归 | 一致性套件在 SQLite 与 PostgreSQL 上运行 | 全部用例在两种方言上通过且结果一致 | FR-18、NFR-14 | 存储一致性套件 |
| S-32 | 回归 | 旧版本数据库文件执行 `arctl migrate` | 迁移成功，旧运行可被重放并到达终态 | NFR-15、NFR-17 | 集成测试 |
| S-33 | 回归 | 旧 jar 产生的日志用新 jar 重放 | 输出逐字节一致，没有 `Drift` 或 `Nondeterministic` 错误 | NFR-15 | 重放确定性测试 |
| S-34 | 边界 | 步骤开销基准 B-1 | 每步耗时 p99 不高于 10 毫秒（SQLite）或 20 毫秒（PostgreSQL），每步恰好 2 个写事务（目标值） | NFR-4、NFR-5 | 基准测试 |
| S-35 | 边界 | 重放基准 B-2 | 10,000 步历史恢复 p99 不高于 2 秒（目标值） | NFR-7 | 基准测试 |
| S-36 | 边界 | 吞吐基准 B-3 | 不低于 100 步每秒每进程（目标值） | NFR-8 | 基准测试 |
| S-37 | 边界 | 唤醒延迟基准 B-4 | 信号 p99 不高于 2 倍轮询间隔，定时器 p99 不高于扫描间隔加轮询间隔（目标值） | NFR-6 | 基准测试 |
| S-38 | 回归 | 24 小时混合负载 soak B-7 | 线程数与堆内存无单调增长，`ar_abandoned_fragments_total` 不增长 | NFR-9 | soak 测试 |
| S-39 | 边界 | 以运行时角色对 `events` 执行 UPDATE 或 DELETE；载荷与日志中出现环境变量里的密钥值 | 写入被拒绝，事件内容不变；密钥值出现即失败 | NFR-11、NFR-13 | 存储一致性套件 |
| S-40 | 边界 | 开启 `Cipher` 后运行并直接查询数据库 | payload 列为密文，标识列明文可查，重放输出与明文运行一致 | NFR-12 | 集成测试 |
| S-41 | 边界 | 非幂等 `TOOL` 在意图事务提交后、handler 启动前崩溃 | 重放时 Agent 函数收到 `OutcomeUnknown`，该步骤的 handler 调用计数为 0；按 5.8 节对账后，台账中生效的调用恰好 1 次 | FR-5 | 故障注入 |
| S-42 | 边界 | 非幂等 `TOOL` 在外部调用已到达下游、回执事务提交前崩溃 | 重放时 Agent 函数收到 `OutcomeUnknown`，该步骤的 handler 调用计数保持 1；对账查到上一次调用的结果，台账中生效的调用恰好 1 次 | FR-5 | 故障注入 |
| S-43 | 回归 | 暂停回收器，让旧 worker 在租约截止时或之后申请续期、写回 | 即使行仍是 `RUNNING` 且纪元未变，两种请求均抛 `LeaseLostException`，租约与日志不变 | FR-17 | 故障注入 |
| S-44 | 回归 | 接管事务提交后，下一个新步骤的意图事务提交前终止子 JVM | 再次接管后追加第二条 `RUN_RECOVERED`，其 `from_epoch` 等于上一次接管的纪元；最终输出与无故障基准逐字节一致 | FR-17、NFR-1 | 故障注入 |
| S-45 | 回归 | 13.4 节的任务基线在 6 个逻辑切割点各崩溃一次后恢复 | 每个切割点下独立台账中重复生效的副作用为 0，运行到达与无故障基准相同的终态，恢复成功率 100%（目标值） | NFR-1、NFR-2 | 故障注入 |
| S-46 | 边界 | 载体线程数为 1，一个片段在等数据库，另一个虚拟线程被启动 | 另一个虚拟线程的启动延迟不超过 50 毫秒；存储执行器的线程是平台线程 | NFR-18 | 集成测试 |
| S-47 | 边界 | 发布 jar 在 JDK 21、25、27 上运行一致性套件；扫描 jar 内全部 class 文件 | 三种 JDK 上结果一致；class 主版本不超过 65，没有 `--enable-preview` 编译的类 | NFR-14 | 多 JDK 矩阵 |

S-41 与 S-42 对未声明幂等的 `EFFECT` 各重复一遍。S-46 的做法就是调研时用的放大实验（调研 §3.5.2）：`-Djdk.virtualThreadScheduler.parallelism=1`。

灾备演练（8.8 节）：先备份，再让退款生效，然后恢复到意图之前。断言外部账本仍有退款、恢复库中无意图；校验日志不能发现这笔退款。对账前禁止重启和重新提交；核实后阻止重发，台账中仍只有一笔退款。

### 13.3 故障注入矩阵

每行对应一个 `KillPoint` 注入点，行首反引号里的名称就是注入点名。「依赖的保证」一列指向提供该保证的章节。

| 注入点 | 崩溃时的持久状态 | 重启后的预期行为 | 依赖的保证 |
|---|---|---|---|
| `step.before_intent_tx` | 该步骤没有任何事件，投影无记录 | 视为新领地：重新写入 `STEP_SCHEDULED` 并执行 handler | 事务原子性，见 5.1 节 |
| `step.after_intent_tx` | `STEP_SCHEDULED` 已提交，步骤 `scheduled`，无回执，handler 尚未启动 | 幂等种类以同一幂等键重新执行；非幂等 `TOOL` 与 `EFFECT` 不重试，报告 `OutcomeUnknown`（S-41） | 三步协议，见 5.8 节 |
| `step.after_handler` | 外部调用已到达下游，回执事务未开始 | 幂等 handler 由下游按键去重；`LLM` 重新调用；非幂等 `TOOL` 与 `EFFECT` 报告 `OutcomeUnknown`（S-42） | P1、幂等键，见 5.8 节 |
| `step.after_receipt_tx` | 步骤 `succeeded` 或 `failed`，回执事件已追加 | 重放命中，直接返回输出或错误，handler 不执行 | 记忆化，见 5.3 节 |
| `step.after_failure_tx` | `STEP_FAILED` 已提交，步骤 `waiting`（`wait_kind = 'retry'`） | 到 `next_attempt_at` 后由 `TIMER_FIRED` 置为 `retry_ready` 并唤醒，重放时写新一轮意图事务再重试 | 持久退避，见 9.3 节 |
| `child.after_start_tx` | 子运行行与 `CHILD_STARTED` 已提交，父步骤 `waiting` | 父重放时挂接同一 `child_run_id`，不创建第二个子运行 | 同事务创建，见 7.5 节 |
| `wait.after_waiting_tx` | 步骤 `waiting`，运行 `SUSPENDED`，`timers` 或 `approvals` 行存在 | 重放时再次挂起，不重复创建定时器或审批行 | 等待原语，见 5.3 节 |
| `wait.before_resolution_tx` | 解决事务未提交，步骤仍 `waiting` | 定时器到点或决定到达后再次执行解决事务 | 解决事务可重入，见 9.2 节 |
| `wait.after_resolution_tx` | 步骤 `succeeded`，`STEP_RESUMED` 已追加，运行 `PENDING` | 运行被认领并重放，等待步骤直接返回解决载荷 | 解决事务原子性 |
| `signal.after_accept_tx` | `SIGNAL_RECEIVED` 已提交，`signals` 行未消费 | 下次重放 `waitForSignal` 直接消费该信号，不进入 `waiting` | 缓冲信号，见 5.10 节 |
| `cancel.after_request_tx` | `RUN_CANCEL_REQUESTED` 已提交，运行仍 `RUNNING` | 重放时首个步骤调用抛出 `Cancelled`，终态 `CANCELLED` | 取消协议，见 6.5 节 |
| `patch.after_marker_tx` | `PATCH_MARKER` 已提交 | 重放读取记录值，补丁表达式不再求值 | 补丁标记，见 5.11 节 |
| `run.after_terminal_tx` | `RUN_COMPLETED` 或 `RUN_FAILED` 已提交 | 运行不再被认领，`Client.get` 返回终态与 output | 终态事务 |
| `run.after_continue_tx` | 当前运行 `CONTINUED`，后继运行 `PENDING` | 后继运行被认领执行，当前运行不再执行 | 续接，见 7.6 节 |
| `run.after_recovered_tx` | 认领事务已提交：运行 `RUNNING`，纪元已加一，`RUN_RECOVERED` 已追加 | 租约再次过期后再次接管，追加第二条 `RUN_RECOVERED`；中间那个纪元除自己的 `RUN_RECOVERED` 外没有写入事件（S-44） | 重放只读，见 5.3 节；认领，见 5.6 节 |
| `lease.expired_before_reap` | 运行仍 `RUNNING`，租约到期而回收器尚未释放 | 旧进程新发的续期与写回均被拒绝（S-43） | F1、F3、F5 |
| `lease.expired` | 运行仍 `RUNNING`，`lease_until` 已过期，旧进程卡死 | 回收器释放之前运行不可被认领；释放之后旧进程的写入抛 `LeaseLostException` | F1、F3、F4、F6，见 5.6 节 |
| `process.random_kill` | 上述任一状态 | 终态与无故障基准一致，重复副作用仅限幂等键可去重的范围 | 全部保证的合取 |

设计理由：注入点只放在两次持久状态变更之间，因为崩溃的唯一后果是"持久状态停在某个已提交事务之后"；枚举这些间隙就穷尽了崩溃点，矩阵的行数是有限的。`run.after_recovered_tx` 是认领事务与下一个意图事务之间的间隙，重放本身不写日志，所以这一行只有一个持久状态。两个 `lease.*` 行的间隙由数据库时钟界定，不由进程内的两次写入界定，所以单列。

```mermaid
sequenceDiagram
    participant T as 测试父进程
    participant A as 子 JVM A（旧 owner）
    participant D as 数据库
    participant B as 子 JVM B（新 owner）
    T->>A: 启动，环境变量指定注入点
    A->>D: 提交步骤意图
    A->>A: 命中 KillPoint，Runtime.halt()
    T->>D: 断言持久状态：scheduled 且无回执
    T->>B: 启动新的 worker
    B->>D: 租约过期后认领，追加 RUN_RECOVERED
    B->>D: 重放并写出回执
    T->>D: 断言终态与副作用计数
```

每行矩阵至少一个用例；`process.random_kill` 以固定随机种子运行一批运行，种子入库，保证失败可复现。

### 13.4 基准测试

基准把 10.2 节的目标值原样作为通过阈值。写放大一列的事务计数通过存储层的监听器统计，不依赖数据库自身的监控视图。每项基准预热后运行 5 轮，报告 p50、p95、p99 与原始数据；CI 只比对阈值。空操作步骤使用声明为幂等的 `effect`，handler 立即返回。

| 编号 | 负载 | 指标 | 通过阈值（全部为目标值） |
|---|---|---|---|
| B-1 | 单个 worker 顺序执行 1,000 个空操作 `effect` 步骤 | 每步耗时（不含 handler）p50 与 p99；每步写事务数 | p99 不高于 10 毫秒（SQLite）、20 毫秒（PostgreSQL）；恰好 2 个写事务 |
| B-2 | 重放含 1,000 与 10,000 个已记录步骤的运行 | 从 `loadJournal` 到首个新步骤执行的耗时 p99 | 每步不高于 1 毫秒；10,000 步恢复 p99 不高于 2 秒 |
| B-3 | `concurrency` 32 个运行各执行 100 个空操作步骤 | 每进程的步每秒 | 不低于 100 步每秒（SQLite，不计 handler 耗时） |
| B-4 | 挂起的运行被信号或定时器唤醒各 1,000 次 | `ar_wakeup_latency_seconds{reason}` p99 | 信号不高于 2 倍轮询间隔；定时器不高于扫描间隔加轮询间隔 |
| B-5 | handler 执行中终止子 JVM 100 次 | 崩溃到 `RUN_RECOVERED` 的时间 | 全部不高于 45 秒（默认参数） |
| B-6 | 1,000 次运行各承受一次随机时刻终止 | 到达 `COMPLETED` 的比例 | 不低于 99.9%（不含业务错误导致的 `FAILED`） |
| B-7 | 24 小时混合负载：启动、等待、取消、注入崩溃 | 活跃线程数、堆内存、数据库连接数的时间序列 | 三条曲线无单调增长 |

环境与报告要求：硬件、操作系统、JDK 版本与发行版、JVM 参数、SQLite 版本、PostgreSQL 版本、磁盘类型全部写入报告；PostgreSQL 与 worker 同机。JVM 的基准要说明预热方式，报告里分开列前若干轮与稳定后的数据。

### 13.5 验收清单

v1.0 的完成定义，每一项都是二元的：

- [x] 荆棘滚轮（13.6 节）全部通过，并在两种后端上各跑一遍。这是其余各项之前的门槛。
- [ ] 13.2 节的 47 个场景全部通过，每个场景有对应的自动化测试。
- [x] `store.conformance` 在 SQLite 与 PostgreSQL 上全部通过。
- [ ] 13.3 节矩阵逐行通过，每个注入点有独立用例。
- [ ] jcstress 对认领、续期、栅栏、信号消费零违反。
- [ ] 黄金样例在 Go 与 Java 两个原型上通过。
- [ ] 24 小时 soak 完成，线程数与堆内存无单调增长。
- [ ] B-1 到 B-5 达到目标值，报告附环境信息与原始数据。
- [ ] 退款演示（S-41、S-42、S-45）的脚本、台账原始数据与报告入库。
- [ ] 2.3 节每条 FR 与 NFR 至少对应一个已通过的场景。
- [ ] `arctl` 全部子命令在 10.4 节运行手册中演练过一次。
- [ ] 上一版本的数据库文件经 `arctl migrate` 升级成功，旧运行可重放。
- [ ] 在 JDK 21、25、27 上各跑一遍一致性套件；发布 jar 的字节码扫描通过。
- [ ] 指标名与 12.2 节清单一致，且没有 `run_id` 标签。
- [ ] 审批决定、`RUN_RECOVERED`、`RUN_CANCEL_REQUESTED` 在事件与日志中可追溯。
- [ ] 文档各章齐全，交叉引用有效，术语与词表一致。
- [ ] 发布产物附 SHA-256 校验文件与签名。

### 13.6 荆棘滚轮

合格的定义只有一条：荆棘滚轮全部通过。它是按行为而不是按模块组织的一组测试，每道栅栏对应运行时的一句承诺，通过条件都是二元的；任何一道失败，不论其余测试通过多少，这个构建都不合格。

- 标记为 `gauntlet` 的测试就是荆棘滚轮。`mvn test` 总是包含它；单独运行用 `mvn test -Dgroups=gauntlet`。
- 除只属于一种后端的用例外，每道栅栏在 SQLite 与 PostgreSQL 上各跑一遍，也就是 13.1 节的 `runtime-on-postgres` 执行。
- 新增或修改运行时行为时，先在这里加一道栅栏，或者改一道已有的。
- 每道栅栏都核对 `fold(events) == projection`。

| 编号 | 承诺 | 用例 | 通过条件 |
|---|---|---|---|
| G-01 | 进程在步骤执行中被杀，另一个进程从断点接管 | `KilledWorkerProcessTest`：启动真实的子 JVM，在第 23 步的 handler 执行中把它强杀，由测试进程接管 | 留下的状态是前 22 步有回执、第 23 步只有意图没有回执；接管后前 22 步的 handler 调用次数为 0，第 23 到 30 步各 1 次；第 23 步用的幂等键仍是 `{run_id}/23`；`RUN_STARTED` 与 `RUN_RECOVERED` 各一条 |
| G-02 | 有回执的步骤不重做，模型的输出只取一次 | `EffectStepsTest.replaysRecordedStepsWithoutRunningTheirHandlersAgain`、`RecoveryTest.aRunWhoseWorkerDiedIsTakenOverWhenItsLeaseExpires`、`QuickStartTest.anAgentThatWaitsForAnApproval` | 挂起再唤醒、租约过期再接管之后，各步骤的 handler 与模型调用次数都是 1 |
| G-03 | 回执丢失时按幂等性处理 | `RecoveryTest.aStepSafeToRetryThatLostItsReceiptIsRunAgain`、`RecoveryTest.aStepNotSafeToRetryThatLostItsReceiptReportsAnUnknownOutcome` | 幂等的步骤用同一个键重做；非幂等的步骤不重做，向 Agent 代码报告 `OutcomeUnknown` |
| G-04 | 瞬时故障自愈，不重做已完成的步骤 | `RateLimitedModelCallTest.aRateLimitedCallHealsItselfWithoutRedoingTheStepsBeforeIt`、`RecoveryTest.aTransientFailureIsRetriedAfterItsBackoffUnderTheSameKey` | 30 步的任务在第 23 步被限流两次后自行完成；其余步骤各调用 1 次，第 23 步 3 次；每次重试前各有一条 `STEP_FAILED`、`TIMER_FIRED` 和 `RUN_RECOVERED`，说明运行确实挂起过又醒过来 |
| G-05 | 重试有上限，耗尽后明确失败，进度保留 | `RateLimitedModelCallTest.aCallThatStaysRateLimitedFailsLoudlyAndKeepsTheStepsBeforeIt`、`RecoveryTest.retriesStopWhenThePolicyRunsOut` | 默认策略 3 次之后运行是 `FAILED`，错误种类 `Transient`，代码是适配器给的；前 22 步各调用 1 次且都有回执；最后一个事件是 `RUN_FAILED`，此后的扫描周期里日志不再变化 |
| G-06 | 挂起的运行不占线程，也不占租约 | `SuspendedRunHoldsNoThreadTest` | 运行是 `SUSPENDED` 且租约为空；片段线程和它上一个 handler 的线程都已结束，等待期间没有该运行的新线程；信号到达后照常完成 |
| G-07 | 慢的模型调用不阻塞其他运行，也不会因超过租约而被重复 | `SlowModelCallTest` | 一个模型调用被拖住两个半租期：其间另一个运行照常完成；租约没有丢，没有 `RUN_RECOVERED`，模型对这一步只被调用 1 次 |
| G-08 | 漂移默认失败；步骤的种类、名称、顺序或数量变化判为不确定 | `EvolutionTest.aChangedToolContractIsDriftAndTheDefaultPolicyFailsTheRun`、`EvolutionTest.aRenamedStepIsNondeterminismNotDrift`、`EvolutionTest.fewerStepCallsThanRecordedIsNondeterminism` | 旧运行没有被静默走完：分别以 `Drift` 和 `Nondeterministic` 结束 |
| G-09 | 并行步骤的结果与完成顺序无关 | `ParallelTest.branchesRunAtTheSameTimeAndAnswerInDeclarationOrder`、`ParallelTest.theFailureOfTheLowestStepIsTheOneRaised` | 分支确实同时运行，结果按声明顺序返回；两个分支都失败时，抛出的是步骤号小的那个 |
| G-10 | 多个 worker 不重复执行；并发的事务不丢唤醒，也不共享运行 | `SeveralWorkersTest.twoWorkersShareTheQueueWithoutRunningAnythingTwice`、`PostgresStoreConcurrencyTest.claimersWorkingAtOnceNeverShareARun`、`PostgresStoreConcurrencyTest.aSignalNeverLeavesAWaitingRunStranded` | 两个 worker 分担 40 个运行，每个运行的 handler 只执行 1 次；8 个线程并发认领 240 个运行，没有一个被认领两次；信号投递与等待创建同时发生 200 轮，没有运行停在挂起。后两项只在 PostgreSQL 上运行 |
| G-11 | 存储原样保存 JSON 文本 | `StoreConformance.jsonTextIsGivenBackAsItWasWritten`，两种后端各跑一遍 | 键的顺序、空白、数字写法和转义读回来与写入时逐字节相同 |

截至 2026-12-10，11 道栅栏在两种后端上全部通过。

**栅栏要在该失败的时候失败。** 新增的两道做过变异验证：让重放不再复用已记录的结果，G-01 失败；让心跳不再续租，G-07 失败，失败信息里的模型调用序列是 `[slow, quick, slow]`，正是这道栅栏要防的重复调用。8.4 节的两条加锁规则也各有一次去掉锁就复现的记录。

**没有栅栏的地方。** 下面这些没有任何一道栅栏把关，不能当作已保证：

- 失败的运行从断点续跑。运行一旦 `FAILED`，重新发起就是从头开始（14.1 节）。
- 性能。每步 p99、重放耗时和 13.4 节的基准都没有测量，只有一次冒烟。
- 13.3 节矩阵的其余各行。G-01 覆盖的是 `step.after_intent_tx` 这一行的持久状态，handler 已经启动但没有完成；它用阻塞的 handler 代替 `KillPoint`，接管者是测试进程而不是第二个子 JVM。
- 长时间、多进程的压力，以及跨进程的取消、审批和子 Agent。
- 令牌流、`maxTokens` 预算，以及模型适配器对错误的归类。

**本章要点**

- 测试分十个层级，核心是黄金样例、存储一致性套件、`fold(events) == projection` 属性测试、jcstress 和子 JVM 故障注入。
- 47 个场景契约全部二元可判定，S-46、S-47 是 Java 版新增的；每条需求都能找到对应场景。
- 故障注入矩阵按"已提交事务之间的间隙"枚举崩溃点，共 18 行。
- 基准把 10.2 节的目标值原样作为阈值；JVM 的基准要说明预热方式。
- v1.0 的完成定义是 17 项二元清单，全部勾选才算发布。
- 合格只有一条定义：荆棘滚轮的 11 道栅栏全部通过；没有栅栏的地方不能当作已保证。

## 14. 实施计划与风险

### 14.1 实现状态

本节按 2026-12-10 的仓库状态写。`mvn test` 通过：`Store` 契约套件、运行时场景与荆棘滚轮先在 SQLite 上跑一遍，再在 PostgreSQL 上各跑一遍，全部在 JDK 21 上运行。核心运行时已经可以从公共 API 在两种后端上跑通：注册、发起运行、认领与心跳、步骤执行与重放、等待与唤醒、子 Agent、并发步骤、取消、续接与关闭；换成 PostgreSQL 之后，多个进程可以共用一个数据库。

**已实现并有测试覆盖的部分**

| 范围 | 内容 | 对应章节 |
|---|---|---|
| 公共 API | `Runtime`、`RunContext` 的全部步骤方法（`txEffect` 除外）、`Worker`、`Client`，选项与错误类型，三个控制信号 | 7.3、6.4 |
| 日志 | 17 种事件与载荷、原样嵌入的 JSON 值、摘要、`Journal.fold` 与行转移 | 4.5、5.2 |
| SQLite 存储 | 事务只用语句开启和结束；带校验和的迁移 001 到 003；认领、心跳、回收；带栅栏的写入与 `Tx` 失效；信号、定时器、审批、取消；子运行的结束事务解决父步骤，取消级联到子运行 | 8.1 到 8.3、5.6、5.10、9.2 |
| 执行器 | 片段的生命周期与五种结局；步骤编号、重放与描述符校验（含输入摘要）；三步协议与在途策略；重试退避；等待步骤与挂起后的复查；并发块；子 Agent；时钟与补丁标记；续接 | 5.1 到 5.11 |
| 线程 | 片段、handler、存储执行器与调度循环分属四类线程；存储执行器拒绝回调内的嵌套调用；handler 的超时、放弃与宽限期 | 6.1 到 6.6 |
| 调度与关闭 | 每个循环一个平台线程；优先级加防饥饿；并发上限；关闭时先排空再放弃，不取消运行 | 9.1、9.4、9.5、6.8 |
| 控制 | 同进程的取消直接通知片段；其他进程的请求在下一次扫描（默认 1 秒）或下一次带栅栏写入时生效 | 5.10 |
| 共用存储内核 | `JdbcStore` 把 `Store` 契约整个写一遍，协议的每条语句只有一份；`Session` 约定工作怎样跑在数据库上，`JdbcTx` 提供行锁、时钟与 JSON 参数的钩子；每个写事务先锁运行行再读时钟 | 8.1、8.4 |
| PostgreSQL 存储 | HikariCP 连接池；`READ COMMITTED` 加行锁；认领与回收用 `SKIP LOCKED`；死锁与无法串行化时整事务重来；迁移 001 到 003，与 SQLite 成对 | 8.4、8.6、9.1 |
| 一致性套件 | `StoreConformance` 在两种后端上各跑一遍；`PostgresStoreConcurrencyTest` 覆盖并发认领（S-22）、信号对等待、子运行结束对父运行取消、心跳对回收、并发迁移；运行时场景在 PostgreSQL 上再跑一遍 | 13.1 |
| 荆棘滚轮 | 11 道行为栅栏（13.6 节）。新增四类此前没有断言的行为：真实的子进程在步骤执行中被强杀后由另一个进程接管；模型调用被限流后的自愈与明确失败；慢的模型调用不阻塞其他运行；挂起的运行不占线程。其余是把已有的恢复、漂移、并行与多 worker 场景标成栅栏 | 13.6 |

每个端到端测试都核对 `fold(events) == projection`。执行器写出的投影行全部经过 `Journal` 的行转移方法，与折叠使用同一份代码，所以这条恒等式是靠构造成立的，不只是靠测试。

**实现与 v1.0 文字的差异**（均已同步进正文）

| 主题 | v1.0 的写法 | 实际做法 | 章节 |
|---|---|---|---|
| handler 的线程 | handler 跑在片段线程上 | handler 跑在自己的虚拟线程上，片段线程是唯一的写入者；宽限期满了放弃的是 handler，片段留下来写结束 | 6.1、6.5、6.6 |
| 关闭与失权 | 排空超时后中断片段 | 区分取消与放弃：放弃不写结束事件，运行留给接管者 | 5.10、6.8 |
| 吞掉挂起 | 结束事务带栅栏写入 `RUN_FAILED` | 运行已是 `SUSPENDED`，经 `withSuspendedRun` 写入 | 5.3、8.1 |
| 重放校验 | kind、name、指纹、步骤数 | 增加输入摘要，代码 `input_mismatch` | 5.5 |
| 并发块里的重试 | 未规定 | 失败回执不挂起，全部分支有回执后统一复查并挂起；`failFast` 只被终态失败触发 | 5.9、9.3 |
| 信号的解决值 | 载荷本身 | 信封 `{signal_id, payload}` | 5.2 |
| 规范化数字 | 只允许整数 | 十进制小数按文本归一 | 4.5 |
| 轮询退避 | 空认领退避到 1 秒 | 不退避 | 9.1 |
| API 命名 | `ToolContext`、`apply`、`Client.wait` | `StepContext`、`handle`、`Client.await` | 7.3 |
| 子运行的归属 | 未规定 | 进入子 Agent 的队列，继承会话、优先级与预算 | 7.5 |
| `EffectOptions` | 没有版本 | 增加 `version`，进入指纹 | 7.3、5.5 |
| 漂移策略的粒度 | 按步骤种类与 `name` 可配 | agent 级的策略，`ALLOW` 按 `name` 通配 | 5.5 |
| PostgreSQL 的 JSON 列 | `JSONB` | `json`：同样校验合法性，但原样保存文本 | 8.1 |
| PostgreSQL 的标识列 | `uuid` | `TEXT`，与 SQLite 相同 | 第 4 章、8.1 |
| 跨运行事务的锁序 | 未规定 | 不规定全序；死锁时整个事务重来，`withRun` 的回调因此可能运行不止一次 | 8.4 |
| 到期定时器的挑选 | 一条 `FOR UPDATE OF r SKIP LOCKED` 语句批量挑出并锁住 | 先不加锁地读一批候选，逐条在锁住运行行的事务里处理 | 9.2 |
| JSON 的两种转义 | 允许 | `\u0000` 与不成对的代理项转义在边界上拒绝，两种后端一致 | 8.5 |

**尚未实现的部分**

| 部分 | 现状 | 计划 |
|---|---|---|
| 模型提供方适配器、令牌流 | `Provider` 接口已有，由应用实现；`TokenSink` 没有 | M4 |
| `TxEffect`、`maxTokens` 的强制 | `maxTokens` 已记录，不强制 | M4 |
| 并发块里的子 Agent 分支 | `Branch` 只能声明 `LLM`、`TOOL`、`EFFECT` | v1.1 |
| 监听器、指标、JFR 事件、日志里的运行键值、`Cipher` | 未开始 | M5 |
| `arctl`、离线重放 | 未开始 | M5 |
| 失败运行的续接 | 运行以 `FAILED` 结束后不能从日志续跑，重新发起是一次从头开始的运行；计划提供带旧回执的分叉（`arctl runs fork`） | v1.1 |
| 测试辅助 | 按 13.3 节矩阵逐点注入的 `KillPoint`、jcstress、基准与黄金样例目录未开始。跨进程已有一道真实的用例（13.6 节 G-01），其余崩溃场景仍在进程内模拟，做法是直接写入崩溃后会留下的状态 | M2、M5 |
| 运行手册、多 JDK 矩阵 | 未开始；只在 JDK 21 上运行过 | M6 |

### 14.2 里程碑

估算口径：单人全职的人周数，已含每个里程碑自带的测试，不含评审与等待时间。M1 的估算比 Go 版多，原因写在表后。

进度（2026-12-10）：M1 到 M3 的功能范围，以及 M4 中除模型提供方适配器、令牌流、`TxEffect` 与 `maxTokens` 强制之外的部分，已在 SQLite 与 PostgreSQL 上实现（14.1 节）。各里程碑的验收还没有按 13.2 节的场景编号逐条对照。

| 里程碑 | 范围 | 验收 | 估算 |
|---|---|---|---|
| M1 存储修正与单步闭环 | 14.1 节的修改项；控制信号体系；JDBC 事务边界与 `Tx` 失效；迁移 002；黄金样例；一致性套件骨架；存储执行器；最小执行器加 `ctx.effect`；重放 | S-01、S-13、S-14、S-28、S-46、S-47 | 3 人周 |
| M2 恢复与栅栏 | 心跳、回收、纪元栅栏、在途策略、子 JVM 崩溃注入、jcstress；`Client` 的查询、等待与取消 | S-02、S-15、S-22、S-23、S-24、S-26、S-43、S-44 | 2.5 人周 |
| M3 持久等待 | 信号、审批、定时器、截止、持久退避、`parallel`；`arctl` 的查询与等待类命令 | S-03 到 S-08、S-16 到 S-21、S-30、S-41、S-42 | 3 人周 |
| 退款演示 | 13.4 节的任务基线在 SQLite 上的可运行版本，含独立副作用台账与六个逻辑切割点的注入脚本 | S-41、S-42、S-45 | 0.5 人周 |
| M4 Agent 层与双存储 | `llm`、`tool`、`subAgent`、provider 适配器、`TokenSink`、硬预算、`TxEffect`、`continueAsNew`；PostgreSQL 后端与完整的一致性套件 | S-06、S-07、S-09、S-10、S-31 | 3.5 人周 |
| M5 生产化 | 漂移策略与补丁标记、离线重放、故障矩阵其余行、基准、监听器与桥接、`Cipher`、保留与归档 | S-11、S-12、S-25、S-27、S-29、S-32 到 S-37、S-39、S-40 | 2.5 人周 |
| M6 验证与发布 | soak、多 JDK 矩阵、运行手册演练、文档、发布 | S-38 与 13.5 节的全部清单 | 1.5 人周 |
| 合计 | | | 16.5 人周 |

M1 比同类估算多出约一周，因为现有存储代码里有三处会在运行时出错的缺陷要先修，而且一致性套件必须先于执行器建立，否则修完也无从验证。M1 到 M3 加退款演示合计约 9 人周，目标是先打通"崩溃后能继续"的闭环，这段路上的验收不依赖任何模型调用。Agent 层放在 M4，因为它建立在租约、栅栏与等待原语之上。退款演示放在 M3 之后，因为它只用 M1 到 M3 已有的能力，却能最早回答"非幂等的退款在任一切割点崩溃后是否只生效一次"。

### 14.3 风险登记册

可能性与影响各取高、中、低三档；触发信号对应 12.5 节的告警或 CI 结果。

| 风险 | 可能性 | 影响 | 缓解措施 | 触发信号 |
|---|---|---|---|---|
| 现有存储代码的事务缺陷到集成时才暴露 | 高 | 高 | M1 先修，一致性套件先于执行器建立 | 一致性套件在 SQLite 上失败 |
| SQLite 单写者锁争用使步骤开销超过目标值 | 中 | 高 | 单 worker 部署、短事务；PostgreSQL 作为横向扩展出口 | B-1 的 p99 超过 10 毫秒；`SQLITE_BUSY` 出现 |
| handler 吞掉中断，残留片段线程累积 | 高 | 中 | `interruptGrace` 后放弃；指标；评审 handler 的中断处理 | `ar_abandoned_fragments_total` 增长 |
| `catch (Throwable t)` 吞掉控制信号 | 中 | 中 | 检测 `suspend_swallowed`；文档写明 | `Nondeterministic` 失败 |
| 心跳与扫描被 Agent 执行拖慢，活着的 worker 丢租约 | 低 | 高 | 三类线程分开；SQL 只在存储执行器上执行 | 无 GC 停顿时 `ar_lease_lost_total` 上升 |
| 与 Go 版的线格式不一致，两个原型不互通 | 高 | 中 | 黄金样例；两个原型各自修正 | 黄金样例失败 |
| 用了预览特性，换 JDK 就失效 | 中 | 高 | 字节码扫描；CI 的多 JDK 矩阵 | S-47 失败 |
| 租约过期后旧 handler 仍在运行并产生迟到写入 | 高 | 中 | 栅栏校验、中断片段线程、幂等键 | `ar_lease_lost_total` 上升 |
| 结果未知的对账负担落到 Agent 作者身上 | 高 | 中 | 文档化对账模式；鼓励把工具设计成幂等 | 步骤长时间停在 `scheduled` |
| 指纹粒度不当，过粗漏检、过细误报 | 中 | 中 | 指纹只覆盖影响输出的字段；先用 `WARN` 观测再收紧 | `WARN` 策略下的漂移占比偏高 |
| 载荷超过 1 MiB（大模型上下文、工具返回） | 高 | 中 | `maxPayloadBytes` 可配置；默认不记录步骤输入；对象存储留到 v1.1 | `Validation` 错误率上升 |
| sqlite-jdbc 维护不活跃，且全部经 JNI | 中 | 中 | 把驱动隔离在 `store.sqlite` 一个包里；PostgreSQL 路径不受影响 | 上游长期无安全补丁 |
| 构建或运行用的 JDK 带已知漏洞 | 中 | 高 | CI 扫描 JDK 与依赖；文档写明最低补丁版本 | 扫描报告 |
| Spring AI 3.0 的检查点与 AgentScope Durable 覆盖了本设计的定位 | 高 | 中 | 差异收窄到调研第 7 章的三条；与 Go 版共享协议 | 调研 §5.5 的六个条件里有新的项目满足 |
| 单人工期估算过于乐观 | 高 | 高 | M1 到 M3 先交付闭环，退款演示前移；M5 范围可裁剪 | 里程碑验收连续两周未达成 |

风险在每个里程碑结束时复审一次；高影响且缓解未落地的风险，优先级高于新增功能。

### 14.4 开放问题

每个问题给出需要做的决定和未决时的默认做法；默认做法足以让 M1 开工。

| 编号 | 问题 | 未决时的默认 |
|---|---|---|
| Q-1 | UUIDv7 自己实现还是依赖 `java-uuid-generator` | 自己实现，用 RFC 9562 的测试向量验证 |
| Q-2 | 日志门面用 SLF4J API 还是 JDK 自带的 `System.Logger`。前者是生态惯例，后者能做到核心零依赖 | SLF4J API；M1 结束时复核 |
| Q-3 | `arctl` 的打包方式 | 普通 jar 加 Picocli；jlink 镜像留给用户按自己的 JDK 生成 |
| Q-4 | 既没有取消也没有超时的 `InterruptedException` 怎样归类 | `Transient`，code 为 `interrupted` |
| Q-5 | 队列级上限 `queueLimits` 何时做 | v1.1 |
| Q-6 | 黄金样例放在仓库的什么位置 | 仓库根下的 `protocol/golden/`，Go 与 Java 的测试都读它 |
| Q-7 | PostgreSQL 的时间戳用 `BIGINT` 还是 `TIMESTAMPTZ`。Go 设计文档写的是后者，Go 原型用的是整数毫秒 | `BIGINT`，与 SQLite、两个原型保持一致；Go 文档需要同步 |
| Q-8 | SQLite 部署里 `arctl` 只读打开数据库是否足以规避 WAL-reset bug | 只读打开；需要写入的命令要求 worker 已停止 |
| Q-9 | 要不要做字节码静态检查器 | v1.1，只报告不阻断 |
| Q-10 | JUnit 是否升到 6 | 留在 5.14.5；坐标未变，可随时升 |
| Q-11 | `Client.stream` 阻塞式跟踪事件 | v1.1 |
| Q-12 | 仓库的许可证 | 发布前声明 |

**本章要点**

- 当前代码的骨架（接口、事件、折叠、编解码、模型）与设计一致；存储实现里有三处会在运行时出错的缺陷要先修；执行器与调度尚未开始。
- 六个里程碑加一个前置演示合计估算 16.5 人周；M1 到 M3 加演示约 9 人周，先打通不依赖模型的恢复闭环。
- 15 项风险里高影响的有 6 项，缓解都落在 M1、M2 与 M5 的验收里。
- 12 个开放问题都有默认做法，不阻塞 M1 开工。

## 15. 附录

### 15.1 设计取舍来源对照

本设计的每个主要决策都能在 Java 生态调研或 Go 版调研里找到先例，或者被明确标注为新增。「调研出处」指 [Java 生态调研](../research/agent-runtime-survey.md)的章节，「Go 调研」指 Go 版调研的章节。

| 设计决策 | 借鉴对象 | 调研出处 | 本设计的调整 |
|---|---|---|---|
| 从头重跑 Agent 函数，已记录的步骤不再执行 | Temporal、Restate、DBOS | 调研 §2.1、§3.1、§3.2；Go 调研 §3.2 | 保留。JDK 没有公开的 continuation API，所以 Java 与 Go 一样只能重放 |
| 按调用顺序给步骤编号，作为记忆化键 | Temporal 按序匹配命令；Restate 的命令序号；DBOS 的调用序号 | 调研 §2.1、§3.2；Go 调研 §3.2 | 保留。并发步骤在规划时按声明顺序分配序号 |
| 事件日志是唯一真值，步骤结果是可重建的投影 | Temporal 的事件历史；Spring AI 2.1 的会话事件 | 调研 §3.1、§3.4 | 执行热路径只读投影；日志用于审计、离线重放校验与重建 |
| 先记意图，再执行，最后记回执 | Temporal 每条命令一个状态机 | 调研 §3.1；Go 调研 §3.2 | 简化为意图与回执两个事务 |
| 描述符与指纹的漂移检测 | 无先例。AgentScope Durable 只比对版本字符串，Spring AI Alibaba 只比对工具调用 | 调研 §3.4、§5.5 | 本设计新增 |
| 版本钉住与补丁标记 | Temporal 的 `getVersion` 与 Worker Versioning；Restate 的不可变部署；AgentScope Durable 的三版本钉住 | 调研 §3.1、§3.2、§3.4；Go 调研 §3.2、§4.2 | 增加离线重放校验，作为迁移的前置步骤 |
| 所有权用栅栏纪元加租约表达 | DBOS、AgentScope Durable、Spring AI Alibaba 的执行租约 | 调研 §3.4；Go 调研 §3.2 | 与 Go 版相同的 F1 到 F6 |
| 等待时释放执行上下文 | 所有框架 | 调研 §3.2、§3.4 | 作为默认行为。挂起时虚拟线程退出，而不是停在 future 上 |
| 用异常展开调用栈实现挂起 | Restate Java 的 `AbortedExecutionException`；Temporal Java 的 `DestroyWorkflowThreadError` | 调研 §3.1、§3.2 | 控制信号取同样的形状：`Error` 的子类，不带栈轨迹，在片段边界接住。Go 版用返回哨兵错误 |
| 中断用户线程来传播取消 | 本设计新增。Temporal Java 与 Restate Java 都不中断 | 调研 §2.2、§3.1、§3.2 | 步骤 API 入口检查取消标志兜底，中断只是加速 |
| 数据库调用走有界的平台线程 | 本设计新增，依据是载体线程占用的实测 | 调研 §3.5.2 | 存储执行器。对 SQLite 在任何 JDK 上都必要 |
| 审批是一等步骤，决定带审批人与理由 | Temporal 的 Signal 加 `await`；Restate 的 awakeable | 调研 §4.1、§4.2；Go 调研 §4.4 | 附带不可变的审批审计记录与持久超时 |
| 结果未知与幂等键 | Temporal 上的 Pi agent 记录 outcome unknown；AgentScope Durable 的 `UNKNOWN` | 调研 §3.4；Go 调研 §4.5 | 标准化为 `OutcomeUnknown` 与 `ToolOptions.idempotent`；不像 AgentScope 那样要求执行方声明能力 |
| 续接新运行 | Temporal 的 Continue-As-New | 调研 §3.1；Go 调研 §3.1、§4.1 | 以事件数软上限加指标提示，不强制 |
| 确定性时钟 | Temporal 的 `Workflow.currentTimeMillis()`；Restate 的 `instantNow()` | 调研 §3.1、§3.2 | 实现为隐式步骤 `sys.clock`，时间取数据库时钟 |
| 数据库即协调点，没有独立服务端 | DBOS Java、Skipper、AgentScope Durable | 调研 §3.3、§5.1 | 保留。SQLite 起步，PostgreSQL 扩展 |
| 编译基线 Java 21，增强用多版本 jar | Temporal Java 的 `versions/21`；Restate 的 `versions/23` | 调研 §2.3.8、§3.1、§3.2 | 21 为基线；25 的增强放 `versions/25` |
| 可观测性走自己的监听器接口 | Temporal Java 的 `ReplayAwareLogger` 与 metrics scope | 调研 §3.1 | 核心不绑定框架；桥接是可选工件 |
| 对违规用法做字节码静态检查 | Temporal 的 `temporal-workflowcheck` | 调研 §3.1 | v1.1 的可选工具 |

### 15.2 与 Go 版的差异对照

事件类型、表结构、状态机、栅栏规则、幂等键与描述符结构没有差异。实现 Java 版时定下了几条 Go 原型还没有的协议细则，列在表的后半部分，标有"Go 版需同步"；它们要由同一组黄金样例在两边验证。其余差异集中在执行模型、API 形态和平台适配上。

| 维度 | Go 版 | Java 版 | 原因 |
|---|---|---|---|
| 执行载体 | 每个执行片段一个 goroutine | 每个执行片段一个虚拟线程 | 平台对应物 |
| 挂起的表达 | 返回哨兵错误 `ErrSuspended` | 抛出控制信号 `Suspended`，展开调用栈 | Java 没有多值返回；返回值表达不了控制流 |
| 取消 | 取消 context | 置取消标志加中断线程，步骤 API 入口兜底 | Java 的中断只能唤醒部分阻塞点 |
| 数据库访问 | 在 goroutine 上直接执行 | 经存储执行器，在平台线程上执行 | JDBC 驱动在调用期间占住载体线程 |
| 调度循环 | goroutine | 平台线程 | 同上 |
| 并发步骤 | goroutine 加信号量 | 片段为分支启动虚拟线程，并发度由片段掌握，回执统一由片段线程写；步骤 API 只认片段线程 | `StructuredTaskScope` 是预览；Java 能检测自起线程调用步骤 API；被放弃的分支不占名额 |
| 上下文 | 显式的 `ctx` 参数 | 显式的 `RunContext` 参数 | 相同。Java 不用线程本地或 ScopedValue |
| 错误 | `error` 返回值加 `errors.Is` | `StepException` 的 `kind()` 与 `code()`；运行时定义的子类可以用 `instanceof` | Java 的异常体系让重放错误可以保留类型 |
| 事务 API | 驱动的事务方法 | SQLite 用语句开启和结束事务；PostgreSQL 用 JDBC 事务 API | sqlite-jdbc 在自动提交模式下拒绝 `commit()` |
| PostgreSQL 时间戳 | `TIMESTAMPTZ` | `BIGINT` 毫秒 | 与 SQLite 和两个原型的实际做法一致（开放问题 Q-7） |
| 可观测性 | `Options.logger` 与 `Options.tracer`（OpenTelemetry） | 监听器接口加 SLF4J 键值；桥接是可选工件 | 核心不绑定可观测性框架 |
| JFR | 无 | 自定义事件，把运行时步骤和 JVM 事件放在同一条时间线上 | JVM 特有 |
| 沙箱 | 不做（设计取舍） | 不做，也做不了 | Security Manager 自 JDK 24 起禁用 |
| 并发正确性检测 | `go test -race` | jcstress | 平台对应物 |
| 模糊测试 | Go 原生 fuzzing | jqwik 属性测试 | 平台对应物 |
| 崩溃注入 | SIGKILL；冻结用 SIGSTOP | `Runtime.halt()`；冻结用片段线程 park | 没有跨平台的信号 API |
| 关闭信号 | SIGTERM、SIGINT 或 ctx 取消 | 宿主调用 `close()`；不注册关闭钩子 | 库不替宿主决定关闭流程 |
| 步骤 API 的位置 | 独立的 `step` 包 | `RunContext` 上的方法 | Java 没有包级函数，接口方法最自然 |
| 发布形态 | 单二进制 | 普通 jar；`arctl` 是带依赖的 jar | 平台对应物 |
| 事件、表、状态机、栅栏规则、幂等键、描述符 | 见 Go 设计第 4、5、7 章 | 完全一致 | 协议同源 |
| handler 的线程 | 在片段的 goroutine 上执行 | 在片段为它启动的虚拟线程上执行，片段线程是唯一的写入者 | 宽限期满了放弃 handler 而不是片段，结束由片段自己写 |
| 规范化数字 | 设计较早的写法是只允许整数 | 整数原样保留；其他数字按十进制文本归一，不经浮点 | 业务载荷里本来就有小数；Go 版需同步 |
| 信号等待的解决值 | 信号的载荷本身 | 信封 `{signal_id, payload}` | 步骤 API 据此区分"收到了载荷"与"超时"；Go 版需同步 |
| 重放校验 | kind、name、指纹、步骤数 | 增加输入摘要，代码 `input_mismatch` | 记录的结果属于另一个输入，重放它等于回答另一个问题；Go 版需同步 |
| 并发块里的重试 | 未规定 | 失败回执不挂起，全部分支有回执后统一复查并挂起；`failFast` 只被终态失败触发 | 兄弟分支还要继续写回执，而栅栏只放行 `RUNNING`；Go 版需同步 |
| 吞掉挂起 | 带栅栏写入 `RUN_FAILED` | 经 `withSuspendedRun` 写入 | 此时运行已是 `SUSPENDED`，普通栅栏会拒绝；Go 版需同步 |
| 取消与放弃 | 未区分 | 取消写 `RUN_CANCELLED`；关闭 worker 与租约丢失只是放弃，不写结束事件 | 关闭 worker 不应取消它的运行；Go 版需同步 |

### 15.3 参考资料

- [Java 生态调研](../research/agent-runtime-survey.md)，本仓库。它是本文所有「调研 §x.y」引用的来源。
- Go 详细设计与 Go 调研，位于同一工作区的 `go/` 下，不在本仓库里。协议同源，通用引擎在 Go SDK 中的实现步骤在那里。
- Temporal Java：[工作流定义的约束](https://docs.temporal.io/develop/java/workflows/basics)、[版本标记](https://docs.temporal.io/develop/java/workflows/versioning)、[测试](https://docs.temporal.io/develop/java/best-practices/testing-suite)。
- Restate：[Java SDK 文档](https://docs.restate.dev/develop/java/)、[外部事件](https://docs.restate.dev/develop/java/external-events)、[架构](https://docs.restate.dev/references/architecture)、[版本策略](https://docs.restate.dev/services/versioning)。
- JDK：[JEP 444 虚拟线程](https://openjdk.org/jeps/444)、[JEP 491 同步不再固定载体线程](https://openjdk.org/jeps/491)、[JEP 505 到 543 结构化并发](https://openjdk.org/jeps/543)、[JEP 506 Scoped Values](https://openjdk.org/jeps/506)、[JEP 12 预览特性](https://openjdk.org/jeps/12)、[JEP 486 永久禁用 Security Manager](https://openjdk.org/jeps/486)、[JDK 版本与支持路线图](https://www.oracle.com/java/technologies/java-se-support-roadmap.html)。
- 存储：[SQLite 的 WAL 模式](https://www.sqlite.org/wal.html)（第 11 节是 WAL-reset bug）、[sqlite-jdbc](https://github.com/xerial/sqlite-jdbc)、[pgjdbc 42.6.0 发布说明](https://jdbc.postgresql.org/changelogs/2023-03-17-42.6.0-release/)、[HikariCP 池大小](https://github.com/brettwooldridge/HikariCP/wiki/About-Pool-Sizing)、[PostgreSQL 的 `SKIP LOCKED`](https://www.postgresql.org/docs/14/sql-select.html)。
- 标准：[RFC 8785 JSON Canonicalization Scheme](https://datatracker.ietf.org/doc/rfc8785)、[RFC 9562 UUID](https://datatracker.ietf.org/doc/rfc9562)。

**本章要点**

- 19 条主要设计决策里，3 条是本设计新增（漂移检测、中断用户线程、数据库调用走平台线程），其余都能在 Java 生态或 Go 版调研里找到先例。
- 与 Go 版的差异全部在执行模型、API 形态和平台适配上，协议没有差异。
