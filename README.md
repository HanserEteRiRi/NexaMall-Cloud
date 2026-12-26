# NexaMall Cloud

[![Verify](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/workflows/verify.yml/badge.svg?branch=main)](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/workflows/verify.yml)

**NexaMall Cloud 是一个支持跨店合并结算的多商户电商平台。** 买家可以一次付款购买多家店铺的商品，各店独立发货、处理售后。一个商户可以经营多家店铺，按店核算收入，再按商户统一结算。

> [!IMPORTANT]
> **V2 升级版持续开发中。** 下文介绍 V2 完整版的产品设计和目标技术栈。当前可在本地验证跨店下单、库存预留、模拟支付、按店退款和消息恢复，具体进度见[开发记录](docs/PROGRESS.md)。支付只接本地模拟渠道，演练不涉及真实资金或配送。

## 三端 PC 网页

[web 工作区](web/README.md)提供独立的买家、商家和平台入口，共用本地插画与中日英组件。网页使用单独的 npm 锁文件和验证流程，Java 构建无需 Node。

在根目录使用 `node web/scripts/demo.mjs` 打开本地三端认证演练。9080 已占用时可明确选择 `--gateway=9082`。按终端提示收取临时邀请、激活和登录，输入 `q` 回车停止。三端支持真实授权码登录、设备管理和撤销。加上 `--business` 可查跨店订单、申请和审核入驻、管理店铺及员工权限。参见[三端业务演练](web/README.md#三端业务演练)。

## 员工与分店授权

负责人可邀请新员工或已有商家账号加入指定店铺，按店分配多个角色。员工能在自己的授权范围内查看、暂停或恢复店铺。撤权后重试历史操作也会重新核权。邀请只通过回环模拟邮箱投递。

[接口约定、并发时序和一键复跑](docs/M7-E-RESULTS.md) · [脱敏结果与扫描对照](docs/evidence/m7-e/summary.json)

## 商户入驻与经营

商家可提交模拟资质，被驳回后修改再申请。平台单级审核通过后，负责人能在已授权类目内自主开多家店铺。暂停与平台冻结独立记录，解冻保留商户意愿。冻结判断目前仅在商户侧生效，结清未知时拒绝关店。

[一键复跑双进程审核、多店隔离和撤销测试](docs/M7-D-RESULTS.md) · [脱敏实测与镜像摘要](docs/evidence/m7-d/summary.json)

## 买家本人订单查询

买家通过独立身份服务登录后，可经 Spring Cloud Gateway 查询自己的跨店订单。网关核对令牌和账号域，交易服务再次验签，用可信的 UUID 与数字买家号绑定查订单，并在返回前向身份服务核对会话。另一买家与不存在的订单都返回 404，身份服务中断时拒绝读取。网关不提供下单、支付、退款或运维入口。

[复现、信任边界和故障实测](docs/M7-C-RESULTS.md) · [脱敏证据](docs/evidence/m7-c/summary.json)

## 独立身份服务实验

同一合成邮箱可以分别登录买家、商家与平台。平台账号仅限受控开通并强制绑定 TOTP。使用 `./mvnw -B -ntp -Pcoverage clean verify` 复现，Windows 使用 `.\mvnw.cmd`。测试会启动临时 PostgreSQL 和独立身份服务进程，模拟收信，执行授权码加 PKCE、设备撤销与跨进程重放测试。无需本机 Docker。

[账号生命周期与密码找回](docs/M7-A-RESULTS.md)记录首版约束。[三端登录与撤销实测](docs/M7-B-RESULTS.md)给出当前密钥注入、回调、会话状态和复算步骤。身份服务只监听回环地址。未接入真实邮件、交易写入口、正式经营授权或公网部署。

## 一次付款，两家店铺

假设买家在 A 店购买了 12,000 日元的键盘和鼠标，又在 B 店购买了 7,500 日元的商品。忽略优惠和运费，买家只需支付 **19,500 日元**。

1. **提交订单。** 平台按店铺生成两张子订单。若 B 店缺货，平台释放 A 店已预留的库存，展示剩余商品和新金额，等买家重新确认。
2. **合并付款。** 两张子订单共用一个付款期限，默认 15 分钟。若付款通知迟到，平台主动查询原支付结果。只有确认未付款且原支付请求已关闭，才会取消订单并释放库存。
3. **按店退款。** 如果 B 店还未发货，买家可以单独申请退回 7,500 日元。退款成功后恢复 B 店库存，A 店的 12,000 日元订单照常履约。即使同一退款通知多次到达，也只能退款一次。

## 三个独立的 Web 端

三个站点以桌面浏览器为主，支持中文、日文和英文。各端使用独立账号和权限，基础交易币种在部署时配置。

- **买家端** · 搜索和筛选商品，使用店铺券与跨店平台券，参与秒杀，跟踪多个包裹，申请退货退款，管理收藏、到货提醒、积分和评价。
- **商家端** · 维护共享商品库，为各店独立定价和管理库存，按店铺给员工授权，分批发货、接待顾客、处理售后并核对账单。
- **平台管理端** · 审核商户、经营类目和商品资料，管理店铺经营状态，核查异常交易，核对佣金、退款和商户结算差异。

## V2 目标技术栈

后端采用 Java 微服务架构。各服务独立构建和部署，独占自己的数据库、访问账号和迁移脚本。客户端通过网关访问 REST API，服务间使用 gRPC 同步调用，通过 Kafka 发布业务事件。

| 领域 | 技术与设计 | 在 NexaMall 中的用途 |
| --- | --- | --- |
| 后端与构建 | Java 25 LTS、Spring Boot 4.1、Spring Cloud、Maven Wrapper | 单仓库多模块构建，服务独立打包与发布 |
| 网关与通信 | Spring Cloud Gateway、REST、gRPC、Protocol Buffers、Netty | 三端路由、入口限流、服务调用与接口契约 |
| 身份与授权 | Spring Security、OAuth 2.0、OpenID Connect、JWT、双因素认证、RBAC | 账号隔离、设备管理、商户与店铺范围内的角色授权 |
| 数据与迁移 | PostgreSQL 17、JDBC、MyBatis-Plus、MyBatis、Flyway | 按服务分库，使用条件更新、唯一约束和行锁保护库存与资金 |
| 服务容错 | Resilience4j、gRPC Deadline、幂等键、UUIDv7 | 限制调用时间和重试次数，隔离故障，按原标识查证结果 |
| 分布式事务 | 持久化状态机、Saga、TCC | 跨店下单失败时补偿，余额支付时冻结、确认扣款或解冻 |
| 消息与任务 | Apache Kafka、Transactional Outbox、Inbox、PostgreSQL `SKIP LOCKED`、任务租约 | 可靠投递、消费去重、失败重放和到期查款 |
| 缓存与并发 | Caffeine、Redis、Cache Aside、Redisson、布隆过滤器 | 两级缓存、版本校验、热点重建和数据库回源保护 |
| 秒杀 | Redis、Lua、Kafka、PostgreSQL | 独立活动库存、限购校验、原子预扣、异步建单与库存回收 |
| 商品搜索 | CQRS、事件驱动索引、多语言检索 | 按店铺与 SPU 展示商品，在同一 SKU 上匹配规格、价格与库存 |
| 监控与追踪 | Micrometer、OpenTelemetry | 关联日志、指标和分布式调用链，跟踪消息积压与故障恢复 |
| 容器与部署 | Docker、Docker Compose、Kubernetes、Helm | 本地联调、服务发现、独立迁移 Job、健康检查、水平自动扩缩容（HPA）、滚动更新与回滚 |
| 测试与交付 | JUnit Jupiter、AssertJ、Zonky Embedded PostgreSQL、Maven Surefire / Failsafe、Python 3、GitHub Actions | 真实数据库并发测试、独立进程故障注入、容器联调与持续集成 |

PC 网页采用 Vue 3、TypeScript、Vite、Vue Router 和 Vue I18n。搜索引擎尚在选型。商品检索将采用独立查询模型，下单时由交易服务重新核对售价和库存。

## 本地体验与验证

安装 JDK 25，在仓库根目录运行 `./mvnw -B -ntp clean verify`（Windows 使用 `.\mvnw.cmd -B -ntp clean verify`）。测试会启动临时 PostgreSQL 和独立的服务进程，无需预先创建数据库。

容器验证另需 Python 3.11+、Docker BuildKit 和 Compose v2。先在根目录运行 `python scripts/build_images.py`，再复现以下场景。此命令从源码构建本地镜像，无需预先生成宿主机 JAR。

- [跨店下单与缺货补偿](scripts/verify_m3.py) · 运行 `python scripts/verify_m3.py`，核对两家店的子订单、商品明细和库存余额。
- [消息投递与故障恢复](scripts/verify_m4.py) · 运行 `python scripts/verify_m4.py`，在三个不同时间点中断进程，核对消息积压、重复投递和到期任务的处理结果。
- [本地模拟支付与退款](scripts/verify_m5.py) · 运行 `python scripts/verify_m5.py`，核对合并收款、B 店退款、回补中断恢复和到期关单。另运行 `python scripts/verify_m5.py --early-refund --both`，在确认库存期间并行退回两店全款。

[支付服务](payment-service/) · [模拟渠道](channel-service/) · [支付契约](payment-contract/) · [交易服务](trade-service/) · [库存服务](inventory-service/) · [库存通信契约](inventory-contract/) · [验证记录](docs/PROGRESS.md) · [旧版源码](https://github.com/HanserEteRiRi/NexaMall-Cloud/tree/9a5ae379893c19bd4b961210efd1450b54dc9bc8)

<details>
<summary><strong>开发者指南 · 构建环境、服务启动与故障复现</strong></summary>

## 本地 Kubernetes 验证

[四节点操作指南](deploy/kind/README.md)涵盖独立 kind 集群、Secret 静态加密、网络隔离、分库迁移与四个 Helm Release。交易和回调由显式 Job 推进。完整入口为 `python deploy/kind/accept.py`，请先按指南设置专用名称并准备本地镜像。检查完毕后执行 `python deploy/kind/cluster.py delete`。

常驻模式下，交易 API 受理提交、查询、付款与按店退款。Worker 自动投递、消费、查款及恢复库存任务。仅用于隔离实验，未接入用户身份认证。默认 Helm 不启动这些新增副本。

- `gh workflow run workers.yml --ref main` 依次复验消息重发、到期核查、持租约实例退出和两店提前退款。
- `gh workflow run kind.yml --ref main` 在单节点临时集群中复验隔离、gRPC 分流及 B 店回补提交后强杀接管。详见[常驻实验手册](deploy/kind/README.md#常驻实验)。
- 每次推送的 Verify 继续运行 Maven 质量与覆盖率、镜像检查、SBOM、扫描及原四组 Compose。单机实验未覆盖跨主机容灾、生产负载或真实支付。

## 构建与验证

将 `JAVA_HOME` 和 `PATH` 指向 JDK 25。在仓库根目录执行以下命令。首次构建需要访问 Maven Central。

```powershell
.\mvnw.cmd -version
.\mvnw.cmd -B -ntp clean verify
```

在 Linux 或 macOS 上用 `./mvnw` 替换 `.\mvnw.cmd`。根 POM 继承 Spring Boot 4.1.3 的依赖和插件版本管理，Wrapper 3.3.4 固定 Maven 3.9.11 并校验下载包的 SHA-256。

测试在 x86-64 环境下通过 Zonky 启动临时 PostgreSQL 17.12 进程，使用独立数据目录和随机端口，结束时关闭并清理。无需本地数据库账号或 Docker。请使用允许启动子进程的普通用户运行，PostgreSQL 的 `initdb` 不支持以 root 运行。

## 质量检查与独立进程覆盖率

Enforcer 支持 Java 25、Maven 3.9.11 至 4.0 之前版本，禁止依赖服务实现产物。Spotless 在 validate 检查手写 Java，修正用 `./mvnw spotless:apply`。ArchUnit 对六模块编译输出检查包边界，SpotBugs 检查生产代码 Medium 及以上，排除两个契约的 v1 生成包。以下命令在根目录运行，先完成 clean 再生成其他报告。Windows 将 `./mvnw` 换为 `.\mvnw.cmd`。

```sh
python scripts/check_boundaries.py
./mvnw -B -ntp -Pcoverage clean verify
python scripts/check_tests.py
python scripts/coverage.py
```

原 81 项按完整方法标识核对，另检查身份模块新增至少 18 项和测试输出脱敏。JaCoCo 合并本次构建的测试与服务 JVM 数据，报告位于 `trade-service/target/coverage-report`。服务侧单独核对五个关键方法，包括身份独立进程的 IdentityHttp.handle。强杀之前通过 JDK Attach 采集本机子进程，快照后到退出之间可能有遗漏。查看 summary.json 的 missing 和日志中的 coverage-missing。契约无手写生产类，分母按五个服务分别统计。Compose 未带代理。此轮记录基线，不设统一百分比。

## 独立镜像与供应链验证

共享 [Dockerfile](Dockerfile) 的构建和运行基础镜像按摘要固定。BuildKit 只接收 POM、生产源码、契约与迁移等白名单文件。运行镜像使用 UID 10001 与 JRE，/tmp 可写，业务入口需显式配置。单独构建用 `python scripts/build_images.py --service inventory`，参数也可为 trade、payment、channel。原四服务复现用下列命令。

```sh
python scripts/build_images.py
python scripts/inspect_images.py
python scripts/measure_images.py
python scripts/verify_images.py m3
python scripts/verify_images.py m4
python scripts/verify_images.py single
python scripts/verify_images.py both
```

`--measure` 使用预拉取的基础镜像、每服务独立 Maven 缓存、禁用层缓存的第一次构建和紧随其后的重复构建。常规构建共享 Maven 缓存。target/images 保存 Git HEAD、工作区状态、基础镜像、平台、本地 ID 和大小。target/image-runtime.json 记录启动与内存采样。隔离脚本仅复制 Compose、场景脚本和镜像元数据，检查每个服务的镜像 ID 和零挂载，使用临时数据库，退出后清理本次项目。执行 Maven clean 后需重建镜像元数据。

安装 Trivy 0.77.0 后，在同一份干净源码中保留上述镜像与元数据，再执行以下步骤。只访问本地 Docker 引擎中的应用镜像，下载安全数据库需要网络。

```sh
./mvnw -B -ntp -Psbom -DskipTests package
trivy image --disable-telemetry --download-db-only
trivy image --disable-telemetry --download-java-db-only
python scripts/scan.py --self-test
python scripts/scan.py
python scripts/identity_image.py
python scripts/gateway_image.py
```

target/supply 保存 Java 聚合 CycloneDX 清单、原四个镜像清单、Trivy JSON 与 gate.json。身份镜像单独构建、扫描和启动，结果见 identity.cdx.json、identity-scan.json、identity-gate.json。随后独立验证网关镜像，见 gateway.cdx.json、gateway-scan.json 和 gateway-gate.json。旧四服务的签名交付清单没有扩展到身份和网关。扫描按每份报告统计，包含重复出现的共享组件。已有修复版本的 CRITICAL 阻断，其他等级及暂无修复的发现均保留报告，依赖升级、基础镜像变更或数据库更新后复查。没有按漏洞编号设置豁免。扫描结果用于筛查，仍需核实实际可达性。缺库、库超期、组件不完整、镜像错配或命令失败都不能判为通过。离线样例只验证判定逻辑。

[Verify](.github/workflows/verify.yml) 在推送、拉取请求或手动触发时执行。quality 作业上传 SpotBugs 与覆盖率，images 作业上传同一批镜像的元数据、运行采样、场景摘要和清单扫描。产物名称含提交 SHA。没有发布镜像、部署或签名步骤。

## 独立服务进程

从根目录运行 `clean verify` 会按模块打包服务，由 Failsafe 启动独立 JVM。身份服务单独验证。交易测试在临时 PostgreSQL 中创建 inventory 和 trade 库，支付测试创建 payment 和 channel 库。每组测试都为两个服务创建专用登录角色，并撤销跨库连接权限。交易服务只依赖生成桩，通过回环 TCP 调用 Find，单次截止时间 5 秒。可在两端日志按 `trace` 串联请求。集成测试报告位于 `trade-service/target/failsafe-reports/`。

库存 gRPC 默认禁用。显式设置 `--inventory.grpc.mode=local` 后绑定 127.0.0.1，端口由 `--inventory.grpc.port` 指定，默认 9090。仅在隔离容器网络使用 `container` 模式，不向宿主机发布端口。交易服务的本地命令只在 `local` 配置下启用，一次执行后关闭，无入站端口。在独立配置交易数据库连接的终端可执行如下探测。

```sh
java -jar trade-service/target/trade-service-2.0.0-SNAPSHOT.jar --spring.profiles.active=local --trade.action=find --trade.reservation=019b1234-0001-7000-8000-000000000001
```

### 本地交易

日志中 `purchase` 是交易主键，新建交易和预留使用独立 UUIDv7。`trace` 每次调用重新生成，独立于买家提交键。历史主键保持不变。库存参数错误与业务冲突停止推进，临时不可达和超时均保留查证路径。`trade.line.last_failure` 保留最近一次异常分类和状态码或业务冲突原因。

沿用交易服务的本地启动方式，将探测参数换为 `--trade.action=prepare --trade.buyer=7 --trade.key=one --trade.items=1:87:1,1:88:2,2:87:1` 可只保存交易。明细格式为店铺、SKU、数量，用冒号分隔。仅 local 环境提供固定报价，1 店 87、88 和 2 店 87 分别为 8000、2000 和 7500 日元。示例生成两张子单，总额 19500 日元。提交时会按店铺和 SKU 排序并合并重复项。同一买家同键重放沿用原报价和预留标识，换参返回 PARAMETER_CONFLICT。

将 `prepare` 换成 `submit` 会在提交本地事务后按店铺和 SKU 逐行预留。每次发送前先提交 RESERVING。通信异常保留 UNKNOWN，同键重试先用原标识 Find，查不到时继续使用相同标识和参数 Reserve。只有全部为 RESERVED 时交易才进入 AWAITING_PAYMENT，统一记录 15 分钟期限，重放不延长。到期后的处理见下文。

恢复时传 `--trade.action=recover --trade.buyer=7 --trade.key=one`，无需重传商品。交易进程从持久化进度继续预留或补偿。仅在明确放弃准备中的交易时用 `abandon`，已预留的行调用 Release，在途或结果不明的行用原参数 Cancel。通信异常保留待处理进度。恢复由本地命令触发，没有后台调度。

缺货时先补偿，再返回 SHORTAGE。日志的 `shortage` 列出已拒绝商品，`remaining` 是其余待重新确认商品，可能包括未尝试的明细。系统不会自动下单。重新确认需更换提交键并再次提交选定商品，预留时重新核对库存。

### 跨店冲突补偿

预留出现永久错误时，交易先保存 FAILING，随后逐行补偿。已成功预留的行先用 Find 核对原 UUID、店铺、SKU 和数量，再按原标识释放。尚未发出的 NEW 行不操作。请求在途、结果不明或遇到参数错误时，即使一次查无记录，也用原标识和完整参数 Cancel，防止迟到预留。明确发生标识归属或状态冲突的行保留为 REVIEW，其余可安全处理的行继续补偿。

所有行安全收敛后，主交易为 FAILED，本地命令保留 `result=CONFLICT phase=FAILED`。无法核实的行与交易最终进入 REVIEW，保留库存供人工核查。临时补偿错误在同次调用中跳过该行，下次恢复可重试，累计三次失败后转 REVIEW。已进入 FAILED 或 REVIEW 的交易不再自动尝试。原始错误与补偿错误分开记录在明细的 `last_failure`、`compensation_failure`，各有对应调用标识。历史记录缺失的调用标识不补造。

V7 升级后可通过原买家与提交键执行 `recover` 处理旧 PREPARING 或 CANCELLING 冲突记录。失败交易不创建待付款事件或到期任务。已待付款的交易仍按原到期核查规则处理。

### 跨进程故障与容器复验

根工程 `clean verify` 包含全部独立 JVM 用例。以下两条命令分别运行 M3.5 故障专项和 M4.6 冲突专项。测试代理仅在测试进程中转发真实 gRPC 请求，按同步点暂存请求、丢弃响应或暂停返回。退出用例在库存提交后强制结束交易 JVM，由新 JVM 执行 recover。并发用例先检查 PostgreSQL 中竞争进程已被锁阻塞，再放行。

```powershell
.\mvnw.cmd -B -ntp "-Dit.test=TradeProcessIT#fault*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify
.\mvnw.cmd -B -ntp "-Dit.test=TradeProcessIT#conflict*+invalid*" "-Dtest=ReservationProtocolTest" "-Dsurefire.failIfNoSpecifiedTests=false" verify
```

构建本地镜像后，在仓库根目录执行下列命令。Linux 上可用 `python3`。GitHub Verify 在隔离副本中执行同一脚本。

```powershell
python scripts/verify_m3.py
```

脚本以随机项目名启动 [隔离的 Compose 环境](compose.m3.yaml)，需要能拉取 `postgres:17.12`。交易和库存使用本地镜像，启动时检查实际 ID 和挂载。两个数据库各用独立内部网络、临时密码和内存数据目录，服务间仅共享 RPC 网络，宿主机不发布端口。测试脚本在临时库存库写入样例，提交跨店交易、同键重放和缺货交易，按交易 ID 核对重放，按调用标识核对两端日志，分别查库断言子单、明细和余额。脚本退出时清理本次项目。

### 本地到期核查

在交易服务的 local 命令中指定 `--trade.action=due` 可领取一条已到期的核查任务。实例通过 PostgreSQL 的 `FOR UPDATE SKIP LOCKED` 领取，提交后释放行锁。租约有效期 60 秒，过期后其他实例可接管。完成和失败回写均校验领取代次与租约时间。失败后依次退避 1 秒和 2 秒，累计三次领取仍失败或最后一代租约过期则转 REVIEW 待人工核查。

任务 DONE 仅表示已在 `trade.payment_review` 登记 PENDING_CHECK。交易继续保持待付款，库存保持预留。查款由独立的 `check-due` 命令推进。升级时只为历史待付款记录补登记原期限的核查任务。

### Kafka 与通知投影

完成镜像构建后运行 `python scripts/verify_m4.py`。脚本叠加 [Kafka 配置](compose.m4.yaml)，启动独立的单节点 KRaft、三分区主题和服务进程，使用原有临时数据库与隔离网络。Kafka 不向宿主机开放端口。脚本只在测试中构造序号 2 验证乱序，业务只发首次待付款事件。

显式 local 工作命令 `publish` 按租约投递，分区键为交易 ID。收到 Kafka 确认后才将 PUBLISH 工作置为 DONE。独立的 `consume` 进程禁用自动提交。每条消息的 Inbox 和通知投影共用一个数据库事务，提交后再确认该分区的下一偏移。两个命令的 `--trade.count` 默认为 1，分别表示本批最大发送数和预期消费数。

投影只在交易库内记录，不发送外部通知。消费职责和事件 ID 共同去重。缺序、冲突或格式错误的消息单独存放在 `trade.isolated`，保留原始键、内容、分区和偏移。补齐前序后用原始键和内容重投，成功后记录解决时间。数据库异常会阻止消费进度推进。

### M4 故障复现

执行 `python scripts/build_images.py`，然后依次运行 `python scripts/verify_m3.py` 与 `python scripts/verify_m4.py`。M4 脚本检查随机 Compose 项目标签后，仅终止本次创建的故障容器，验证退出码 137。三个同步点为交易提交后、Kafka 确认后和 Inbox 提交后。脚本还在一次性库内注入通知写入失败，验证事务回滚和未推进的 Kafka 消费进度。日志中的 `reject_notice` 是该断言预期触发的约束。

以 `M4.5` 开头的输出记录发布积压、分区偏移差、重试次数、事件创建至投递完成的最大延迟，以及独立进程启动到本批恢复命令退出的耗时。脚本只在临时库推进中断任务的租期和样例交易的核查期限，恢复计时不含等待原租约到期的时间。数据用于功能复验，不代表生产吞吐或延迟。

### 本地模拟支付、关单与退款

从仓库根目录执行镜像构建，再运行下面两组验证。GitHub Verify 使用同一批本地镜像执行四组回归。每次运行都叠加 [M5 配置](compose.m5.yaml)，创建独立的交易、库存、支付和模拟渠道进程与数据库，使用临时账号密码、内网 gRPC 和单节点 Kafka，结束后清理本次项目。

```powershell
python scripts/verify_m5.py
python scripts/verify_m5.py --early-refund --both
```

也可用 `--expiry-only` 只验到期查款，用 `--refund-only` 只验支付及 B 店退款，或用 `--early-refund` 在确认库存期间只退 B 店。提前到期和推进重试、租约时间仅修改一次性测试库。服务命令由脚本显式调用，没有后台调度。支付和渠道仅在 local 配置下分别设置 `payment.mode` 和 `channel.mode` 时启动监听，local 绑定回环地址，container 使用隔离网络。默认端口分别为 9091 和 9092。支付适配器只连接本地模拟器。

| 操作 | 脚本使用的命令和核对点 |
|---|---|
| 发起支付 | 交易命令 `pay` 携带买家、交易提交键和 `--trade.payment-key`。金额、币种、店铺和商品取自交易库。网络重试复用原键。确认旧尝试失败或关闭后，在原期限内可换键。 |
| 核对收款 | 渠道命令 `paid` 只记账，`notify` 发送通知。交易命令 `query-pay` 查询原尝试，`close-attempt` 只关闭该尝试。支付命令 `publish` 将结果发到 `payment.results.v1`，交易命令 `consume-results` 提交 Inbox 和待执行步骤，`advance` 逐行确认，全部确认才开放履约。 |
| 到期查款 | `due` 登记后，用原买家和交易提交键执行 `check-due`。遇到未知结果保留库存，前两次等待 10 秒、30 秒，第三次转 REVIEW，之后每 300 秒可再次执行。没有可靠记录的历史单保留核查。整单关闭结果经消息送达后，`advance` 才释放。 |
| 申请退款 | `refund` 额外携带 `--trade.shop=2 --trade.refund-key=return-2`，冻结对应子单履约和原支付的可退额度。请求可能未送达时用原键重试。渠道命令 `refunded` 和 `refund-notify` 分开记账和通知。丢通知时用 `query-refund` 核实，再发布和消费结果。 |
| 恢复库存 | 退款成功后重新执行 `advance`，等待确认完成后按退款明细调用 Restock。库存回补与流水同事务，重试只补未完成的行。原预留保持 CONFIRMED。 |

默认场景在支付结果入库、首行库存确认、退款事件收到 Kafka 确认和库存回补后中断进程。验证同一事件重发只生效一次、库存不可达时保留进度、重启后 B 店只增加 1 件，渠道净收 12000 JPY。双店场景在确认完成前并发退款，验证两笔退款事件和三行回补，累计 19500 JPY。Maven 的 `PaymentProcessIT` 与 `ExpiryFaultIT` 还覆盖收款和关单竞争、迟到请求、丢失响应、通知重放及退款额度并发。

## 启动库存服务

手动启动使用专用 PostgreSQL 数据库。通过进程环境提供 `SPRING_DATASOURCE_URL`（格式为 `jdbc:postgresql://localhost:5432/inventory`）、`SPRING_DATASOURCE_USERNAME` 和 `SPRING_DATASOURCE_PASSWORD`。该账号需能在目标 schema 建表。请勿指向个人已有业务库或提交本地配置。

Flyway 在空库依次执行 V1 至 V4。V2 新增预留表，V3 扩展状态约束以支持提前取消，V4 增加按退款明细去重的回补流水。升级保留已有库存，不补造历史记录。V1 遗留的预留量没有对应标识，不能通过新操作单独确认或释放。

```sh
java -jar inventory-service/target/inventory-service-2.0.0-SNAPSHOT.jar --server.port=0
```

日志中出现 `Started InventoryApplication` 后即可用 Ctrl+C 停止。端口由系统分配，当前没有库存 HTTP 接口。

## 内部库存预留

`InventoryService.reserve(id, shopId, skuId, quantity)` 接收调用方提供的 UUIDv7。预留记录和库存条件更新在同一个 Spring 本地事务中提交。库存充足时返回 `RESERVED`，库存不足或没有库存行时记录 `REJECTED`。调用方可以用 `find(id)` 查询，未找到返回空 Optional。

响应丢失时使用相同标识和参数重试。返回值的 `accepted()` 表示原预留是否成功，`status()` 表示当前状态。已拒绝的标识在补货后仍返回拒绝，新尝试需要新标识。无效标识、非正数量或使用同一标识更换参数均抛出 `IllegalArgumentException`。

`confirm(id)` 和 `release(id)` 只接受预留标识。服务在事务内锁定原记录，按已存的店铺、SKU 和数量更新库存。同一标识的确认与释放互斥。

| 当前状态 | `confirm(id)` | `release(id)` |
|---|---|---|
| `RESERVED` | 转为 `CONFIRMED`，预留量减少 | 转为 `RELEASED`，预留量转回可用 |
| `CONFIRMED` | 返回 `CONFIRMED`，库存不变 | `STATUS_CONFLICT` |
| `RELEASED` | `STATUS_CONFLICT` | 返回 `RELEASED`，库存不变 |
| `REJECTED` | `STATUS_CONFLICT` | `STATUS_CONFLICT` |
| `CANCELLED` | `STATUS_CONFLICT` | `STATUS_CONFLICT` |
| 未找到 | `NOT_FOUND` | `NOT_FOUND` |

冲突和未找到均不写入数据。确认或释放时若库存行缺失或预留量不足，抛出 `IllegalStateException`，整个操作回滚。数据库写入异常也会回滚，调用方可用原标识核对结果。库存服务不会因超时自动释放，也不记录先于预留到达的释放请求。

仅当调用方已决定放弃本次尝试时，使用原参数调用 `cancel(id, shopId, skuId, quantity)`。取消先到会写入 `CANCELLED`，迟到的同参预留返回该状态且 `accepted()` 为假。预留先到则按原记录释放一次并返回 `RELEASED`。重复取消保持 `CANCELLED`、`RELEASED` 或 `REJECTED`，已确认时返回 `STATUS_CONFLICT`。换参会触发参数冲突。超时或暂时查不到记录时，不能据此判定请求已失败或主动取消。

## 内部 Protobuf 契约

[InventoryReservations](inventory-contract/src/main/proto/inventory/v1/reservations.proto) 定义六个一元调用。调用方只依赖 `inventory-contract` 的消息与生成桩。Reserve 和 Cancel 传入完整原始参数，Find、Confirm、Release 传入 UUIDv7。Find 命中时同时返回原始明细。Restock 传入退款明细 UUIDv7、原始预留参数和本次回补数量。

库存拒绝、未找到、参数冲突、状态冲突分别为 `REJECTED`、`NOT_FOUND`、`PARAMETER_CONFLICT`、`STATUS_CONFLICT`。无效请求使用 gRPC `INVALID_ARGUMENT`。遇到 `UNAVAILABLE` 或 `DEADLINE_EXCEEDED` 时，调用结果仍可能已经提交。查证和重试沿用原标识。

gRPC 入口校验标准 UUIDv7 文本、正整数店铺和 SKU 标识及正数量。内部运行异常返回 `INTERNAL`，不透传异常细节。M2 测试中使用 Netty 以明文 TCP 绑定 `127.0.0.1` 的随机端口，独立客户端使用生成桩，关闭自动重试。单独复现联调时从根目录执行以下命令，`-am` 会同时编译契约模块。

```powershell
.\mvnw.cmd -B -ntp -pl inventory-service -am "-Dtest=InventoryGrpcTest" "-Dsurefire.failIfNoSpecifiedTests=false" clean test
```

### 远程故障复现

上述命令同时运行四个故障用例。测试拦截器在服务端统计实际收到的 RPC，输出以 `M2.4` 开头的状态、两店余额和分方法调用次数。余额顺序为（可用量，预留量）。每个场景独立从 A 店 (10, 0)、C 店 (5, 0) 开始，申请 A 店 SKU 87 共 3 件。

| 同步点 | 调用方行为 | A 店最终状态和余额 |
|---|---|---|
| 首次 Reserve 已提交，发送时丢弃响应正文并以 UNAVAILABLE 结束 | Find 查证，使用原标识重试 Reserve 一次 | RESERVED (7, 3) |
| 原请求暂停，Find 返回 NOT_FOUND，调用方明确放弃 | 先 Cancel，再放行原请求，重试 Cancel 一次 | CANCELLED (10, 0) |
| 原请求暂停，Find 返回 NOT_FOUND，调用方仍需预留 | 使用原标识重试 Reserve 一次，再放行原请求 | RESERVED (7, 3) |
| Confirm 和 Cancel 都到达后同时放行 | 分别重试一次并查询终态 | CONFIRMED (7, 0) 或 RELEASED (10, 0)，另一操作冲突 |

测试用锁存器控制顺序，超时只用于防止无限等待。每个场景还核对预留记录只有一条、C 店不变、A 店可用量加预留量加已确认数量等于 10。故障注入只存在于测试代码中。

## 观测和弹性实验

[同一批镜像的实测报告](docs/M6-D-RESULTS.md)记录接管时间、两组扩缩对照、原始计数和未覆盖场景。

`gh workflow run kind.yml --ref main -f experiment=suite` 在同一个 Linux runner 上构建一次镜像，串行冷建、回收六个隔离环境，再跑常驻进程故障回归。该命令只适合专属测试环境。采集、伸缩控制器和模拟故障默认关闭。

- [观测手册](docs/LAB-OBSERVE.md)包含基线、五类仪表盘、日志和追踪、告警与强杀接管的复现路径。
- [弹性实验](docs/ELASTICITY.md)说明 API 固定副本与 CPU HPA、支付结果固定消费者与 KEDA 两组对照。单次实验不能用于预测生产容量。
- [开发记录](docs/PROGRESS.md)保留实际运行结果及限制。独立实验可将 suite 替换为 baseline、observe、fault、hpa、keda 或 recovery。检查运行结束后再发起下一项，防止覆盖同一并发组中的排队任务。

## 签名交付与故障演练

[交付实测和复算方法](docs/M6-E-RESULTS.md)给出同一组已验镜像从测试、签名到迁移、滚动、自动回滚和七类故障的记录。实验用本地模拟支付，完成后销毁临时仓库、密钥和集群。

`gh workflow run delivery.yml --ref main` 在专用 GitHub Actions runner 上串行执行。需要 GitHub CLI 的仓库工作流权限。单机多节点只模拟节点级故障，未向外部仓库发布镜像。

## 回归验证

`InventoryApplicationTest` 覆盖空库、V1 升级和重启。重启用例复用同一个临时数据库，关闭第一个 Spring 应用上下文，再启动第二个，核对四种状态和重放后的余额。可以单独复现这项测试。

```powershell
.\mvnw.cmd -B -ntp -pl inventory-service -am "-Dtest=InventoryApplicationTest#restartPreservesAllOutcomesAndReplaysDoNotMoveStock" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

`InventoryReservationTest` 覆盖最后一件的并发竞争、同标识重试、跨店隔离、异常回滚、确认与释放互斥及库存守恒。完整验证使用上面的 `clean verify`，并发用例验证正确性，未测量吞吐量。

</details>
