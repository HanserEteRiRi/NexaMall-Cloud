# NexaMall V2 · 库存服务验证记录

M0 对应规划 R99，M1 对应 R100。各步的命令在对应提交的仓库根目录执行。使用 Windows x64、Temurin JDK 25.0.5.1+2、Maven Wrapper 3.3.4、Maven 3.9.11 和 Spring Boot 4.1.3。测试明细可在本地 `inventory-service/target/surefire-reports/` 查看。

## M0.1 · 工程构建通过

- 根 POM 只聚合库存服务。Java 编译目标为 25，Boot 父 POM 统一管理版本。保留旧模块及许可证。
- `.\mvnw.cmd -version` 确认 Maven 使用 Java 25。系统默认 JDK 21，验证时只为当前进程调整了 `JAVA_HOME` 和 `PATH`。受限环境无法读取 Wrapper 缓存，在具备缓存和依赖访问权限的环境中运行成功。
- `.\mvnw.cmd -B -ntp clean verify` 构建成功，随机端口启动测试 1 项通过，失败、错误、跳过均为 0。编译插件 3.15.0，Surefire 3.5.6，Tomcat 11.0.27。
- `java -jar inventory-service/target/inventory-service-2.0.0-SNAPSHOT.jar --server.port=0` 实际启动成功，确认日志出现 `Started InventoryApplication` 后停止进程。
- 已知提示包括 Maven 内置 Guice 的 Unsafe 弃用警告和测试中 Mockito 动态加载代理的警告，均未阻断本次验证。此步尚未接入数据库，下一步验证独立 PostgreSQL 的迁移与跨店读写。
- 推送核验通过，提交 `8062f937777e56876832cb553fa03ce467526430` 与推送后的 GitHub main 一致。

## M0.2 · 数据库迁移和读写通过

- `.\mvnw.cmd -B -ntp clean verify` 通过 2 项集成测试，失败、错误、跳过均为 0。启动检查已合并到迁移测试。Docker 引擎未运行，改用测试依赖 Zonky 2.2.3 创建独立的 PostgreSQL 17.12 原生进程。每个测试自动创建、关闭临时实例，无需配置已有数据库。
- 首次启动前 public 中没有表，启动后只有 `inventory` 和 Flyway 历史表。第二次启动未执行迁移，V1 成功记录仅 1 条，原库存保留。
- MyBatis-Plus 写入 A、C 两店同一 SKU，分别读回可用量 10 和 5，另一 SKU 未命中。数据库拒绝重复键、负可用量、负预留量，日志中相应约束错误为测试预期。
- `.\mvnw.cmd -B -ntp -pl inventory-service dependency:tree` 核对 MyBatis-Plus Boot 4 Starter 3.5.19、MyBatis 3.5.19、MyBatis-Spring 4.1.0、Flyway Core 和 PostgreSQL 模块 12.4.0、PostgreSQL JDBC 42.7.14、JUnit Jupiter 6.0.3。
- 已知限制为 MyBatis-Plus 提示缺少单列 `@TableId`。数据库主键为 `(shop_id, sku_id)`，查询同时指定两列，不使用单列 ById 方法。下一步验证内部预留、并发和回滚。
- 推送核验通过，提交 `08ea6c29b21a4ecccb57eb2347d22e89c828b6ab` 与推送后的 GitHub main 一致。

## M0.3 · 内部预留和事务验证

- `InventoryService.reserve` 使用 Spring 本地事务。手写 MyBatis UPDATE 同时检查店铺、SKU、正数和库存余额，通过受影响的行数判断结果。无对外库存接口。
- 首次执行 `.\mvnw.cmd -B -ntp clean verify` 时 4 项通过、1 项出错。并发测试在同步前将 PostgreSQL 的 `xid8` 强转为 `bigint`，数据库拒绝转换。改用 `pg_current_xact_id()::text` 比较事务标识，保留独立事务数量断言。
- 修复后重跑同一命令，构建成功。迁移与跨店读写 2 项、库存预留 3 项，共 5 项通过，失败、错误、跳过均为 0。
- 并发测试在 8 个不同的 PostgreSQL 事务中取得事务标识，再通过同步屏障同时争抢 A 店 SKU 87 的最后一件。1 次成功、7 次返回 false。提交后 A 店（可用、预留）从 (1, 0) 变为 (0, 1)，C 店同款保持 (5, 0)。
- 回滚测试先提交 SKU 87 的初始库存 (4, 1)。在同一事务内用 MyBatis-Plus 插入 SKU 88，通过手写 SQL 将 SKU 87 更新为 (2, 3)，读回两处变更后抛出异常。事务外确认 SKU 88 不存在，SKU 87 恢复 (4, 1)。
- 边界测试覆盖零和负数、未知 SKU、余额不足及一次预留多件。仅验证本地事务正确性，未做性能压测或跨服务重试去重。
- M0 开发范围到此为止。后续范围、跨服务协议、幂等标识和旧文件清理时点待架构确认。

## M1.1 · 预留记录与迁移（R100）

- M0.3 推送后远端 main 已核对为 `9e22acf03ef093f981c69b0afe30afbda042d22d`。
- 保留 V1，新增 V2 预留表，UUID 主键绑定店铺、SKU、正整数数量及四种状态。按标识查询可区分未找到与拒绝。拒绝记录可保留不存在的 SKU，因此不对库存表设外键。
- Java 25.0.5.1、临时 PostgreSQL 17.12，执行 `.\mvnw.cmd -B -ntp clean verify`，6 项通过，失败、错误和跳过均为 0。空库执行 V1、V2，重启无新增迁移。V1 升级后两店库存仍为 (8, 2) 和 (5, 0)，未生成历史预留。重复标识、数量为零、非法状态均被数据库拒绝。
- 本步保留原业务入口，下一步接入幂等预留。

## M1.2 · 幂等预留（R100）

- M1.1 推送核验通过，远端 main 与本地 `a8cdac3f5fbe4f6842955bc494a41eca01aac0eb` 一致。
- 仅保留带 UUIDv7 的服务入口。唯一键冲突时读取原请求并校验参数。首次请求在本地事务中写记录、条件更新库存，未命中则持久化拒绝结果。
- 初次全量验证中 MyBatis 解析 UUID 属性时未找到类型处理器，9 项启动出错。改为显式命名参数后，`.\mvnw.cmd -B -ntp -pl inventory-service -Dtest=InventoryReservationTest test` 通过 6 项。Java 25、临时 PostgreSQL 17.12 重跑 `.\mvnw.cmd -B -ntp clean verify`，9 项通过，失败、错误和跳过均为 0。
- 8 个独立事务重放同一标识，只写 1 行，库存从 (20, 0) 到 (18, 2)。8 个不同标识抢最后一件，1 次成功、7 次拒绝，C 店不变。响应丢失重试、参数冲突、补货后拒绝重放及新标识重试均符合预期。
- 测试专用 MyBatis 拦截器在库存写入前读到已写入的预留状态并抛出运行时异常。直接调用服务，无外层事务，另开事务确认库存未变且无记录。原混合 SQL 回滚验证保留。下一步验证确认与释放。

## M1.3 · 确认与释放（R100）

- M1.2 推送核验通过，远端 main 与本地 `7ce080026c0786cdf517eeeed4bcf47a91835afc` 一致。
- 先锁定预留记录，再按记录的原始店铺、SKU 和数量变更库存。仅 RESERVED 可确认或释放。重复同向操作返回原结果，反向操作和已拒绝记录返回 STATUS_CONFLICT，未知标识返回 NOT_FOUND。
- Java 25、临时 PostgreSQL 17.12，执行 `.\mvnw.cmd -B -ntp clean verify`，14 项通过，失败、错误和跳过均为 0。两个独立事务并发确认和释放，只有一个终态生效。终态后重放原请求未再次占用。
- 分别在写入确认、释放状态后阻断库存更新，独立事务读回原 RESERVED 状态和原库存。两店多 SKU 场景按行核对初始总量等于最终可用量、预留量与累计确认量之和，未出现负数。下一步检查应用重启后的重放。

## M1.4 · 重启与回归（R100）

- M1.3 推送核验通过，远端 main 与本地 `5da1eee33ce56b1ce00a1dd71311e80332b956aa` 一致。
- `.\mvnw.cmd -B -ntp -pl inventory-service "-Dtest=InventoryApplicationTest#restartPreservesAllOutcomesAndReplaysDoNotMoveStock" test` 单项通过。关闭并重新启动 Spring 应用上下文，复用同一临时 PostgreSQL。四种状态均可查询，原请求重放、终态重复操作及反向冲突均未改变余额（可用 5、预留 2、累计确认 3）。第二次启动无待执行迁移。
- `.\mvnw.cmd -version` 确认 Temurin 25.0.5.1、Maven 3.9.11。使用 Zonky 启动独立 PostgreSQL 17.12，执行 `.\mvnw.cmd -B -ntp clean verify`，构建成功，耗时 45.204 秒。迁移、隔离与重启 4 项，预留、并发与回滚 11 项，合计 15 项通过，失败、错误、跳过均为 0。复现步骤与操作语义见 [README](../README.md)。
- 覆盖范围限于单服务本地事务和同库应用重启。未模拟 JVM 强制终止、数据库宕机、跨服务乱序补偿或性能压测。V1 遗留的无标识预留量保持原值。未新增自动释放或对外接口。M1 到此结束，后续阶段待确认。

## M1.5 · 清理旧版工程与旧版 LICENSE

- M1.4 的本地提交和 GitHub main 均为 `022f3285926ec7e3408008f101fa25ad26b7ce42`。清理前核对 971 个已跟踪文件，待删的 952 个文件与旧版 `9a5ae37` 的路径、内容和模式一致，期间没有 V2 修改。
- 移除旧业务模块、旧部署和基础设施配置、脚本、数据样例、图片、旧说明及根目录旧 LICENSE。未创建新许可证。保留 19 个已跟踪文件，包括 V2 库存服务、两版迁移、测试、构建文件、Maven Wrapper 及其 Apache 声明。保留 Git 历史及本地未跟踪、忽略的资料。
- Temurin 25.0.5.1、Maven 3.9.11、一次性 PostgreSQL 17.12，执行 `.\mvnw.cmd -B -ntp clean verify`，构建成功，耗时 44.425 秒。应用测试 4 项、预留测试 11 项，合计 15 项通过，失败、错误和跳过均为 0。

## M2.1 · 明确取消与迟到预留

- 起点为已核验的 M1.5 提交 `47d012db8c086347291a0b4eef0b4175f7868fc2`。V3 只扩展状态约束，保留 V1、V2。取消和预留使用相同 UUIDv7、店铺、SKU、数量及唯一键。普通释放遇到未知标识仍返回 NOT_FOUND。
- 取消先到持久化 CANCELLED，重启后重试和迟到预留均不占库存。已有预留只释放一次，拒绝保持原结果，已确认不能反转，换参报冲突。超时不触发取消。
- Java 25、独立 PostgreSQL 17.12 执行 `.\mvnw.cmd -B -ntp clean verify`，19 项通过，失败、错误、跳过均为 0。覆盖并发两种合法顺序、4 个独立事务重复取消、注入异常回滚及重启后重试，逐行核对库存守恒。

## M2.2 · 内部 Protobuf 契约

- M2.1 已核对 GitHub main 与本地 `20a5635dea81f2c8410ac411b12b0b729adf9fc9` 一致。新增 inventory-contract 模块，五个一元方法共享消息和生成桩。通信失败由 gRPC 状态表达，业务结果和参数冲突使用不同枚举。未引入业务实现依赖。
- 采用 Spring Boot 4.1.3 父工程管理的 grpc-java 1.84.1、Protobuf Java 与 protoc 4.36.2、protobuf-maven-plugin 5.1.12。Java 25 执行 `.\mvnw.cmd -B -ntp -pl inventory-contract clean verify`，2 项通过。检查 JAR 包含 proto 和生成类，无库存实体和 Mapper。
- `.\mvnw.cmd -B -ntp clean verify` 全量构建成功，契约 2 项、库存 19 项，无失败、错误或跳过。插件跳过本机 PATH 中一条无效路径，代码生成成功。本步未启动 gRPC 监听。

## M2.3 · 回环 TCP 联调

- M2.2 已核对 GitHub main 与本地 `56d71254c21876d29280f45c0f3db752b7ba5121` 一致。Spring 组件只做请求校验、业务委托与响应转换。grpc-netty-shaded 1.84.1 仅用于测试。服务器实际监听地址断言为单个 127.0.0.1 随机端口。客户端仅依赖生成桩和 gRPC 通道，禁用自动重试。
- 首次测试编译时监听地址集合的通配符类型与 AssertJ 可变参数不匹配，改用单元素和地址相等断言。重跑 `.\mvnw.cmd -B -ntp -pl inventory-service -am "-Dtest=InventoryGrpcTest" "-Dsurefire.failIfNoSpecifiedTests=false" clean test`，3 项通过，失败、错误和跳过均为 0。
- 覆盖五个操作、UUIDv7 与数值校验、两店同款隔离、业务拒绝和冲突。测试中制造库存不一致，确认客户端只收到 INTERNAL 和通用描述，原预留状态已回滚。未开放常驻 gRPC 端口。

## M2.4 · 远程故障与全量回归

- M2.3 已核对 GitHub main 与本地 `ed192b7d1951a301e12b078c62339a5353f2ac52` 一致。Windows x64、Temurin 25.0.5.1、Maven 3.9.11、Spring Boot 4.1.3、gRPC 1.84.1、临时 PostgreSQL 17.12。测试使用同 JVM 的独立客户端与服务器，通过随机端口的回环 TCP 通信。
- 执行 `.\mvnw.cmd -B -ntp -pl inventory-service -am "-Dtest=InventoryGrpcTest" "-Dsurefire.failIfNoSpecifiedTests=false" clean test`，7 项通过。再执行 `.\mvnw.cmd -B -ntp clean verify`，构建成功，耗时 1 分 3 秒。契约 2 项、应用 4 项、预留 15 项、TCP 7 项，合计 28 项通过，无失败、错误或跳过。按 M1.5 基线测试名核对 Surefire 报告，原 15 项均已执行。
- 测试拦截器在首次响应写出或请求完整到达时介入，使用锁存器控制派发。下表为全量构建的服务器实际收件次数与独立 SQL 核对结果。每次使用原标识，每个场景只留一条记录。A 店初始 (10, 0)，C 店始终 (5, 0)，余额顺序为可用、预留。

| 场景 | 收到的调用及重试 | 最终状态 | A 店余额 |
|---|---|---|---|
| 提交后抑制响应正文并返回 UNAVAILABLE | Reserve 2 次（重试 1 次），Find 2 次 | RESERVED | (7, 3) |
| 迟到预留前明确取消 | Reserve 1 次，Cancel 2 次（重试 1 次），Find 2 次 | CANCELLED | (10, 0) |
| 原请求在途，查无记录后仍继续 | Reserve 2 次（重试 1 次），Find 2 次 | RESERVED | (7, 3) |
| 同时放行确认和取消 | Reserve 1 次，Confirm、Cancel 各 2 次（各重试 1 次），Find 1 次 | RELEASED | (10, 0) |

单跑 TCP 时竞争结果为 CONFIRMED，A 店 (7, 0)，累计确认 3 件。两次都只有一方成功，另一方重放仍冲突。未模拟跨主机网络分区、进程崩溃或数据库故障切换，未测量吞吐量。当前无阻塞项。

## M3.1 · 双服务独立进程（R106）

- M2 基线及 GitHub main 为 `b25d7576748d6ee19d4bcc79b12506f155f1c0ed`。新增交易模块、独立 Flyway schema 和 Java 25 CI。交易本地命令执行一次退出，无入站端口。库存 gRPC 默认禁用，本机和容器模式分别配置。容器模式只用于隔离网络。
- Windows x64、Java 25、Maven 3.9.11、临时 PostgreSQL 17.12。Failsafe 启动两个独立 JAR，专属账号无法连接另一服务的库。生成桩调用 Find，截止时间 5000 ms，两端核对关联标识。专项验证库存 PID 16060，交易 PID 40428，端口 3041。
- `.\mvnw.cmd -B -ntp clean verify` 构建成功，M2 的 28 项和跨进程 1 项均通过，无失败、错误、跳过。全量运行库存 PID 17840、交易 PID 36280、回环端口 4536，关联标识 `a4fa31e5-d647-44e1-abcd-919b425c7ebd`，结果 NOT_FOUND。CI 托管执行状态需在推送后单独核对。

## M3.2 · 幂等交易与报价快照

- M3.1 本地与远端均为 `80159a3cca0769ead965f6d5080643dfdcc941da`，GitHub Verify 49738455485 通过。
- 交易库 V2 新建交易、店铺子单和明细。在一个本地事务中按买家和提交键竞争唯一约束，保存规范化请求、JPY 报价、金额、UUIDv7 及初始进度。仅 local 配置提供测试身份入口与报价。
- `.\mvnw.cmd -B -ntp "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过契约 2 项、独立进程 2 项，无失败、错误、跳过。首次初始化探测误用 UUIDv4 被库存校验拒绝，已修正测试输入。重跑交易 PID 13088 和 6024 共用一笔交易，两个子单 12000 和 7500 日元，三行合计 19500 日元，均未预留，到期时间为空。换参冲突，另一买家同键独立生成 16000 日元交易。

## M3.3 · 持久化正向预留

- M3.2 推送后核对 main 为 `aa1b8c8a1eadb5efab2428b022a3c909fdb05f73`。每次短事务锁定交易，先提交调用意图再请求库存。结果按预期状态写入，记录明确终态，冲突中止推进，通信异常保留 UNKNOWN。全部预留成功才按 R99 记录一次 15 分钟期限。
- `.\mvnw.cmd -B -ntp "-Dit.test=TradeProcessIT#unknownOutcome*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过契约 2 项及跨进程专项 1 项，失败、错误、跳过均为 0。无响应端口触发 DEADLINE_EXCEEDED，进度为 UNKNOWN、NEW、NEW，无到期时间。新进程 Find 未找到后沿用 `01a27da5-f738-7268-8fff-a35fa65c8b57` 预留，三行均成功。再次提交无 RPC，期限仍为 2026-12-16 16:14:28.439638+09。按店铺和 SKU 排序的可用/预留为 9/1、3/2、1/1、9/0。

## M3.4 · 缺货补偿与显式恢复

