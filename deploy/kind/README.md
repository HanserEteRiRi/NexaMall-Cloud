# 本地四节点实验

仅使用本机 Linux Docker，Windows PowerShell 7 示例。本机后续验证已将 WSL2 限制为 8 核、10 GiB 内存、4 GiB 交换空间。建议在 Windows 预留至少 8 GiB 可用内存，首次运行预留 30 GiB 磁盘。kind 节点共享宿主资源。请先检查 docker context、磁盘、内存及现有集群，避免与 VPN、Pod 网段 10.244.0.0/16、Service 网段 10.96.0.0/16 冲突。

在 PATH 放置 Python 3.12、curl、Docker CLI、kind v0.27.0、kubectl v1.32.2 和 Helm v3.17.3。节点使用 kindest/node v1.32.2 的固定摘要，禁用默认 CNI。脚本校验 Calico v3.29.3 清单 SHA-256 并加载同版本 cni、node、kube-controllers 和 busybox 1.37.0。首次需要访问官方镜像库和 GitHub。

从仓库根目录运行，每次新建使用新名字，同次实验保留该变量。脚本强制使用临时目录下的独立配置和对应上下文。

```powershell
$env:NM_LAB = "nm6b-" + [guid]::NewGuid().ToString("N").Substring(0,8)
$env:NM_LAB
python deploy/kind/cluster.py create
python deploy/kind/cluster.py check
# 完成实验后
python deploy/kind/cluster.py delete
```

检查会读取一次随机 Secret 并直接核验 etcd 密文前缀与明文缺失，随后删除临时命名空间。API Server 通过只读挂载使用每次新生成的 AES-CBC 密钥。不要上传临时目录、导出 Secret 或记录 kubeconfig 内容。本机管理员和 Docker 管理者仍能接触实验数据。

创建后若只中断在安装网络插件，可执行 `python deploy/kind/cluster.py cni` 重试。若在记录四节点归属前失败，保留现场，核对临时目录、Docker 节点标签、容器 ID 与网络归属，禁止套用其他集群配置或全局 prune。正常删除会校验专用配置指纹、节点及网络 ID，复查节点卷，保留宿主镜像缓存。

## 从空集群完成整轮复验

完整入口与分步命令二选一。先按上文准备工具，确认 Docker 为本机 Linux 容器，预先拉取 postgres:17.12、apache/kafka:4.2.2。确认未使用真实业务数据。下面的镜像构建在干净的 main 上运行，与 kind 创建分开，避免叠加资源峰值。镜像与数据库迁移必须来自相同提交，请显式设置 NM_REVISION。不要用其他提交的镜像冒充当前版本。

```powershell
# 从仓库根目录，使用 PowerShell 7.4+
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
.\mvnw.cmd -B -ntp -Psbom -DskipTests package
python scripts/build_images.py
$env:NM_REVISION = git rev-parse HEAD
$env:NM_LAB = "nm6b-" + [guid]::NewGuid().ToString("N").Substring(0,8)
python deploy/kind/accept.py
# 核对卷、命令、重放和账款证据后，仅删除本次集群
python deploy/kind/cluster.py delete
```

accept.py 按序执行创建、加密和网络检查、命名空间与网络隔离、身份检查、改密、分库、持久化、迁移、安装、重复升级、网络验证、交易、退款中断恢复与重放。使用 --install 时在安装、升级和网络复验完成后退出。中断时保留现场，先从输出定位步骤。按需使用下列只读命令。不要在日志里打印完整 Pod 环境、Secret 或 kubeconfig。

```powershell
$config = Join-Path $env:TEMP "$env:NM_LAB\config"
kubectl --kubeconfig $config --context "kind-$env:NM_LAB" -n mall get pods,jobs
kubectl --kubeconfig $config --context "kind-$env:NM_LAB" -n infra get pods,pvc
helm --kubeconfig $config --kube-context "kind-$env:NM_LAB" -n mall list
```

