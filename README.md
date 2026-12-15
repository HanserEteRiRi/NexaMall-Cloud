# NexaMall Cloud V2

当前 Maven 工程只构建 `inventory-service`。旧模块、旧说明和部署文件仍保留在仓库中，不参与 V2 构建。各阶段验证记录见 [开发进度](docs/PROGRESS.md)。

## 构建与验证

将 `JAVA_HOME` 和 `PATH` 指向 JDK 25。在仓库根目录执行以下命令。首次构建需要访问 Maven Central。

```powershell
.\mvnw.cmd -version
.\mvnw.cmd -B -ntp clean verify
```

在 Linux 或 macOS 上用 `./mvnw` 替换 `.\mvnw.cmd`。根 POM 继承 Spring Boot 4.1.3 的依赖和插件版本管理，Wrapper 3.3.4 固定 Maven 3.9.11 并校验下载包的 SHA-256。

## 启动库存服务

```sh
java -jar inventory-service/target/inventory-service-2.0.0-SNAPSHOT.jar --server.port=0
```

日志中出现 `Started InventoryApplication` 后即可用 Ctrl+C 停止。端口由系统分配，当前没有库存 HTTP 接口。