- M3.3 本地与 GitHub main 均为 `e60cf25ddcc8d49e03c44497d2fb7b636a89932b`。GitHub Verify 49739383334、49739716785（M3.2、M3.3）均通过。
- 先持久化补偿方向和逐行意图，已预留用 Release，明确放弃时对在途或不明尝试使用带原参数的 Cancel。按买家和原提交键执行 recover。未启用调度或付款处理。
- `.\mvnw.cmd -B -ntp "-Dit.test=TradeProcessIT#shortage*+explicit*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过契约 2 项、独立进程 2 项，无失败、错误、跳过。2 店缺货后 1 店两行恢复为 10/0、5/0。仅新键重新确认后变为 9/1、3/2，再恢复旧交易未发 RPC，3 店始终 9/0。预留和后续取消均超时时保留 CANCELLING，重启对 `01a27da8-1fa9-7d83-aa1e-0c8aaec07f41` 完成 Cancel，无库存占用。

## M3.5 · 跨进程故障与回归

- M3.4 推送后核对 main 为 `d9162767dbc73f2b8728932b67b8452fb0dfb765`，GitHub Verify 49740137507 成功。M3.5 在 Verify 的全量构建后增加 Compose 验证。
- Windows 本机专项 `.\mvnw.cmd -B -ntp "-Dit.test=TradeProcessIT#fault*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过契约 2 项、故障 5 项。随后 `.\mvnw.cmd -B -ntp clean verify` 用时 2 分 52 秒，契约 2、应用 4、库存预留 15、原 TCP 7、独立 JVM 10，共 38 项，失败、错误和跳过均为 0。库存 PID 15072，交易探测 PID 4200，回环端口 8205。故障代理只存在于测试中。
- 预留提交后中断交易 PID 9872，关联标识 `29a82615-7d42-4792-b6c1-fa2269b7e270`，进度 RESERVING、NEW、NEW。另一次提交后丢响应返回 UNAVAILABLE，按原标识 `01a27dad-f8c1-75bb-a12c-ca3274f8a4c4` Find 查证。两例重启均完成三行预留。用数据库锁确认同键进程 37816、39780 发生竞争，最终同一笔交易、两张子单、三个预留，按店铺和 SKU 排序余额 9/1、3/2、1/1、9/0。
- 释放提交后中断交易 PID 38504，关联标识 `fde95fbe-b2f4-46ed-969f-03ed1ef2fc6d`，进度 RELEASING、RESERVED、REJECTED。恢复后两行 RELEASED，余额 10/0、5/0、0/0、9/0，再次恢复没有 RPC。延迟的预留在明确取消后送达，仍为 CANCELLED。
- Docker 后端退出，重启残留的 Desktop 客户端后恢复，无数据重置。Docker 20.10.24、Compose 2.17.2、Python 3.12.10，`python scripts/verify_m3.py` 实测成功。两个 PostgreSQL 17.12 实例、两个 Temurin 25 JRE 服务。首笔与重放同为 `0987ce6b-a022-44ad-a9af-5d2873531cba`，缺货交易 `3930e7a6-61ec-4b9e-a915-468343521517`。共 4 张子单、6 条明细，3 条已预留、2 条已释放、1 条已拒绝。临时项目已清理。
- Java 25 下 Netty 原生库加载有警告，未影响本次验证。未覆盖跨主机分区、数据库故障切换或压力测试。恢复需显式触发，未实现付款、到期处理或后台调度。M3 至此申请独立验收。

## M4.1 · 标识与库存故障分类

- M3 基线为 `49e1a9da0ad943a6eb75a38edff9f7324d838e25`，远端一致，GitHub Verify 49741104337 已通过。新交易和预留使用独立 UUIDv7。每次提交或恢复另有调用标识。V3 仅新增最近失败原因，既有主键不变。
- ` .\mvnw.cmd -B -ntp "-Dit.test=TradeProcessIT#concurrent*+invalid*+unknown*+faultLost*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过契约 2 项、跨进程 4 项，无失败或跳过。两个进程共享交易 `01a27dff-02ca-76f1-bede-64da09d5c882`，调用标识不同。INVALID_ARGUMENT 持久化为永久失败，手工恢复未再发请求。UNAVAILABLE 与 DEADLINE_EXCEEDED 分别记录临时失败和待查证，继续使用原预留标识。

## M4.2 · 待付款事件与任务原子写入

- M4.1 远端核对为 `c83be6eab6a0c4936e9d1fadb6fc875542341a99`。V4 增加 Outbox 和工作记录。首次进入待付款时在同一事务写 UUIDv7 事件、投递工作和唯一到期任务，截止时间取自交易行。升级前已待付款的交易保留原 ID 和期限，只补核查任务，不追发历史通知。
- `.\mvnw.cmd -B -ntp "-Dit.test=TradeProcessIT#outbox*+faultInterrupted*+shortage*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过契约 2 项、跨进程与迁移 4 项，无失败、错误、跳过。临时库拒绝到期任务写入后交易仍为 PREPARING，无事件或任务，恢复后仅一笔事件 `01a27e00-c568-704e-9762-bceda5e921e0`。复验重放、补偿中、缺货和 V3 升级路径。

## M4.3 · 到期任务与多实例接管

- M4.2 本地与远端均为 `4bd3a392e93c7fbabe3f1696700b311aeccec984`。显式 local 命令领取，SKIP LOCKED 单语句短事务，租期 60 秒，代次校验同时保护成功和失败回写。最多三次领取，失败退避 1、2 秒，耗尽进入 REVIEW。
- `.\mvnw.cmd -B -ntp "-Dit.test=TradeProcessIT#lease*+outboxUpgrade*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过契约 2 项、跨进程及升级 3 项，零失败、错误、跳过。测试仅调整一次性库中的期限和租约。第一代暂停时竞争者未领到任务，第二代领取后强制退出，第三代登记一条 PENDING_CHECK。第一代晚到影响 0 行。另一次连续三次注入写入失败后停止领取，核查记录为 0。交易保持待付款，三行仍已预留，余额 9/1、3/2、1/1、9/0。

## M4.4 · Kafka 投递、Inbox 与乱序重放

- M4.3 远端核对为 `141914c0572bd0787379a09e6c180f6c1d25ec53`。复用已管理的 Kafka 客户端 4.2.2。显式 local 命令 publish 和 consume 各启一个独立进程。Kafka 确认后按代次回写。消费事务写入 Inbox 与本地通知投影，提交后再推进分区偏移。
- `.\mvnw.cmd -B -ntp -DskipTests package` 打包成功，`python scripts/verify_m4.py` 在独立 Compose 中通过。真实 Apache Kafka 4.2.2，单节点 KRaft、三分区。交易 `01a27e06-873f-7300-8365-d9766bf4b2c8` 的待付款事件 `01a27e06-8a2f-7a21-860a-83fd25e7f226` 在分区 0 偏移 2 收到确认，首次回写 1 行。
- 分区 0 偏移 0 至 5 依次得到 GAP、INVALID、APPLIED、APPLIED、DUPLICATE、DUPLICATE。序号 2 仅为乱序测试构造，按隔离记录原内容及 ID 重放后解决，格式异常记录单独保留。最终 2 条 Inbox、1 条投影，版本为 2。未发送任何外部通知。

## M4.5 · 故障恢复与完整回归

- M4.4 远端核对为 `58d72c7f02b440a9f649739ae83fcfa4d2070a63`。前四次 GitHub Verify 49755101152、49755472879、49755921037、49756594529 均通过。本步将 M4 隔离脚本加入 Verify，推送后单独核验托管运行。
- Windows 本机 `.\mvnw.cmd -B -ntp clean verify` 用时 4 分 5 秒，契约 2、应用 4、库存预留 15、回环 TCP 7、交易独立进程及迁移 15，共 43 项（M3 的 38 项及新增 5 项），零失败、错误、跳过。`python scripts/verify_m3.py` 通过，交易 2、子单 4、明细 6。
- `python scripts/verify_m4.py` 实测通过。交易提交后、Kafka 确认后及消费库提交后三个进程均在指定位置以 137 退出。PUBLISH 未完成数 2 → 0，重发 1 次，原事件 ID 不变。通知写入注入失败后 Inbox 数仍为 2，消费偏移未变。消费提交后中断时 Inbox 为 3，积压仍为 3。新进程识别两条重复，应用一条新消息，分区 0、1、2 的末端偏移 0、8、1，积压 3 → 0。3 个真实业务事件各有一条 Inbox，另有一条乱序样例，通知投影共 3 条。
- 本次含故障暂停的最大创建到投递完成延迟 32097 ms。发布与消费恢复进程分别耗时 6.922 s 和 7.375 s，含进程启动，不含手动推进临时库租约的等待时间。重复执行到期任务仅登记 1 条 PENDING_CHECK。3 笔交易保持待付款，6 条库存预留，三店余额 7/3、7/3、9/0。
- 首次脚本误以为消费组总会列出所有分区，修正为独立查询主题末端和已提交偏移。第二次末尾库存断言误用了转义换行，改为逐行核对后重新从空库完整通过。未测试多副本 Kafka 故障切换、跨主机分区、数据库主备切换、长时间积压或吞吐。没有接入真实付款、关单或外部通知。

## M4.6 · 跨店冲突后的补偿与核查

- 起点 `4a023b35a12ae5062afd63194919dab5f1c09ef3` 与 main 一致，GitHub Verify 49758284789 已通过。新增独立的 B 店故障模式，未应用外层诊断补丁。先用 `.\mvnw.cmd -B -ntp "-Dit.test=TradeProcessIT#conflictSecond*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 复现失败，主交易 PREPARING，明细 RESERVED、RESERVED、CONFLICT，四行可用/预留为 9/1、3/2、2/0、9/0。
- 追加 V7，不改旧迁移。永久错误走 FAILING，核对绑定后释放，未知或可能在途的行按原参数 Cancel。明确归属冲突保留 REVIEW，继续处理安全行。临时补偿失败每次调用最多尝试该行一次，累计三次失败转 REVIEW。原始与补偿错误、调用标识分别保存，历史调用标识不补造。
- 实际复验 A 店两行共 3 件预留后 B 店 INVALID_ARGUMENT，无须 abandon 即进入 FAILED。两行 RELEASED，B 店 CANCELLED，保留 PERMANENT/INVALID_ARGUMENT。四行恢复至 10/0、5/0、2/0、9/0，expires_at 为空，Outbox 和工作记录均为 0。保留首行永久错误测试。B 店实际已提交但丢响应且随后 Find 失败时，原标识 Cancel 使三行均为 RELEASED。
- 首次释放已提交后终止交易 PID 28928，库存 PID 37640。进度 RELEASING、RESERVED、CONFLICT。数据库锁确认同键提交、恢复和放弃三个进程同时等待，再放行后仅补偿一次，终态重放无 RPC。旧 PREPARING、CANCELLING 冲突记录可恢复。归属不符时保留其他预留，另一笔真实待付款交易的库存与事件不变。模拟连续三次无法查证时，问题行保留 1 件进入 REVIEW，其余两行已补偿，后续恢复不再发 RPC。
- Windows 本机 `.\mvnw.cmd -B -ntp clean verify` 用时 5 分 29 秒，原 43 项加新增 7 项，共 50 项，失败、错误、跳过均为 0。专项复现命令见 README。两套 Compose 实测通过。运行 `python scripts/verify_m3.py` 核对 2 笔交易、4 张子单、6 条明细。运行 `python scripts/verify_m4.py` 核对 3 个退出码 137，发布积压 2 → 0、消费积压 3 → 0，重发 1 次。最大投递延迟 43786 ms，发布和消费恢复 9.204 s、8.422 s。到期只登记 1 条 PENDING_CHECK，3 笔待付款和 6 条预留不变。
- REVIEW 需人工核查，未增加人工处置平台。未测多主机分区、数据库主备故障切换和压测。GitHub Verify 在本步推送后单独核对。

## M5.1 · 支付服务与独立模拟渠道

- 起点 `bc3e69786518a4f0250657c555ad0e9bb38ce1e8` 与远端一致。新增 payment-contract、payment-service、channel-service。两个服务必须显式启用 local 配置和对应的 mode 才监听 gRPC，模拟渠道与支付各有独立库、账号及迁移。
- `.\mvnw.cmd -B -ntp "-Dit.test=PaymentProcessIT#*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过契约 2 项及独立进程 1 项。首次测试遇到监听早于数据库就绪，已为两个监听器增加数据库初始化依赖并复验。支付 PID 12360、模拟渠道 PID 4188，两账号无跨库 CONNECT 权限。经支付适配器和真实 TCP 查询依次返回 NOT_FOUND、PENDING 和金额不符的 CONFLICT。

## M5.2 · 支付主单与尝试

- M5.1 核对远端为 `a5a4f96fd44fa1472fd1a2e5c925cf2699951a76`。交易入口 pay 从数据库读取金额、币种、店铺、原明细和期限。支付主单以交易为唯一键，尝试按买家与支付键判重。渠道按原尝试标识条件收款和关单，数据库约束一笔交易最多一笔成功。
- `.\mvnw.cmd -B -ntp "-Dit.test=PaymentProcessIT#*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过契约 2 项、独立支付与渠道进程 3 项，无失败、错误、跳过。支付 PID 18408、渠道 PID 20264。同键并发创建一条尝试，改变期限返回 CONFLICT，未知时换键返回 BUSY，关闭与失败后允许在期限内换键。成功后重试仍为一笔 19500 JPY，迟到请求不能重开已关尝试。未知场景在临时库模拟未写回状态。

## M5.3 · 支付结果与库存确认

- M5.2 远端核对为 `0e337a7c8c8b6d1af2dfbe1cc0764ccd1700565d`。渠道响应、主动查询、通知使用同一支付状态机。资金成功与 Outbox 同事务，发布到 payment.results.v1。交易 Inbox 和逐行确认意图同事务，全部确认才允许履约。付款期限与金额快照保留。
- `.\mvnw.cmd -B -ntp "-Dit.test=PaymentProcessIT#*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过契约 2 项、支付独立进程 4 项，无失败、错误、跳过。错误金额与币种均拒绝，回调与查询竞争和重复通知仅产生一条 PAID 事件。
- `python scripts/verify_m5.py` 在隔离容器中完成交易 `01a27e98-8e84-7efa-8602-db401cd9e3bc` 付款 19500 JPY。Inbox 提交后、第一行库存确认提交后分别强制结束交易进程（137）。重启识别重复，第一行确认后可履约子单为 0，最终三行已确认，两张子单 12000 与 7500 均 READY，库存余额 9/0、3/0、1/0、9/0。

## M5.4 · 到期查款与渠道关单

- M5.3 远端核对为 `526378177ee0c2512b72ad0178a64365cb259e2d`。其首次 Verify 49785601586 在构建前下载 Maven 3.9.11 失败，已重跑。M5.1、M5.2 的托管验证通过。
- 原 due 仅登记，新增 check-due 领取并触发查款。新交易无尝试时仍按稳定标识先查再关，无法判定的历史单保留 REVIEW。未知结果保留库存，前两次间隔 10、30 秒，第三次转 REVIEW，后续间隔 300 秒。显式执行核查命令驱动。资金结果与关闭结果互斥，交易只消费渠道确认的整单关闭事件后逐行释放。
- `.\mvnw.cmd -B -ntp "-Dit.test=PaymentProcessIT,ExpiryFaultIT" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过 2 项契约、7 项支付与渠道用例，零失败、错误、跳过。付款先到、关单先到、两者竞争分别为 PAID、CLOSED、PAID。真实进程代理覆盖已关丢响应、延迟发起、持续离线期间已收款及丢通知。未知期间无关闭事件。
- `python scripts/verify_m5.py --expiry-only` 通过。隔离库将未付款交易的期限提前，连续三次不可达仍有 3 行预留，登记 REVIEW；仅临时库推进下次核查时间，恢复查款关单后由 Kafka 触发释放 3 行，余额全部恢复，期限保留。

## M5.5 · 子订单退款与库存回补

- M5.4 远端核对为 `379f671b67a76ad8fb1ea88cbc17c64cbcf6bb5a`。M5.3 重跑及 M5.4 的 GitHub Verify 已通过。四库追加迁移，原始确认与支付成功记录保留。交易按买家与退款键绑定子单，受理时冻结该店履约，成功事件驱动原明细逐行 Restock。
- 定向构建 `.\mvnw.cmd -B -ntp "-Dtest=ReservationProtocolTest,InventoryGrpcTest,InventoryApplicationTest" "-Dit.test=PaymentProcessIT,ExpiryFaultIT" "-Dsurefire.failIfNoSpecifiedTests=false" verify` 通过 2 项契约、13 项库存与 7 项支付测试。增加退款用例后以相同命令缩小 -Dtest 至 ReservationProtocolTest，再通过 2 项契约和 10 项支付测试，均无失败、错误、跳过。并发回补按原确认数量封顶，缺库存行时回补流水回滚。渠道收单后代理丢退款响应，7500 额度未归还，换退款号遭拒，查证后仅转已退一次。同店并发、失败后重申、错币种及金额、双店并行均验证。双店全退 19500，独立两条退款结果，换支付键仍只有一笔收款。
- `python scripts/verify_m5.py --refund-only` 和 `python scripts/verify_m5.py --early-refund` 均通过。B 店退款号分别为 `01a27ea5-19c7-7f9f-b168-70b8d63c1553`、`01a27ea6-b72f-7e8f-870a-b46c59857681`。未发退款通知，主动查询发现已退。提前退款场景的 3 行仍在 CONFIRMING 时，回补数为 0。两次均在 Inbox 提交、第一行确认、回补提交后中断交易进程（137）。回补进度仍 PENDING 时重启，最终只有一条回补，三条原预留均为 CONFIRMED。四行可用量/预留量为 9/0、3/0、2/0、9/0。A 店 READY，B 店 REFUNDED，主交易 PAID，19500 减 7500 后净收 12000 JPY。

## M5.6 · 故障回归与交付

- M5.5 远端核对为 `8e1feaad339c42c31b2114e42f98a4125c9b0e89`。GitHub Verify 保留原构建与 M3、M4 验证，追加两组独立的 M5 容器作业。托管结果在推送后核验。
- Windows、Temurin 25.0.5.1+2、Maven 3.9.11。实查打包依赖为 Spring Boot 4.1.3、MyBatis-Plus 3.5.19、Flyway 12.4.0、PostgreSQL JDBC 42.7.14、gRPC 1.84.1、Protobuf Java 4.36.2、Kafka Clients 4.2.2。容器使用 PostgreSQL 17.12 和 Kafka 4.2.2。
- `.\mvnw.cmd -B -ntp clean verify` 用时 6 分 33 秒。契约 2、库存应用 4、库存 TCP 9、预留 15、交易进程 22、支付进程 8、故障代理 2，共 62 项，失败、错误、跳过均为 0。包含原 50 项。实测关单先到 CLOSED、付款先到 PAID、并发竞争本轮 PAID。M4.6 部分成功后冲突仍为 FAILED，余额 10/0、5/0、2/0、9/0。
- `python scripts/verify_m3.py` 通过，交易 2、子单 4、明细 6。`python scripts/verify_m4.py` 通过，三次指定中断均退出 137，发布积压 2 → 0、消费积压 3 → 0、重发 1 次。仅登记 1 个待查款，3 笔待付款、6 行预留保持不变。
- `python scripts/verify_m5.py` 通过。交易 `01a27eaa-3f49-7977-bb2f-76f4ccdbb4ce`、尝试 `01a27eaa-6ad0-78f2-99a7-7d9773bb0f9b` 和渠道均核对为一次收款 19500 JPY。支付 Inbox、首行确认、退款事件 Kafka 确认、回补提交四处中断均为 137。重发沿用原事件，消费一次 APPLIED、一次 DUPLICATE。同店两进程并发只受理 `01a27eab-de11-7449-ae1c-928fd2c02045`。未发送退款通知，额度仍占用 7500，查证后已退 7500、处理中 0。库存不可达返回 UNAVAILABLE，回补 0、待执行 1。恢复后退款明细 `01a27eab-de14-7419-8c2d-06e8f3fa0700` 对应原预留 `01a27eaa-3f50-7103-9569-47768d026042`，B 店 SKU 87 回补 1 件。原确认 3 行不变，四行可用/预留 9/0、3/0、2/0、9/0。A 店 12000 READY，B 店 7500 REFUNDED，净收 12000。独立到期单三次未知保留 3 行，在确知 CLOSED 且交易收到关闭事件后才释放。
- `python scripts/verify_m5.py --early-refund --both` 通过。库存尚未全部确认时两店并行退款，退款号 `01a27eac-ac07-7654-876e-f068302d7187` 和 `01a27eac-af7c-7d54-878c-0a6da178da66`。两个事件独立生效。首次回补提交后中断，恢复后三行共 4 件均回补，余额 10/0、5/0、2/0、9/0。支付仍为 PAID，已退 19500、处理中 0，净收 0。
- 仅在本机和隔离网络验证，使用固定报价与模拟渠道。查款、消息投递和恢复由显式命令驱动。未测跨主机分区、Kafka 多副本、数据库主备切换和负载极限。未接真实支付或沙箱，未实现余额、物流或结算。等待独立验收。

