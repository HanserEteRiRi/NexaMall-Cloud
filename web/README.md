# NexaMall PC

## 从干净副本启动

需要 JDK 25（JAVA_HOME）、Node 26.15.0 和 npm 11.21.3。在仓库根目录的交互终端执行以下命令。默认使用 9080，若本机已有程序使用它，请直接使用第二条命令。只选一条。

```sh
node web/scripts/demo.mjs
node web/scripts/demo.mjs --gateway=9082
```

启动器先在 127.0.0.1 检查五个端口，再运行锁文件安装、类型检查、测试、四份构建和 Maven Wrapper。初次装配需要下载公开依赖。网页不访问外部字体、图片或分析服务。网关选项与 PC_GATEWAY_PORT 冲突会立即退出。请勿与另一轮演练同时运行。启动时只看本轮终端提示，打开 [买家](http://127.0.0.1:9101/)、[商家](http://127.0.0.1:9102/) 和 [平台](http://127.0.0.1:9103/)，请使用本次专用浏览器配置或无痕窗口。

1. 只用合成邮箱。夹具为 `dev@example.invalid` 生成一次平台邀请。在演练终端输入 `m` 回车取下一封模拟邮件，按用途和账号域区分。手工将邀请内容填入平台的接受邀请页，自设临时密码，按提示用离线验证器绑定 TOTP 再登录。后续登录需要新时间步的动态码。
2. 在买家、商家分别用同一合成邮箱注册。各自从该终端收信、激活和登录。可用另一个隔离浏览器配置登录买家，在设备管理中修改设备名和退出第一台设备。回第一台逐端检查会话。
3. `c` 回车清屏。邮件只在交互终端显示，45 秒后尝试清屏。终端回滚记录取决于终端实现，勿录屏、共享或开启日志。取信使用本次本机命名管道或私有目录下的 Unix 套接字，无网页收件入口。禁止使用真实邮箱、生产口令和密钥。
4. `q` 回车结束，等待确认五个端口已释放，再关闭无痕窗口并丢弃临时验证器条目。浏览器夹具最长运行 55 分钟。本次数据库、短期证书和信箱均临时生成。保留本地依赖缓存与构建产物供下次重用。

## 无人值守复验

在根目录执行。使用默认网关时省略网关参数。这两条命令应先后运行。

```sh
node web/scripts/demo.mjs --gateway=9082 --self-test
node web/scripts/demo.mjs --gateway=9082 --verify
```

第一条启动同一套交互夹具，核对三个站点、首封邀请、空队列和停止清理，不输出邮件内容。第二条安装锁定的 Chromium headless shell，执行实际构建的静态导航、两轮独立进程 BrowserLab 及清理检查。第一轮覆盖三端边界、授权、刷新和双页签。第二轮使用真实表单、模拟收件和两个隔离会话，包含真实时间步等待、离线切换、延迟读取和关闭身份进程。输出只含状态计数，六张空表单和入口截图位于 `web/reports/views`。额外的依赖审计在 web 目录执行 `npm run supply`，需要连接官方源。Linux 最小系统需预备 Chromium 运行库与中日文字体，例如 fonts-noto-cjk。仅托管临时运行器会在缺少字体时安装。浏览器以实际标题字体比较中日文的像素，另与缺字符号和替代符号对照。

## 分步安装与单独启动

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

## 授权与本机网关

默认网关为 `http://127.0.0.1:9080`。如本机端口冲突，可在运行构建、启动及联调的同一 PowerShell 会话先设置 `$env:PC_GATEWAY_PORT='9082'`。仅接受这两个值。每个 PC 包带有 `.gateway-origin` 文件，静态服务和浏览器夹具在启动前核对。每次切换必须重新构建，既有进程不会被停止。身份服务固定在 9081，浏览器不能更改回调、签发方或网关。

授权入口使用顶层导航，oauth4webapi 发起授权码和 S256 交换并验证 ID 令牌签名，jose 核对访问令牌。协议请求不随附 Cookie，只开放受限的跨源令牌表单和公钥读取。临时上下文在当前页签有效 60 秒，回调一次性消费。仅在内存保留访问令牌。状态读取只发给选定网关，刷新会通过有效身份会话重新授权。测试中真实 HTTP 请求验证跨源边界，签名、nonce、过期和状态异常使用隔离生成的测试数据。
