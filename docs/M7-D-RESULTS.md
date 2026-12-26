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
