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