## M6-A.1 · 构建与格式基线

- 起点与远端 main 均为 a12b0d1f1ca5f6956d12f921989db45590a05a17。Windows 10.0 amd64、Temurin 25.0.5.1+2、Wrapper 3.3.4、Maven 3.9.11、Python 3.12.10。启动原 Docker Desktop 后客户端和引擎均为 20.10.24，Linux amd64、Compose 2.17.2、Buildx 0.10.4。
- 原构建 `.\mvnw.cmd -B -ntp clean verify` 耗时 6:08，62 项全部通过。固定原测试类、方法和参数序号清单，`python scripts/check_tests.py` 核对 62/62，新增 0。Linux 使用 ./mvnw。
- Enforcer 3.6.2 要求 Java [25,26)、Maven [3.9.11,4)。Spotless 3.1.0 在 validate 检查 src/main/java、src/test/java 的 LF、缩进制表符转换、行尾空白和末尾换行，跳过生成目录。首次按平台换行导致 Windows 与仓库 LF 冲突，统一 Java 为 LF，四个混合换行文件规范化后 Git 内容不变。独立 jar 样例含尾空格且无末尾换行，validate 失败，spotless:apply validate 修复后通过。根工程同命令通过，覆盖 46 个手写文件。无额外 Checkstyle 规则。

## M6-A.2 · 依赖边界与静态分析

- A.1 已推送核对 e3d33f0f1817ec1e32353ba87689b75d3b526342。Maven dependency:tree 限定 com.nexamall 后，库存依赖库存契约，支付和模拟渠道依赖支付契约，交易依赖两份契约。Enforcer 检查直接和传递依赖，即使代码未使用也禁止引用服务产物。`python scripts/check_boundaries.py` 使用一次性 reactor 证明 trade-service 引用 inventory-contract 通过，引用 inventory-service 被 BannedDependencies 拒绝。
- ArchUnit 1.5.1 分别导入六个模块的 target/classes，检查归属与真实字节码引用。合法契约夹具通过，引用其他服务实现包的测试夹具被拦截。SpotBugs 4.10.5.0 检查生产类 Medium 及以上，过滤仅限两个生成的 v1 包。首轮 CT_CONSTRUCTOR_THROW 两处，将 InventoryClient 与 LocalPaymentConfiguration 设为 final，后者只用参数注入，无 Bean 方法互调，关闭配置类代理。RV_RETURN_VALUE_IGNORED 一处，故障等待改为同样 120 秒的 sleep。无业务规则变更，无手写代码豁免。
- `.\mvnw.cmd -B -ntp "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" "-Dit.test=ModuleBoundaryIT,PaymentProcessIT,TradeProcessIT#findUsesIndependentJvmsAndDatabases" verify` 通过，2 项契约、2 项新增架构检查、8 项支付和 1 项交易网络测试通过，六模块 SpotBugs 均无剩余发现。报告在各模块 target/spotbugsXml.xml。

## M6-A.3 · 独立 JVM 覆盖率

- A.2 远端 0ff8b62c38f1ed27ff00de46c19ec3adc101a3db。A.1 CI 首次下载 Maven 失败，重跑成功。运行 `.\mvnw.cmd -B -ntp -Pcoverage clean verify`（6:42）、`python scripts/check_tests.py`、`python scripts/coverage.py` 通过，原 62 项逐项匹配，新增 2 项架构测试，零失败、错误、跳过。
- JaCoCo 0.8.16，按模块、Surefire/Failsafe 和 fork 区分文件，服务进程按 UUID 独立写入。强杀前及长期服务关闭前使用本地 Attach 读取 JMX 探针。交易 4、库存 1、支付 2、渠道 2 个快照，保留强杀和查库断言。本机无空文件缺少快照，最后快照至退出之间不能保证采集。合并仅用本轮 clean 输出，见 trade-service/target/coverage-report 下各模块 HTML、XML 和 summary.json。
- 行 / 分支命中分别为库存 145/152、68/80，交易 252/627、132/411，支付 260/310、150/221，渠道 117/152、62/101。仅使用对应子进程数据抽查 InventoryService.reserve 10 行、TradeSaga.run 18 行、PaymentService.expire 14 行、ChannelEndpoint.apply 16 行。两契约模块仅有生成代码，不计入分母。未设统一阈值。
- 不把 Compose 运行算入 Maven 覆盖率，交易的支付结果消费、退款编排、Kafka 发布和渠道命令仍有缺口，部分校验和异常分支未命中。仅 coverage 配置启用测试代理，工具与数据放在 target，未加入生产依赖。

## M6-A.4 · 独立非 root 镜像

- A.3 远端 b0dfefead340a02ac72e9d1d07e00f68b46cf179。下表为该 HEAD 加本步改动的本地预提交验证（dirty=true），linux/amd64，未发布，无 RepoDigest。干净提交复建见下一步。基础镜像锁定 `maven:3.9.11-eclipse-temurin-25@sha256:407c4423cec0cf2981055bc2c6c0dc211d9605b6669279b95997f2d1c7e91e2c` 和 `eclipse-temurin:25-jre@sha256:daac5882d913911e9e6a8636545b89fa774963a97a2f18f57825d288246ff15a`。运行时仅 JRE。旧 BuildKit 不识别首轮以通配符开头的模块白名单，改用明确路径。构建使用与 Wrapper 一致的 Maven，避免精简 JDK 缺 unzip 导致 Wrapper 切换压缩包格式。
- `python scripts/build_images.py --measure --jobs 2`，冷构建使用预拉取基础镜像、独立新 Maven 缓存、--no-cache，含并行等待。热构建重复同命令并核实 ID 不变。Boot 分层保留约 38 至 59 MB 依赖目录，应用 JAR 约 17 至 80 KB，可复用不变的依赖层。未测单次代码改动节约的传输量。
- `python -B scripts/inspect_images.py` 核对导出文件系统与项目 JAR，未见源码、私钥、测试配置、覆盖率代理或构建工具。契约关闭 proto 源嵌入。`python scripts/measure_images.py` 验证四个 Java 进程为 PID 1、UID 10001、无挂载、可写 /tmp，默认 SIGTERM 均退出 143。启动按容器 StartedAt 至监听日志计算，交易至首次下单提交暂停点。内存为该点之后一次 docker stats 采样，不代表峰值。

|服务|本地镜像 ID（sha256）|字节|冷/热秒|启动秒|MiB|
|---|---|---:|---:|---:|---:|
|库存|ed060d2db068d71ec059a0b6fff590edb2e95e3f40f908d7041ae794cc14c089|383735945|74.41/0.47|2.902|326.9|
|交易|9c74b3f50fb93a66c8be882bb83c6404316e6302adc7ead06414abf66bbb6fd7|396491730|65.14/0.38|2.855|290.2|
|支付|34f2c15c87ae4d861105a5e41d2eb06793f865967084623d3ab63713753edad2|396369379|53.19/0.44|2.175|276|
|渠道|3f3aab47a14a315123cd80bdde08c4fd9cbe2f4e95d6fd7774c5558d031576d3|375572869|86.03/0.38|2.049|272|

## M6-A.5 · 无宿主机 JAR 的回归

- A.4 远端 af59d3bd43fbe4f9550e73db99f5b2a9f2a8b877。干净工作区 `python scripts/build_images.py` 复建（dirty=false，同上游摘要与平台）。再次导出检查，按 A.4 口径重新实测，四个实例均为 UID 10001、Java PID 1、收到 TERM 退出 143。镜像配置和实际容器均无挂载，构建记录与运行 ID 一致。

|服务|本地镜像 ID（sha256）|复建秒|启动秒|MiB|
|---|---|---:|---:|---:|
|库存|00330f728f4593abafb45b95ad8331680db24029b214809887ce58bac7906fb1|21.61|3.909|297|
|交易|95c1380552e007f66e92a8ac69f7a287f348541b0182f03cf9ba57c03bb1074d|11.76|3.627|323.6|
|支付|7b04663ffc0275fabe088d011c8a606726695c510b5ecb99b1aa8b634c70fa08|7.23|2.541|283.4|
|渠道|37c058156a290dd337c3af551a6fcd79f7f76de274028c9fc0c5b0ee19d713a3|7.56|2.466|269.6|

- `python scripts/verify_images.py` 分别传入 m3、m4、single、both，在只含脚本、Compose 与镜像元数据的临时目录运行原四组入口，均通过。M3 核对 2 笔交易、4 张子单、6 行明细，缺货补偿后 9/1、3/2、0/1、9/0。M4 三处真实中断退出 137、两条重复识别、写入失败回滚，发布 2 → 0，消费积压 3 → 0，登记 1 条待查款，6 条预留未释放。
- 单店支付 19500 JPY，退款 01a28408-1f16-7f85-9235-6e6469ddcc7b 只退 7500、回补 B 店一件，A 店 READY、净收 12000，余额 9/0、3/0、2/0、9/0。另单三次未决保留 3 行，收到 CLOSED 才释放。双店在确认期间并发退款，渠道仅一笔收款 19500，两笔退款共 19500，三行四件全部恢复，余额 10/0、5/0、2/0、9/0，净收 0。

## M6-A.6 · 供应链与交付

- A.5 远端 0e0288da0eddc3efc4fa33d55247ada075f11861。使用 A.5 核对过的四个干净镜像，未发布。运行 `.\mvnw.cmd -B -ntp -Psbom -DskipTests package`，CycloneDX Maven 2.9.3 生成并校验 1.6 聚合清单，项目 2.0.0-SNAPSHOT、93 组件，包含四服务和两个契约，排除测试。镜像清单校验本地 ID、Git 版本、对应服务、Spring Boot 4.1.3 和 libc6 2.43-2ubuntu2.7。
- 本机校验 Trivy 0.77.0 发布包 SHA-256，漏洞库更新时间 2026-12-17 07:10:57 UTC，Java 索引 00:59:36 UTC。索引未下载完成时试扫失败，待两个库就绪后从头执行 `python scripts/scan.py` 通过。Trivy 解析 Maven 清单时提示部分 SHA-3 与 SHA-384 算法不支持，组件识别及漏洞匹配完成。下表按报告内发现项计数，括号内为扫描器给出修复版本的条数，共享依赖跨镜像重复出现。

|范围|严重|高|中|低|
|---|---:|---:|---:|---:|
|Java 聚合|0|4 (4)|2 (2)|1 (1)|
|库存|0|13 (11)|137 (85)|5 (0)|
|交易|0|16 (14)|139 (87)|6 (1)|
|支付|0|16 (14)|139 (87)|6 (1)|
|模拟渠道|0|13 (11)|137 (85)|5 (0)|

- 采用已有修复版本的 CRITICAL 阻断规则，无单项豁免。离线自测覆盖阻断、通过和空报告。HIGH 发现保留复查，Java 涉及 lz4-java、Guava、snappy-java，未自行改依赖或断定可利用性。依赖、镜像或安全库更新后复扫。未测多架构、生产负载、集群、签名和外部发布。
- Verify 改用固定提交的 checkout v7.0.1、setup-java v6.3.0、upload-artifact v7.0.2，增加 Wrapper 下载重试、质量检查、覆盖率、同一组镜像回归和扫描。实际命令见 README。推送、PR 和手动运行均执行。以上为本机数据，最终托管结论与可下载报告以验收提交的 GitHub Verify 运行记录为准。

## M6-B.1 本机隔离集群

- 本地及 GitHub main 起点 ec07a141fab9768119586901809029402bd7f6d8。Docker Desktop 20.10.24 Linux/amd64、kind 0.27.0、Kubernetes/kubectl 1.32.2、Calico 3.29.3、Python 3.12.10。使用 deploy/kind/README.md 的 create、check。专用配置与随机密钥保存在受限临时目录。
- 1 控制平面和 3 工作节点全部 Ready，DNS 解析成功。临时 Secret API 回读相符，直接读取 etcd 确认 AES-CBC 密文前缀且不含样本。8080 同一目标 HTTP 成功、默认拒绝超时、按来源放行后成功，临时命名空间已删除。
- docker stats 瞬时内存控制平面 1.194 GiB、工作节点 671.2/774.3/673.7 MiB，CPU 合计 62.4%（单核为 100%）。首次并行导入镜像时控制器与调度器各重启两次，随后就绪。保留本次专用集群供后续验证，清理和空集群复装在 B.6 验证。

## M6-B.2 身份和配置

- 本机 identity.py setup / check / rotate 通过。mall 和 infra 共 16 个账号禁用令牌自动挂载。验证账号读取指定配置成功，逐账号对 Secret get/list、跨命名空间 Pod 查询、创建 Job（服务端 dry-run）共 64 次实际请求均 Forbidden。
- 临时 PostgreSQL 17.12 非 root、只读根、禁提权、移除能力、RuntimeDefault，使用独立可写目录。首次发现回环默认信任无法证明改密，改用 TCP SCRAM 后库存账号原凭据先成功，轮换后旧凭据认证失败，新凭据新建连接成功，检查日志无凭据。临时实例已删除。持久库上线前执行，连接池更新步骤见部署说明。正式业务 Pod 和 Helm 渲染在 B.4 核验。

## M6-B.3 持久化、分库和独立迁移

- 本地 PostgreSQL 17.12 标识 7721739091648393245，PVC 5d23c79b-bdcd-4d39-a0fb-a326c29f4bd3 在 worker3。Kafka 4.2.2 KRaft 标识 zOf3PxJWRjWri_s-0Dt67A，PVC 1e99a839-8302-4a51-9d25-3f6fa803f7af 在 worker2。standard RWO，均只能在原节点恢复。两个主题均实测 3 分区、单副本。
- 按 deploy/kind/README.md 执行 database、broker、migrate。Flyway 12.4.0 新库 inventory/trade/payment/channel 分别 4/10/5/2 条成功历史，第二次新增均为 0，校验和及顺序一致。初版故障挂载冲突已改为独立目录，确认 V999 除零失败、历史未变、修复重试成功。四个真实运行身份均可插入和读取，建表、改表、读取迁移历史、跨库连接被拒。
- 已确认 A.6 revision、非 root 与节点 ID。库存、交易、支付、渠道本地 ID 前缀分别 f6b40613f417、5d9395d834f3、f83d362547b4、5ab50e2a6d42。此前并行加载造成内存压力，改为逐节点加载并设 Windows 内存门槛。本机 WSL2 现限 10 GiB/8 核/4 GiB swap，业务镜像导入前最低采样 11.1 GiB 可用。重启后 11309 落在 Windows 保留区，使用临时回环 TLS 转发恢复专用 API，保留原卷。

## M6-B.4 Helm Release 与进程生命周期

- Helm 3.17.3 lint --strict、四次模板渲染、安装及重复升级均通过。单独升级支付时支付 Pod UID 从 d64fb28f 变为 5d884725，库存、渠道、交易模板、PostgreSQL 和 Kafka 的 UID 均不变。业务只挂载运行凭据，检查 Helm 内容与服务日志未出现生成的密码。
- releases.py check 核实三服务 TCP 启动、就绪和存活探针与运行状态。故意配置错误渠道就绪端口，实例已启动、未就绪、无服务端点，支付与库存未重启，修复后端点恢复。仅测本地监听，不代表依赖健康。
- 交易按需 Job 记录键 probe-only。正常查询退出 0，非法命令退出 1 且原因匹配，1 秒期限触发 DeadlineExceeded。默认 150 秒，backoffLimit=0。无空转交易容器或调度器。

## M6-B.5 通信隔离与合并付款

- network.py 在 mall、infra 施加双向默认拒绝与按来源、角色、端口放行。验证 23 条成功、18 条超时，均先解析 DNS。同一库存 9090 和渠道 9092 存在合法连接及未授权拒绝。路径矩阵见 deploy/kind/README.md。
- 实测订单 01a298c7-ce81-7c36-8532-83b1a55ff904，支付 01a298c8-3fa9-7a18-a28c-4331498328e1，退款 01a298c9-00e0-710d-8764-14ed8976f918。重复提交与支付返回原标识。渠道实收 19500 JPY 一次，退款通知前冻结 7500 且回补 0，通知后 B 店退款 7500 一次，A 店 12000 READY。SKU 87 回补 1 次，库存 9/0、3/0、2/0、9/0。
- scenario.py begin / finish / verify / replay。初次位点检查漏计无提交的空分区，改用日志末端及消费组双重核对。支付结果按分区末端 2/0/0，待付款 1/0/0，积压为零。重放退款键和原始消息，分别 2、1 条 DUPLICATE；再推进仍为同一账款、明细和库存。

## M6-B.6 本机原卷恢复与复装

- 第一套集群在交易完成后执行 recover.py complete。第二套空集群执行 accept.py，在订单 01a298d8-0da2-700e-b782-355b5801385e 的退款 01a298d9-3e59-77cb-8e88-4ef96ef0c354 已由渠道处理、尚未通知时执行同样的重建。每次仅删除一个 Pod。以下为实际标识。

| 场景 | 实例 | 原 Pod UID | 新 Pod UID | 保留的 PVC UID |
| --- | --- | --- | --- | --- |
| 完成后 | PostgreSQL | 944d50da-575c-4cdd-ab2d-128e43ccfe44 | 64dcb92f-0be6-4c8f-8273-1fe219179078 | 5d23c79b-bdcd-4d39-a0fb-a326c29f4bd3 |
| 完成后 | Kafka | 577c7540-b21f-4dc7-bdee-9004010cf61b | c3fd53aa-5afa-412e-8929-54d61d2491c6 | 1e99a839-8302-4a51-9d25-3f6fa803f7af |
| 待通知 | PostgreSQL | 0f298456-bc3c-46e4-b226-02dd521cff8c | 2707ff3c-4211-44dd-b27a-4d91e81e8008 | ce33d2d2-bcfd-4934-8966-cf2ab1d890b3 |
| 待通知 | Kafka | bf65693e-ffc3-47c0-b120-11412f2b15f8 | b1187ae5-622b-4590-af12-6b6ba1dab0eb | e00ba6e2-bac4-41bd-9194-4e4421118d47 |

