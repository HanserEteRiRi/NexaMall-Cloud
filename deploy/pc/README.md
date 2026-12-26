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