选用本机 WSL2 时可参考本轮配置。此设置会影响当前用户的所有 WSL2 发行版。如需手动调整应先保留原有设置，并在合适的重启窗口生效。脚本不会修改它。

```ini
[wsl2]
memory=10GB
processors=8
swap=4GB
```

## 配置和权限

集群检查通过后首先执行下面的 setup。它先创建 mall、infra，随即安装两个命名空间的双向默认拒绝和必要白名单，成功后才配置身份和凭据。失败立即停止，不可跳过或推迟到安装后。保持策略开启并准备 postgres:17.12 本机镜像。运行 `python deploy/kind/identity.py setup` 后依次执行同一脚本的 `check`、`rotate`。setup 重跑保留凭据，check 以各 ServiceAccount 的身份和组实际访问 API，rotate 仅限持久化数据库初始化前。它使用独立临时 PostgreSQL、库存运行账号及其真实 Secret，强制 TCP 使用 SCRAM，验证轮换后重新登录，最后删除临时实例。

Secret 由部署端写入，业务配置来自 mall 的各服务 ConfigMap。运行账号无需直接读取 API。修改 Secret 不会更新已启动进程的环境变量或已有数据库连接。持久库轮换需协调数据库改密与 Secret 更新，滚动重建相关 Pod，让连接池使用新凭据重新连接，核对就绪后再结束旧连接。一次性命令使用新 Job。不要对已部署的持久库执行临时轮换实验。

## 持久化与迁移

需本地 JDK 25，先用 Maven Wrapper 构建项目以缓存 Flyway 12.4.0。在同一干净提交运行 `python scripts/build_images.py` 构建四个镜像并设置 `$env:NM_REVISION = git rev-parse HEAD`。脚本校验构建 revision、服务名和 USER，并以节点容器运行时报告的镜像 ID 对照本机 Docker ID。ID 不代表仓库 manifest 摘要。须保留本次干净提交生成的四份 target/images 构建记录。冷装先核查 git HEAD、显式 NM_REVISION、记录与 Docker 实际 ID，升级与迁移还核对各可调度节点的镜像。直接渲染模板时也必须显式传入 --set-string revision=<40 位提交号>。

```powershell
# 先在本机准备 postgres:17.12 和 apache/kafka:4.2.2
Push-Location deploy/kind
python -c "from lab import load_images; load_images('postgres:17.12', 'apache/kafka:4.2.2')"
python database.py
python broker.py
python migrate.py load
python migrate.py check
Pop-Location
```

任一步非零退出都应停止后续安装。镜像按批导出到临时文件，再逐节点导入。业务镜像只传给 worker。Windows 可用内存低于 8 GiB 阻止新传输，传输中低于 5 GiB 或超时终止客户端，恢复后重跑会跳过已验证的节点。不会自动更改用户 WSL 配置。

PostgreSQL 与 Kafka 使用 standard 本地 RWO 卷，只能在原节点恢复。重建 Pod 保留卷，删集群会删除数据。Kafka 的 KRaft 元数据与日志同卷，控制器 9093 仅绑定回环。初始化按服务分库，Job 结束清理临时凭据。独立迁移 Job 使用部署时编译的小型入口和对应镜像内原版 Flyway、驱动及 SQL，成功后对运行角色授予业务表 DML，排除历史表。check 特意运行一次失败的 V999，要求错误是除零且重试后历史一致。权限测试在回滚事务中插入并读取数据。

## 服务安装和生命周期检查

执行 `python deploy/kind/releases.py install`，再执行 `python deploy/kind/releases.py check`。入口固定本次集群和 mall 命名空间，使用 Helm 3.17.3。deploy/chart 为每个服务创建独立 Release，复用 charts/common。pre-install、pre-upgrade 的独立 Job 必须迁移成功才继续。普通配置、身份、Secret 在安装前准备，Release 只保存引用。业务进程关闭自动迁移，使用非 root 只读根文件系统和独立 /tmp。

