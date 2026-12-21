# 数据库业务指标

开启 `nm.metrics.enabled` 后，交易 Worker、支付服务端、库存服务端分别通过自己的数据源查询本库。交易 API、支付 Worker、模拟渠道均不运行采样任务。以下名称对应 Prometheus 导出格式，均为 Gauge。公共标签为 `service` 和 `role`。额外标签值在代码中固定，单号、实例持有者和异常文本不会进入标签。

每个进程最多一个后台采样线程，首次立即采样，随后在上一次结束 5 秒后重采。每轮借一个池连接，只执行一条只读 SQL，JDBC 查询超时 1 秒。借连接超时由原连接池控制。抓取接口仅读内存。采样会扫描历史记录，适合受控实验，扩大数据量前需重测查询代价与连接池压力。

## 有效性与去重

- `nm_ledger_refresh_ok` 最近一次采样成功为 1，失败或尚未成功为 0。
- `nm_ledger_snapshot_age_seconds` 为上次成功查询开始后经过的秒数，按该 JVM 的单调时钟计算。首次成功前为 NaN。失败保留前次快照，查询卡住时年龄仍增长。
- 采样成功且没有匹配行时数量、金额和最长时间为 0。采样从未成功时业务指标为 NaN。无可用实例时保留无数据状态。对各副本先检查抓取和采样，再按同一环境、同一服务、同一业务标签取最大值。多个副本看到的是同一批数据。异步采样可能让下降中的值短时偏高。

单集群单实验库的示例，假设 `job,instance` 唯一标识一个抓取目标，抓取周期 5 秒。跨集群或多库面板另按环境与库分组。

```promql
max by (service, role, queue) (
  nm_ledger_pending
  and on (job, instance) (nm_ledger_refresh_ok == 1)
  and on (job, instance) (nm_ledger_snapshot_age_seconds < 15)
  and on (job, instance) (up == 1)
)
```

## 队列与时钟

`nm_ledger_pending{queue}` 统计下表对象数量，`nm_ledger_oldest_seconds{queue}` 取其中最老对象的等待秒数。时间按本库同一查询中 `now()` 减下表起点计算，负值截为 0。各队列可重叠，不能相加推算订单数。V13 对新记录使用数据库语句时间，只有真正的阶段或状态变更才更新起点。迁移前已存在的阶段或状态从迁移时计时，年龄是下界。

| 服务 | queue | 对象及起点 |
| --- | --- | --- |
| trade | recovery | 按交易去重的预留、补偿、关单释放、确认、待解锁店铺或回补工作，含租约中与退避中的交易。取最早的相关交易阶段开始或退款成功时间 |
| trade | compensation | COMPENSATING、CANCELLING、FAILING、CLOSING 交易，从进入当前阶段开始 |
| trade | confirmation | CONFIRMING 行，从交易进入 PAID 开始 |
| trade | restock | 交易库已记 REFUNDED 且回补行仍 PENDING，从交易库记退款成功开始 |
| trade | payment_check | 未 RESOLVED 的 payment_review 记录，含待通知和核查，从 registered_at 开始 |
| trade | refund_check | 交易库仍 PENDING 的退款，从创建开始，含等待支付结果的时间 |
| trade | due | 已到期且未 DONE 的 DUE 任务，从 due_at 开始 |
| trade | isolated | 未解决的隔离记录，从 isolated_at 开始 |
| trade | expired_lease | 保留过期恢复租约的交易，从 recovery_until 开始，重新领取即退出该集合 |
| trade | outbox | 未 DONE 的 PUBLISH 任务，从 due_at 即 Outbox 创建时开始 |
| payment | outbox | 未记 sent_at 的事件，从 created_at 开始 |

## 交易与投递

| 指标 | 来源与单位 |
| --- | --- |
| `nm_ledger_purchases{phase}` | trade.purchase 各阶段订单数，含 12 个规定阶段的零值 |
| `nm_ledger_recovery_leases` | 当前未到期的恢复租约数 |
| `nm_ledger_recovery_remaining_seconds` | 未到期恢复租约的最大剩余秒数，不能直接据此推算接管耗时 |
| `nm_ledger_recovery_generation` | 全部交易中的最大恢复代次，含已完成交易。具体单据的持有者和代次须查日志 |
| `nm_ledger_restocked_lines` | trade.refund_line 已记 RESTOCKED 的行数 |
| `nm_ledger_outbox_retries` | 各库发布记录的 max(generation − 1, 0) 之和，含已完成任务。表示重新领取次数，不能推出 Kafka 重复消息数 |

## 支付与库存

- `nm_ledger_money_jpy{balance}` 仅从 payment.orders 的 PAID 主单汇总日元。paid 为收款额，held 为 refund_pending 占额，refunded 为已退额，net 为收款额减已退额。未知退款占额仍计入净收款。核对净额以同一快照的 net 为准。
- `nm_ledger_unknown{operation}` 统计状态为 UNKNOWN 的支付尝试行数 charge 和退款行数 refund。PENDING 不计入 UNKNOWN。
- `nm_ledger_stock_units{effect}` 以件计。available 和 reserved 来自库存当前余额，confirmed 为所有 CONFIRMED 预留的原始数量之和，restocked 为 inventory_restock 记录的回补数量之和。已回补不冲减原确认量。

在单笔跨店样例中，支付库可出现 paid 19500、refunded 7500、net 12000。库存库已回补 1 件时，交易库仍可能有 1 行待回补。只有接管者写回后该行才退出待办。跨库快照没有共同事务，需结合日志、原始记录和连续刷新核对，短于采样周期的变化可能无法观测。
