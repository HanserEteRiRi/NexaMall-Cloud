# M7-D 商户入驻与多店经营

[网关路由](../access-contract/src/main/java/com/nexamall/access/MerchantRoute.java) · [商户事务](../merchant-service/src/main/java/com/nexamall/merchant/MerchantService.java) · [数据库迁移](../merchant-service/src/main/resources/db/migration) · [跨进程用例](../identity-service/src/test/java/com/nexamall/identity/MerchantJourney.java)

## 复跑

Java 25、Python 3.11+，以普通用户在仓库根目录执行。Windows 用 `.\mvnw.cmd`。下面一条命令会顺序打包网关、商户和身份服务，启动独立 JVM、临时 PostgreSQL、回环 mTLS、模拟邮箱和合成账号。保留 9101 至 9103 回调端口。无需 Docker。

```sh
./mvnw -B -ntp -pl gateway-service,merchant-service,identity-service -am -Pcoverage "-Dmaven.jar.forceCreation=true" "-Dit.test=ReviewRaceIT,MerchantAccessIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify
```

第一次增量打包中网关仍嵌入只认识旧路由的契约，开店返回 404。强制重打包后，直接比较两个服务和独立契约 JAR 中的 MerchantRoute 字节，三者一致。完整回归使用干净构建。先保存 target 内需要留存的报告。

```sh
python -B -m unittest discover -s deploy/kind
python -B scripts/check_boundaries.py
./mvnw -B -ntp -Pcoverage clean verify
python -B scripts/check_tests.py
python -B scripts/coverage.py
```

## 从入驻到关店

1. 已验证商家经授权码和 PKCE 获得商家权限，平台审核员经受控开通和 TOTP 登录。写请求需要单一 Idempotency-Key、JSON 和对应 scope。平台审核另查专库授权。负责人只信任固定发行方、账号域与主体标识。申请、材料和店铺越权与不存在统一返回 404。
2. 商家用 `/api/merchant/materials` 登记合成材料，在 `/applications` 提交不可变版本。每人最多 16 份，每份 4096 字节，每版 1 至 3 份。只接收以 SYNTHETIC- 开头的受限文本。审核员只可读已引用材料。列表以 `/page/0` 起始，每页最多 20 项。
3. 平台经 `/api/platform/applications/{id}/decision` 竞争当前待审版本。决定、结果通知、首次通过的商户和负责人、授权、幂等结果同事务提交。两位审核员对第一版和第二版各竞争一次，数据库确认每轮两个等待者。第二版通过后客户端放弃读取响应，重启商户与网关并重放。通知在商家 `/notifications/page/0` 可查。
4. 负责人通过商家 `/shops` 自主开店，通过 `/extensions` 申请扩类。开店和批准扩类共用负责人事务锁。以实际提交顺序为准，旧授权持续有效，原店范围不会自动扩大。不同商户相同键互不影响。重放先核当前权限，再比较规范化业务参数与路径。
5. 两端 `/shops/{id}/state` 的 GET 返回条件和版本，POST 要求版本、动作及理由。意愿与平台限制分开，冻结优先，解冻保留最近意愿。发生版本冲突时读新状态再决定是否重试。业务拒绝在测试中通过前后对比商户库各业务表的行位置及事务标识验证，日志只输出计数。

| 有效状态 | 发布和新单 | 原单直接付款 | 已付款发货 | 未发货需退款 |
|---|---|---|---|---|
| 正常 | 是 | 是 | 是 | 否 |
| 暂停 | 否 | 是 | 是 | 否 |
| 经营限制 | 否 | 否 | 是 | 否 |
| 严重风险 | 否 | 否 | 否 | 是 |
| 永久关闭 | 否 | 否 | 否 | 已核清 |

历史、退款及必要售后始终保留。已结清关闭时保留最后的限制值和审计记录，终态优先于风险提示，停止提示未发货退款。正式进程未接清算核对，未知时拒绝关闭。仅测试适配器可验证订单、退款、结算全零时关店。未来接入应先阻止核对期间新增义务，再做一致性核查。冻结后如何查款、关闭原支付、保留正常店并重算确认，以及按未发货数量去重退款，均待下游接入。本阶段不改变已有订单、库存或资金结果。

## 信任边界和验证范围

网关与服务独立验签，商户进程只信任网关证书，再用自己的服务身份向身份服务发起限定账号域的会话核对。在线检查有 1.5 秒期限，不重试。检查发生在商户事务之前。已经获准并阻塞于行锁的请求可能在退出后提交，跨库没有原子撤销保证。退出后新请求及同键重放均须再验证。身份中断拒绝访问。