- 两轮均核对 PV、节点、交易与明细、三行已确认预留、库存、渠道和支付、事件及组位点。第一轮结果/通知末端与位点分别 2/0/0、1/0/0。第二轮 PostgreSQL 标识 7721750994804670493、KRaft 标识 kWEhvateSueVZBbITMN5Uw 未变，两主题均 1/0/0，分区 0 已提交 1，空分区未提交。退款中为 19500/7500/0，B 店库存 1/0，尚无回补。两轮各自替换库存、渠道、支付 Pod 后重新就绪。
- 第二轮 20 步完成。显式通知、发布、消费、推进和重放后 A 店 12000 READY，B 店 7500 REFUNDED，渠道净收 12000 JPY，明细 01a298d9-3e5b-7ecc-9aac-737f27a5b645 仅回补 1 件，余额 9/0、3/0、2/0、9/0。两种消息重复分别 2、1 次，位点追平。23 条连通及 18 条拒绝复验通过。模拟重名创建被拒，未泄露密钥或改变原容器 ID。两套专属集群、转发、卷、临时配置和密钥均已清理，原 kubeconfig 无上下文，Docker 无残留容器或卷，保留宿主镜像。
- 本机 Maven SBOM 构建成功（跳过测试）。Trivy 0.77.0 使用 2026-12-21 11:02 UTC 漏洞库和 01:02 UTC Java 索引。recheck.py 在最后一个节点镜像未导入时按预期拒绝，三个工作节点 ID 与 A.6 四个镜像逐一匹配后通过。Java 93 个组件，HIGH 4 条，涉及 lz4-java、Guava、snappy-java。库存/交易/支付/渠道 HIGH 为 12/15/15/12，较 A 阶段各少一条 stdlib CVE-2026-97047，未升级依赖，不计作修复。无 CRITICAL 或例外。待独立评估 HIGH 修复影响。
- GitHub Verify B.1 至 B.5 均通过，对应运行 50803278483、50803954487、50809495655、50810269069、50811466108。托管 CI 保留质量、覆盖率、构建扫描和四组 Compose。本机 kind 独立实测，未测托管集群、跨机容灾、生产压力、第三方基础镜像全量扫描、真实资金或自动扩缩容。

## M6-C.1 安装前隔离与资源检查

- 基线 126924974f3512fc6772f0f49d1e0e5ef0f5df59。本机 Windows 可用内存 21.5 GiB，项目、临时目录、Docker Desktop 数据盘同在 C 盘，空余约 7.5 GiB。实际冷启动预检拒绝，未启动 Docker 或 WSL，未调整系统配置。保留传输前 8 GiB、传输中 5 GiB 保护。
- identity.py setup 在两个 Namespace 后立即应用双向拒绝及白名单，失败停止。完整与分步入口一致，冷安装后保持隔离做升级再验实际网络。python -m unittest discover -s deploy/kind 通过 8 项，覆盖顺序、失败中断、网络正反例、资源不足和传输中止。Verify 纳入离线测试。
- 新增按需 Kind acceptance，使用 GitHub 标准临时单节点，启动前检查磁盘和内存，先于初始化安装策略，运行 --install 后按归属清理。提交时尚未执行该托管工作流，后续补记实测。

## M6-C.2 请求与后台运行模式

- local 下交易仅可选择 trade.action、trade.role=api、trade.role=worker 之一。内网表单 POST /submit、/query、/pay、/refund 复用原逻辑，默认 127.0.0.1:9080，/live、/ready。买家参数仅供隔离测试，不具备身份认证。交易 Worker 独立监听 /health，默认 9081，复用 DUE 登记。支付 API、命令、Worker 互斥，后台无 PaymentTask 时拒启，投递任务在 C.3 接入。
- 每个进程可独立配置连接池、API 并发和后台轮询，停止接单后限时退出。Windows 离线 Maven verify 指定 RuntimeModeIT，2 项成功，无失败、错误和跳过，格式与 SpotBugs 通过。用真实临时 PostgreSQL、独立库存及交易 JVM 检查作用域、输入、重复请求、互斥与进程退出。Windows 不提供 SIGTERM 钩子语义，Linux CI 单独断言关闭日志。端到端支付与退款由后续常驻场景验证。

## M6-C.3 常驻投递与消费

交易和支付发布端按租约代次提交，复用原事件 ID，失败退避。两个消费组各自用独立线程管理 poll、分区分配和手动提交，业务事务完成后再提交位点，失败重入组。交易可用 trade.worker.tasks 单独选择 due、publish、notice、results。

本机限制 CPU 和堆，离线 verify 指定 RuntimeModeIT 2/2 通过，补充客户端初始化异常重试后再次离线编译通过。故障脚本语法检查通过。C.1 的 GitHub Verify 50818865400 和单节点隔离冷装、升级、清理 50818897607 均成功。真实双链路四次强杀、位点和副作用验证通过 gh workflow run workers.yml --ref main 单独启动，随推送后结果补记。本机未启动容器。

## M6-C.4 到期与退款核查

C.2 Verify 50820206868 成功。C.3 Worker acceptance 50821530001 的两次 ACK 后强杀和两次本地提交后强杀均退出 137，发布代次 1→2，原事件重发。两个消费组分别 applied=1、duplicates=2、lag=0。

增加 check、refund、resume 调度。到期先登记再查款，只有支付结果入箱才允许确认或释放。退款按原号查证，未明确时保留额度。短期重试三次后仅不确定结果继续低频复查，等待事件和人工冲突停查。trade.expiry-seconds 默认 900，trade.worker.review-seconds 默认 300。V11、V12 追加核查和恢复租约。

本机离线 verify 指定 RuntimeModeIT,ExpiryFaultIT，4 项全过，含 2 秒订单到期、支付不可达转 REVIEW 并自动复查、保留四件预留，另有迟付和退款丢响应。修正 SpotBugs 构造器告警后 trade-service -am verify -DskipTests 通过。scripts/verify_due.py 语法检查通过，推送后以 Worker acceptance 复验双单及退款。

## M6-C.5 自动接管与逐行恢复

resume 通过 PostgreSQL SKIP LOCKED 领取中断的预留、补偿、关单、确认和回补。业务写入与代次、实例、有效期校验同事务，RPC 在锁外，失败等待 1 至 64 秒，终态和人工 REVIEW 不再领取。各行沿用原预留与退款明细 ID。

本机离线 verify 指定 RecoveryIT 成功。真实 API 库存 RPC 超时，原主 PID 13484 暂停，3 秒租约结束后 81 ms 由 PID 10196 接管，generation=2，旧主放行 applied=0，三行原 ID 不变，四件仅预留一次，单事件、两任务。脚本语法检查通过，Worker acceptance 新增确认和回补强杀、两店提前全退与库存不可达退避，真实容器结果待推送后补记。

## M6-C.6 常驻角色与库存请求分配

C.4 Worker acceptance 50822650524 通过，两笔查款超时保留 8 件，恢复后分别付款、关闭，迟付被拒，退款漏通知自动补查。C.3 Verify 50821502483 成功。

新增 trade-api、trade-worker、payment-worker 独立身份、数据库列权限、连接池、探针、网络和资源配置，默认副本为零。库存 Headless 就绪地址定期刷新，单通道 round_robin 与独立 ClusterIP 通道作对照。固定客户端每组 12 次只读 Find，按 trace 和 EndpointSlice 对照，记录扩缩、退出和滚动时的错误与接流时间。

本机 helm lint --strict、四个 Release 渲染、13 项 Python 离线检查、RuntimeModeIT 三项和静态门禁通过。集群验证入口 gh workflow run kind.yml --ref main，待推送后运行。

## M6-C.7 自动恢复验收入口

C.4、C.5 Verify 50822613481、50823295970 均成功。Worker acceptance 50823325614 的真实独立容器验证全部通过。首行确认后强杀，7.611 秒后收敛。B 店回补已提交而明细仍 PENDING，3355557fc5e0 退出 137，备用 cc3a7c17bab2 已在线。强杀后租约剩 10.591 秒，到期后 568 ms 第四代领取，强杀后 11.451 秒完成。实付 19,500，已退 7,500，净额 12,000 日元。A READY，B REFUNDED，SKU 87 仅回补一件，余额 9/0、3/0、2/0、9/0。另测两店提前全退，领取后退出，库存暂停时连续三次退避，解除故障后恢复三行四件，净额为零。

本机重跑 RecoveryIT、13 项离线检查、双 Worker Helm 渲染及脚本导入通过。gh workflow run kind.yml --ref main 按当前 SHA 重建、复测分流和常驻角色，通过独立 API 发起交易，强杀已核对身份的 Worker 并只读验证接管，始终清理所属集群。集群结果随提交后 CI 单独报验。Windows C 盘约余 7.4 GiB，未启动本机 Docker/WSL，未复测四节点。详见 deploy/kind/README.md。

### M6-C.7 集群复验修正

C.6 Verify 50824282167 通过，kind 50824307116 冷装升级成功后交易客户端未就绪，所属集群清理成功。发现 Docker 上下文遗漏了交易 DNS 的 SPI 注册文件。只补该文件，镜像导出时验证 app.jar 内的实现名，并在常驻升级后等待实际 Deployment 就绪。C.7 kind 50825641717 构建时 Maven Central 返回 HTTP 429，未创建集群。保持原仓库和依赖版本，随修正提交重跑。

用本机 Java 25 按 Dockerfile 分层提取，app.jar 内注册值为 com.nexamall.trade.InventoryDns。13 项离线检查通过。

### M6-C.7 地址刷新线程复核

检查本机 grpc-core 1.84.1 的 onResult2 实现，发现其要求通道同步上下文。解析仍在专用线程，通知改为通过该上下文提交。新增 RuntimeModeIT#packagedApiResolvesTheHeadlessTargetAndReusesItsChannel，独立交易 JVM 使用临时 hosts 文件解析至回环库存进程。离线 verify 单项及 SpotBugs 通过，连续两组各 12 次 Find 且服务端 trace 匹配。此项只验证真实 RPC 和打包加载，多地址分配另看集群实测。

### M6-C.7 接管证据解析复验

79ea95b 的 Verify 50827505972（Maven 69 项）和 Worker acceptance 50827946252 均通过。单节点 kind 50827528878 固定进程分流通过，收敛样本为 6/6、3/3/3/3，扩容两个新增副本在 Ready 后约 3.505、3.331 秒收到首个样本，退出替换和滚动后均为 3/3/3/3。各阶段 ClusterIP 同组 12 次命中单个实例。检查交易 API、交易 Worker、支付 Worker 的独立身份、凭据和路由通过。

该轮集群 SIGKILL 退出 137，数据库明细已恢复且租约释放，脚本在解包唯一接管日志时失败，未完成最终核账，集群已清理。修正为核对唯一记录后读取其三字段。增加接管者和重建实例、缺失、重复、提前接管的脚本测试，15 项离线检查通过。重建空集群复验全部断言。

## M6-D.1 观测入口与版本检查

统一的 telemetry 模块只依赖外部库，各服务可使用该库但不可依赖其他业务实现。Spring Boot Actuator 4.1.3、Micrometer 1.17.3、Prometheus client 1.7.0。默认关闭额外监听与导出，开启后独立 9464 仅允许固定健康和指标路径。HTTP 和 gRPC 标签白名单、角色、抓取策略、采样方式和资源预算见 docs/OBSERVABILITY.md。安装前核对 NM_REVISION、HEAD、干净构建记录、Docker 及节点 ID。拒绝未传版本、错误格式和 A.6 遗留版本。

本机 22 项离线检查、四个 Release 渲染和三个版本负例通过。限额 Maven verify 选 RuntimeModeIT,ModuleBoundaryIT 共 6 项通过，无失败或跳过，含真实 API 抓取、敏感路径 404 和进程独立性，SpotBugs 通过。首次离线缺 Prometheus 运行依赖，按原 BOM 从 Central 补齐。未启动本机 Docker 或 WSL。推送后运行 gh workflow run kind.yml --ref main -f experiment=baseline 获取实际 cgroup 数据和网络证据。

## M6-D.2 交易指标与跨进程追踪

- D.1 远端 1eabdc423a001e9dfd2eac8ef3f5afea726c752d，Verify 50835719390 成功。基线 50835740928 首次遇 Central 429，同 SHA 重试中。
- [追踪](TRACE.md)、[存量与时钟](LEDGER-METRICS.md)、[消息指标](KAFKA-METRICS.md)。首次交易与支付落库保存可空上下文，同步 gRPC 父子关联，异步尝试、消息与恢复用 link。原事件、载荷和投递顺序不变。业务计数区分提交效果与请求。
- JDK 25 本地 verify 定向 ModuleBoundaryIT、RecoveryIT、RuntimeModeIT 共 7 项通过，包含 Collector 不可达、实际提交与重放、原始上下文、过期接管。SpotBugs 指出 lag 采样开关的线程可见性，改为 volatile 后离线 verify -DskipTests 构建及静态检查通过。Python 22 项通过，Helm 追踪参数渲染通过。真实采集、Kafka 关联及告警在 D.3、D.4 实测。

## M6-D.3 观测栈与五类面板

- D.2 远端 9d58900918cafbecd168d6a3bd57ed561b9a70de。基线 50835740928 同提交重试通过，[原始计数及复现](LAB-OBSERVE.md)。六角色授权抓取、拒绝越权、敏感路径 404，五笔订单各类调用计数 1 → 5，时序数均保持 1。
- Helm 声明式部署七组件、五个仪表盘，带网络隔离、动态发现和实际查询核账。25 项 Python 与 Helm strict lint 通过。仅 GitHub 免费单节点满足本轮冷建要求，推送后用 experiment=observe 验证，运行结果另记。

## M6-D.4 本地告警与接管复盘

- D.3 远端 6728472d1ecfffc0a49c2f03de6ce414f3a85bb1，正常组 50839719575 实验已发起。新增 fault 独立冷建，复用 C.7 强杀与自动恢复，支付期间中断 Collector。分开记录杀进程区间、剩余租期、领取和处理，断言积压归零时交易仍待回补。
- 本地 28 项 Python、Helm strict lint、Prometheus 3.5.0 promtool test rules 的 4 组样例均通过。Windows 官方包 SHA256 b3c2607d1e80a277735fd3cde86432eb1b6843897cb82fb04fbf4c7ffb1d1c36。仅提取 promtool，未启动本机服务。告警样例不计入真实接管，集群触发、去重、恢复和实际分段值待串行复验。

## M6-D.5 API CPU 对照实验

- D.4 远端 a0a00a488741ce4fe4d01737c6acc21d95992a63，故障组 50840679577 在正常组后串行执行。D.2 Verify 50838445631 通过。
- [控制变量与复现](ELASTICITY.md)。API 独立 HPA、限时查询和采样，默认关闭副本响应头及伸缩。metrics-server 发布清单、镜像摘要和临时集群身份均需验证。
- 本地 Maven 离线 verify 定向 RuntimeModeIT 4 项和静态检查通过，Python 39 项、Helm lint 及开启 HPA 的渲染通过。负载测试使用虚拟时钟独立检查 54 个窗口，真实扩缩、吞吐与成本待前组释放实验槽位后实测。

## M6-D.6 支付结果消费隔离

- D.5 远端 872f6af22e47cd50707cf8eadf4b3191caba4f31。D.3 正常退款组 50839719575 已确认五类 43 个面板均有数据，25 条关联事件及 8 条追踪，金额、库存及两消费组核对通过。D.3、D.4 Verify 均通过。
- [固定与 KEDA 对照](ELASTICITY.md)。三个分区，单独订阅支付结果，常驻数据库任务保留。原样重投 2 条已处理事件，逐分区核验末端和提交位点，保留原业务核账。
- 本地 Python 51 项、Maven 离线构建及静态检查、重放程序 Java 17 目标编译通过。固定和 KEDA 渲染通过，未隔离时启用 KEDA 返回 1。实际控制器行为与重平衡等待独占实验槽位，未提前认定。

## M6-D.7 统一验证入口

- D.6 远端 c8b54b7f5a49e110b70648db1c8ac1fcc27e3484。D.5、D.6 Verify 均通过。故障组 50840679577 已通过并删除专用集群。[原始时间线](evidence/d4.json)及[复盘](LAB-OBSERVE.md)记录零积压而回补仍待办、确认退出至写回 27,239 + 311 + 747 ms、告警一次与同指纹恢复一次。
- 新增 suite 单次构建、六次独立冷建、四组进程回归和统计脚本。增加重平衡、租约接管面板，要求每张图有样本。对真实 D.3/D.4 数据复核客户端、服务端及 Kafka 生产与消费链路。将每轮重复投递扩至 60,000 条，留出消费者冷启动时间，验证新增实例实际处理且完成缩容稳定观察。
- 本地 55 项 Python 通过，Helm strict lint、重放编译和 promtool 均通过。串行真实整体验收在推送后启动，HPA、KEDA 实测及最终清理另记。

## M6-D.7 全量回归结果

- 代码远端 e43d081271b2c0ac8583208986f2873395f47796。[Verify](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50845464671) 的 69 项 Java 测试、静态与覆盖率检查、四组 Compose、SBOM 和扫描门禁通过。仍有非阻断 HIGH 发现，详见[实测报告](M6-D-RESULTS.md)。
- [同镜像回归](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50845489763/attempts/2)首次受 Central 429 限流，原提交重跑 73 分 06 秒通过。六次专属集群创建及清理、四组常驻进程验证全部成功，正常与故障组 45 个面板均有样本。强杀后 27,623 + 517 + 17 ms 自动接管并完成，告警一次、恢复一次。两组 Kafka 位点已追平时交易仍有一行待回补，最终 B 店只补 1 件，净收 12,000 JPY。
- HPA 和 KEDA 均实际从 1 扩至 3 再回 1。API 稳定期均达到每秒 150 次成功查询。两轮各重放 60,000 条，KEDA 新实例处理 30,235 条。单轮不足以预测生产容量。原始证据已核对，统计脚本本机复算一致。未动本机 Docker、WSL 及用户配置。等待独立验收。

## M6-E.1 同一构建的交付清单

- 从干净的当前提交或指定 D 基线 a66f98c 各串行构建四个服务一次。收集 Java、Python、质量、子进程覆盖率、SBOM、Trivy、非 root 和四组 Compose 证据，逐文件 SHA-256 复核。可修复 HIGH 按运行镜像 P1、仅 Java 清单 P2 列出版本和修复目标，沿用原阻断规则。
- 只推送临时 runner 回环仓库。区分测试过的配置 ID、OCI manifest 摘要及部署引用。GHCR 只校验固定目标和最小权限样例。
- python -B -m unittest discover -s deploy/kind 运行 74 项通过（含并行准备的后续 9 项，本步新增 10 项）。覆盖混入提交、换镜像、报告缺失、扫描失败、标签或配置变化及异常清理。实际两版构建、扫描明细与仓库联调留到 E.6–7 串行运行，本机未启动 Docker/WSL。

## M6-E.2 签名与按摘要部署

- 固定 Cosign v2.6.1 并校验二进制 SHA-256。runner 单次生成独立密钥，固定公钥指纹，禁用公共日志，验签绑定摘要、服务、提交和完整清单哈希。会话结束销毁临时目录。此信任只覆盖本次 runner。
- 部署前核查仓库标签、签名、节点 CRI 配置 ID 与 repoDigest、Helm 渲染结果。实际 Pod、迁移及命令 Job 留下 UID 和 imageID。普通部署仍使用原 HEAD 防误用校验。
- 本步 8 项新增 Python 通过，连同并行准备的演练共 95 项通过。Helm strict lint 通过，四个模板分别命中 inventory 2、payment 4、channel 3、trade 4 处摘要引用，拒绝外部标签。真实签名、改指拒绝和节点命中待远端集成。

## M6-E.3 兼容扩展与旧版读写核对