库存 9090、支付 9091、渠道 9092 只使用集群内短域名和 ClusterIP。三种 TCP 探针仅测本地监听，业务正确性由跨服务场景验证。check 重复升级四个 Release，单独滚动更新支付，再临时将渠道就绪端口改为 1，确认移出端点且未引起其他服务重启，最后恢复。故障用例包含非法动作和 1 秒超时，预期各留一个 Failed Job。若手动中断故障验证，先检查 Deployment 的就绪端口并恢复为 9092。

交易、支付发布、渠道回调通过各自 Release 的 ConfigMap 提供 Job 模板。由 releases.command 显式传入 action 与业务键，创建唯一 Job 并核对终态、退出码和日志。默认 150 秒期限，零重试，禁止在参数中放凭据。显式模式的交易 API 和 Worker 副本数均为零。

## 网络与跨店场景

`python deploy/kind/network.py` 仅以临时客户端复验 setup 已安装的策略。验证账号模拟相应标签，未就绪的测试 Pod 不参与服务转发。NetworkPolicy 根据 Pod 标签和命名空间匹配，须配合禁止业务账号创建或修改 Pod 的 RBAC。每条输出包含来源、目的 DNS、端口、预期和实际结果。探针来自节点，未为其开放跨工作负载入口。

| 来源 | 允许的 TCP 目标（另按需允许到 CoreDNS 的 TCP/UDP 53） |
| --- | --- |
| 交易命令 | PostgreSQL 5432、库存 9090、支付 9091、Kafka 9092 |
| 支付监听 / 发布 | 各自数据库，监听可访问渠道 9092，发布可访问 Kafka 9092 |
| 渠道监听 / 回调 | 各自数据库，仅回调命令可访问支付 9091 |
| 库存监听、迁移、建库、运行账号权限测试 | PostgreSQL 5432 |
| 主题初始化、Kafka 自连 | Kafka 9092 |
| 两命名空间普通验证来源 | 仅 DNS |

在全新隔离库运行 `python deploy/kind/scenario.py begin finish replay`。只由测试端在数据库 Pod 内初始化四行库存和只读核对，业务操作通过 Release 的命令模板完成。begin 在渠道完成退款而通知尚未发送时停止，验证未回补且退款额度保留。finish 通知、发布、消费和逐行回补。replay 重放退款键并将本实验的两个专用消费者组回退到最早位点，逐条核对 DUPLICATE，再核对账款、库存、消息数与位点。仅需读取结果时使用 verify。已存在交易时禁止再执行 begin。

## 原卷恢复与扫描

`python deploy/kind/recover.py pending` 用于 begin 后、finish 前的暂停点。对于已经完成的同一笔交易，使用 `python deploy/kind/recover.py complete`。二者都先记录交易、库存、渠道、支付事件、PostgreSQL 系统标识、Kafka 集群标识、三个分区末端和消费组位点。每次只删除一个有状态 Pod，分别对比新旧 Pod UID、PVC UID、PV 和节点，再逐个替换无状态服务。恢复后 pending 需显式执行 finish 和 replay，脚本不部署后台恢复程序。单机节点丢失、跨机恢复和多副本故障未测。

本机使用 Trivy 0.77.0。在四个业务镜像已加载、集群尚未删除时，先执行 Maven SBOM 构建，再分别运行 `trivy image --download-db-only`、`trivy image --download-java-db-only`、`python deploy/kind/recheck.py`。复用现有 scripts/scan.py 阻断规则，四个应用镜像按实际 revision 和 ID 与三个工作节点逐一核对，结果写入忽略的 target/kind-scan，与原有 target/images 隔离。扫描范围不包含 kind 节点或外部基础设施镜像。GitHub Verify 运行离线单测、Maven、镜像扫描和四组 Compose。单独的 Kind acceptance 手动工作流仅在 GitHub 托管标准 Linux runner 上用一个控制平面兼工作节点执行冷安装、升级、网络检查及常驻实验。该拓扑不能证明跨节点行为。

