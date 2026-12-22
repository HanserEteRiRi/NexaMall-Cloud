# M7-C 网关、服务身份与本人订单

[入口](../gateway-service/src/main/java/com/nexamall/gateway/GatewayApplication.java) · [服务证书](../access-contract/src/main/java/com/nexamall/access/ServiceTls.java) · [归属查询](../trade-service/src/main/java/com/nexamall/trade/OrderReader.java) · [跨进程验证](../identity-service/src/test/java/com/nexamall/identity/EdgeIT.java) · [脱敏记录](evidence/m7-c/summary.json)

买家通过独立身份服务登录。网关可以判断令牌属于买家域、持有读取权限，但订单归属只在交易库里。交易服务用可信绑定限制查询，再向身份服务确认会话仍然有效。**没有绑定、其他买家的订单、不存在的订单统一返回 404。** 远程状态不明时宁可暂时不能查单。

## 复验

在仓库根目录用 Java 25、Maven Wrapper 3.9.11、Python 3.11+ 和普通用户执行。使用临时 PostgreSQL、回环 TCP、临时证书、隔离模拟邮件，预留回调端口 9101 至 9103。测试按模块串行打包，身份模块最后消费同一次构建的网关与交易 JAR，禁止并行 Maven。Windows 将 `./mvnw` 换为 `.\mvnw.cmd`。

```sh
./mvnw -B -ntp -Pcoverage clean verify
python -B scripts/check_tests.py
python -B scripts/coverage.py
python -B -m unittest discover -s deploy/kind
```

单条命令只复跑本阶段重点用例，可在干净仓库直接执行。包含交易模块依赖及三个真实进程所需的打包步骤。

```sh
./mvnw -B -ntp -pl trade-service,gateway-service,identity-service -am -Pcoverage "-Dit.test=GatewayIT,OrderReaderIT,EdgeIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify
```

## 调用时序与边界