- 新增 payment V7 可空演练标记，旧迁移保持原样。独立已验签 Job 验证 V1–V6 历史、V7 增量、V999 除零拒绝、成功重试和原 Release 不变。回填仅更新空标记，回滚后核对增量写入，不降级数据库。
- 多笔同场按订单逐行重算四库及 Kafka 位点。前置库存按轮次设置，最终剩余 9、3、2、9，所有预留回零。
- 本步新增 8 项 Python 通过，工作区含后续演练共 104 项通过。真实迁移、旧客户端与回滚后的写入由 E.6–7 在隔离 runner 统一复验。

## M6-E.4 有界请求下的支付回滚

- 同一次安装内依次执行真实旧订单、兼容扩展、标签改指拒绝、在途支付重放、支付就绪故障自动回滚、旧版新订单和正常升版。校验两个版本同时存在、EndpointSlice、历史状态、原摘要和其他 Release 修订。回滚失败直接中止。
- 有界闭环 /pay 记录逐次延迟，独立 2.5 秒时隙记录 /probe 与队列。只在交付实验调整退款复核间隔至 5 秒。未改变到期判断、业务租约或资金规则。
- 工作区 Python 105 项通过，含失败回滚反例。Helm 四个模板及 strict lint 通过，故障支付端口为 9091 / 1 / 9091（启动、就绪、存活）。实际滚动、可用性和账款待远端串行演练。

## M6-E.5 七类故障与统一核账

- 单节点顺序验证支付回滚、首行确认后中断、领取后中断、回补后中断、Kafka 暂停和 ACK 后重投、库存副本退出。独立四节点将两个库存副本分散在 worker2/3，其他常驻服务与数据库、Kafka 固定在 worker。核验归属和负载后才允许停 worker3，finally 启动原节点。
- 仅 local 演练在指定文件存在时才进入中断点，保留原 D 路径。交易租约沿用 60 秒，发布租约 45 秒，不改数据库时间或手动推进。恢复后查原订单、其他订单、库存、账款和消费分区。
- Python 105 项全部通过，包含不同代次、状态、重复消费和节点身份反例。交易模块 33 个 Java 文件离线 Spotless 通过，多节点 Helm 渲染及 strict lint 通过。真实进程和节点故障尚待 E.6–7 执行。

## M6-E.6 按需串行交付

- GitHub main 只读手动工作流 Signed delivery，与 kind 共用串行组，160 分钟上限。两版各在自己的干净目录运行原门禁。隔离临时仓库签名后先执行单节点升级和故障，再在独立四节点集群复用同一候选摘要，最后复验四组常驻进程。仅归档指定实验输出下的 JSON、TXT。
- 记录 CPU、磁盘和可用内存，沿用 8/5 GiB 保护。异常退出按所有权检查删除集群，临时签名目录及临时仓库分别在上下文退出清理。
- Python 107 项通过，含清理异常和拒绝已有集群，在 Actions 环境标记下复跑通过。已检查只读权限和手动入口，未启动本机容器。真实运行及原始数据在 E.7 记录。

## M6-E.7 交付联调第一轮

- 前六次 Verify 均通过，3f3e6ee 为 69 项 Java、107 项 Python 及四组 Compose。Signed delivery 50873132356 完成两版共八个应用的完整门禁与真实 Cosign 正反例。连接 kind 网络后再次访问本地仓库时遇到 ConnectionRefusedError，未进入应用部署，单节点集群清理成功。
- 保持临时 Registry 只绑定回环，移除跨网络连接。按已验清单从本地取回 OCI 描述符和各层，逐个校验大小及摘要，直接导入自有节点，保留原 CRI 和 Pod 核对。获批样本的本地 ID 与配置摘要一致，仓库清单摘要另记。
- 新增离线原始数据复算脚本和正常滚动双就绪断言，支付 UNKNOWN 仅在同一订单和尝试时计失败。重验两版实际归档报告、Python 108 项、四个模板及 lint 均通过。需按新提交重新构建并串行演练，不复用首轮结果充当本轮镜像。

## M6-E.7 节点镜像登记

- 08fdd7b 的 Verify 通过。交付 50880312187 再次完成门禁和签名，已从回环仓库读取、校验并导入 OCI 归档。第一次导入后 CRI 尚未查到所需摘要，拒绝上线，集群已清理。
- 导入时用完整摘要直接登记镜像，不再另打标签。核对 containerd 的完整引用和目标摘要，再有界等待 CRI 索引，出现配置不匹配即中止，最终仍按完整摘要检查。Python 109 项通过，含延迟可见和错误配置反例。

## M6-E.7 自动回滚与 Worker 可用时间

- 12b188a 的 Verify 通过。交付 50887522225 完成按摘要导入、旧订单、增量迁移、失败迁移拦截、标签改指拒绝和支付自动回滚。支付修订号由 1 到 3，旧摘要端点就绪，50 次闭环同键支付全部成功。即时检查发现旧支付 Worker 启动仅 6 秒，仍为 0/1，验收中止并清理。
- Helm 返回后继续采样，分别等待原支付服务及 Worker 的 Deployment 完成滚动并核对摘要、代次和可用副本。Python 110 项通过，包括服务可用但 Worker 尚未恢复时拒绝通过。

## M6-E.7 交付完成，待独立复验

- D 基线 a66f98c，最终代码 0de940d。[完整交付 50896223006](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50896223006) 和 [Verify 50896204509](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50896204509) 均通过。Verify 镜像作业前两次下载 CycloneDX 插件受 429 限流，第三次通过。各版 Java 69 项，Python 55 / 110 项，原四组 Compose、独立进程覆盖、质量、运行身份及扫描通过。候选四组常驻进程均通过。
- 单节点 9 单和四节点 2 单合计收 214,500、退 82,500、净 132,000 日元，在途零。每笔只回补 B 店一件，两组最终库存 9/0、3/0、2/0、9/0。七类故障 278 次探测，零失败零漏发。支付自动回滚同键 52/52 成功。实停 worker3 后 1.040 秒观察到存活实例成功，82.266 秒双端点恢复。单机多节点未验证物理机容灾。
- [复现、信任边界、三次失败、七类故障及可修复 HIGH 明细](M6-E-RESULTS.md)。两版共用的 15 条可修复 HIGH 记录仍待评估，无新豁免。外部发布和公共透明日志未启用。两集群、卷、临时仓库和密钥清理通过。下载完整归档复算一致，本地 Python 110 项及仓库内离线核账通过。本次仅提交说明和脱敏证据，签名对象仍是最终代码 0de940d。

## M7-A.1 独立身份服务

- 基线 62070af。Java 25、Boot 4.1.3、Spring Security Crypto 7.1.3、MyBatis-Plus 3.5.19、Flyway、PostgreSQL。复用父工程质量、SBOM、依赖边界，JaCoCo 采集独立进程。身份模块单独打包，原四服务镜像清单不变。
- JDK HTTP 仅绑定 127.0.0.1。GET /health 校验专库和运行角色，未知路径返回 NOT_FOUND，请求由服务生成 X-Request-Id。迁移入口只接受 identity_migrate，运行用户 identity_app 仅能追加审计。测试使用临时 PostgreSQL 17.12，移除夹具的补充授权后复跑，权限完全来自迁移。
- 本机限内存 -pl identity-service -Pcoverage verify，1 项通过、0 跳过，独立进程健康 200、未知路径 404、两次跨库和九项 SQL 拒绝，SpotBugs 零告警。首轮 Windows 文件尾 CRLF 被 Spotless 拒绝，统一 LF 后通过。python -B scripts/check_boundaries.py 通过，双向服务依赖均拒绝。未启动 Docker/WSL。

## M7-A.2 域内唯一与开通边界

- 仅 POST /buyer/register 和 /merchant/register 固定域、只接受单一 email 字段。拒绝客户端指定域、初始密码和权限。无公开平台或员工入口，无经营授权。平台只用迁移用户在隔离测试中创建待绑定夹具。
- 接受 ASCII 邮箱，去首尾空白，投递保留首个申请的大小写。同域比较全地址小写，保留点号和加号。数据库生成规范键，联合唯一约束和冲突不更新保证同域并发只插入一次，主键为独立 UUID。审计与账号用联合外键关联，运行账号无审计读改权限。
- 身份模块 -o -Pcoverage verify，4 项通过、无跳过、SpotBugs 零告警。真实四请求并发只创建一个账号和一条成功审计，同一邮箱三域主键独立，重启不恢复停用账号。已验证账号的密码保护和凭据生命周期在后续步骤实测。

## M7-A.3 隔离投递和一次性凭据

- 服务在账号事务提交后交给有界队列，目的地只允许 127.0.0.1 上的实验接收端口，禁代理和重定向。未配置端口时拒绝投递。测试夹具没有查信 HTTP，业务只返回受理结果。失败更新只作用于原凭据，进程突然退出可能丢失内存队列，可在冷却后重新申请。
- SecureRandom 生成 32 字节秘密，UUID 定位记录，库内仅保存 SHA-256 摘要。按账号、域、用途、状态和数据库时间核对。默认有效 900 秒、重发冷却 60 秒、5 次错误耗尽。账号锁和部分唯一索引保证同一用途至多一条 ISSUED。重发提交后旧邮件即使晚到也无效。
- 本机身份模块 -o -Pcoverage verify，6 项通过、无跳过，SpotBugs 零告警。模拟 503 后重新申请、重发拒旧、过期、错误耗尽、跨域及跨用途不增加失败次数、消费回滚均已用 PostgreSQL 验证。

## M7-A.4 持有人设置密码与找回

- 只在正确域和用途的凭据校验成功后设置密码。消费、状态条件更新、版本递增和成功审计同一事务。重置不登录、不发令牌、不启用平台。只提供内部 PasswordEncoder 匹配能力。
- Spring Security 7.1.3 PBKDF2-HMAC-SHA256，16 字节随机盐、600,000 次迭代、版本前缀。沿用 JDK 实现避免新原生依赖。本机 Java 25、两逻辑处理器上限，预热后 5 次编码分别 125、164、128、115、110 ms。仅为本次选择参数的样本。
- 找回请求在查询邮箱前统一入有界队列并返回 202 ACCEPTED。仅 ACTIVE 可签发。未注册、待验证、停用与已开通响应一致。仅在隔离环境使用，不承诺抵抗系统级计时侧信道。
- 本机身份模块 -o -Pcoverage verify 9 项通过、0 跳过、SpotBugs 零告警。同邮箱两端激活，买家重置后原密码拒绝、新密码通过、版本 2；商家及待绑定平台凭据和版本保持不变。重放、错域、错用途、已发凭据遇停用均拒绝。

## M7-A.5 两进程并发、事务中断和重放

- 两个独立 JVM 通过 HTTP 竞争。由第三个连接持有锁并观察 pg_locks 的两个等待者再放行，覆盖同域注册、同凭据激活、重发先排队与旧凭据消费、同凭据重置。四轮分别只创建一个账号、一次激活、替换一条和一次改密。凭据版本最终为 2。
- 在 PostgreSQL 成功审计触发器注入异常，注册全部回滚且不投信，重置回滚后旧密码仍有效。回环代理读到上游 200 后丢弃响应，调用方收到 0 字节。重启后两次重放均拒绝，成功审计一条、密码只更新一次。
- PowerShell 初次将带点的 Maven 属性拆分，改用 "-Dit.test=IdentityRaceIT" 后定向验证通过，3 项 IT 加 2 项单测，无跳过，SpotBugs 通过。子进程合并输出检查了合成邮箱、凭据、密码、异常标记；本机 Maven 输出匹配敏感样式 0 条。未接业务指标和追踪导出。

## M7-A.6 独立镜像与回归门禁

- 保留原四服务构建、扫描和四组 Compose 后，独立构建身份镜像。验证镜像 ID、修订、依赖版本、无挂载、Java PID 1 及 UID 10001，隔离 PostgreSQL 执行迁移和健康请求。按 M6-E 四元组对照 HIGH，沿用原有可修复 CRITICAL 阻断规则。
- 本机限内存身份模块离线 clean verify 用时 2 分 04 秒，2 项单测、10 项集成测试全过，无跳过，SpotBugs 0 告警。独立 JAR 分层解包通过。依赖边界检查通过，Python 116 项通过（原 110 加门禁 6 项）。检查本地已存在报告的 69 个历史用例和 12 个身份用例，身份测试输出与本次 Maven 日志敏感标记均为 0。
- 原四服务本机未重跑。Docker 和 WSL 继续关闭，干净全量构建和真实镜像结果以本次推送的 Verify 为准。

## M7-A.6 回归与交付记录

- A.1 至 A.6 的六个代码版本均通过 Verify。[复现与实测](M7-A-RESULTS.md) 列出提交、CI、接口、状态、取舍和故障。0c5ce31 的 [Verify 50921370701](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50921370701) 干净构建通过 Java 81（新增 12）、Python 116（新增 6），零跳过。完整 CI 日志 5,828 行未命中敏感标记。身份覆盖行 194/217，分支 113/142，子 JVM 入口命中 16 行。原四组 Compose 通过。
- [脱敏数据](evidence/m7-a/summary.json) 已与远端产物复核。身份镜像 133,599,098 字节，UID 10001，PID 1 为 Java，无挂载，四个迁移成功，健康 200。六份 Trivy 报告重新计算阻断项为 0，15 个去重 HIGH 均为 M6-E 已有，身份镜像中 11 项可修复 HIGH 仍在。没有放宽门禁。
- 文档链接、六个代码 SHA、CI 计数、镜像 ID 和漏洞汇总核对通过，Python 116 项再次通过。本机未启动 Docker、WSL。未重跑 M6-E 集群故障演练，未接入外部邮件、登录态、令牌和商户授权。停止在 M7-A，等待独立复验。

## M7-B.1 统一回环入口

- 基线 9d3ce1e。Boot 4.1.3 管理 Spring Security 7.1.3 授权服务器，启用 OIDC。移除 JDK 服务监听，Servlet 链保留 A 合约，限定回环 Host，浏览器写操作检查来源和 CSRF。V5 只读映射三个 PC 公开客户端、精确回调、域、scope 和 audience。密钥由夹具和镜像实验注入，未提交私钥。
- 两轮限内存定向 verify 均通过。第一轮 2 单测加 5 IT，覆盖空库、V4 升级保留密码与审计、重复迁移、权限、账号和健康。第二轮 2 单测加 4 IT，含发现、公钥、拒绝动态注册、旧双 JVM 竞争和丢响应。SpotBugs 零告警，Python 116 通过。浏览器三端并存随登录实现验收。

## M7-B.2 第一因素

- 三端密码入口统一错误。买家和商家可用 8 位一次性登录码，独立随机流程号、PBKDF2 存储、有效 180 秒、60 秒重发间隔、5 次封顶。账号锁串行化两实例，连续 5 次失败冷却 120 秒。服务端凭据摘要与分域 HttpOnly Cookie 分离。
- 缺失 CSRF 初测经错误转发变成 404，改用拒绝处理器直接返回 403。LoginIT 两个跨 JVM 集成用例及两项单测复跑通过，含同浏览器双域、冷却恢复、跨域拒绝、过期、5 次耗尽、单次消费和脱敏，SpotBugs 零告警。平台启用和注销在后续子步测试。

## M7-B.3 动态验证码与管理员

- java-otp 1.0.0，30 秒步长、前后各一步。AES-GCM 加密种子并绑定账号。共享密钥指纹不一致拒绝启动。首验与登录共用单调时间步。密码或邮箱码通过后只发两分钟的一次性待验证票据。关闭要求密码和原动态码，换绑需先关闭，平台不能关闭。
- 受控启动变量引导首位管理员，部分唯一索引防重复。仅最近五分钟通过双因素的超级管理员可邀请，先收信设密再绑定。找回使用 /auth/platform/forgot 和 /auth/platform/reset，保留原 /platform/reset 拒绝。首位邀请未送达或过期需受控恢复，启动不自动轮换。
- 两轮集成测试覆盖并发引导、邀请、绑定、重置、跨实例防重放与 V4 升级。首轮静态检查发现密钥指纹可空，显式拒绝缺失后复跑 AdminIT、CredentialsIT、FactorIT 共 4 IT 与 3 单测（含 RFC 6238 向量），全部通过，SpotBugs 零告警。

## M7-B.4 授权码和 OIDC

- Spring Security 授权服务器只开放授权码加 S256，公开客户端无秘密及刷新令牌。发现文档限定支持范围。固定回调、state、nonce 与两项 scope。授权只持久化码与访问令牌的摘要和恢复协议所需字段。兑换写回时再次核对会话并原子标记已用。
- 初次兑换缺少 Spring 7 的认证因素时间，从持久化的登录方式与实际创建时间恢复 FactorGrantedAuthority 后通过。SpotBugs 指出可空协议字段，显式校验后零告警。KeyIT 验证重启、公钥与密钥不匹配拒绝，ProtocolIT 3 项用真实 TCP 回调校验 state、nonce、JWKS 签名、两类令牌用途与拒绝路径。最后定向 verify 3 单测和 3 ProtocolIT 均通过。

## M7-B.5 设备、续期与撤销

- 浏览器会话空闲 30 分钟，绝对 8 小时。有效会话重新执行授权码流程续期，完成授权时更新活动时间，无浏览器长期刷新凭据。支持本端活跃设备、近 100 条成功登录记录、展示名称、撤销和退出。数据库触发器随密码版本、因素变更或停用撤销旧会话和待验证请求。
- 双设备实测撤销后旧令牌离线验签成功 1，在线授权成功 0，已发码兑换拒绝，另一台续期 1，随后注销 1。ID Token、错域、空闲和绝对到期、停用均拒绝。离线最长残余 300 秒。定向回归含 FactorIT、CredentialsIT、DeviceIT，修复静态检查提示的 sid 空值后复跑 DeviceIT 2 项与 3 单测通过，SpotBugs 零告警。

## M7-B.6 多进程并发与恢复

- 两轮定向 verify 各 3 单测加 2 IT，SpotBugs 零告警。JourneyIT 同一合成邮箱、同一个 Cookie 容器三域登录，买家双设备。撤销另一台后重新登录，再重置买家密码，买家会话可用 0、商家 1、平台 1。CommitOrderIT 在 pg_locks 确认两个等待者，撤销先于续期、重置先于旧密码登录，后者均拒绝，新密码可登录。
- CompeteIT 两 JVM 争用同一邮箱码、同一步 TOTP 和同一授权码，三组分别成功 1 次。两进程退出后，重启重放三次均拒绝，两个有效会话保留。LostTokenIT 真实回环代理收到兑换 200，客户端收到 0 字节，重启拒绝重放，TOKEN 审计和访问令牌摘要各 1 条。

## M7-B.7 回归门禁

- 按名称保护原 81 项 Java，用例总数门禁另含本段 18 项。扩展身份输出敏感标记。仅无 Cookie、无浏览器来源的原八个回环路径兼容 A 的测试调用，其余写操作使用 Spring CSRF 或协议校验。负例覆盖不受信签名、错误签发方与有效期。
- 镜像清单添加授权服务器、Nimbus 和 java-otp 版本检查。扫描对照 M7-A 的 15 个 HIGH，保留 M6-E 分类。迁移历史下限为 9。最初旧模拟夹具只返回 3，已更新并增加缺 V9 时拒绝服务启动测试。Python 117 项通过。
- 限内存定向 verify 4 单测和 6 IT 全过，SpotBugs 零告警，本地累计报告核对 99 项 Java。干净构建、镜像运行与四组 Compose 待本提交的 Verify。

