# NexaMall V2 · M0 验证记录

规划版本 R99。各步的命令在对应提交的仓库根目录执行。使用 Windows x64、Temurin JDK 25.0.5.1+2、Maven Wrapper 3.3.4、Maven 3.9.11 和 Spring Boot 4.1.3。测试明细可在本地 `inventory-service/target/surefire-reports/` 查看。

## M0.1 · 工程构建通过

- 根 POM 只聚合库存服务。Java 编译目标为 25，Boot 父 POM 统一管理版本。保留旧模块及许可证。
- `.\mvnw.cmd -version` 确认 Maven 使用 Java 25。系统默认 JDK 21，验证时只为当前进程调整了 `JAVA_HOME` 和 `PATH`。受限环境无法读取 Wrapper 缓存，在具备缓存和依赖访问权限的环境中运行成功。
- `.\mvnw.cmd -B -ntp clean verify` 构建成功，随机端口启动测试 1 项通过，失败、错误、跳过均为 0。编译插件 3.15.0，Surefire 3.5.6，Tomcat 11.0.27。
- `java -jar inventory-service/target/inventory-service-2.0.0-SNAPSHOT.jar --server.port=0` 实际启动成功，确认日志出现 `Started InventoryApplication` 后停止进程。
- 已知提示包括 Maven 内置 Guice 的 Unsafe 弃用警告和测试中 Mockito 动态加载代理的警告，均未阻断本次验证。此步尚未接入数据库，下一步验证独立 PostgreSQL 的迁移与跨店读写。