Verify 复用原四服务的 Compose 路径，另建身份、网关和商户镜像。商户冒烟只与临时数据库共享回环网络，验证六版迁移、运行身份、类目读取和 TCP 监听。业务联调使用独立 JVM。没有部署到集群、发布镜像、外发邮件、接入真实资料或建设员工权限。原四服务签名交付逻辑未改。

## 实测与复算

[修正版实测 51956319951](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/51956319951) 的代码提交为 `3c8769d976f09d037adafda44c4af41568f99e5d`。[脱敏摘要](evidence/m7-d/summary.json)保留了该次运行的镜像 ID、版本、覆盖率、扫描和校验值。下载对应两份产物后从仓库根目录执行，避免使用 Python 优化模式。

```sh
gh run download 51956319951 --dir target/audit-d-51956319951
python -B docs/evidence/m7-d/recheck.py target/audit-d-51956319951
```

复算脚本对照 25 个文件的 SHA-256、各服务子进程覆盖、镜像身份、依赖和八份扫描报告。摘要中 ci 为单独读取该次 Verify 日志得到的计数，脚本只检查归档计数的预期值。需独立核对时查看该运行的 quality 步骤，搜索 `M7-D` 和 `Ran 130 tests`。原始日志 8,845 行，既定敏感标记命中 0，不代表任意形式的泄露均可自动识别。

| 验证 | 结果 |
|---|---|
| 全量 | Java 原 123 加新增 18，合计 141，跳过 0。Python 原 124 加新增 6，合计 130。Compose m3、m4、single、both 均通过 |
| 竞争与恢复 | 两轮各 2 名数据库等待者，先驳回再通过，冲突 2 次。未读响应 1 次、重启 1 次，重放不增行 |
| 业务行 | 申请版本 4+1、决定 5、通知 5、负责人 2、授权 3、店铺 4、店铺类目 4、审计 3+1 |
| 分店与撤销 | A 解冻仍暂停，此时 C 和 B 营业。独立撤销实验对 C 的在途写入返回 200。退出后两次写入均 401，身份中断写入 503。累计 17 次拒绝前后商户行无变化 |
| 终态补测 | 规划预检发现 RISK 关闭后提示仍在，先用原实现复现再修复。三种限制下核清关店 3 次，双端复读 6 次、重放 3 次、审计 5 行，关闭前风险提示 1，关闭后 0 |
| 商户覆盖 | 行 318/336，分支 194/236，子进程入口覆盖 18 行。在线核对、请求处理、审核、状态变更均有子进程探针命中 |
| 商户镜像 | 156,017,116 字节，UID 10001、Java PID 1、零挂载，迁移 6 版，读取 3 个类目，端口 18083 实测可连 |

商户 SBOM 记录 Boot 4.1.3、MyBatis-Plus 3.5.19、PostgreSQL JDBC 42.7.14、Flyway 12.4.0、gRPC 1.84.1 和 Spring Security OAuth2 JOSE 7.1.3。扫描按漏洞、组件、安装版本和修复版本四元组去重。八份报告均无可修复 CRITICAL。商户镜像单独含 HIGH 12、MEDIUM 155、LOW 5。全部报告去重 HIGH 13 条均来自 C 的 15 条，新增 0，保留 P1 跟踪，未添加豁免。

- D.1 和 D.4 的质量通过，镜像扫描阻断。D.2、D.3、D.5 的排队运行被替代，不作通过计。Tomcat 修补 `c76bf81` 的 [Verify 50957830249](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50957830249) 覆盖这些更改，七份报告可修复 CRITICAL 均为零。[Apache](https://tomcat.apache.org/security-11.html) 评级 Important，Trivy 评级 CRITICAL。最终 Java 与库存镜像的三项嵌入组件均为 11.0.29，CVE-2026-118028 未再检出。
- D.6、D.7 首版和终态修复验证分别为 51952697938、51953690518、51954522781，均通过。D.6 刷新扫描库后比 C 多一条 [CVE-2026-93452](https://github.com/advisories/GHSA-pm27-vjq7-f5fv)，总计 16。经单独授权修补 Snappy 后，交易、支付与 Java 均为 1.1.10.9，未给其他服务增加该包。上述新增项和 C 基线中的 CVE-2026-108106、CVE-2026-93451 均未再检出。保留其余风险，未更改扫描策略。
