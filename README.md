# NexaMall Cloud V2

当前 Maven 工程只构建 `inventory-service`。旧模块、旧说明和部署文件仍保留在仓库中，不参与 V2 构建。各阶段验证记录见 [开发进度](docs/PROGRESS.md)。

## 构建与验证

将 `JAVA_HOME` 和 `PATH` 指向 JDK 25。在仓库根目录执行以下命令。首次构建需要访问 Maven Central。

```powershell
.\mvnw.cmd -version
.\mvnw.cmd -B -ntp clean verify
```

在 Linux 或 macOS 上用 `./mvnw` 替换 `.\mvnw.cmd`。根 POM 继承 Spring Boot 4.1.3 的依赖和插件版本管理，Wrapper 3.3.4 固定 Maven 3.9.11 并校验下载包的 SHA-256。

测试在 x86-64 环境下通过 Zonky 启动临时 PostgreSQL 17.12 进程，使用独立数据目录和随机端口，结束时关闭并清理。无需本地数据库账号或 Docker。请使用允许启动子进程的普通用户运行，PostgreSQL 的 `initdb` 不支持以 root 运行。

## 启动库存服务

手动启动需要专用的空 PostgreSQL 数据库，首次启动会自动运行 Flyway。通过进程环境提供 `SPRING_DATASOURCE_URL`（格式为 `jdbc:postgresql://localhost:5432/inventory`）、`SPRING_DATASOURCE_USERNAME` 和 `SPRING_DATASOURCE_PASSWORD`。该账号需能在目标 schema 建表。请勿指向已有业务库或提交本地配置。

```sh
java -jar inventory-service/target/inventory-service-2.0.0-SNAPSHOT.jar --server.port=0
```

日志中出现 `Started InventoryApplication` 后即可用 Ctrl+C 停止。端口由系统分配，当前没有库存 HTTP 接口。

## 内部库存预留

`InventoryService.reserve(shopId, skuId, quantity)` 在 Spring 本地事务中执行一条条件更新。仅当店铺和 SKU 匹配且可用量充足时，才把指定数量从可用转到预留。更新一行返回 `true`，记录不存在或库存不足返回 `false`，数量小于等于零抛出 `IllegalArgumentException`。没有请求去重，每次调用都是一次独立的预留尝试。

`InventoryReservationTest` 覆盖最后一件的并发竞争、跨店隔离、异常回滚和数量边界。完整验证使用上面的 `clean verify`，并发用例验证正确性，未测量吞吐量。
