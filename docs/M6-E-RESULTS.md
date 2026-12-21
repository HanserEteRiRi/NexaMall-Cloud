# M6-E 签名交付与故障演练

[完整实验 50896223006](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50896223006) 在 2026-12-21 20:51–22:05 UTC 完成。D 基线为 `a66f98c5ae9f3d6b73e8a6606b7eb24e4d11efb3`，E 候选为 `0de940d2d62b644ef0b49c1529b6ff3b5df531d2`。每版在自己的干净目录中各构建四个应用镜像一次，单节点升级后复用本次候选在第二个四节点集群做停机演练。[独立 Verify](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50896204509) 的镜像另行构建，未作为签名来源。其镜像作业前两次下载 CycloneDX 插件遇到 Maven Central HTTP 429，第三次通过，未调整版本或豁免。

**结果**　11 笔模拟订单各收 19,500 日元一次，B 店各退 7,500 一次，挂账零，A 店 READY、B 店 REFUNDED。每笔确认三行四件，仅回补一件 B 店 SKU 87。单节点 9 单收 175,500、退 67,500、净 108,000，四节点 2 单收 39,000、退 15,000、净 24,000。两次独立初始化按订单数预置可售量，两轮最终 A87、A88、B87、无关店铺的可售/预留分别为 9/0、3/0、2/0、9/0。另有两店提前全退，三行四件、净收零。

## 复现和证据

1. 在原 main 执行 `gh workflow run delivery.yml --ref main`。这会对运行时的 main 重新构建，生成新的摘要和实验密钥。工作流只读，限专用标准 Linux runner，串行组为 `nexamall-experiment`，上限 160 分钟。本机无需启动 Docker 或 WSL。
2. 查看 `gh run list --workflow delivery.yml` 和 `gh run view <运行号>`。下载原实验的完整证据并重算如下。需要 Python 3.12 和 GitHub CLI。新运行请换用对应运行号、提交及尝试序号。

```sh
gh run download 50896223006 -n delivery-0de940d2d62b644ef0b49c1529b6ff3b5df531d2-1 -D target/e-audit
python -B deploy/kind/delivery_report.py target/e-audit
```

3. [原始采样和核账记录](evidence/m6-e/delivery.json)与[复算汇总](evidence/m6-e/summary.json)只精简了 JSON 排版。两份批准清单保留原始字节。完整 SBOM 和扫描明细保存在有期限的 Actions artifact，过期后仍可使用下列命令离线核对故障、逐单账本和采样。重新验证完整文件清单需原 artifact。示例在仓库根目录执行。

```sh
python -B -c "import sys,json,pathlib;sys.path.insert(0,'deploy/kind');import delivery_report as a;p=pathlib.Path('docs/evidence/m6-e');e=json.loads((p/'delivery.json').read_bytes());r=json.loads((p/'summary.json').read_bytes());c={**e['single']['cases'],**e['multi']['cases'],'6':e['single']['upgrade']['rollback']};assert all(a.case(int(i),x)==r['cases'][i] for i,x in c.items());assert all(a.ledger(x['order'],x['order']['totals']['orders'],2 if i=='5' else 9) for i,x in c.items());print('7 cases verified')"
```

## 来源和信任边界