## M7-B.7 托管回归修复

- 0ee815f 的 Verify 50931212990 锁观察超时两项，ac762ca 的 Verify 50931736786 原路径 404 被 403 替代两项。两次镜像作业通过，质量作业失败，保留历史结果。
- 收信和异步投递审计提交是两个时刻。先查证 MAIL_DELIVERED 可见再拿锁，隔离可能参与排队的外键检查。CI 没有当时的锁快照。未放宽等待、竞争或审计断言。对未开放路径恢复 404，受保护写操作缺少 CSRF 仍为 403。
- 本机限内存 AccountsIT、CredentialsIT、LoginIT、CompeteIT、CommitOrderIT 共 8 IT 及 4 单测通过，无跳过，SpotBugs 零告警，用时 2 分 22 秒。

## M7-B.7 全量复验与交接

- [修复版 a28dadc 的 Verify](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50934208002) 质量与镜像均通过。Java 99（新增 18），Python 117（新增 1），零跳过。身份覆盖行 682/736，分支 406/533，独立 JVM 入口命中 12 行。6,753 行 CI 输出敏感标记零命中。四组 Compose 均通过。
- [实测与复现](M7-B-RESULTS.md) 和[脱敏数据](evidence/m7-b/summary.json) 已核对链接、提交和复算命令。本地再跑 Python 117 通过。身份镜像 146,244,822 字节，UID 10001，零挂载，迁移 9，健康 200。六份报告 15 个去重 HIGH，新增 0，身份镜像 11 项可修复 HIGH 仍待升级复扫。
- 仅在受信回环使用模拟邮件与合成数据。未验证图形浏览器、全局反滥用、外部部署或跨机漂移。未改系统配置，本机 Docker、WSL 未启动。停在 M7-B，等待独立验收。

## M7-C.1 网关进程与路由

- 基线 aab219e。仅 gateway-service 使用 Cloud BOM 2025.1.3，Gateway WebFlux 5.0.3，Boot 4.1.3 保留兼容性校验。独立回环进程只接受三端精确 GET 状态路径。使用固定上游和部署公钥，不依赖业务库。旧写路径、运维、未知路径均不可代理。
- 本机限内存 -pl gateway-service -Pcoverage verify 3 项独立进程 IT 通过，模拟上游按域核对转发，拒绝路径上游计数不变。首次静态检查提示启动事件服务器可能为空，显式校验后 SpotBugs 零告警。六组依赖边界正反检查通过。签名负例、服务身份与真实三端令牌在后续子步复验。

## M7-C.2 两层令牌校验

- 独立 access-contract 提供一致的声明策略。网关和身份服务分别以部署公钥和本地签名公钥验签，固定 RS256、kid、issuer、时限、用途、域与目标对应关系、UUID 主体和会话、正整数版本。无效或重复凭证 401，完整有效但无本路由域或 scope 为 403。入口重建请求头和 UUID，错误统一 JSON、no-store。
- -pl gateway-service,identity-service -am -Pcoverage "-Dit.test=DeviceIT,GatewayIT" verify 通过。身份 4 单测和 2 IT、网关 7 IT，含真实签发后在线访问和撤销、错误算法与签名、跨域、重复头及未信任头清除。拒绝时上游计数不变。SpotBugs 零告警。模块定向构建需带 -am。

## M7-C.3 服务身份与在线状态

- 新增三种独立进程证书，私有测试 CA、回环 IP 与唯一角色 SAN 同时校验。网关只用 HTTPS，身份状态只接受 gateway，独立 gRPC 只接受 trade。依赖的端口由进程配置指定。旧 M6 链路未改。
- 复用 Devices.online 的签名、会话、账号版本和兑换摘要检查，交易客户端限 1.5 秒、禁重试、无成功缓存。仅显式 active 可以放行。离线验签仍有 300 秒窗口，在线判定以身份事务读到的状态为准，已放行的响应不追溯。
- 修正测试临时目录重名和文件行尾。分批 -Pcoverage verify，GatewayIT 10 项含无证书、错误 CA、错误两端角色，DeviceIT 2 项及身份单测 4 项，ModuleBoundaryIT 2 项与协议单测 2 项通过，SpotBugs 零报告。真实 RPC 与并发撤销在 C.6 贯通。

## M7-C.4 订单详情与买家归属

- GET /api/buyer/orders/{purchaseId} 仅接受小写规范 UUID，其他域 403。TRADE_ROLE=orders 是独立进程，拒绝 local 参数，不启动旧入口、迁移或后台任务。交易独立验签，以单条 SQL 查询主子单快照，返回前对命中与未命中统一执行一次在线核对，未知结果 503。
- Flyway V15 新建 trade_access，避开旧 trade 模式的整库应用授权。绑定只由受控夹具写入，不按邮箱匹配。trade_reader 按列 SELECT，启动检查身份、敏感列和写权限。历史数据不自动绑定。
- GatewayIT 11 项、OrderReaderIT 2 项、ModuleBoundaryIT 2 项、协议 2 项通过。真实 PG 验证 V14 升级、同键不同买家、双向越权、绑定唯一性及 xmin 不变。修复 SpotBugs 的可空返回值告警，复跑零报告。C.1 Verify 50940700725 镜像任务获取 Boot 父 POM 遇到 Central 429，保留原版本与门禁，后续复验。

## M7-C.5 单实例入口治理

- 三端 Origin 固定为 B 的 9101/9102/9103，预检只允许 GET 和 Authorization，不允许凭据通配。CLI 可无 Origin。连接对端 IP、固定路由、域内用户分别限额，拒绝伪造转发头，订单并发最多 8。每键 60 秒空闲后回收，每次至多清理一个，满表拒绝新键。
- 选令牌桶以渐进恢复。9 次确定性请求放行 5，1 秒滑窗放行 4。并发 64 抢 7 个额度恰放行 7。连接 1 秒、TLS 2 秒、响应 4 秒、总处理 6 秒，禁重试。按固定模板及状态计数与计时。灰度由服务配置切换 0 或 50%，受信替身 4 次各 2，C.6 复核真实双实例。
- 网关 -Pcoverage verify，BucketsTest 5 项、GatewayIT 15 项通过，含三端来源、同主体换令牌、429 后恢复、另一用户正常和并发名额归还。C.2 Verify 50941131285 已全绿，Central 429 未持续。

## M7-C.6 跨进程复验

- 重用 B 的真实 PC 授权码 + PKCE 和模拟邮件。两个独立 PG、身份服务、独立网关与同版本双交易读取进程，旧 prepare 生成买家 7/8 同键订单各 19,500 JPY，按店 12,000 / 7,500。私钥只在临时夹具，共享测试 CA 源码仅编进测试。
- 指定 EdgeIT 和 4 项单测、SpotBugs 通过。29 请求中 200/401/403/404/503 为 14/6/2/6/1。分流 2/2，关闭后备用零请求。交易 21 次含 3 次带证书直连拒绝，在线 RPC 18 次。无证书握手拒绝。13 张表 14 行含 xmin 改动 0。撤销抢先锁定，在途与提交后均 401。改密与停用失效、同邮箱其他域继续正常。身份进程退出后 14,206 微秒返回 503，重启后恢复。单次样本不作性能保证。
- 首次离线缺 BC 测试依赖，按锁定版本下载。首次复用单邮件等待器忽略了管理员邀请，按邀请和重置两封审计断言修正并从空库复跑。未改 B 的验证码、密码或会话语义。

## M7-C.7 回归门禁

- Verify 增加网关 ArchUnit、子进程覆盖探针、B 原 99 和 C 新 24 项逐名检查、输出敏感标记检查。保留原四服务 Compose 与签名范围。身份镜像之后单独构建网关，按镜像 ID/提交/组件版本核对 SBOM、复算七份报告，相对 M7-B 15 条 HIGH 比较，仍阻断可修复 CRITICAL。推送工作流按 ref 排队。
- 本机限内存网关 verify 6 单测、15 IT、SpotBugs 通过。累计报告 123 项无缺失或跳过，Python 124 项通过。仅本地生成一次性测试证书及离线脚本断言，非 root 容器运行、真实扫描、全量干净构建及四组 Compose 等待原仓库 Verify，再写入可复算证据。

### C.7 恢复时序修正

- C.5 的质量作业 50943502306 获取 Central 父 POM 遇 429，C.6 的 50944614655 全绿。402cb5e 的 50945078479 镜像和四组 Compose 通过，质量作业在身份重启后固定等 2 秒的新请求仍得到 503。进程就绪与原有 gRPC 通道恢复不是同一时点。
- 改为在 15 秒窗口中最多 12 次独立探测，逐次记录每个 503，必须有新请求返回完整且正确的本人订单。每个请求 UUID 独立且仍最多一次 RPC，无业务重试。保留断服 503、撤销 401、业务快照和调用次数断言。
- 本地 EdgeIT 与 4 单测、SpotBugs 通过。30 请求，交易 22 次，RPC 19 次，停服 14,764 微秒拒绝，进程重启后又拒绝 1 次，1,121,756 微秒恢复。

### C.7 全量复验与交付

- [ff3d656 的 Verify](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50947266312) 通过。Java 原 99 + 新 24 共 123，Python 124，四组 Compose 通过。网关行 155/157、分支 76/94。7,697 行输出敏感标记命中 0。29 请求、21 次交易 HTTP、18 次在线 RPC，停服 18,352 微秒拒绝，恢复探测 120,226 微秒成功。13 表 14 行改动 0。
- 已从同一提交的两份 GitHub 产物[复算](evidence/m7-c/recheck.py) 22 份文件，网关镜像 UID 10001、PID 1 为 Java、无挂载。七份报告 HIGH 去重 15、相对 B 新增 0。网关仍有 11 条可修复 HIGH，未做可达性验证或新增豁免。本机复跑 Python 124 全过，文档链接与[归档](evidence/m7-c/summary.json)已核对。
- [复验方法、故障时序、历史异常及未测边界](M7-C-RESULTS.md)。只读回环实验，无外部镜像发布、生产操作或系统配置改动，本机 Docker 与 WSL 保持关闭。停在 M7-C，等待独立验收。

## M7-D.1 商户进程与专库

- 基线 fa3f21f，新增 merchant-service，Java 25、Boot、MyBatis-Plus、PostgreSQL 与 Flyway 复用父工程。V1 初始化合成类目 COMPUTER、DIGITAL、FOOD，不初始化审核员和负责人。商户 UUID 与身份主体分开，负责人关系限定可信 issuer、MERCHANT 与 sub。
- merchant_migrate 与 merchant_app 使用不同 SCRAM 凭据，应用通过 MyBatis-Plus 读取类目，不能授权审核员、改变既有材料、读取迁移历史、执行 DDL 或跨库连接。进程覆盖纳入原 JaCoCo 合并。材料只允许插入编号、归属和 1 至 4096 字节内容。
- 离线运行 scripts/check_boundaries.py 8 个正反场景通过。限内存 -pl merchant-service -am -Pcoverage verify，架构 1 项与独立 JVM、真实 PostgreSQL 2 项通过，含重复迁移和互换角色拒绝，SpotBugs 零报告。无 Docker 或 WSL。

## M7-D.2 受保护的商户读写

- V10 保存实际授权范围，旧码回填 openid 与本域 read。商家显式申请 merchant.write，平台显式申请 platform.review 且另查受控 reviewer 表。最小写入口为合成材料，网关按方法、路径、来源、长度、类型及幂等键放行，清除 Cookie 和外部身份头。保留旧买家 GET 限制。
- 商户仅接受 gateway 证书，自验 JWT，独立 mTLS gRPC 只允许 merchant 证书核对商家或平台。在线检查 1.5 秒、无重试，成功后才开始本地事务。撤销先于检查则拒绝，检查后开始的写入可能先于撤销完成或在撤销后提交，两个库无原子性。重放也重新校验。按域和 sub 的事务锁串行同主体命令，键含操作，指纹含路径与有序业务字段。
- 分批 verify，商户架构及数据库 3 项、身份单测 4 项、迁移和协议 5 项、网关 23 项、MerchantAccessIT 1 项通过，SpotBugs 零报告。真实 PKCE 和平台 TOTP，网关前置拒绝 4 次，未授权审核员 403，授权后 200，材料同键重放仍 1 行，参数冲突 409，退出后新写及重放 401，身份中断 503。

## M7-D.3 申请快照与受限材料

- V3 按主体保留独立 UUID 和连续版本，唯一待审、唯一成功入驻及企业名称唯一索引。申请资料与材料归属用复合外键绑定，运行账号不能覆盖提交字段。驳回后重新提交，旧版本仍可查。按页码路径分页，每页最多 20，跨主体 404。
- 材料仅限 SYNTHETIC- 开头的受限 ASCII 文本，单份至多 4096 字节，每人 16 份，每版 1 至 3 份；本人可读，审核员仅可读已引用材料。键比较规范化字段和集合，重放无需依赖最新业务状态，但仍须通过当前授权。
- 首次 MyBatis 把 byte[] 当成多行结果，改为显式解码受限文本，恢复跨主体 404。真实 PG ApplicationIT 3 项、架构 1 项与 SpotBugs 通过。覆盖材料限制、非法字段、同键隔离、驳回快照及 21 条分页。此步驳回由迁移角色夹具模拟，真实审核见 D.4。

## M7-D.4 审核竞争、通知和恢复

- 以申请 UUID、版本、PENDING 条件更新并核对行数。决定、负责人和经营授权、通知、幂等响应同事务，通知引用不可变决定。驳回原因必填，旧版本 409。撤销审核资格后重放也会拒绝。
- 两个商户 JVM、两个网关及两位真实 TOTP 审核员。观察两轮各 2 个数据库等待者，第一版驳回、第二版通过，两败者均 409。第二轮客户端不读取响应，确认提交后断开，重启原实例和网关，同键重放与数据库原回复相同。合计 2 决定、2 通知、1 商户、1 负责人、1 类目授权。
- 撤销通知 INSERT 权限触发实际回滚，决定和授权等五表均空，申请仍待审。两轮定向 verify 共网关 23 项、商户 2 项、身份 5 项均通过，SpotBugs 零报告。D.2 的远端排队任务由 D.3 替代，D.2 未单独执行完整 CI，保留本地与后续回归结果。

## M7-D.5 授权类目与自主多店

- V5 由商户授权和店铺双重外键约束店铺类目。新增类目复用申请版本和审核，批准只追加授权，已有店铺范围保持不变。开店和扩类批准以负责人为单位串行。
- Java 25 离线 -Pcoverage -pl merchant-service -am "-Dit.test=ShopIT,ReviewIT,ApplicationIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify 通过，架构 1、真实 PostgreSQL 7，零跳过。覆盖混合越权、跨商户隔离、同键竞争及开店和审批相反次序。
- D.1 Verify 50954313128 质量通过，镜像门禁因既有库存 Tomcat 11.0.27 的 CVE-2026-118028 阻断，待修复复扫。D.2、D.3 排队作业被较新提交替代，不计通过。

## M7-D 安全修补 · Tomcat 11.0.29

