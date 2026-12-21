# 本地四节点实验

仅使用本机 Linux Docker，Windows PowerShell 7 示例。预留 8 核、12 GiB 可用内存和约 25 GiB 磁盘，Docker Desktop 实测分配上限 24 核、约 25 GiB。kind 节点共享宿主资源。请先检查 docker context、磁盘、内存及现有集群，避免与 VPN、Pod 网段 10.244.0.0/16、Service 网段 10.96.0.0/16 冲突。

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

## 配置和权限

先准备 postgres:17.12 本机镜像。运行 `python deploy/kind/identity.py setup` 后依次执行同一脚本的 `check`、`rotate`。setup 重跑保留凭据，check 以各 ServiceAccount 的身份和组实际访问 API，rotate 仅限持久化数据库初始化前。它使用独立临时 PostgreSQL、库存运行账号及其真实 Secret，强制 TCP 使用 SCRAM，验证轮换后重新登录，最后删除临时实例。

Secret 由部署端写入，业务配置来自 mall 的各服务 ConfigMap。运行账号无需直接读取 API。修改 Secret 不会更新已启动进程的环境变量或已有数据库连接。持久库轮换需协调数据库改密与 Secret 更新，滚动重建相关 Pod，让连接池使用新凭据重新连接，核对就绪后再结束旧连接。一次性命令使用新 Job。不要对已部署的持久库执行临时轮换实验。