1. 登录、回调、兑换沿用 [M7-B](M7-B-RESULTS.md) 独立入口。每个 PC 客户端使用自己的授权码及 PKCE S256。网关接收单个 Bearer，重建 UUID 请求号，删除外来 Cookie、Forwarded、内部身份和灰度头。拒绝未知路由、非预期方法、查询串和非规范路径。
2. 选择 [Spring Cloud 2025.1.3](https://spring.io/blog/2026/08/20/spring-cloud-2025-1-3-has-been-released/) 和 [4.1 兼容线](https://spring.io/blog/2026/06/11/spring-cloud-2025-1-2-aka-oakwood-has-been-released/)。Cloud BOM 仅在网关模块。网关使用 [Spring Security 响应式 JWT 解码器](https://docs.spring.io/spring-security/reference/reactive/oauth2/resource-server/jwt.html)。接收方独立解码，复用 [声明检查](../access-contract/src/main/java/com/nexamall/access/AccessPolicy.java)。受信部署注入 IDENTITY_PUBLIC_KEY，即 Base64 编码的 X.509 RSA 公钥。身份服务从自己的签名密钥取得公钥。固定 RS256、至少 2048 位、kid 为 JWK 指纹，固定 issuer 为 http://127.0.0.1:9081。传输端口可以不同。拒绝令牌指定取钥地址的做法，未实现在线轮换。
3. 三端状态由网关经双向 TLS 访问身份服务的内部 HTTPS 监听器。买家订单改走交易服务独立的 orders 进程。后者不启动旧 local 入口、Worker 或迁移，不能通过 URL 传 buyer。只读 SQL 将绑定表、主交易、子单联接成一次快照。
4. 交易服务在返回前经双向 TLS 做一次 [BuyerOnline.Check](../identity-contract/src/main/proto/identity/v1/online.proto)，用相同请求号关联交易、网关及身份服务。未命中也要查，防止已撤销设备探测状态。网关本地验签无需远程往返。在线核对额外涉及一次 RPC、再次验签、账号与会话行锁及已兑换摘要查询，不缓存成功。日志只记录请求号、固定标签、计数和耗时，取样不等同于分项 CPU 基准。
5. 身份事务在有效会话读取时锁定账号和会话。撤销先提交，等待中的检查重新判断后拒绝。检查先成功时，随后撤销不能撤回已经许可的在途响应。单独离线验签可能持续接受旧令牌直至 300 秒到期，在线入口每次检查。

三个服务的 NM_TLS_DIR 分开，各含自己的 key.pem、cert.pem 与私有 ca.pem。证书须匹配角色 DNS 名 gateway.test、trade.test、identity.test 和回环 IP。网关上游按配置端口选择角色，两个内部 HTTPS 监听器只信任 gateway，身份 gRPC 只信任 trade。证书只证明服务身份，还须有效用户令牌。网关 IDENTITY_PORT 指向身份服务 NM_STATUS_PORT，交易 NM_GRPC_PORT 指向身份同名端口。仅隔离回环测试，外层 HTTP 不适合传输公网凭据。未改系统信任库，未把 M6 旧链路纳入此范围。

## 合约

| GET 路径 | 账号域 / audience / 必要 scope | 200 内容 |
| --- | --- | --- |
| /api/buyer/status | BUYER / buyer-api / buyer.read | active 为 true |
| /api/merchant/status | MERCHANT / merchant-api / merchant.read | active 为 true |
| /api/platform/status | PLATFORM / platform-api / platform.read | active 为 true |
| /api/buyer/orders/{purchaseId} | BUYER / buyer-api / buyer.read | id、phase、currency、total、shops，每个子单仅 shopId、total、fulfillment |

- 所有响应使用 no-store，关联头为 X-Request-Id。错误体示例 `{"error":"NOT_FOUND"}`。未开放路径 404，浏览器来源错误 403，配额不足 429。通过这些前置检查后，缺失、重复、错误签名、用途、签发者、时间、账号域与 audience 组合不合法或 ID Token 返回 401。有效令牌跨端、scope 不足返回 403。在线撤销或禁用返回 401，依赖失败返回 503。错误码使用 HTTP 枚举名。
- token_use 必须为 access。sub、sid 为规范 UUID，ver 为正整数且最终等于账号凭据版本。iat 不可在未来，exp 必须未到期，签发 300 秒，按秒序列化允许的最大跨度为 301 秒。没有过期宽限。参考 [OAuth 安全实践](https://www.rfc-editor.org/rfc/rfc9700.html)。
- [V15](../trade-service/src/main/resources/db/migration/V15__buyer_binding.sql) 只创建空绑定表。受控夹具确定 issuer、BUYER、sub 对唯一正 BIGINT buyer_id 的映射。旧订单不自动认领。独立 trade_access 模式避开 trade 模式原来的整库授权。夹具在两笔 prepare 后禁用原写账号，并把绑定表和模式所有权交给受控初始化者。运行进程使用 trade_reader，只读必要列。启动时复查账号、列权限及写权限，绑定管理与历史归属审批尚未产品化。

## 入口治理

浏览器 Origin 按买家、商家、平台分别限定 http://127.0.0.1 的 9101、9102、9103 端口。预检仅接受 GET、Authorization，不开放携带 Cookie 的跨域请求。无 Origin 的 CLI 仍须认证。IP 取 TCP 对端，不信转发头。

| 单实例令牌桶 | 最多键数 | 初始/最大额度 | 每秒回补 |
| --- | ---: | ---: | ---: |
| IP | 2048 | 160 | 80 |
| 路由模板 | 4 | 100 | 50 |
| 域与主体 | 4096 | 32 | 16 |

空闲 60 秒过期，每次最多移除一个旧键。容量用尽时拒绝新键，不挤走活跃用户。相同 9 个离线样例中桶放行 5 次，滑动窗口放行 4 次。选桶以平滑恢复。实际进程另用 2 个额度、每秒 1 个回补验证 429、另一主体成功、恢复成功。ORDER_CONCURRENCY 默认及上限为 8，测试使用 1 验证占用和归还。ORDER_PORT 是主端口，ORDER_ALT_PORT 是固定备选。ORDER_CANARY 显式开启后轮流分配，关闭后只选主端口，无客户端指定目标或自动切换。

连接 1 秒，TLS 握手 2 秒，网关上游响应 4 秒，网关处理预算 6 秒。交易连接池等待 750 毫秒，SQL 1 秒，gRPC 1.5 秒，不自动重试。预算可重叠，网络故障时未承诺响应一定能到达客户端。没有跨网关共享额度，也未验证集群、正式边缘 TLS、真实邮件、外部密钥管理、持续负载或任意分区。

## 实测与复算

[代码提交 ff3d656 的 Verify](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50947266312) 使用原仓库标准托管 runner。Java 123 项逐名核对，B 的 99 项完整保留，新增 24 项，跳过 0。Python 124 项包含原 117 项。SpotBugs 通过。网关 JaCoCo 行 155/157、分支 76/94，独立 JVM 的 main 命中 7 行，入口、传输和限流探针均命中。身份服务行 740/804、分支 415/539，交易服务行 688/1280、分支 304/749。覆盖数据包含单测、集成测试和子进程。

### 两位买家与两台设备

- 真实 prepare 生成两个 PREPARING 订单。买家号 7、8 使用相同提交键，每笔 19,500 JPY，两店分别 12,000 和 7,500，履约状态均为 BLOCKED。绑定前读取 404，受控绑定后两位买家分别成功。读期间对照 13 张表的 14 行，包含 xmin 的快照变化 0 行。验证只涵盖准备阶段订单的真实跨进程展示，另有 DAO 用例覆盖 AWAITING_PAYMENT。
- 网关 29 请求，200、401、403、404、503 各 14、6、2、6、1 次。六个状态请求直接去身份服务。两次跨端、一次 ID Token、一次夹带参数和一次旧路径共五次拒绝没有调用交易。其余 18 次各发出一次在线核对。另有直连交易的三次请求通过服务证书层后因缺少用户凭据、ID Token 或跨端被拒，RPC 0 次。无证书连接在 TLS 层被拒。交易 HTTP 合计 21 次。限流 429 由 GatewayIT 的独立低配额场景验证，未混入这 29 次。
- 同版本交易进程灰度开启后各收两次，关闭后备用进程新增零次。锁队列内撤销先于在线检查，在途请求和撤销提交后新请求均 401，另一设备仍可访问。买家改密后原令牌 401，同邮箱商家和平台状态各 200。第二位买家停用后 401。
- 本次第 22 个请求在身份停服后 18,352 微秒得到 503。进程再次就绪后，首个探测 120,226 微秒取得本人订单。本地另一次重启后先被拒绝 1 次，1,121,756 微秒后恢复。恢复探测计入总数，最多 12 次、限 15 秒。若额外拒绝 n 次，网关总数、交易 HTTP、在线 RPC 分别为 29+n、21+n 和 18+n。每次使用新请求号，业务不自动重试。
- [原始计数](evidence/m7-c/summary.json) 的 ci.counts 包含按 [EdgeIT](../identity-service/src/test/java/com/nexamall/identity/EdgeIT.java) 顺序的每次耗时，单位微秒。correlation 为一次成功请求在三个进程四处日志核对过的关联号。样本包含首次建连、证书握手和 JVM 预热，不能外推吞吐或延迟分位数。Verify 输出共 7,697 行，按 [项目敏感标记](../scripts/check_tests.py) 检查命中 0 次。没有归档完整 CI 日志或测试账户材料。

### 镜像与风险

四组 Compose（m3、m4、single、both）均通过。身份容器迁移 9 项，健康 200。网关镜像 167,480,739 字节，进程 UID 10001，PID 1 为 Java，零挂载，网络 none，回环请求分别验证 401 和 404。网关组件为 Boot 4.1.3、Cloud Gateway Server WebFlux 5.0.3、Spring WebFlux 7.0.11、Spring Security OAuth2 Resource Server 7.1.3、Nimbus JOSE JWT 10.9.1。临时证书从内存归档注入一次性容器，退出销毁。身份和网关独立检查，保留原四服务签名范围。未重跑集群签名、节点故障、自动回滚或公网部署。

Trivy 的 Java 聚合与六个镜像报告以漏洞编号、组件、安装版本、修复版本去重，共 15 条 HIGH，全部匹配 [M7-B](evidence/m7-b/summary.json)。网关 HIGH 11、MEDIUM 149、LOW 5，其中 HIGH 11 和 MEDIUM 91 有修复版本。可修复 CRITICAL 为 0。未降级策略或新增豁免，后续需更新基础镜像及依赖并复扫。未评估漏洞可达性。

从 GitHub 下载指定代码版的两个产物到新目录。复算脚本核对 22 份文件的 SHA-256、七份报告、服务与镜像版本、镜像 ID、运行时证据、四组场景与覆盖率。不需要 Docker。产物过期后可由 [Verify](../.github/workflows/verify.yml) 在隔离 runner 重建，镜像 ID、扫描库和耗时会变化。

```sh
gh run download 50947266312 --dir target/m7c
python -B docs/evidence/m7-c/recheck.py target/m7c
```

### 历史异常

各步 SHA 与运行编号见 [history](evidence/m7-c/summary.json)。C.1 的镜像作业和 C.5 的质量作业在 Maven Central 获取 Spring Boot 父 POM 时收到 429。两次历史运行保留失败状态。C.2、C.3、C.4、C.6 全绿。C.7 首次质量作业因固定等两秒后 gRPC 通道尚未恢复得到 503。修正为上面的有界探测，每次拒绝仍然计数，恢复必须核对本人订单完整内容。