- 经规划确认，仅覆盖 Boot 4.1.3 的 tomcat.version。D.1 的 Trivy 对 CVE-2026-118028 评级 CRITICAL，[Apache 公告](https://tomcat.apache.org/security-11.html)为 Important。按原门禁修补，不据评级推测线上可利用性。无独立版本约束、策略或豁免调整。
- Java 25 -pl inventory-service -am -Psbom -DskipTests package 成功。核对聚合 CycloneDX、库存 JAR 内 SBOM 和 BOOT-INF/lib，core、el、websocket 均为 11.0.29，旧版 11.0.27 为零。完整回归与正常更新数据库的镜像复扫另记。

## M7-D.6 店铺营业意愿、平台限制和关店

- GET /api/{merchant,platform}/shops/{id}/state 返回版本、原因、意愿、限制与各动作布尔值。POST 只收 version、action、reason。负责人 PAUSE、RESUME、CLOSE，授权平台人员 FREEZE_BUSINESS、FREEZE_RISK、UNFREEZE。版本条件更新须恰好命中一行，命令响应和审计同事务。暂停期间不新增，冻结期间不能直接付款，严重风险另禁发货并提示未发货部分需退款。历史、退款、售后保留。
- 默认结清核对未知，正式进程无法关店。隔离适配器验证 300 ms 超时及订单、退款或结算非零拒绝，全部为零才能永久关闭。客户端不能自报。数据库触发器阻止重开，运行角色不能修改或删除审计。接真实下游前需在核对到提交期间阻断新增义务。
- 后续付款前须查款并安全关闭原支付，保留正常店部分重算、重新确认。严重风险按未发货数量幂等退款。交易、库存、资金结果未改，本阶段不会自动执行这些操作。
- Java 25 离线 -Pcoverage -pl merchant-service -am verify，架构 1 项、真实 PostgreSQL 12 项，零失败零跳过，SpotBugs 零报告。实际并发一胜一 409，输家使用新版本重试后暂停与冻结同时保留。撤销审计插入权限后状态与命令回滚，同键重试成功。
- 安全修补 c76bf81 的 Verify 50957830249 成功，Java 137、Python 124、四组 Compose 通过。下载重算 Java 和六镜像全部七份扫描，修复目标和可修复 CRITICAL 均为 0，Tomcat 三组件统一 11.0.29。HIGH 与 C 基线四元组相同，继承 15、新增 0。此前 D.4 运行失败、D.5 排队取消，修补提交已覆盖二者。

## M7-D.7 跨进程主线与镜像验证接入

- D.6 的 1919cc3 已核对远端。按 [复现说明](M7-D-RESULTS.md)低并行运行，定向 verify 13 项通过，SpotBugs 零报告。首次增量构建网关嵌入旧契约导致开店 404，强制重新打包后两服务与契约的路由类字节一致。沙箱 Wrapper 无法读取本机缓存，在原用户 Maven 环境下重跑架构 8 项通过。Python 130 项通过。锁定 123 个原测试及 17 个新增测试身份，完整干净构建以 Verify 为准。
- 两商户进程、两网关、两位 TOTP 审核员，第一版驳回、第二版批准，各有 1 个冲突。丢响应重启重放后继续同一主体开两家数码店，扩类先拒后批再开食品店。另一商户同键开店。最终 4+1 个版本、5 决定、5 通知、2 负责人、3 授权、4 店铺、4 审计。解冻 A 后仍暂停，C 和 B 当时正常。
- C 的单独在途写入获准后锁等待，退出后提交 200，随后重放和新写入均 401。身份停机时 B 的写入 503。17 次拒绝逐次比对全商户库业务表行标识，无变化。新增商户镜像独立非 root 启动、SBOM、子进程覆盖与累计八份扫描检查。真实容器与远端全量结果待取回。

## M7-D.7 终态优先级修复

- 规划预检发现严重风险店已核清关闭仍提示未发货退款。新增 StateIT 先在原代码验证 refundUnshipped 实际 true、预期 false，再将风险指示限定在未关闭期间。历史限制不变，历史查询、退款和售后仍可用。无资金动作。
- 本地 -pl merchant-service -am -Pcoverage verify 14 项全过。隔离结清适配器下 NONE、BUSINESS、RISK 三种关店，双端读取 6 次，重放 3 次，审计 5 行，关闭前风险提示 1、关闭后 0。默认未知关店仍拒绝。清单在 123 项基线和 D 新增 17 项外再锁定 1 项。
- D.6 Verify 51952697938 通过，Java 140、Python 124、四组 Compose、7 份扫描可修复 CRITICAL 为 0。比 C 新增 HIGH 1 条，Trivy 报告 CVE-2026-93452 命中 Java、支付和交易的 snappy-java 1.1.10.7，列出 1.1.10.9。复核 c76bf81 三份 SBOM 同为 1.1.10.7。本次依赖修补只获授权 Tomcat，保留该 HIGH 报告。38edce9 的 Verify 51953690518 已启动，保持串行验证。

## M7-D.7 Snappy 运行时依赖修补

- 经规划单独授权，仅在父 dependencyManagement 管理 org.xerial.snappy:snappy-java 1.1.10.9，未给其他服务引入依赖。保持 Boot 4.1.3、Kafka clients 4.2.2、业务、签名和门禁不变。D.6 的交易、支付、Java 三份报告均含 CVE-2026-108106、CVE-2026-93451 和 CVE-2026-93452 三条 HIGH，按 HIGH 处理。
- Java 25 -pl trade-service,payment-service -am -Psbom -DskipTests "-Dmaven.jar.forceCreation=true" package 成功。聚合及两个内置 SBOM、两个 Boot JAR 的 Kafka 均为 4.2.2，Snappy 均为 1.1.10.9，嵌入依赖与 Maven 实物字节相同。用受信 ASCII 样本 "NexaMall synthetic sample 0123456789" 重复 8 次，原文 288 字节、压缩 52 字节。两个独立类路径下分别调用 Snappy.compress 和 uncompress，1.1.10.7 与 1.1.10.9 自身及双向读取均与原文一致。
- 38edce9 Verify 51953690518 质量与镜像均通过，2dda886 Verify 51954522781 已开始，未替换其排队任务。补丁后的实际扫描结果另录。

## M7-D.7 交付证据

- 关店修复 2dda886 与 Snappy 修补 3c8769d 的 Verify 51954522781、51956319951 均通过。[复现及边界](M7-D-RESULTS.md)和[脱敏证据](evidence/m7-d/summary.json)对应后者。Java 141、Python 130、四组 Compose 均过，既定敏感标记 0。商户行 318/336、分支 194/236，真实非 root 镜像执行六版迁移，运行无挂载。
- 复算 25 个文件一致。Java 加七镜像的八份扫描可修复 CRITICAL 全为 0。Tomcat 旧版与目标项无残留。Snappy 三条 HIGH 均未再命中，交易、支付和聚合为 1.1.10.9，其他镜像未引入。全局 HIGH 从 D.6 的 16 降至 13，均来自 C，新增 0，保留 P1 跟踪。
- 仅包含隔离模拟资料和商户侧决策，未接入实际履约、下游资金动作或正式结清。完整阶段以归档提交最终 Verify 与规划独立验收为准。

## M7-E.1 任职与分店边界

- 基线 fef02e7。V7 增量添加任职代次、角色修订、店铺授权和有效动作视图。有效任职按商户与商家主体唯一，发行方与域固定。复合外键约束店铺、角色及任职归属。每个角色必须有 VIEW，允许追加 PAUSE、RESUME、INVITE。任职本身不给店铺权限。
- 本人 memberships、负责人 staff 及可见 shops 每页最多 20 条。真实 PostgreSQL 隔离夹具验证同人两商户、跨店与跨任职组合拒绝、离职新代次不继承旧授权。V6 原商户、负责人、店铺、审计升级后逐行不变，迁移重跑不重复。真实邀请及授权调整后续步骤接入。
- Java 25 定向 verify UpgradeIT、StaffIT、ShopIT 和架构共 6 项通过，SpotBugs 零报告。镜像冒烟迁移检查同步至 7 版，Python 离线冒烟 4 项通过。

## M7-E.2 角色与版本

- V8 为已有和新商户分别初始化 READER、OPERATOR 和 ADMIN，模板不可修改。负责人经 roles 创建、复制或按版本修订自定义角色，限定本商户或单店。每次变化追加权限快照和审计，授权保留授予时的版本，有效权限按各店启用角色最新版本取并集。
- 定向 RoleIT、StaffIT、UpgradeIT 及架构共 5 项通过，镜像迁移离线检查 4 项通过。真实 PostgreSQL 验证同名模板隔离、复制、失效版本、禁止动作和停用。撤共享暂停权后仅 A 仍可暂停，再撤专属角色后两店只剩查看。此步验证授权视图，实际员工营业写入在 E.5 接入。

## M7-E.3 限时邀请、撤销与重发

- V9 保存受邀规范邮箱和 32 字节随机凭据的摘要，按数据库时间 24 小时有效。凭据只经回环模拟邮件交付，命令响应仅含引用、版本和状态。提交后单次投递，失败或丢信由邀请人用新键重发，替换凭据和期限。撤销不可重发。每份最多 12 个店铺角色组合，每分钟每发起人 20 次、每商户同收件人 5 次。沿用身份邮箱规范，收件人与真实账号核对在 E.4。
- 发出前核对店铺角色版本、所属商户、专属范围与邀请人能力，不允许员工转授邀请权。商户级事务锁保护更新。此步不授任职与店铺角色。
- 定向 Java 19 项通过，包含 PostgreSQL 下的发出零授权、摘要替换、版本控制、重放、限频及回环投递、重定向、失败和回滚。Python 冒烟 4 项通过，迁移检查至 V9。

## M7-E.4 身份核对与原子接受

- 商户服务在事务前读取收件绑定，经原商户 mTLS 通道让身份服务核对有效会话、已验证商家账号及邮箱摘要，只返回匹配判断。商户锁内重新核对收件人、凭据、期限、邀请者及角色版本，再同事务消费邀请、建立或复用任职、逐店授予、记审计及幂等回复。注册激活与接受是独立事务。
- 实测新老员工各 1 人共 4 台设备。错误收件人 2、迟到 1、撤销 1、过期 1 均拒绝。接受 2、同键重放 2、异键冲突 2，只有 2 条任职与 2 条授权。原账号与密码散列未变。双店授权撤销审计插入权后全事务回滚，恢复权限重试成功。
- 定向网关 6 项、商户 6 项、身份 5 项通过。排除新增测试的换行格式问题，补齐代次和已验主体非空检查后重跑身份 verify 通过，未豁免 SpotBugs。镜像冒烟 4 项通过，迁移检查至 V10。

## M7-E.5 店铺操作、即时撤权与离职

- GET shops 列表和详情按相同 SQL 返回商户与店铺 ID、OWNER 或 STAFF 关系及当前授权动作，营业状态另查 state。店内可代邀角色按真实能力过滤。无查看权 404，缺动作 403。受保护写入先锁主体，再取商户共享事务锁，核对最新动作后才查历史命令。员工营业写入指纹区分任职代次，每个生效来源角色和版本可用请求号关联营业审计。
- 负责人 grant、remove、leave、角色变更、邀请和接受用同商户排他锁。移除角色时使该收件人含同店同角色的旧邀请整份失效。解除任职同时撤掉旧授权、同商户待收与发出的邀请，保留审核历史和其他商户任职。重新入职创建新代次。
- 定向商户 verify 17 项通过，追加可代邀读取后复跑 8 项通过，V11 镜像离线检查 4 项通过。覆盖同名店铺负责人兼另一商户员工、待收邀请精确失效、离职与重入、平台优先和原负责人路径。跨进程次序单列 E.6。

## M7-E.6 双进程竞争、重启与撤权

- Java 25 低并行离线 verify 两轮通过。网关、商户、身份单测共 15 项及 StaffRightsIT 通过，第二轮身份单测 4 项及 StaffRaceIT 通过。7 组竞争均在真实 PostgreSQL 观察到商户应用锁等待进程从 1 到 2 后才放行。两个网关分别指向独立商户 JVM。
- 暂停先入队、撤权随后为 200/200，撤权先入队、暂停随后为 200/403。A、C、B 各有 4、2、2 条营业变化和共 9 条角色依据。离职后两设备旧令牌、重新授权令牌重放 8 次被拒，B 店与同邮箱买家仍可用。
- 两设备竞争接受 200/409，撤销先于接受 200/409，重发先于旧凭据 200/404，修改角色先于多店接受 200/409，代邀者失权先于接受 200/404。身份停机、撤掉审计插入权分别返回 503，消费、任职、授权和命令均未生效。恢复后原参数提交，客户端不读响应，观察到提交再重启商户并重放。核对 2 名员工账号、1 条任职、6 份邀请、2 次接受、2 条授权仅 1 条仍有效，审计和命令无重复。

## M7-E.7 验证清单与扫描对照

- 固定 M7-D 的 141 项和本阶段新增 16 项 Java 用例，沿用零跳过、零失败和敏感标记检查。为商户独立进程新增发邀、接受、写入核权、授权调整与角色版本五处 JaCoCo 检查。保留历史扫描结果的格式，八份报告合并后按漏洞、组件、安装版本和修复版本与 M7-D 的 13 条 HIGH 对照，分列新增和消失项。
- 本机 Python 131 项通过。增量测试报告清单核对 157 项，E.6 商户子进程数据确认五处方法分别覆盖 16、20、10、25、5 行。以上是本地分步检查，干净构建、四组 Compose、镜像和扫描由本提交的 Verify 运行后单独归档。

## M7-E.7 实测归档与交接

- [复跑命令、接口和并发时序](M7-E-RESULTS.md)及[可复算摘要](evidence/m7-e/summary.json)对应 cba250b 的 [Verify 51965352091](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/51965352091)。两项工作全部通过，Java 157、Python 131，跳过 0，日志 9718 行敏感标记命中 0。商户行覆盖 655/687，分支 356/444。原架构、静态检查、四组 Compose 及全部镜像验证通过。
- 复算 25 份文件一致，Java 和七镜像可修复 CRITICAL 均为 0，13 条既有 HIGH 继续跟踪，无新增、无例外。商户 11 次迁移成功，镜像以 UID 10001 启动。E.2、E.3、E.5、E.6 排队时被后续提交替换，本轮包含全部改动。阶段归档提交另核验 Verify。
- 仅合成数据、回环模拟投递，未验证真实邮件、集群、前端、商品、履约或大规模负载。离职与撤权证据仅适用于商户侧。等待规划会话独立验收。

## M7-F1.1 三个 PC 入口与独立 Web 门禁

- 基线 d965c57。Node 26.15.0、npm 11.21.3，Vue 3.5.48、TypeScript 6.0.3、Vite 8.4.6。三个 npm 工作区独立入口和 dist，精确回环地址，单锁，Java 构建不依赖 Node。[安装、验证与启动](../web/README.md)。
- npm ci、严格类型、5 项 Vitest、三端构建通过。Chromium 161.0.8219.4 对三个地址逐个验证刷新、前进后退、未知路径和中断回调，均通过。先初始化路由会把清理过的查询串恢复，现先清理再创建历史。Windows 自定义 Git Bash 在嵌套 npm 运行时找不到 Node，仅在测试进程使用原生解释器。临时监听测试改用 Node HTTP，避免 Fetch 对随机端口的限制。
- 原扫描覆盖 Java 与镜像。新增独立 Web CI 检查。移除间接引入废弃 glob 的组件测试工具后使用 Vue 挂载。锁摘要 624e13bc1789fccda287a3f7f169034df54192eeb7ee6b73482aa8664a8e8cbb，运行 89、纯开发 64 个锁位置，npm audit 全部级别 0。此步尚未接真实登录。

## M7-F1.2 身份同源页面

- F1.1 Web 51971229217 通过。身份服务仅在配置绝对 NM_ACCOUNT_DIST 时加载构建快照。限定路径、域、语言、操作与静态资源名。沿用 no-store、no-referrer、请求号、来源和 CSRF，增加 CSP 与禁止嵌入。无有效会话的授权仍为 401，仅顶层 HTML 导航提供恢复入口。登录后只返回对应 PC 的 /connect，授权交换在 F1.3。
- 新增显式 BrowserLab 和 Web 工作流。真实 Chromium、临时 PostgreSQL、身份 9081 和三个静态入口实测买家与商家密码登录 200、未开通平台 401，三次缺 CSRF 均 403，四个未授权页面 404。身份单测 6 项和 BrowserLab 通过，前端 7 项、类型检查、四包构建及三端导航通过，npm audit 0。SpotBugs 文件名空值提示修复后重跑通过。
- 本机 9080 已被其他程序占用，第一次网关启动失败。未干预其他进程，本次本机 PC_MODE=identity 未测网关。Web CI 用 9080 验证，后续按任务书增加显式本机 9082 选项。

## M7-F1.3 浏览器真实授权码与刷新

- F1.2 Web 51972148194 默认 9080 通过。本机显式 PC_GATEWAY_PORT=9082，构建标记、CSP 与 Java 启动检查使用同一个选项。仅允许 9080 或 9082，端口占用和配置不匹配均先失败。身份服务只对匹配的 PC 允许无凭据令牌表单和公钥 GET。SpotBugs 指出响应头回写请求值，改从固定来源集合取值后通过。
- oauth4webapi 3.8.9 和 jose 6.3.1 分别核验签名及声明。授权上下文只在当前页签暂存 60 秒，回调即移除地址参数并消费上下文。访问令牌仅存内存，有效会话刷新后重新授权。对旧响应、跨页签切换、页面缓存恢复做失效处理。
- 35 项 Vitest、四包构建、三端静态导航、身份单测 10 项与 BrowserLab 通过。真实买家和商家登录、刷新、双页签共存及网关查询通过。主页签各捕获两次授权 302、交换 200、公钥 200、三次状态 200。三端未认证网关 401，错误来源、客户端与回调三次 403。首次浏览器断言失败后将刷新等待拆成导航提交和最终在线状态，另检查授权上下文清空。错误 nonce、签名、过期、重放等为隔离协议测试。平台受控开通在下一步联调。

## M7-F1.4 账号、验证器与设备管理

- F1.3 代码 8c32b17 在默认 9080 的 Web 51973123767 通过。新增买家、商家注册、设密、激活、邮箱码登录、可选 TOTP 及停用，平台受邀开通与强制绑定，三端找回密码、查看和管理设备。邀请入口按同源权限提示展示，提交仍由原服务在事务内复核。绑定用 @scure/base 2.5.1 在本地把服务返回的种子转为验证器需要的 Base32。测试用 otpauth 9.6.0，不把验证码注入登录态。
- 35 项 Vitest、类型检查、三端导航与四包构建通过。锁摘要 a09fa6a4f2f76eeba987d1600957b6b65c75716bf82f640a369f22f10bf72bbe，运行 90、纯开发 66 个锁位置，npm audit 0。
- 本机 9082，PC_MODE=accounts 真实 Chromium、身份、网关和 PostgreSQL 通过。平台未绑定登录 401，绑定后动态口令成功。买家、商家完成注册和邮箱码登录，三端同一邮箱同时在线，平台设备改名、历史和邀请入口通过。首轮脚本错误拆分邮件里的 8 位验证码，按 LocalMail 实际交付格式修正后通过。跨设备撤销及重置矩阵留在 F1.6。

## M7-F1.5 三语言和桌面检查

- F1.4 默认 Web 51974016361 通过。入口页重排主次操作并收紧短屏留白。40 项 Vitest、类型检查、四包构建和导航测试通过。原币种整数最小单位格式化保留 19,500 JPY，另验美分负值和较大金额。组件模拟 429、503 后可切换提示语言，密码清空且无重发。
- PC_MODE=visual，Chromium 161.0.8219.4，三端 × 中日英 × 入口和登录 × 1280×800、1440×900、1024×768、640×400 共 72 组无水平溢出。640 宽用于检查放大后的等效布局。核对 Tab 焦点、密码管理器属性和表单错误切换。初测按 textbox 数量推断密码框存在偏差，已直接逐项断言邮箱及密码的可访问名称。
- [六张代表截图](evidence/m7-f1/views)来自本机空白表单、未登录浏览器上下文，已逐张人工查看，无账号数据或遮挡。未做实体读屏软件或跨浏览器测试。

## M7-F1.6 真实三端浏览器与多标签联调

- 本机选 9082 串行启动临时 PostgreSQL、身份、网关和 Chromium。40 项 Vitest、四包构建、静态导航与 BrowserLab 默认和 full 两轮通过。平台受邀后未绑定 401，绑定 TOTP 后成功并能发邀请。买家日文、商家和平台英文，同一合成邮箱三端同时在线。第二上下文撤销买家后原页查网关 401，商家和平台仍为 200。重置撤销两份会话并拒绝旧密码，买家可绑定和停用 TOTP。
- 旧版实测设备页返回后另一页 retained=0，退出后 stale-devices=1。显式新登录与普通返回分开，9081 以账号域广播无数据的变更信号。修复后买家和商家各 retained=1、再次查询 200、stale-devices=0。注销、换号和重置均清空旧设备页。用真实读取延迟 JSON 完成验证旧结果无法回填，商家设备页仍在。
- 错来源、无会话、三次中断回调均拒绝。浏览器断网后手动重试 200，停止身份进程后显示不可用。初测严格空存储遇到 Vue Router 空滚动缓存，no-referrer 使 Navigation API 隐藏部分旧地址。仅允许该空结构及已知语言偏好，并用 Chromium 页签历史核对旧地址，无原始 URL 输出。主上下文观察顶层授权与 fetch 选项，实际响应由页面和网关断言。仅输出计数，未保存报文、录像和跟踪。Web 工作流保留默认回归并增加 full 和六张空白表单与入口截图。 本机主上下文 3 页、15 条历史、7 条控制台消息，匹配异常 0。

## M7-F1.7 本地演练与验收工具

- 从根目录执行 [一键演练和复验](../web/README.md)。本机 9082 先后通过 --self-test 和 --verify。各自从 npm ci 开始，手动夹具自检三个入口、首封邀请与空队列，两轮 Chromium 通过，40 项 Vitest，四个包 15 份文件标记 0。3 页、15 条历史检查异常 0。两次停止后复查 5 个回环端口均释放。实际 9080 占用、9083 非法值、命令和环境不匹配均在启动前退出。未干预原监听者。
- 手工收信只在交互终端可用，通过每次启动的专用 IPC 与测试夹具通信，无网络取信入口。自动路径不显示邮件。保留 Java 单独执行，六项身份页面和来源测试纳入逐项门禁。复算工具读取两套工作流的四份解压产物。
- F1.5 Verify 51974666216 在下载 JaCoCo 时遇到 Central 429。F1.6 Web 51976613778 首轮通过，次轮在 Linux 预检 9081 地址占用。仅 Linux 预检允许复用已关闭连接的地址，仍拒绝活跃监听，Windows 保持排他检查。托管连续启动及原完整门禁待同版本实测。

## M7-F1.7 托管字形修正

- Web 51977477650 首次连续完成两轮浏览器和夹具自检，但规划复验发现中日文截图缺字。本地对照下载的日文登录页也看到方框。原 72 组只证明边界，不能证明字形可读。
- 仅在 Web 临时 Linux 运行器检查并按需安装 fonts-noto-cjk。三端的入口和登录页各用实际标题字体渲染四个汉字或四个假名，比较像素，拒绝空白、重复、缺字与替代符。脱离端口的本机 Chromium 两组正常样本通过，四组重复或替代符样本全部被拒。托管 12 组真实页面检查及六张图待复核。未改用户机器和站点依赖。

## M7-F1.7 实测归档

- [完整记录、复现和局限](M7-F1-RESULTS.md)。ffbe11a 对应 Web 51978415811 和 Verify 51978415782 均成功。40 项前端、163 项 Java、131 项 Python、四组 Compose、七个镜像与八份扫描通过。可修复 CRITICAL 0，既有 HIGH 13 条，无新增。npm 运行 90、纯构建 66，审计 0。
- 实际 9080 连续两轮浏览器和交互夹具自检成功。12 组字形、72 组布局，六张托管图均人工查看，未再发现中日文方框。检查两套日志共 11,549 行，指定敏感标记 0。复算 Verify 25 份和 Web 10 份文件成功。本机未启动 Docker、WSL 或干预 9080。未做跨浏览器和实体读屏测试。
- 归档仅包含脱敏计数、截图、结果与复算所需的摘要。业务页面、集群接入仍待独立验收及后续派工。

## M7-F2.1 本人订单入口

- 原仓库起点 361af0b。买家从真实登录页进入订单列表，网关与交易服务按原读权限、账号域和在线状态核验。按绑定主体、主单 UUID 降序，每页 5 笔。无绑定空页，其他人的详情不可见。未开放写交易，未把数字店铺编号和新商户 UUID 关联。原详情协议不变，按 JSON 数字原文转 bigint，列表用十进制字符串。
- 本机 9082 通过 47 项 Vitest、四包构建和静态浏览器导航。OrderReaderIT、GatewayIT、EdgeIT 已通过。真实网关 35 请求、27 次订单读取、24 次在线 RPC，13 表 14 行快照改动 0。新增测试覆盖十笔分页与绑定、游标和授权拒绝。回跳变量与校验函数重名导致首次类型检查失败，已改名通过。
- 构建交易、网关、身份包后显式 PC_MODE=orders 跑 BrowserLab。临时库按本次生成的 UUID 绑定一个合成买家。使用真实准备流程的跨店单及五份独立分页样例。日文浏览器两页 5+1，刷新原详情仍为 PREPARING、两店 BLOCKED，JPY 19,500 = 12,000 + 7,500，9,007,199,254,740,993 的金额和店号均精确。停止并恢复交易只读进程后重试成功。新注册无绑定账号为空且不能读该详情。最初第二设备也请求邮件码，触发 60 秒冷却，改用夹具当次随机密码正常登录，限流不变。撤销原设备后旧页重读 401，交易全表快照无改动。

## M7-F2.2 商家申请、通知与开店

- 在商家工作台复用申请、材料、扩类、通知、授权类目和店铺接口。一次提交一份合成 text/plain 材料，历史按原版本展示全部材料。表单的幂等键只存在当前组件内，重复点击受限，未确认的相同操作重试复用键，确认成功后重新读取。开店前显示主体和类目。
- 本机 9082 通过 58 项 Vitest、四包构建与静态导航，MerchantAccessIT 保留初始拒绝、审核资格、重放、撤销和离线验证。首次组件测试未挂入文档，复选框事件未生效，挂入后重跑通过。
- PC_MODE=applications 的 BrowserLab 使用真实商户与身份进程、网关、独立临时库，商家中文注册、申请、驳回后修改重交、查看旧材料、开 A/C 两店及单独扩类均通过。平台侧暂由夹具正常登录并通过网关做决定。数据库 3 版申请依次驳回、通过、通过，3 份材料关联、3 个决定和 3 条通知，2 个授权类目、同一商户 2 家店。平台实际页面另在 F2.3 验证。

## M7-F2.3 · 平台审核与店铺限制

- 保留审核资格校验，新增按申请人查询历史、按已批准入驻定位商户及店铺的分页读取。目录带获批申请编号和版本，清空待审、刷新页面后仍能回看历史材料。经营限制展示归属、原因与影响，风险冻结另行确认。商户按意愿和授权执行暂停、恢复及关店核对，页面不推断资金结果。
- 本机 9082，npm run check（66 项、四构建）与 smoke 通过。一次 smoke 遇前一轮实验占用 9101，待退出后串行重跑通过。Java 25 离线 -Pcoverage -pl merchant-service,gateway-service,identity-service -am -Dit.test=MerchantAccessIT,BrowserLab -Dfailsafe.failIfNoSpecifiedTests=false verify，PC_MODE=review。初测目录查询返回两个同名 id 列，申请编号断言和浏览器回看均失败。为商户与申请列显式取不同别名后复跑通过。最终复跑使用已验证的网关包，-pl merchant-service,identity-service。两个访问集成用例覆盖同名归属和普通平台账号。浏览器通过真实登录、邀请和 TOTP 使用两位审核员及一个无审核权账号，第二人对已驳回版本提交获 409 并读回原结果，普通账号被拒。
- 两家商户共 4 份申请、4 条决定、4 条通知、4 份材料。清空待审后由目录重开 V2 批准、V1 驳回和材料，切到另一家不保留。A 店暂停、经营冻结、风险冻结、解冻共 4 条审计，最终 PAUSED/NONE V5，结清未知关店 409，C 店 OPEN/NONE V1。仍需补验角色、邀请、三端视觉与干净副本。

## M7-F2.1 补验 · 按买家定位订单游标

- 独立复验在 200 人各 200 单、按 UUID 聚集的样本中观察到旧查询为最早一组的首页倒扫 39,806 条主单。V16 增加 (buyer_id, id DESC)，由 V15 已唯一的三元主体标识取得 buyer_id。首页和后续页采用独立固定 SQL，避免通用计划下可空游标 OR 退化。历史迁移、详情接口与列级权限未改。
- 本机 PC_GATEWAY_PORT=9082 PC_MODE=orders，Java 25 离线 -pl trade-service,identity-service -am -Pcoverage -Dit.test=OrderCursorIT,OrderReaderIT,BrowserLab -Dfailsafe.failIfNoSpecifiedTests=false verify。V15 先装载 40,000 条主单再升级 V16，交易只读连接内强制通用计划，最早和最近两人各翻 40 页共 400 条逐条核对，无绑定、错域和游标边界均为空。原 3 项 OrderReaderIT 与真实浏览器查单回归通过。
- OrderCursorIT 用实际 SQL 输出四组 EXPLAIN ANALYZE BUFFERS。买家 1 和 200 的首页及第 39 页均从 purchase_buyer_cursor 取 6 行主单，深页 id 条件在索引中。顶部 shared hit 依次 7、7、7、8，200 行绑定表另有过滤。命中是缓存访问次数，不能推导生产延迟。测试约束数据结果，不锁定计划和时间。

## M7-F2.4 · 逐店角色与任职

- 团队页显示商户、店铺稳定编号与身份，支持复制预置、共享和专属角色、版本化修改及停用。负责人分页选成员并核对、授予或移除角色，解除任职明确影响整家商户。员工只读本人有效来源。两个按店读取入口分别校验当前本人可见性、负责人和在职归属，负责人可见未撤回的停用来源。
- 为经真实流程建立任职，先接入单店邀请与已激活账号接受。模拟凭据输入后立即清空，重试仅在内存保留摘要和请求键。多店、代邀和回执在 F2.5 继续。
- 本机 9082，npm run check 共 74 项、四构建及 smoke 通过。离线 -Pcoverage -pl gateway-service,merchant-service,identity-service -am -Dit.test=StaffRightsIT -Dfailsafe.failIfNoSpecifiedTests=false verify 两项通过，另以 PC_MODE=staff 和 -pl identity-service -am -Dit.test=BrowserLab 复测通过。两名商户各由页面开设 Sample A，一人同时在对方任职，先只读再增加专属权限。数据库核对角色版本 1/2/2、两条生效授权和两次操作来源，目标店暂停恢复至 OPEN V3，自有店 OPEN V1。员工上下文无角色修改、解除任职和关店操作。F2.3 的 Web 51988483637 通过，Verify 51988483671 排队被后续提交替换，按后续完整运行核验。

## M7-F2.5 · 多店邀请、撤权与回执

- 同一商户最多选 12 项逐店角色。按店分页查授权范围内的邀请，收件人仅投影首字符和掩码，过期依据服务端时间。发起、重发与取消均保留版本和独立意图，按真实结果重新读取。代邀者仅见当前任职期间自己发出且全项仍可授权的记录。初次实测接受后留在原页看不到新增可代邀店铺，已改为成功后清除旧选择并重读。
- 本机 9082，npm run check 81 项、四构建与 smoke 通过。Java 25 -Pcoverage -pl gateway-service,merchant-service,identity-service -am -Dit.test=StaffAccessIT -Dfailsafe.failIfNoSpecifiedTests=false verify 两项通过，含过期（隔离数据库时钟条件模拟）、重发、版本及多店隔离。PC_MODE=staff -pl identity-service -am -Dit.test=BrowserLab 通过，浏览器未等待真实 24 小时。
- 真实窗口验证双店同邀、代邀后新员工注册，重发旧凭据与错收件人 404，重复接受、取消、失效角色、撤权前旧邀请、代邀人离职后未接受邀请 409。另一台设备撤专属角色，旧页面 PAUSE 403，保留查看权。解除任职后两设备重读不再可见，独立商户及同邮箱买家状态正常。新任职代次 2。数据库 4 份接受、4 份撤销、3 条授权撤回，仅两条只读来源，原操作审计 2 条，三家店版本 1/3/1。

## M7-F2.6 · 三端业务浏览器与视觉复核

- 以 9082 和编译产物串行运行 PC_MODE=orders、review、staff，各用 Java 25 -pl identity-service -am -Pcoverage -Dit.test=BrowserLab -Dfailsafe.failIfNoSpecifiedTests=false verify，事先准备交易、商户与网关包。三个实验各自启动隔离网关、身份及所需服务和数据库。真实登录，无会话注入。六个正常与边界画面 × 中日英 × 1024 / 1280 / 1440 宽，共 54 组通过。逐张检查 web/reports/business 中六张本机图，字段为合成业务数据，截图前排查凭据、邮箱和材料标记。
- 回归键盘提交、确认对话框焦点、长三语原因、表单错误、普通平台账号拒绝、读服务进程停止与恢复，以及权限加载中清空旧内容。员工页暂缓真实响应再切换商户，放回原响应后仍只显示当前店铺。检查所测窗口历史、存储与控制台的敏感标记。仅覆盖 Chromium 和所列桌面样本，其他引擎和移动端未验。
- ec5c626 的 Verify 51988843560 和 Web 51988843557 均通过，覆盖此前 34a4cb9 排队取消的 Verify。49883f2 的 Verify 51989789851 排队被替换，Web 51989789699 通过。F2.7 前另行处理邀请草稿跨商户与不确定写入的同键重试。

## M7-F2.5 补验 · 邀请草稿归属与重试

- 草稿单独记录商户与当前店铺，切换商户或身份清除收件人、已选授权、回执和旧意图。选择同店、翻角色页及刷新后回到同店保留不确定请求的原键。切到另一家店重新建立意图，同一商户可继续批量选择。
- 独立 reviewer-invites.mjs 使用 Chromium 和合成接口。未选角色、取消末项、刷新后换商户三种邮箱残留与 503 后同店重选换键，三语下修复前各 1、修复后各 0。没有据此推断真实重复发信。仓库新增六项组件测试，npm run check 87 项及四构建通过，smoke 通过。9082 PC_MODE=staff 的真实 BrowserLab 再次通过，接受和撤销各 4 份、最终两条只读来源。

## M7-F2.7 · 业务演练入口及托管验证接入

- 见 [交互与无人值守说明](../web/README.md)。保留原认证命令，新增 --business 启动一套隔离的身份、网关、交易只读及商户进程。平台初始主体才有审核资格，买家随机主体绑定旧样例，其他注册照常。--business --verify 按订单、审核、员工独立串行执行。Web 原有步骤后追加业务回归和组合演练自检，保留全部门禁。新三组本机浏览器主体分别约 54、127、56 秒，另有 Maven 构建、临时库初始化和站点重建开销，Web 作业上限从 15 调整至 30 分钟。
- 本机 node web/scripts/demo.mjs --business --gateway=9082 --self-test 从锁文件重建四包，87 项 Vitest 与自检通过。三端可访问、初始模拟邀请 1 封、队列剩余 0、交易变更 0，退出后 5 个端口释放。逐项比对原 163 个 Java 标识和六个新增标识，六项均有本地成功报告。全量干净构建、9080 流程、Compose、镜像及扫描以本次推送后的托管实测为准，另行归档。

## M7-F2.7 · 同版验证归档

- [交付记录、截图与复现命令](M7-F2-RESULTS.md)对应 a74fc515162e0196a08cb03ac35df67549a84a75。Verify 51992736552 和 Web 51992736570 全绿。169 Java、131 Python、87 Vitest，四组 Compose、七镜像、八扫描及两套启动自检通过，13 条既有 HIGH 无增减，npm 审计 0。
- 原始五份产物复算匹配 25 + 10 + 6 份文件。指定敏感标记 0。逐张检查托管业务图，正常和边界画面共 54 组布局通过。真实服务回归与合成故障分开记录。到 F2.7 等待独立验收，未进入 F3。

## M7-F3a.1 · 端点和运行模式

从已验收 d75aa72 干净工作区开始。新增 deploy/pc 独立清单，精确区分两种 IDENTITY_PORT、内部 DNS 和回环发行方，保留旧四服务验证集合。Java 入口拒绝隔离模式下的错配和写入角色。按 deploy/pc/README.md 复现。低并行离线 Maven 十模块编译和 PcNetworkTest 2 项通过，Python 清单 5 项通过，加入 Verify。未启动本机 Docker、WSL 或占用浏览器端口。实际网络与镜像验证待后续步骤。

## M7-F3a.2 · 内部服务通信

3c7dbad 已核对远端。隔离模式采用唯一 DNS SAN，服务仍以私有 CA、角色和主机名核对双向 TLS。网关状态、商户、订单含备用均指向对应 DNS，两个 gRPC 客户端在隔离模式直接验证目标名。保留原超时和关闭重试设置。显式隔离模式才启用容器监听。
本机低并行离线执行 -pl gateway-service,merchant-service,identity-service,trade-service -am -Pcoverage -Dit.test=GatewayIT -Dfailsafe.failIfNoSpecifiedTests=false verify，44 项通过，SpotBugs 通过。含真实回环套接字握手 1 成功和 4 拒绝，GatewayIT 18 项含备用与权限回归。未改系统解析。此处握手只测试证书命名与角色，实际隔离网络 DNS、服务中断和恢复由 F3a.6 随镜像一起验收。

## M7-F3a.3 · 分库、迁移和一次性准备

5a69691 远端一致。按 deploy/pc/README.md 拆分三个迁移、三个种子和三个运行账号。隔离库撤销身份运行账号的超级管理员标记写入权限，普通邀请不写此列。重放核对预分配 UUID 和原记录。错主体不接管，真实交易写入口不参与。
本机沿用上步 Maven 命令改为 -Dit.test=TradeSetupIT,IdentityPrepareIT,AdminIT，30 项通过，SpotBugs 通过，耗时 2 分 05 秒。临时 PostgreSQL 交易 15 升 16 再迁移、重复准备、冲突和读权限通过，3 行 4 件共 19,500 日元。身份冲突回滚、投递一次、TOTP 绑定后重跑和原管理员邀请通过。Python 清单与初始化 8 项通过，核对 d75aa72 的 37 份迁移。三库同实例连接限制和容器重启留到 F3a.6 实测。

## M7-F3a.4 · 静态入口与隔离收件

4c9be80 已核对。复用四份 Vite 构建，按受限白名单核对入口引用和各文件 SHA-256。静态服务每进程仅读一个入口，身份仍走 AccountPages。模拟收件限各自回环，只能经私有进程取走合成邮件。
本机 PC_GATEWAY_PORT=9082 执行 npm run check 和 npm run smoke，类型、87 项 Vitest、构建、Chromium 三端通过，15 份文件敏感模式 0，三次脚本缺失后刷新成功，自动写请求 0。独立 javac 25 编译、PcServerTest 和 InboxTest 均通过，Python 9 项通过。镜像网络 HTTP 逐字节比对待 F3a.6。

## M7-F3a.4 补充 · 主脚本不可用时的回调隐私

00d9f3b 已核对。规划独立复验发现旧回调需等主脚本执行才清除查询串。Vite 将固定小脚本放在 PC 文档头，Node 和 Java 均用同一 SHA-256 的 CSP 授权。先替换当前历史，再以内存闭包供主模块一次读取。脚本报错、pagehide 或 30 秒后清除，无法完成时提示回首页重新登录。页面未交给浏览器或禁用全部脚本时无法用此机制清除。
9082 本机 npm run check 87 项通过。首次导航检查解析浏览器不可见的历史 URL 失败，改为检查可见条目。npm run smoke 三端主模块 404、延迟、正常共 9 组无查询残留，自动写 0。独立 Java 文件服务、Inbox 测试、15 文件与策略摘要检查通过。PC_MODE=full 的 BrowserLab 真实授权与设备回归通过，Maven 1 分 58 秒。

## M7-F3a.5 · 独立镜像与 Helm 清单

16ee7ec 已核对。固定 Helm 3.17.3 和项目内临时 PyYAML 6.0.3，运行 deploy/pc/render.py 实际 lint 并渲染 10 个 Release，核对 12 个容器，5 个错误输入及 7 个篡改渲染结果均拒绝。样例摘要仅作结构检查。默认拒绝策略单列在启动之前，三个迁移 Job 不持有常驻密钥。python -m unittest discover -s deploy/pc 共 9 项通过，aux_images.py --self-test 通过。新增两个独立 JRE 镜像和身份页面打包，保留原七镜像、四 Compose 和扫描门禁。实际构建和 Trivy 只在干净推送后的托管环境运行，结果随 F3a.7 归档。

## M7-F3a.6 · 托管镜像联调入口

808b347 已核对。联调接到原 Verify 的镜像作业，复用已扫描的本地镜像 ID，在隔离 bridge 内串行运行，浏览器操作不注入会话。数据库、网关、gRPC 记录和浏览器计数独立核对。收件、日志和清理见 deploy/pc/README.md。仅允许原库临时托管 runner。
本机 Python 部署检查 12 项通过，四角色 OpenSSL 自检、三个浏览器脚本语法和差异检查通过。此提交用于触发干净提交的真实镜像验证。尚不计为联调通过，故障、实测数字和清理随通过版本归档。

## M7-F3a.7 · 镜像联调验收归档

6e500fa 已核对远端，Verify 52007667406、Web 52007667341 全部通过。[验收及复算](M7-F3a-RESULTS.md)记录各步运行、排队替换、故障和恢复。五份产物和两次日志已在线复算，再用归档离线比对通过。Java 175、Python 131 + 12、Vitest 87、原四组 Compose、实测浏览器及两个自检、架构、覆盖和扫描通过。九镜像与 Java 共十份扫描 CRITICAL 0，去重 HIGH 13，仍按 P1 跟踪。
同一提交的六个交付镜像通过隔离网络测试。查单 5 次 200、1 次 503，三次核对 19,500 日元。撤权后旧写 403，A 店保持暂停 V2，C 店正常 V1。原配置重启后撤销和 TOTP 绑定保留。141.34 秒完成并清理。Helm 只做 lint 与渲染。归档提交另验两项 CI 后报验，停止于 F3a.7，未签名或安装集群。
