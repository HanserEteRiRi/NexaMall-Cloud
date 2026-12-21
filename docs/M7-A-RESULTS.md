# M7-A 账号隔离与邮箱验证实测

[回到项目](../README.md) · [计数及扫描差异](evidence/m7-a/summary.json) · [身份模块](../identity-service) · [Verify](../.github/workflows/verify.yml)

在一个隔离实验里，同一邮箱对应三条不同的账号记录。买家完成激活和密码重置后，凭据版本从 0 增至 2。商家仍为 ACTIVE、版本 1，平台夹具仍为 AWAITING_BINDING、版本 1。后两者的密码编码逐字未变。另一个平台夹具没有密码。两个夹具都只能由测试侧创建，平台管理员没有启用。

## 复现

使用 Java 25 和 Wrapper 提供的 Maven 3.9.11。单模块验证使用临时 PostgreSQL 17.12、合成数据和本机回环端口，需普通用户权限。初次运行需要下载依赖。Windows PowerShell 在仓库根目录运行下列命令。第二行可单独重跑双进程竞争和故障。

```powershell
.\mvnw.cmd -B -ntp -pl identity-service -Pcoverage clean verify
.\mvnw.cmd -B -ntp -pl identity-service -Pcoverage "-Dit.test=IdentityRaceIT" verify
python -B -m unittest discover -s deploy/kind
```

