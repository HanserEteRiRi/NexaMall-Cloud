# 单节点观测实验

`gh workflow run kind.yml --ref main -f experiment=baseline` 对比六种角色，`experiment=observe` 冷建独立集群，安装七个观测组件，执行一次正常跨店支付退款。自动删除本次专有集群，保留 14 天实验 JSON。各批次独占实验并发组。仅用标准 Linux runner，预计 4 核、16 GiB 内存、14 GiB 以上初始可用磁盘、每轮 15–25 分钟。业务容器各限 640 MiB，Prometheus 512 MiB，Loki 和 Tempo 各 384 MiB，Collector 192 MiB，Alertmanager 128 MiB，桥接进程 64 MiB。保留 8 GiB 预检、5 GiB 传输停止线和磁盘检查。

[基线原始数据](evidence/d1.json) 来自 [50835740928 第二次运行](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50835740928)。同镜像、资源限制和角色，预热 15 秒，再观察各自约 20 秒。平均核数由 cgroup cpu.stat 增量计算，内存为末次 memory.current，含采样命令开销。开启组在窗口中抓取一次。单次样本受预热、GC、调度影响，不能推算生产容量。

| 角色 | 关闭 / 开启 CPU 毫核 | 关闭 / 开启内存 MiB |
|---|---:|---:|
| channel server | 2.405 / 4.039 | 141.17 / 142.88 |
| inventory server | 2.905 / 4.034 | 169.47 / 178.89 |
| payment server | 2.574 / 3.580 | 160.79 / 142.24 |
| payment worker | 3.317 / 4.846 | 145.50 / 137.64 |
| trade API | 2.175 / 3.360 | 132.61 / 138.59 |
| trade worker | 17.941 / 19.859 | 166.81 / 167.55 |

[Helm 清单与面板导出](../deploy/observe/) 固定版本，运行时记录镜像摘要。Prometheus 每 5 秒抓取、每 2 秒评估，数据保留 2 小时或 256 MB。Loki 24 小时、Tempo 1 小时，受限临时盘随集群销毁。Grafana 只读匿名查看，仅实验内部回环转发。无外部告警、持久令牌或公网地址。

桥接程序每轮读取专属命名空间 Pod 和 Deployment，等 4 秒后重采，20 秒过期。控制端只监听 Pod 自身回环。nm_lab_* 标签限定 service、role。ready 和 replicas 分别为就绪与期望副本数，restarts 为当前 Pod 的累计重启和，替换后可能下降。cpu_limit_cores、memory_limit_bytes 为同模板每个容器限额。scale_changes_total 记录观察期内期望副本数变化次数，首次读取为基线，短时变化可能漏采。JVM 已用内存与容器用量口径不同。其余见[业务指标](LEDGER-METRICS.md)、[Kafka](KAFKA-METRICS.md)和[追踪](TRACE.md)。

从交易面板进入 Loki，按时间与 service_name、nm_role 查找 restock.request 并用 purchase_id 收窄。取结构化字段 trace_id 查看 Tempo，沿同步父子和异步 links 定位事件和实例。脚本经 Grafana API 读取已装载的每个面板，记录查询时间、单位、表达式和实际样本。空结果单独保留。
## 告警与接管

在单独冷建中选择 `experiment=fault`。两组实验均用容器内 promtool 在断网环境校验规则。离线合成样例单独存放，资金或库存异常只在样例中触发。临时实验对照窗口内，可用性与积压持续 1 分钟才告警，金额和库存越界持续 10 秒。回补门槛 6 秒覆盖一轮正常采样，连续 2 秒再触发。按告警名分组，1 秒后本地发送、5 秒更新、5 分钟重复，向专属桥接进程发送恢复通知，无外发目标。规则针对实验，不是生产目标。

在确认支付期间停掉 Collector，库存确认及两店可履约后再恢复。在退款回补已提交、交易结果仍待写回时，按 C.7 强杀实际持有者，保留 30 秒实验租约和默认配置。此后只读取 Kafka 各分区和数据库及解除故障，不调用推进命令。必须在租约到期前读到零积压和 PENDING 并存。接管者的 Pod、代次及明细均须匹配日志。

timeline 中时间均为 Unix 毫秒。支付和退款取同一 PostgreSQL 实例内对应 Outbox 行的创建时刻，库存用首次查到已提交行后的数据库时刻作为上界。强杀取执行前至确认退出码 137 后的交易库时间区间。拆分采用交易库时钟，从确认退出到原租约到期、到期至新领取、领取至成功清租写回。最后一段含 RPC、重复回补校验与本地写回。实际退出可能略早，故另存强杀区间。告警取本地接收器墙钟，只用于事件排序，不参与租约减法。强杀前末批 span 可能未导出，库存行与交易代次为最终凭据。

## 早期实测

[正常组 50839719575](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50839719575) 安装时的 43 个面板都有样本，查询取得 25 条结构化日志和 8 条 trace。核对三条 Reserve 客户端与服务端父子关系和消息发布与消费 link。后续加入重平衡、领取与接管两张面板，改为逐个检查样本。

[故障组 50840679577](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/50840679577) 的 [接收记录和时间线](evidence/d4.json) 可用于复盘。RestockStalled 只有一次触发和一次恢复，指纹一致。在对应时间窗内查找 `{service_name="trade",nm_role="worker"} |= "restock."`，用返回的 purchase_id 及 refund_id 过滤。从 ggnfn 第 3 代的请求与应答可见回补 RPC 已返回，强杀丢失了开放的 span。接手的 52mbz 第 4 代对同一 refund_line_id 重试并写回。库存表只有一行 1 件，交易库同一行 RESTOCKED。接管等待中两个组所有分区均已追平。强杀区间 336 ms，从确认退出到写回 28,297 ms，其中剩余租期 27,239 ms，到期到领取 311 ms，领取到完成 747 ms。Collector 不可用期间付款与两店确认仍然成功。此为单次观测。

## 同一版本全量复现

从原仓库运行 `gh workflow run kind.yml --ref main -f experiment=suite`。实验独占一个免费的标准 ubuntu-24.04 runner，按前面单批预估预留 90–140 分钟，160 分钟超时。每次创建前执行冷建预检。各批复用同一提交的四个应用镜像，重新创建 PostgreSQL、Kafka 和业务数据库。依次测试消费积压、API、故障接管、正常退款、采集基线、原集群回归。每次删除前核对专属 kubeconfig、节点、网络和卷，删除成功才能开始下一项。最后执行原有四个独立进程脚本。原单项手动入口仍可用。

完成后用 `gh run download RUN_ID -D target/lab-download` 取回 lab-suite 开头的目录。运行 `python scripts/lab_report.py 该目录` 可重新生成 summary.json。suite.json 保存提交、应用镜像 ID、节点镜像、Calico 校验值、资源和各批清理标志。baseline、observe、fault、hpa、keda 对应 JSON 提供计数和时间线。进程和原集群回归的逐步断言见 Actions 日志。跨提交输入、缺少回归或清理证据时脚本会失败。故障和正常组使用同一套告警规则。原始报告只包含模拟事件字段，不收集应用请求体、密钥或连接串。
