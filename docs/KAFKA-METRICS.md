# Kafka 投递、消费与积压

开启指标后，常驻进程在各自的管理端口导出下表。公共标签为 `service` 和 `role`。两条固定链路分别为 `trade.awaiting-payment.v1` → `payment-notice-v1` 和 `payment.results.v1` → `trade-payment-results-v1`。计数器按动作更新，目标抓取周期为 5 秒。一次性命令沿用同一业务路径，不额外开放监听端口。

| 指标 | 类型和单位 | 额外标签 | 计数位置与含义 |
| --- | --- | --- | --- |
| `nm_kafka_publish_total` | Counter，次 | topic、result | attempt 在发送前计数，retry 是其中租约代次大于 1 的子集。ack 在 Kafka 确认后计数。sent 表示 Outbox 已更新一行，stale 表示更新零行。error 表示发送或后续处理抛出异常，可能已经收到 ack |
| `nm_kafka_inbox_total` | Counter，次 | topic、result | 本地事务返回后区分 applied（实际应用）、duplicate（相同事件重投）、replay（新事件重复终态决定）、isolated（隔离处理）。error 记录处理异常，不计为成功 |
| `nm_kafka_offset_commits_total` | Counter，次 | group、result | commitSync 返回记 ok，抛出异常记 error。异常时提交结果可能未知 |
| `nm_kafka_rebalances_total` | Counter，回调次 | group、result | 常驻消费者的 assigned、revoked、lost 回调。包含首次分配和正常退出，多个实例可观察同一次重平衡 |
| `nm_kafka_lag_records` | Gauge，估算消息条数 | group、topic | 当前 Worker 名下分区的本地估算值。未分配、重平衡中、缺少任一分区进度或读取失败时为 NaN |

消费线程每次 poll 返回及成功提交后更新积压缓存。空闲 poll 最多等待 500 毫秒。Kafka 的 currentLag 按客户端位置估算，poll 已前移位置，故将本批尚未提交的记录加回。每次最多读取一条。抓取线程仅读缓存。消费阻塞时缓存不会跟随新消息实时变化。重平衡期间分区可能短暂缺报，单个未知分区会使所属实例的总数未知。

在单一实验集群内，以下查询只汇总有有效进度的在线实例。所有实例均无有效值时保留无数据状态。正式核账还需比对 broker 每个分区的末端和消费组提交位点。

```promql
sum by (group, topic) (
  (nm_kafka_lag_records >= 0) and on (job, instance) (up == 1)
)
```

计数器在进程重启后归零，先对每个实例做 rate 或 increase 再汇总。各 result 可能重叠，不能相加当作订单数。强杀可能发生在数据库提交与计数或抓取之间。核对业务效果时结合 [数据库指标](LEDGER-METRICS.md) 和真实明细。即使 Kafka 积压为零，交易库仍可能有待确认或待回补行。

开启追踪时，`outbox.publish` 经 Kafka 的 W3C `traceparent` 头关联 `inbox.receive`。追踪使用 span link，重发保留事件 ID、消息键和载荷。历史消息缺少追踪头或头无效时仍走原有业务校验。单号、事件 ID、退款号和租约代次只作为日志或追踪属性，不进入指标标签。