## 资源预检与离线检查

在仓库根目录先执行 `python -m unittest discover -s deploy/kind`。设置 NM_LAB 后，进入 deploy/kind 执行 `python -c "import lab; lab.preflight(cold=True)"`。Windows 直接检查 Docker Desktop 的 VHDX 所在磁盘，不启动引擎。使用前确认临时目录及项目盘分别至少 5 GiB、四节点 Docker 数据盘至少 30 GiB、可用内存至少 8 GiB。单节点托管 runner 在准备镜像后至少需要 14 GiB 数据盘余量。检查不足时停止，保留用户文件和个人 Docker 资源。

## 常驻实验

先用 `gh workflow run workers.yml --ref main` 按顺序运行四个进程级场景。成功后用 `gh workflow run kind.yml --ref main` 一次复现集群自动接管。用 `gh run list --workflow kind.yml` 定位任务，`gh run view <运行号> --log` 核对证据。两项都在标准 Linux runner 本地构建，镜像不发布。工作流按运行的 Git SHA 检查镜像。单节点拓扑只能验证进程、Pod、网络和应用恢复。

在满足内存和磁盘预检的本机，可按上文准备同版镜像、专用 NM_LAB 和 NM_REVISION。在空环境按次序运行下列命令，任何一步失败立即停止，检查后按名称清理本次独立实验。每轮用新集群，不能接着显式样例的非空数据库运行。

```powershell
python deploy/kind/accept.py --install
python deploy/kind/balance.py
python deploy/kind/takeover.py
python deploy/kind/cluster.py delete
```

- 安装前先建默认拒绝与白名单。trade-api 可访问本库、库存和支付，trade-worker 还可访问 Kafka，payment-worker 只访问本库和 Kafka。各用独立 ServiceAccount、Secret 和数据库角色。API 不可领取后台任务，支付 Worker 仅访问支付 Outbox。四个旧 Release 与命令 Job 仍可独立运行。
- trade Release 的 api.replicas、worker.replicas 和 payment 的 worker.replicas 默认 0。按角色配置 poolSize、resources 和 graceSeconds。trade.worker.tasks 默认 due,publish,notice,results,check,refund,resume。测试通过 mall 内 client/test 标签的探针访问 trade-api:9080，禁止外部暴露。POST 表单为 /submit 的 buyer、key、items，/query 的 buyer、key，/pay 另带 payment-key，/refund 另带 shop、refund-key。订单默认 900 秒，低频复查默认 300 秒。
- 分流阶段仅一个交易 API，库存从二到四，再退出一个和滚动更新。只读 /probe 在实验模式每组调用 12 次 Find。按 trace 关联 EndpointSlice、Pod 地址和服务端日志，readyUTC/first_s 以 Pod 的 Ready 转换时刻为基准，时间戳精度及采样间隔影响数值。headless 输出最后一组各实例计数以及过渡期累计调用和错误，ClusterIP 输出对应对照。随后缩回一个库存副本再启用 Worker。
- 强杀阶段启动两个交易 Worker。仅在 local 和 armed-restocked 模式下以专属 Pod 临时文件启用断点。模拟渠道完成 19,500 日元付款和 7,500 日元退款，省略退款通知。脚本观察到 B 店 SKU 87 回补已提交、交易明细 PENDING 后解除备用实例断点，校验集群、Pod UID 和容器标识，向持有者发送 SIGKILL，验证退出 137 并删除该故障 Pod。Deployment 补足副本，数据库到期租约允许不同实例自动接手。此后只读核验原明细、账款、库存与消费位点，不调用推进命令。工作流退出时只清理所属集群、网络与卷。
