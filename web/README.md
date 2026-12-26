# NexaMall PC

在 web 目录使用 Node 26.15.0 和 npm 11.21.3。三个独立工作区按各自入口打包，共享 Vue 3.5.48、Vue Router 5.7.7、Vue I18n 11.6.0。构建采用 TypeScript 6.0.3、vue-tsc 3.4.5、Vite 8.4.6、Vitest 5.1.2 与 Playwright 1.66.1。Java 构建不依赖本目录。

```sh
npm ci --ignore-scripts --no-audit
npm run supply
npm run check
npm exec -- playwright install chromium --only-shell
npm run smoke
npm start
```

若 Windows 自定义 npm 脚本解释器找不到 Node，在当前 PowerShell 会话使用 `$env:npm_config_script_shell=$env:ComSpec`。依赖安装和审计使用 npm 官方源，必要时在当前会话设置 `$env:npm_config_registry='https://registry.npmjs.org/'`。不需要修改全局配置。安装后页面使用本地资源。

| 工作区 | 地址 |
| --- | --- |
| buyer-pc | http://127.0.0.1:9101/ |
| merchant-pc | http://127.0.0.1:9102/ |
| platform-pc | http://127.0.0.1:9103/ |

可用 `npm run build -w buyer-pc` 和 `npm start -w buyer-pc` 单独构建和启动指定工作区。Ctrl+C 关闭本次进程。端口占用时停止启动，保留原监听者。静态服务器只读各自 dist，拒绝其他 Host，不转发 Cookie 或记录查询串。每端使用精确的 /callback。身份页面由身份服务显式加载 `NM_ACCOUNT_DIST` 指定的绝对构建目录 `web/apps/account/dist`，该包不是新的 OAuth 客户端。未配置时不提供页面。前端凭据表单只向同源发送，登录后按固定地址回到对应客户端。

`npm run supply` 按锁文件位置区分运行和纯开发依赖，包含可选平台包，归档 SHA-256、清单、npm 审计与门禁结果。可修复 HIGH 或 CRITICAL 阻断验证。独立 Web 工作流保留原 Java 和镜像门禁。

## 真实进程联调

从仓库根目录运行以下命令（先在 web 完成安装、check 和 Chromium 安装）。Web 工作流在独立环境执行同样的命令，原 Verify 不依赖前端。

```sh
./mvnw -B -ntp -pl gateway-service,identity-service -am "-Dmaven.jar.forceCreation=true" "-Dit.test=BrowserLab" "-Dfailsafe.failIfNoSpecifiedTests=false" verify
```

BrowserLab 使用临时 PostgreSQL、合成账号、回环邮件及短期证书启动身份服务 9081、独立 mTLS 状态监听与网关 9080。显式设置 `PC_MODE=identity` 仅诊断同源表单与三个静态入口，跳过网关。端口被其他进程使用时应保留原进程，在隔离环境完整验证。测试不记录原始浏览器错误、表单值、回调 URL、追踪或录像。