完整复验按 [README 的质量检查](../README.md#质量检查与独立进程覆盖率) 执行。在干净工作区按 Verify 的 images 作业构建、扫描和跑完旧四组 Compose 后，执行 `python3 scripts/identity_image.py`。需隔离的 Linux Docker 引擎、Trivy 0.77.0 和同一批未过期的漏洞库。本次只在原仓库的标准 Actions 运行镜像实验。

### 数据库与独立进程

1. [IdentityLab](../identity-service/src/test/java/com/nexamall/identity/IdentityLab.java) 和 [镜像脚本](../scripts/identity_image.py) 各自初始化一次性数据库。专库 `identity` 由 `identity_migrate` 拥有。运行角色 `identity_app` 只连接此库。在隔离实例中移除 PUBLIC 的跨库连接和 public 建表权限。请勿在共享数据库上执行实验引导。
2. 对同一可执行 JAR 分别启动迁移和服务进程。通过进程环境注入 `SPRING_DATASOURCE_URL`、`SPRING_DATASOURCE_USERNAME`、`SPRING_DATASOURCE_PASSWORD`。前者使用迁移角色和 `IDENTITY_MODE=migrate`，Flyway 完成 [V1 审计、V2 账号、V3 验证凭据、V4 凭据更新列权限](../identity-service/src/main/resources/db/migration) 后退出。后者只给运行角色，`IDENTITY_MODE=serve` 为默认值，关闭启动时自动迁移。
3. 在每个进程各自的环境中运行 `java -jar` 加 `identity-service/target` 下的 Boot 可执行 JAR 路径。默认只监听 `127.0.0.1:9081`，可用 `IDENTITY_PORT` 改端口。健康请求检查当前角色、库名及审计写权限。测试验证两次跨库连接和九项越权 SQL 被拒绝。
4. 完整收信流程用上述自动化测试复现。`IDENTITY_MAIL_PORT` 只指向同一隔离环境中的 [TestMailbox](../identity-service/src/test/java/com/nexamall/identity/TestMailbox.java)，投递客户端只向回环地址的 `/deliver` POST，禁代理和重定向，204 表示接收成功。默认端口 0 导致投递失败。模拟信箱只有测试进程能读取，无查信接口。持有回环端口的测试接收器和数据库管理者属于受信边界。

## HTTP 合约

`GET /health` 成功返回 `200 OK`。下表的前缀为 `/buyer` 或 `/merchant`，固定为买家或商户负责人，不接受客户端指定的域、角色或店铺。请求体为 `application/x-www-form-urlencoded`，上限 4096 字节，字段必须恰好出现一次。值要做表单编码，地址中的加号应编码为 `%2B`。响应均为纯文本，附服务生成的 `X-Request-Id` 及 `Cache-Control: no-store`。

| POST 后缀 | 字段 | 结果 |
|---|---|---|
| `/register` | email | `202 ACCEPTED`，只给待验证账号申请激活邮件 |
| `/activate` | token、password | `200 OK`，验证成功才写入持有人设置的密码 |
| `/forgot` | email | 已激活、未知、停用、待验证的有效格式请求均走同一队列，正常返回 `202 ACCEPTED` |
| `/reset` | token、password | `200 OK`，只允许仍处于 ACTIVE 的同域账号 |

例如，注册附带 role 会返回 `400 INVALID_REQUEST`，密码太短返回 `400 INVALID_PASSWORD`，重放、跨域或过期返回 `400 INVALID_CREDENTIAL`。`/platform/register` 和员工入口返回 `404 NOT_FOUND`。对已知 POST 路径使用 GET 返回 `405 METHOD_NOT_ALLOWED`。数据库事务异常或找回队列已满可返回 `503 UNAVAILABLE`。受理成功不保证邮件到达。

## 状态与事务

```mermaid
stateDiagram-v2
    [*] --> PENDING : 买家或商户负责人申请
    PENDING --> ACTIVE : 验证邮箱并设置密码
    ACTIVE --> ACTIVE : 重置密码并递增版本
    ACTIVE --> DISABLED : 测试侧停用
    [*] --> AWAITING_BINDING : 平台受控夹具
```

邮箱使用 ASCII 子集，去除首尾空白，保留首次投递拼写。域内按全地址小写判重，保留点号和加号别名。使用 UUID 主键和 `UNIQUE(domain,email_key)`，同一邮箱可分端开户，重复申请不会覆盖已验证密码。商家激活不授予经营权或店铺权限。没有员工邀请、登录、会话、访问令牌、管理员绑定或交易服务接入。

```mermaid
stateDiagram-v2
    [*] --> ISSUED
    ISSUED --> REPLACED : 重发提交
    ISSUED --> FAILED : 模拟投递失败
    ISSUED --> EXPIRED : 校验时已到期
    ISSUED --> EXHAUSTED : 第五次摘要不符
    ISSUED --> USED : 同域同用途一次消费
```

- SecureRandom 生成 32 字节秘密，配合 UUID 定位记录。数据库只留定位信息、SHA-256 摘要及生命周期字段。`IDENTITY_LIFETIME_SECONDS` 默认 900，`IDENTITY_COOLDOWN_SECONDS` 默认 60。到期按数据库时间判定，等于截止时刻也拒绝。错误域或用途不占用原记录的尝试次数。
- 账号行锁串行化申请、重发和消费。部分唯一索引限制每个账号和用途最多一条 ISSUED。获得锁后再次检查凭据。消费、账号状态条件更新、版本递增和成功审计同事务提交。重发提交后旧信即使晚到也无效。
- 参考 [OWASP 找回密码指南](https://cheatsheetseries.owasp.org/cheatsheets/Forgot_Password_Cheat_Sheet.html)，先受理再异步查询。正常响应不区分账号状态。只在事务成功后排队投递。模拟接收器返回 503 时记失败，冷却后可重新申请。队列在内存中，进程中断可能丢失任务。未验证持续过载下的时序差异、全局防滥用或可靠外部投递。
- 密码限制为 15 至 128 个 Unicode 码点，拒绝全空白及 NUL。使用 [Spring Security PasswordEncoder](https://docs.spring.io/spring-security/reference/servlet/authentication/passwords/password-encoder.html) 的 PBKDF2-HMAC-SHA256、16 字节盐和 600,000 次迭代，利用 JDK 提供的算法，参数参考 [OWASP 密码存储指南](https://cheatsheetseries.owasp.org/cheatsheets/Password_Storage_Cheat_Sheet.html)。本机 JVM 限两个逻辑处理器，A.6 预热后的五次编码耗时为 161、174、114、115、120 ms。仅用于参数核对。内部 matches 验证旧密码失效、新密码有效，不对外提供比对接口。

## 并发与失败复盘

| 隔离实验 | 观察与断言 |
|---|---|
| 同域注册 | 四个 HTTP 请求全部收到 202，数据库只有一个账号、一条 REGISTERED |
| 两个独立 JVM | 第三个连接持锁，另一个连接检查 pg_locks，两个运行角色的后端都等待后才解锁。四轮竞争分别得到 REGISTERED、ACTIVATED、REPLACED、RESET 各 1 次 |
| 重发先排队 | 旧信的重置返回 400，密码版本仍为 1，新凭据仍可用。两个进程随后同时使用新凭据，只成功一次，版本为 2 |
| 错域、错用途与到期 | 前两者均不增加本域失败次数。隔离夹具移动数据库时间字段模拟到期和冷却，不改系统时钟 |
| 审计异常 | PostgreSQL 触发器中止事务。注册回滚的账号、挑战和审计均为 0 行，去除故障重试只投递 1 封。重置回滚后旧密码和原凭据仍有效 |
| 提交后丢响应 | 回环代理收到 200，客户端收到 0 字节。重启后拒绝两次重放，重置审计仍为 1，版本为 2 |
| 停用 | 已发出且仍在有效期内的重置凭据被拒。再次请求没有新邮件，密码、状态和版本保持不变 |

[双进程测试](../identity-service/src/test/java/com/nexamall/identity/IdentityRaceIT.java) 验证的是可控锁顺序下的数据库结果，未覆盖任意调度、跨机故障或容量上限。审计只存事件、域、时间、请求和可空的账号标识。应用日志使用请求标识和结果码，未导出身份业务指标和追踪。子进程合并输出检查实际随机秘密和数据库异常。CI 检查测试输出及异常字段中的合成邮箱、凭据格式、密码编码前缀和异常探针。标记匹配不能证明任意未来输入都不会泄露。

本机首次遇到 Windows 行尾导致的格式失败，改为 LF 后通过。PowerShell 会拆分带点的 Maven 参数，定向测试命令已为整个参数加引号。

## 提交与验证

起点 `62070af083e53ea0d7ed2d821a551fdc49c41417`。每次推送后核对了 origin/main。

| 阶段 | 代码 | Verify |
|---|---|---|
| A.1 | [70ae8d1](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/70ae8d114a0f5c2c9d7b1e0dca47d9c7fc7fbfd4) | [50918241763](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50918241763) |
| A.2 | [e6dd1f1](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/e6dd1f182578d354049551e6d3a6219c16cdfcd2) | [50918730777](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50918730777) |
| A.3 | [18a6266](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/18a6266ea650bc7b0f08d051bad490ecf5b51016) | [50919372810](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50919372810) |
| A.4 | [153fafa](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/153fafa0577d88b3e032dcd654e947339599478a) | [50919934017](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50919934017) |
| A.5 | [76ba2cb](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/76ba2cbd83974e8004501f3227d5a9ff5324290f) | [50920297961](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50920297961) |
| A.6 | [0c5ce31](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/0c5ce317ba04a3ec2538b174befb708e49bff65a) | [50921370701](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50921370701) |

六次 Verify 均通过。归档对应 A.6 代码提交 `0c5ce31` 的运行 50921370701，后续文档提交会重新触发 Verify。下列数字可用 [脱敏摘要](evidence/m7-a/summary.json) 复算。

- Java 81 项通过，含原 69 项和身份模块 12 项。Python 116 项通过，含原 110 项和身份镜像门禁 6 项。两套结果均无跳过。扫描此次 Verify 的 5,828 行输出，前述敏感标记匹配 0 行。未将原始日志、测试邮箱、账号 ID 或验证秘密归档。
- 身份模块 JaCoCo 行覆盖 194/217，分支 113/142。仅子进程数据命中 IdentityHttp.handle 的 16 行。五个服务覆盖率报告的 missing 为空。Spotless、SpotBugs、依赖边界及原四组 Compose（m3、m4、single、both）通过。
- 聚合 SBOM 与镜像清单核对 Spring Boot 4.1.3、Spring Security Crypto 7.1.3、identity-service 2.0.0-SNAPSHOT。聚合清单中 MyBatis 与 MyBatis-Plus Core 均为 3.5.19，Flyway Core 12.4.0，PostgreSQL JDBC 42.7.14。
- 镜像本地 ID 为 `sha256:e202bfe6914609187b4620c2e4baf2114205c381ec89fc7064640a219de6a0cf`，133,599,098 字节。数据库使用无外网的网络命名空间，服务共享其回环。在同一镜像上执行四个成功迁移，再以运行角色启动，Java 为 PID 1、UID 10001，零挂载，健康检查 200。
- Trivy 0.77.0 身份镜像报告有 HIGH 11、MEDIUM 150、LOW 5，含 11 个可修复 HIGH。按漏洞、组件、安装版本和修复版本四元组去重，Java 聚合清单与五个镜像合计 15 个 HIGH，全部匹配 [M6-E](evidence/m6-e/summary.json) 的 `0de940d` 基线，新增 0。身份镜像的 HIGH 全部也出现在旧四个镜像中。没有可修复 CRITICAL，无新增豁免。既有 HIGH 仍需升级评估，未验证运行时可达性。
- 复算时从该运行下载 images 和 quality 产物。对 supply 中六份 `*-scan.json` 使用 [assess](../scripts/scan.py) 和 [high_delta](../scripts/identity_image.py)，对照 `gate.high` 中的来源列表。再比对 `identity-gate.json` 的镜像 ID、版本和运行状态，读取覆盖率 `summary.json` 的命中数和总数。镜像 ID 对应该次本地构建，后续重建可能变化。
- 原四服务仍使用独立的构建和交付清单。身份镜像没有加入签名发布、Helm、集群及历史交付演练。本次没有重跑 M6-E 整套故障演练，未发布任何镜像，未启用平台管理员、真实邮件或跨端登录。
