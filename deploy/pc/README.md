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

## 离线 Helm 与镜像检查

在仓库根目录使用 Helm 3.17.3、Python 3.12 和 PyYAML 6.0.3，运行 `python deploy/pc/render.py`，默认用明确标注的样例摘要执行十次严格 lint 和渲染。target/pc/rendered.json 保存完整脱敏清单。七个常驻 Release、三个迁移 Job 分别使用同名的独立 SA，禁用令牌挂载和 Service 环境变量。迁移走相同服务镜像的不同命令，独立 Secret。核对两个回环收件 sidecar 在内的 12 个容器、探针、资源、网络、TLS 和运行配置。目标地址只接受固定回环仓库和摘要。允许用 --images 读取角色到摘要引用的 JSON 映射，样例值不能用于安装。此步未做签名、部署或集群连通性验证。

部署前置网络结构由 `python deploy/pc/network.py` 生成，pc 命名空间默认拒绝，postgres 仅接受各库用户所在的工作负载。--seed 额外输出临时准备任务允许的连接，完成后撤销。浏览器只通过受控回环转发。探针在容器内检查各自监听端口，不表示完整业务可用。每个服务单副本，重建方式会中断服务。

Verify 的 images 作业按 web 锁文件先构建，PC_ACCOUNT=true 在身份镜像内只放身份入口与 JS、CSS。原七个服务及 Java 扫描通过后，用 `python deploy/pc/aux_images.py` 仅以单个主类源文件和对应静态文件组装两个独立构建上下文。固定两级基础镜像与原 Java 服务相同，检查运行用户和进程、JAR 清单及页面摘要、同一版本扫描库和 SBOM。`--self-test` 可离线验证选取与拒绝规则。

## 临时镜像网络

只在原仓库 GitHub 托管 Linux 的 Verify / images 运行。按 workflow 的先后顺序准备网络、镜像和工具，最后运行 `python3 -u deploy/pc/lab.py`。要求当前提交干净、镜像 ID 与扫描一一对应、至少 4 GiB 可用内存和 2 GiB 剩余空间。使用新建的 internal bridge。五个浏览器监听由 runner 上受限的 TCP 转发器按 Docker 报告的临时地址接入，仅绑定回环，不解析请求。Java 服务只用清单中的内部 DNS。每个收件夹具拥有一个网络空间，其对应的业务进程和身份准备作业加入此空间，各自的文件系统与进程隔离。

在受控新库中先让迁移因冲突失败，再去掉本轮创建的空阻断表并复跑。交易先迁移至 V15，之后三库一起执行完整迁移，并在有数据时再跑一次。跨库检查既检查权限，也实际尝试连接。浏览器直接访问镜像内置的网页，先登录并读取跨店订单，停服与人工重试后仍查同一订单。随后执行入驻、审核、两店、员工入职与撤权，退出买家设备后原配置重启身份和商户，再核对状态。浏览器、网关、服务及数据库相互核对。资源数据仅为带时间的样本，输出 target/pc/lab.json。运行结束关闭转发，仅删除本次随机标签且由本进程记录的容器、匿名卷和网络。禁止上传原始服务日志和收件内容。
