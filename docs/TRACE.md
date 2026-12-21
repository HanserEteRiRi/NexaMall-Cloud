# 交易链路的证据

通过 Helm 同时设置 `metrics.enabled=true`、`tracing.enabled=true`。Java 进程内 OpenTelemetry SDK 在实验中全采样，OTLP HTTP 目的地限于 `collector.observe.svc.cluster.local:4318` 的 /v1/logs 和 /v1/traces。日志与 span 各有 512 个排队位置，每批最多 64，500 ms 一批，导出超时 2 秒。网络失败可丢数据，强杀还会丢失开放 span 和末批日志。不要用采集事件数代替数据库核账。

1. HTTP 提交根 span 由 SDK 生成。首次落单时交易库 V14 保存其 W3C traceparent。支付建单时支付库 V6 保存入口 gRPC 服务端上下文。二者都可空，重放不覆盖。支付发布者仅增加建单表的 purchase_id、origin_context 两列读权限。
2. 同步 gRPC client → server 通过 W3C 传播，支付、退款和恢复等新尝试用 span link 指向本库保存的上下文。查找在业务事务外执行，使用原池并限定查询超时 1 秒。历史数据、查询失败、缺头或无效头可缺少关联。Outbox → Kafka → Inbox 另见 [消息指标](KAFKA-METRICS.md)。
3. 结构化事件正文为固定动作或枚举。按 service.name、nm.role 和时间缩小范围，再按 purchase_id、refund_id、refund_line_id、event_id、generation、nm.instance、trace_id 等非索引字段核对。不要采集表单、付款请求体、元数据、提交键或认证信息。定位强杀要保留容器退出码、旧租约及库存行证据。
4. [请求指标](OBSERVABILITY.md)统计尝试。`nm_business_total` 为进程累计次数，标签为 service、role、operation。submitted、payment_paid、payment_closed、refund_held、refund_succeeded、refund_failed、inventory_confirmed、inventory_restocked 在本地事务提交后计数，库存按明细。recovery.claim、recovery.takeover、refund.check、refund.retry 和 restock.* 等动作反映领取或调用进度。出现重试时，restock.ack 可能多于真正入账的件数。[数据库指标](LEDGER-METRICS.md)按存量独立核对。