- [D 清单](evidence/m6-e/a66f98c5ae9f3d6b73e8a6606b7eb24e4d11efb3/approved.json) 与 [E 清单](evidence/m6-e/0de940d2d62b644ef0b49c1529b6ff3b5df531d2/approved.json) 包含平台 linux/amd64、构建工具、构建与运行基础镜像固定摘要、测试、运行记录、SBOM 及扫描文件校验值的关联。具体 UID、PID 1 和信号退出码在对应 runtime.json。JDK 25、Maven 3.9.11、Docker 28.0.4、Buildx 0.39.1、Compose 2.38.2、Python 3.12.3。D 和 E 各通过 69 项 Java，Python 分别 55 和 110 项。两版均执行依赖边界、格式、静态检查、独立 JVM 覆盖率、非 root 和原四组 Compose。E [行/分支覆盖原始计数](evidence/m6-e/0de940d2d62b644ef0b49c1529b6ff3b5df531d2/coverage.json) 中交易为 569/1160 行、270/701 分支，仍有未覆盖逻辑。
- 仅批准固定 D 提交或候选 HEAD。普通入口仍要求当前 HEAD。镜像本地配置 ID 与仓库 manifest 的 SHA-256 分开核对。Docker 格式转 OCI 只转换清单媒体类型，配置及层按内容校验。临时 Distribution 2.8.3 只监听 runner 回环，取回 OCI 后直接导入自有节点。containerd 目标摘要、CRI 配置与 repoDigest、Helm 全部镜像、实际 Pod 的 imageID 逐个核对。D 有 4 次节点核对、23 次 Pod 核对，E 有 16 次和 136 次，包含重复观察。
- Cosign v2.6.1 二进制校验值及实验公钥指纹见原始记录 trust。启动时由本次 runner 独立生成密钥并固定公钥指纹。签名绑定服务名、提交和批准清单哈希，验签核对仓库名及 manifest 摘要。未签名、错误密钥、错误服务或提交、清单替换、摘要不符全部拒绝。改指标签在 Helm 之前被拒绝，原端点和四个修订号不变，原支付尝试可重放。关闭公共透明日志，信任范围限本次 runner 和经审查的代码。密钥和仓库已销毁，归档可复核当时的判断和哈希，无法再次对已删除的仓库对象验签。该机制不防御 runner 本身失陷。
- GHCR 仅离线校验固定目标 `ghcr.io/hansereteriri/nexamall-cloud` 和假设权限 contents 读、packages 写。实际工作流仅 contents 读，无 GHCR 上传、公开 Release、生产或真实资金操作。

| 服务 | D 的 OCI manifest SHA-256 | E 的 OCI manifest SHA-256 |
|---|---|---|
| inventory | `e000597e1e7060642832d59e37e27c4e18c1ae4434ef4f8258921842e92e50e4` | `2f73c0006d9118e4102fa8d27c09b0fa53884dd35c8b5d0aaa1d104f7ddd7f2e` |
| trade | `2ed92f0e4d46f6874c8ff0b37febfc0feab8c9844f97c664342a61abfc611e45` | `760b887cadba7fbf1eb4c9532dbd6afdffa19275ac802ce06fb43ce703a89770` |
| payment | `4b77eb3be9209155435844dc4338b5d4039633ff47e1333e22ef9f1cd90dd8ed` | `211de2faf9a8900ce2a62a8030a7f64a9629747e15ffb963c4717c72c1a7cf1a` |
| channel | `d1e452c9fa6b705c5064812b435458125a5ebf6bad920f9c377efeebaf0bda1a` | `a0f82fa95d71ebc8bc97de447e2323cef583b5666153a85587fcaf420a431678` |

## 升级与回滚

支付 V1–V6 的顺序和校验值未变。独立 Job 加入 V7 可空标记，原程序继续读写。V999 除零失败后停止发布，四个修订号仍为 1。回填首次和重试分别写入 1、0 行，回滚后补齐新增数据分别写入 2、0 行，数据库始终保留 V7。

支付独立发布时，其他三项修订号保持 2。已验签候选只将就绪端口改为 1，启动和存活仍使用 9091。Helm 超时配置 55 秒，失败修订 2 自动回退至修订 3。自开始到收到回滚结果 62.671 秒，再等原 Worker 可用 6.698 秒。复核原服务和 Worker 两者的代次、副本与旧摘要后，在途订单重放并结清，旧版完成一笔新订单。随后正常升至修订 4，采到 6 次新旧同时就绪。回滚期间同键 /pay 52/52 成功，P95/P99 为 283.95/465.11 ms。正常升版 15/15 成功，P95/P99 均为 831.81 ms。这是闭环请求，每次返回并观测端点后再间隔 1 秒发送。

## 七类故障

