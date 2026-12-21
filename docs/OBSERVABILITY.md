# 隔离实验的观测口径

## D.1 基线

运行 `gh workflow run kind.yml --ref main -f experiment=baseline`，在该次运行的 lab-baseline-<SHA> 工件查看 baseline.json。保留默认的 recovery 实验。只在隔离环境测试，先核对工作流的 SHA。使用单节点 kind，四个 Java 镜像和六种常驻角色，PostgreSQL 和 Kafka 各一份。应用容器 CPU 上限各 1 至 2 核、内存各 512 至 640 MiB，合计上限不足 4 GiB。单节点另预留 4 GiB 给基础设施与控制面，冷启动磁盘至少 14 GiB，预计 10 至 20 分钟。该估算不代表实测峰值。Windows 冷建仍需 30 GiB。可用内存不足 8 GiB 不启动，镜像传输时不足 5 GiB 中止。

显式启用 Helm `metrics.enabled=true` 才会在容器额外监听 TCP 9464。只有 observe 名称空间下 app=prometheus 的采集 Pod 获准访问。仅支持 GET /actuator/health 和 /actuator/prometheus。前者使用 Actuator 的聚合健康状态，后者导出 Micrometer 注册表。业务入口和管理入口分开。不开启通用管理 Web 服务。一次性 Job 不设置这些参数。

| 指标族 | 类型和单位 | 标签（除 service 和 role） | 来源 |
| --- | --- | --- | --- |
| /actuator/health | UP 或 DOWN | 无 | Actuator HealthEndpoint |
| jvm_memory_used_bytes、jvm_memory_max_bytes | Gauge，字节 | area、id | JVM 内存池 |
| jvm_threads_live_threads | Gauge，线程 | 无 | JVM 线程 MXBean |
| jvm_gc_pause_seconds | Timer，秒与次数 | action、cause、gc | JVM GC 通知 |
| process_cpu_usage、process_cpu_time_ns | Gauge 比例、累计纳秒 | 无 | 进程 MXBean |
| hikaricp_connections_active、hikaricp_connections_pending | Gauge，连接或等待线程 | pool | HikariCP |
| hikaricp_connections_acquire_seconds | Timer，秒与次数 | pool | HikariCP 获取连接计时 |
| nm_calls_seconds | Histogram，秒与次数 | protocol、method、status，桶含 le | 服务端 HTTP handler 或 gRPC 关闭，单调时钟 |

健康检查按需读取。计数、计时按调用更新，JVM 和连接池在抓取时取样。采集目标周期 5 秒。D.1 空闲对照取同角色容器在至少 20 秒窗口前后的 cgroup v2 内存字节和累计 CPU 微秒，不把启动时间或单轮差值当成长期成本。调用指标只使用静态路由名和协议状态白名单。多笔订单比较同一方法的计数和序列集合。直方图上界从 1 毫秒到 10 秒，超出范围进入正无穷桶，分位值为估计。
