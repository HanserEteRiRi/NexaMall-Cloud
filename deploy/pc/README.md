# 三端服务包

`manifest.py` 按进程生成非秘密配置。四个 Java 入口用 `PcNetwork` 校验显式的 `NM_PC_NETWORK=isolated`。未选时沿用本地回环、测试随机端口与原业务模式。本地 BrowserLab 显式选择网关 9082，托管浏览器使用 9080。禁止在 Windows 占用现有 9080。

|进程|仅允许的来源与端口|运行账号|CPU / 内存上限|
|---|---|---|---|
|identity|浏览器 9081，gateway 9441 状态，trade 9442 和 merchant 9443 各自 gRPC|identity_app|1 / 512 MiB|
|gateway|浏览器 9080|无库|1 / 512 MiB|
|merchant|gateway 9444|merchant_app|1 / 512 MiB|
|trade|gateway 9445|trade_reader|1 / 512 MiB|
|buyer-pc、merchant-pc、platform-pc|浏览器分别 9101、9102、9103|无库|各 0.25 / 128 MiB|

浏览器固定使用 HTTP 127.0.0.1 和表中端口。发行方和身份页同源 9081，三端回调各自精确匹配 /callback。内部目标为角色名加 .pc.svc.cluster.local，服务间以独立角色证书互认。网关的 IDENTITY_PORT 专指 9441，身份进程的同名变量只表示 9081。备用订单路由预留 9446，默认不启用。身份和商户各自向本网络空间的回环 9600 交付模拟邮件。三个数据库独立，postgres.pc.svc.cluster.local:5432 按角色名分库。密码、签名与包装密钥、证书目录由临时实验夹具分别注入。迁移只用各库 *_migrate。

原 Dockerfile 仅复制 .dockerignore 允许的构建输入。原四服务的 lab、delivery_gate、oci 和历史摘要保持原集合。inventory、payment、channel 只参加原 Compose，trade 复用同一镜像以 TRADE_ROLE=orders 独立运行，禁止携带 local profile 或交易写操作。PC 入口共享受限静态镜像，身份页面由身份进程读取 /pages/account。

从仓库根目录执行 `python -m unittest discover -s deploy/pc` 和 `./mvnw -pl gateway-service -am -Dtest=PcNetworkTest -Dsurefire.failIfNoSpecifiedTests=false test`。

## 初始化次序

1. `database.Databases.create` 只在空的临时 PostgreSQL 上运行，拒绝 PUBLIC 的数据库连接。每库分别创建所有者 *_migrate、*_seed 和表中的运行角色，使用独立随机口令。口令不写入清单。用 `job(db, "migrate")` 的非秘密环境加单库密码启动对应镜像。环境为 IDENTITY_MODE、MERCHANT_MODE 或 TRADE_ROLE=migrate，作业不接收常驻网络参数。
2. `migrate()` 依次校验 Flyway 历史，应用 grants 中的实验授权和交易列权限，检查九个角色。任何一步失败即清除就绪状态，拒绝输出运行凭据。身份 10、商户 11、交易 16 与 d75aa72 一致，离线测试逐个核对该版全部 SQL 路径和内容。交易另可在新库以 PC_PREVIOUS=true 演练 15 升 16。已有数据库不重做 create，不以删除记录修复迁移。
3. `prepare()` 只用于合成夹具。用 identity_seed 和 IDENTITY_MODE=prepare，指定每次实验固定的随机 PC_REVIEWER_ID、PC_BUYER_ID，向共享回环的收件夹具投递一次平台邀请。核对两个主体、域和状态，再以 trade_seed 和 TRADE_ROLE=prepare 准备买家 7 的三行四件快照，以 merchant_seed 授予唯一指定主体审核资格。重复执行沿用同一对 UUID。未经确认的引导邮件不会自动重发，实验需用新的隔离环境重建。
4. 三个运行用户均无引导权限。运行时不注入引导地址、样例主体或迁移口令。身份的签名密钥、包装密钥、服务证书和数据库随同一次实验保留，重启不重新生成。

## 网页和收件

使用 web/package-lock.json 安装后执行 npm run check。托管构建 9080 用 python deploy/pc/pages.py 核对页面引用与 SHA-256。本机 9082 构建只用于本机演练，不能打进 9080 镜像。入口文件为 index.html、带内容散列的 JS 和 CSS，PC 各另含仅供启动核对的 .gateway-origin。跨版本遇到旧入口引用的脚本缺失时，三语提示保留到用户刷新。页面不重放上次写请求。

实验 Inbox 单独运行，身份、商户各在自己的网络空间通过回环 9600 投递。模拟收件只允许 example.invalid 地址。只有夹具自己的 /inbox 内存卷保存待取邮件，take 仅通过受控进程标准输入输出按收件人逐封取走。禁止把输出写到日志或测试产物。收件后若传输中断无法恢复原信，普通流程可按已有冷却规则重新申请。一次性超管引导失败按新实验处理。单副本夹具无跨副本路由或持久恢复保证。