每轮都核对四库的全部模拟业务行和两组消费分区。单节点从旧程序对照开始，正常滚动完成后依次执行 1、2、7、3、4，案例 6 引用实际回滚。四节点先跑正常对照再执行 5。表中探测每 2.5 秒发起一次 POST /probe，独立 ClusterIP 通道每次调用 12 次 Find。七个窗口累计 278 次成功，失败和漏发均为 0。延迟含 kubectl 和网络开销，按成功原始纳秒样本排序取最近秩，未平均分位数。每组样本少于 100，P99 对单个慢请求很敏感。

| 编号与注入点 | 探测成功数 | P95 / P99 毫秒 | 恢复秒 | 最终核账秒 | 交易 / 支付待办峰值 | 最老待办毫秒（交易 / 支付） |
|---|---:|---:|---:|---:|---:|---:|
| 1 首行确认提交后杀进程 | 39 | 375.15 / 438.68 | 52.015 | 71.923 | 3 / 0 | 59835 / 0 |
| 2 领取任务后杀进程 | 39 | 379.94 / 526.24 | 53.378 | 71.595 | 3 / 1 | 58916 / 232 |
| 3 Kafka 停机和 ACK 后中断 | 48 | 323.22 / 330.61 | 80.975 | 96.366 | 1 / 1 | 3358 / 72358 |
| 4 库存副本退出 | 18 | 431.54 / 431.54 | 9.509 | 40.537 | 1 / 1 | 4966 / 146 |
| 5 专属工作节点停机 | 51 | 356.72 / 378.04 | 84.169 | 120.358 | 1 / 0 | 7510 / 0 |
| 6 支付版本无法就绪 | 43 | 482.84 / 718.00 | 69.449 | 106.953 | 1 / 1 | 7812 / 174 |
| 7 回补提交后杀进程 | 40 | 422.02 / 583.70 | 54.037 | 62.517 | 1 / 1 | 58221 / 496 |

- 1、2、7 从观察到退出 137 计时，至接管写回完成。剩余租约、到期至领取、领取至写回分别为 51,799 + 169 + 47、52,728 + 510 + 140、53,896 + 125 + 16 毫秒。发出 SIGKILL 到观察到退出分别有 2,446、2,456、2,578 毫秒的不确定窗口。代次分别从 1 到 2、1 到 2、2 到 3。7 中消息已追平，回补行仍待写回，原回补标识最终只用一次。自然等待租约，未改时间、补单或手动推进。过期执行者拒写仍由 Java 回归覆盖。
- 3 从缩到零开始，27.468 秒时 Kafka 已用原卷和 KRaft 身份恢复。中断期间交易三行四件保持预留，一个 PAID 留在 Outbox。发布重试并在 ACK 后打断写回，分区 2 的位点 6 首次应用、7 判重。恢复栏计至发现 DUPLICATE。支付三分区追平到 8/0/9，通知追平到 4/0/4。
- 4、5 从注入请求计至原客户端重新向两个端点成功分流。存活副本首次完整响应分别在 0.354、1.040 秒，调度补齐分别在 0.359、75.860 秒，双端点分别在 7.509、82.266 秒。5 真正停止 worker3，50.401 秒时观测到节点不可用。原 UID `ebdaabb2-fe0a-4757-a4fc-764fff753f4f` 替换为 worker2 上的 `8f44d7a4-7198-496f-9013-30386f5377d1`。原 API、PostgreSQL、Kafka 身份不变。核账后启动原 worker3 并验证相同节点 UID 恢复 Ready。
- 6 从发起故障升级计至回滚并确认可用。所有最终核账时间都包含后续交易步骤和位点核验。轮询时间为观测上界，节点轮询间隔 1 秒另加查询耗时。探测与队列抓取各自串行，短于 2.5 秒的峰值可能漏采。原始记录含时隙、延迟、时间戳、调度及身份。若回滚自身失败则中止，仅离线验证了该反例。

## 资源、清理和局限

GitHub 标准 ubuntu-24.04，4 CPU，kind 0.27.0、Kubernetes 1.32.2、Helm 3.17.3、Calico 3.29.3、PostgreSQL 17.12、Kafka 4.2.2。单节点和一控制面三工作节点串行。记录点可用内存最低 11.11 GiB，余盘最低 59.10 GiB。两次集群均核查节点、卷、专用网络和临时配置清理。最后复用候选镜像跑 workers、due、takeover、early 四条常驻进程回归，全部通过。

