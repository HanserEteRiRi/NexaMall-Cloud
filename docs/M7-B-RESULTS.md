# M7-B 三端登录、双因素与设备撤销

[身份服务源码](../identity-service/src/main/java/com/nexamall/identity) · [进程测试](../identity-service/src/test/java/com/nexamall/identity) · [脱敏计数](evidence/m7-b/summary.json) · [历史账号模型](M7-A-RESULTS.md)

**同一合成邮箱可以在同一个 Cookie 容器里保持三端会话。** 买家撤销第二台设备后，第一台仍可重新授权。第二台重新登录后重置买家密码，两台买家设备均不能继续授权，商家与平台各有一个有效会话。仅验证隔离环境中的身份服务，交易服务仍使用原实验入口。

## 复现

下列命令对应 B 归档提交 aab219e。当前主分支的身份模块增加了跨进程测试，必须先打包交易和网关，使用 [M7-C 复验命令](M7-C-RESULTS.md#复验)。

在普通用户下使用 Java 25、Maven Wrapper 3.9.11 与 Python 3。Windows PowerShell 在仓库根目录执行以下命令。首行是完整身份模块回归，第二行可单独运行并发与恢复场景。测试使用独立 Java 进程与临时 PostgreSQL 17.12，需要回环端口 9101 至 9103 可用。请串行运行，避免回调端口冲突。

```powershell
.\mvnw.cmd -B -ntp -pl identity-service -Pcoverage clean verify
.\mvnw.cmd -B -ntp -pl identity-service -Pcoverage "-Dit.test=JourneyIT,CompeteIT,CommitOrderIT,LostTokenIT" verify
python -B -m unittest discover -s deploy/kind
```

全量构建和镜像检查按 [Verify](../.github/workflows/verify.yml) 两个作业复现。`scripts/check_tests.py` 在全仓 clean verify 之后执行。此次重负载在原仓库标准托管环境运行，本机 Docker 和 WSL 保持关闭。临时模拟收件器与密钥由 [IdentityLab](../identity-service/src/test/java/com/nexamall/identity/IdentityLab.java) 和测试夹具创建，端口、私钥与数据库凭据无需写进项目。

### 启动边界

- 单一 Spring Boot 4.1.3 Servlet 服务，使用 Spring Security 7.1.3 的[授权服务器配置](https://docs.spring.io/spring-security/reference/servlet/oauth2/authorization-server/configuration-model.html)。原 JDK 服务监听已移除。默认只绑定 `127.0.0.1:9081`。受信 issuer 为 `http://127.0.0.1:9081`，独立进程测试使用动态端口作为传输地址，始终核对固定 issuer，忽略代理转发头。
- [Flyway](../identity-service/src/main/resources/db/migration) 使用 `IDENTITY_MODE=migrate` 和专库所有者 identity_migrate。V5 至 V9 依次增加客户端、登录、动态因素、授权与撤销。正常服务进程只使用 identity_app。空库、从 V4 升级和重复迁移均有测试，旧账号、已验证密码和审计保留。运行账号不能改客户端清单。
- 服务进程由外部环境注入 `IDENTITY_SIGNING_KEY`（Base64 编码的 RSA PKCS#8，至少 2048 位）和 `IDENTITY_WRAP_KEY`（32 字节随机值的 Base64）。部署实例共享密钥，数据库记录组合指纹，缺失或与首次绑定不符时拒绝就绪。测试以首次初始化的隔离环境为信任起点，未实现密钥轮换或丢失恢复。
- 首次部署可通过 `IDENTITY_BOOTSTRAP_EMAIL` 指定受控管理员的合成邮箱，`IDENTITY_MAIL_PORT` 指向隔离测试接收器。唯一索引与冲突不更新保护并发启动。首封邀请过期或丢失需要受控恢复，重复启动不会轮换邀请或重设账号。测试没有使用真实邮箱、SMTP、默认管理员密码或长期生产密钥。
- 浏览器写操作先 `GET /csrf`，保留 Cookie，将响应正文放入 `X-XSRF-TOKEN`。使用表单编码，拒绝跨站来源和不匹配的 Host。旧八个 A 路径仅在没有 Cookie、Origin 与 Sec-Fetch-Site 的回环客户端中兼容无 CSRF 头调用。协议端点独立检查 PKCE、精确回调和参数。测试回调使用独立无 Cookie 传输。浏览器 Cookie 不按端口隔离，回环上的所有相关进程都必须受信。非实验部署需独立受信源、HTTPS、Secure Cookie 和相应的跨源策略，本段未验证。

## 登录和授权

| 入口 | 公开客户端 | 精确回调 | 要求的 scope | 访问令牌 audience |
|---|---|---|---|---|
| buyer | buyer-pc | `http://127.0.0.1:9101/callback` | openid buyer.read | buyer-api |
| merchant | merchant-pc | `http://127.0.0.1:9102/callback` | openid merchant.read | merchant-api |
| platform | platform-pc | `http://127.0.0.1:9103/callback` | openid platform.read | platform-api |

```mermaid
sequenceDiagram
    participant C as PC 客户端
    participant I as 身份服务
    participant P as PostgreSQL
    C->>I: 选定入口，密码或邮箱登录码
    I->>P: 锁定本域账号，检查状态与冷却
    opt 已启用或强制开启双因素
        I-->>C: 202 待验证票据
        C->>I: 票据与动态码
        I->>P: 原子消费票据并更新最后成功时间步
    end
    I-->>C: 本域 HttpOnly 会话 Cookie
    C->>I: GET /oauth2/authorize，state、nonce 和 S256 挑战
    I->>P: 核对本端会话，存授权码摘要
    I-->>C: 302 到登记回调
    C->>C: 校验回调和 state
    C->>I: POST /oauth2/token，授权码与 verifier
    I->>P: 再验会话，条件兑换并写审计
    I-->>C: 访问令牌和 ID Token
    C->>C: 检查公钥、签名、用途、目标和 nonce
```

表单路径以 `/auth/{入口}/` 开头。`password` 接收 email 和 password。未知、待验证、停用与错误密码均返回 401 DENIED。连续失败 5 次后本域账号冷却 120 秒，成功后清零。买家和商家还可向 `mail` 提交 email，拿到独立的流程号，再向 `code` 提交 flow 和 code。登录码为 8 位随机数，使用 Spring Security PBKDF2 存储，有效 180 秒、重发间隔 60 秒、最多 5 次尝试。激活、找回、邀请与登录分别校验用途和状态。

```mermaid
stateDiagram-v2
    [*] --> Awaiting : 受控平台邀请
    Awaiting --> Verified : 邮箱凭据与本人设置密码
    Verified --> Active : 首验 TOTP
    [*] --> Active : 买家或商家完成激活
    Active --> Partial : 第一因素通过且要求 TOTP
    Partial --> Session : 120 秒内通过第二因素
    Active --> Session : 未开启可选因素且登录通过
    Session --> Session : 会话有效时重新授权
    Session --> Ended : 注销、撤销、过期、停用或凭据版本变化
```

- 最近 5 分钟内通过密码和 TOTP 登录的超级管理员才可调用平台 `invite`。受邀人用 `accept` 验证邮箱并设置密码，完成绑定前仍为 AWAITING_BINDING。平台仅支持密码第一因素。平台 `forgot` 与 `reset` 维持 TOTP，不能激活待绑定账号。
- `enroll` 重新验证邮箱、密码，返回一次绑定所需的种子，待绑定窗口 5 分钟。`bind` 再次验证身份与动态码。种子用 AES-GCM 加密并绑定账号。`totp` 接受 ticket 和 otp。使用 [java-otp](https://github.com/jchambers/java-otp) 1.0.0，按 [RFC 6238](https://www.rfc-editor.org/rfc/rfc6238.html) 的 SHA-1 向量验证 6 位输出，步长 30 秒，接受前后各一步，成功步必须严格递增。买家和商家换绑需凭密码与原动态码执行 `disable` 后重新绑定，旧会话撤销。平台禁止关闭，丢失因素时拒绝访问。
- 参考 [RFC 9700](https://www.rfc-editor.org/rfc/rfc9700.html)，三端均为公开客户端，使用授权码和 S256。授权码 60 秒有效。禁用动态注册、密码授权、隐式授权和刷新令牌。通过尚有效的服务端会话重新授权续期，需要再走一次回调，浏览器无需保存长期刷新秘密。发现文档 `/.well-known/openid-configuration`，公钥 `/oauth2/jwks`。测试客户端验证 state 和 nonce，授权服务器检查格式、回调、域、客户端、scope 及 PKCE 证明。
- 两类令牌均由服务签名，包含 kid、签发方、目标、账号 UUID、domain、amr、sid、ver、token_use 和时间。ID Token 目标为客户端，只用于认证。访问令牌目标为本域 API，不包含商户或店铺权限。仅持久化授权码和访问令牌的摘要。

## 设备和在线校验

`GET devices` 查询本端活动设备，`GET history` 查看最近 100 条成功登录记录。`POST label` 只修改显示名。`POST revoke` 接收另一设备的 id，限定同一域内同一账号。`POST logout` 注销当前设备。会话 Cookie 按域分开，HttpOnly、SameSite=Strict。空闲 30 分钟、绝对 8 小时，重新授权成功更新活动时间，单纯访问资源不延长会话。

在线核对使用 `GET /auth/{入口}/resource`，以 Bearer 头传入访问令牌。验证签名、kid、issuer、audience、期限、用途、域与 scope，再核对会话、账号、版本及已兑换令牌摘要。有效返回 200 OK，拒绝返回 401 DENIED，存储异常不放行。撤销事务已提交后重新检查会被拒绝。**仅做离线验签时，已签发 JWT 在剩余有效期内仍可能被接受，最长约 300 秒。** 未在网关或交易服务实施此检查。

## 故障证据与修复

| 场景 | 断言和结果 |
|---|---|
| LoginIT 与 FactorIT | 两个服务进程交替失败触发同域冷却。另一端登录成功。密码和邮箱码只能换取待验证票据，绑定、票据消费与时间步防重放均验证 |
| AdminIT | 两个进程同时引导只创建一位超级管理员，过期的下级邀请拒绝，受权重发可完成绑定。普通管理员无邀请权。找回密码后仍需原第二因素 |
| KeyIT 与 ProtocolIT | 相同密钥重启后公钥一致，空签名密钥和不匹配包装密钥均未就绪。真实回调成功。拒绝错误客户端、错误域、缺参数、回调偏移、plain、错误 verifier 和重复兑换 |
| DeviceIT 与 JourneyIT | 一台设备撤销后离线验证成功 1，在线成功 0。未兑换码失效，另一台可续期。三域同一 Cookie 容器，重置后活动会话数分别为 0、1、1 |
| CompeteIT | 两个独立 JVM 和第三个持锁连接，通过 pg_locks 确认两个等待者。三对竞争分别提交一次邮箱码、一次 TOTP、一次授权码兑换。重启后三种重放均拒绝，两个合法会话可用 |
| CommitOrderIT | 两次受控先后顺序，撤销先提交则重新授权成功 0，重置先提交则旧密码登录成功 0。新密码登录 1 |
| LostTokenIT | 回环代理收到 200 后断开，客户端收到 0 字节。重启后拒绝再次兑换，数据库只有 1 条 TOKEN 审计和 1 份访问令牌摘要 |

初次 CSRF 拒绝因错误转发返回 404，改成直接返回 403。第一次 ID Token 兑换在 JwtGenerator 获取认证时间时失败。恢复 Spring Security 的 FactorGrantedAuthority 时使用登录会话的实际建立时间，避免把续期时间用作重新认证时间。静态检查提示空值风险后，补齐密钥指纹和协议字段检查。旧镜像测试夹具仅模拟 3 条成功迁移，现要求至少 9 条，并增加缺 V9 时不会启动服务的测试。

## 提交与复算

起点 `9d3ce1e3d070a99e51fd034354debb4261fc1263`。每步提交并核对 origin/main。以下记录对应代码提交，最终文档和脱敏归档另行提交。

| 步骤 | 提交 | Verify |
|---|---|---|
| B.1 | [efc7eb3](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/efc7eb3b2cdabef5ba46751de7a4b525fa3fac81) | [50927309082](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50927309082) |
| B.2 | [b9a34e3](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/b9a34e398e254d53a3599f3da778686e99e5a34d) | [50927977330](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50927977330) |
| B.3 | [081f5ee](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/081f5ee8ef2a6953076b10e4eb990f151d1a740d) | [50928881954](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50928881954) |
| B.4 | [84e5cb3](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/84e5cb3d178c51066f43a30a3edd9e5d255e1219) | [50930116299](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50930116299) |
| B.5 | [a59dc09](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/a59dc09d2f76ef1adc6d6c49fe529a72306ae386) | [50930665849](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50930665849) |
| B.6 | [0ee815f](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/0ee815fd91fadf9cf3c10ea7c7193bc7c00d22dc) | [50931212990](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50931212990) |
| B.7 | [ac762ca](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/ac762ca08898a1ed8be3d06bdc5b35e7454052ce) | [50931736786](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50931736786) |
| B.7 修复 | [a28dadc](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/a28dadcc4478b00941cdf29c12416e32b5f8bb5f) | [50934208002](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50934208002) |

B.6 的首次托管质量检查在 CommitOrderIT 与 CompeteIT 等待锁时超时。测试接收器收信早于后台投递审计提交。审计外键检查也可能进入账号锁队列，原观察器统计的是全部 identity_app 等待者。现先确认该次 MAIL_DELIVERED 审计可见，再获取锁并等待两个竞争者。没有加长等待时间或减少竞争断言。故障当时没有数据库锁快照，无法从 CI 日志独立还原当时每条等待语句。

B.7 收紧 CSRF 兼容路径后，原本不存在的平台注册、员工注册和旧平台重置请求提前返回了 403。托管 AccountsIT 和 CredentialsIT 检出回归。修复后由拒绝处理器区分未开放路径和受保护接口，前者保持 404，后者缺少 CSRF 证明仍返回 403。上述两次 Verify 的镜像作业均通过，质量作业失败。保留原结果，以修复版的全量实测验收。

### 修复版实测

[Verify 50934208002](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50934208002) 对应 `a28dadc`，质量和镜像作业均成功。前五步的 Verify 均通过。

- Java 99 项通过，原 81 加 18。身份模块 30 项，含单测 4 和集成测试 26。Python 117 项通过，原 116 加缺失迁移检查 1 项。无跳过。Spotless、SpotBugs、依赖边界与 m3、m4、single、both 四组 Compose 均通过。
- 身份模块 JaCoCo 行覆盖 682/736（92.7%），分支覆盖 406/533（76.2%）。独立进程 IdentityHttp.handle 命中 12 行。五个服务的 missing 为空。子进程输出检查实际合成凭据，Verify 的 6,753 行日志中匹配所查敏感标记 0 行。该检查只覆盖已定义的模式。
- 身份镜像 146,244,822 字节，PID 1 为 Java，UID 10001，无挂载，9 个迁移成功，健康 200。镜像清单与聚合 SBOM 核对授权服务器 7.1.3、Nimbus JOSE JWT 10.9.1、java-otp 1.0.0。
- Trivy 0.77.0 的六份报告合计 15 个去重 HIGH，M7-A 以外 0 项。身份镜像 HIGH 11、MEDIUM 150、LOW 5。可修复 CRITICAL 为 0。仍有 11 项可修复 HIGH，未改变阈值或新增豁免。待对基础镜像和相关依赖升级后复扫，未验证既有漏洞在此场景中的可达性。

### 如何复算

在干净的代码版工作区下载 Verify 的 images 与 quality 两份产物到忽略目录，保留下载后的子目录。以下命令只读这些产物和历史基线。`coverage` 中每对数字依次是命中数和总数。

```sh
gh run download 50934208002 --dir target/m7b
python -B -c "import sys,pathlib;sys.path.insert(0,'scripts');import identity_image as g;p=pathlib.Path('target/m7b');d=next(p.rglob('identity-gate.json')).parent;r={k:g.read(d/(k+'-scan.json')) for k in (*g.SERVICES,'java','identity')};a=g.read(d/'identity-gate.json');assert all(g.assess(v,k!='java')==a[k] for k,v in r.items());h=g.high_delta(r);assert h==a['high'];print(len(h),sum(not v['in_m7_a'] for v in h),a['runtime'],g.read(next(p.rglob('summary.json')))['identity'])"
```

[归档](evidence/m7-b/summary.json)包含各份报告 SHA-256、镜像本地 ID、构建基础镜像摘要、版本、扫描库时间和各发现的来源。HIGH 按漏洞、组件、安装版本、修复版本四元组对照 [M7-A](evidence/m7-a/summary.json)。同一个发现可以出现在多份报告里。原始 CI 日志、凭据和会话内容都未归档。重建可能改变镜像 ID，扫描库变化也可能改变结果。

### 验证边界

使用合成账号、临时数据库和 HTTP 客户端的 Cookie 容器。回调经真实 TCP，未运行图形浏览器，未验证浏览器自动填充、跨站部署或公网安全。模拟投递队列仍可能因进程退出丢信。限流为域内账号粒度，未覆盖全局反滥用、持续过载、任意网络分区或多机时钟漂移。保留旧四服务交付清单，没有重跑集群故障、镜像签名和回滚演练。未实现权限网关、商户经营授权、完整页面、人工恢复或生产密钥托管。
