# NexaMall V2 · M0 验证记录

规划版本 R99。各步的命令在对应提交的仓库根目录执行。使用 Windows x64、Temurin JDK 25.0.5.1+2、Maven Wrapper 3.3.4、Maven 3.9.11 和 Spring Boot 4.1.3。测试明细可在本地 `inventory-service/target/surefire-reports/` 查看。

## M0.1 · 工程构建通过

- 根 POM 只聚合库存服务。Java 编译目标为 25，Boot 父 POM 统一管理版本。保留旧模块及许可证。
- `.\mvnw.cmd -version` 确认 Maven 使用 Java 25。系统默认 JDK 21，验证时只为当前进程调整了 `JAVA_HOME` 和 `PATH`。受限环境无法读取 Wrapper 缓存，在具备缓存和依赖访问权限的环境中运行成功。
- `.\mvnw.cmd -B -ntp clean verify` 构建成功，随机端口启动测试 1 项通过，失败、错误、跳过均为 0。编译插件 3.15.0，Surefire 3.5.6，Tomcat 11.0.27。
- `java -jar inventory-service/target/inventory-service-2.0.0-SNAPSHOT.jar --server.port=0` 实际启动成功，确认日志出现 `Started InventoryApplication` 后停止进程。
- 已知提示包括 Maven 内置 Guice 的 Unsafe 弃用警告和测试中 Mockito 动态加载代理的警告，均未阻断本次验证。此步尚未接入数据库，下一步验证独立 PostgreSQL 的迁移与跨店读写。
- 推送核验通过，提交 `8062f937777e56876832cb553fa03ce467526430` 与推送后的 GitHub main 一致。

## M0.2 · 数据库迁移和读写通过

- `.\mvnw.cmd -B -ntp clean verify` 通过 2 项集成测试，失败、错误、跳过均为 0。启动检查已合并到迁移测试。Docker 引擎未运行，改用测试依赖 Zonky 2.2.3 创建独立的 PostgreSQL 17.12 原生进程。每个测试自动创建、关闭临时实例，无需配置已有数据库。
- 首次启动前 public 中没有表，启动后只有 `inventory` 和 Flyway 历史表。第二次启动未执行迁移，V1 成功记录仅 1 条，原库存保留。
- MyBatis-Plus 写入 A、C 两店同一 SKU，分别读回可用量 10 和 5，另一 SKU 未命中。数据库拒绝重复键、负可用量、负预留量，日志中相应约束错误为测试预期。
- `.\mvnw.cmd -B -ntp -pl inventory-service dependency:tree` 核对 MyBatis-Plus Boot 4 Starter 3.5.19、MyBatis 3.5.19、MyBatis-Spring 4.1.0、Flyway Core 和 PostgreSQL 模块 12.4.0、PostgreSQL JDBC 42.7.14、JUnit Jupiter 6.0.3。
- 已知限制为 MyBatis-Plus 提示缺少单列 `@TableId`。数据库主键为 `(shop_id, sku_id)`，查询同时指定两列，不使用单列 ById 方法。下一步验证内部预留、并发和回滚。