单机多节点未覆盖物理机故障、跨可用区、高可用数据库或多副本 Kafka。未接公共签名日志、外部发布、真实支付或生产环境。D 的观测、伸缩配置和执行入口保持原样，新增暂停点只在指定本地演练模式且有对应标记时启用。未重跑完整 D 伸缩对照。

## 扫描和故障记录

Trivy 0.77.0，沿用可修复 CRITICAL 阻断门槛，两版均无阻断，无新增豁免。两版固定基础镜像相同，可修复 HIGH 清单一致。Java、库存、交易、支付、渠道各为 4、12、15、15、12 条，按漏洞、组件和版本合并后 15 条。全部出现在运行镜像，归 P1 优先评估基础镜像或依赖升级并复扫。没有仅 Java 清单的 P2。本轮未执行依赖升级。

| 漏洞 | 组件 | 已装版本 | 扫描器列出的修复版本 | 来源 | 优先级 |
|---|---|---|---|---|---|
| CVE-2026-102554 | com.google.guava:guava | 33.6.0-android | 33.7.2-android | channel, inventory, java, payment, trade | P1 |
| CVE-2026-106451 | at.yawk.lz4:lz4-java | 1.11.2 | 1.11.4 | java, payment, trade | P1 |
| CVE-2026-108106 | org.xerial.snappy:snappy-java | 1.1.10.7 | 1.1.10.9 | java, payment, trade | P1 |
| CVE-2026-136270 | libc-bin | 2.43-2ubuntu2.7 | 2.43-2ubuntu2.8 | channel, inventory, payment, trade | P1 |
| CVE-2026-136270 | libc-gconv-modules-extra | 2.43-2ubuntu2.7 | 2.43-2ubuntu2.8 | channel, inventory, payment, trade | P1 |
| CVE-2026-136270 | libc6 | 2.43-2ubuntu2.7 | 2.43-2ubuntu2.8 | channel, inventory, payment, trade | P1 |
| CVE-2026-136270 | locales | 2.43-2ubuntu2.7 | 2.43-2ubuntu2.8 | channel, inventory, payment, trade | P1 |
| CVE-2026-150246 | login.defs | 1:4.17.4-2ubuntu3 | 1:4.17.4-2ubuntu3.2 | channel, inventory, payment, trade | P1 |
| CVE-2026-150246 | passwd | 1:4.17.4-2ubuntu3 | 1:4.17.4-2ubuntu3.2 | channel, inventory, payment, trade | P1 |
| CVE-2026-93451 | org.xerial.snappy:snappy-java | 1.1.10.7 | 1.1.10.9 | java, payment, trade | P1 |
| CVE-2026-97044 | stdlib | v1.27.3 | 1.26.12, 1.27.5 | channel, inventory, payment, trade | P1 |
| CVE-2026-97048 | stdlib | v1.27.3 | 1.26.12, 1.27.5 | channel, inventory, payment, trade | P1 |
| CVE-2026-97049 | stdlib | v1.27.3 | 1.26.12, 1.27.5 | channel, inventory, payment, trade | P1 |
| CVE-2026-97050 | stdlib | v1.27.3 | 1.27.5 | channel, inventory, payment, trade | P1 |
| CVE-2026-97053 | stdlib | v1.27.3 | 1.26.12, 1.27.5 | channel, inventory, payment, trade | P1 |

前面三次失败均保留原始 CI 记录。每次修复重新从指定版本构建，未将早期实验结果当作最终轮证据。

1. [50873132356](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50873132356) 仓库接入另一网络后回环连接被拒绝，改用本地逐层校验 OCI 归档。
2. [50880312187](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50880312187) 导入后 CRI 首次查询未找到镜像，改用完整摘要直接登记并等候索引。
3. [50887522225](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50887522225) Helm 返回时原支付 Worker 尚未 Ready，增加独立就绪检查，持续记录同键请求。
