# M7-E 员工邀请与分店授权

[网关路由](../access-contract/src/main/java/com/nexamall/access/MerchantRoute.java) · [核权与幂等](../merchant-service/src/main/java/com/nexamall/merchant/MerchantService.java) · [数据库迁移](../merchant-service/src/main/resources/db/migration) · [验收清单](../scripts/m7-e-tests.txt)

## 一键复跑

在仓库根目录使用 Java 25，以普通用户执行。Windows 用 `.\mvnw.cmd`。命令强制刷新打包的契约和程序，顺序启动隔离 PostgreSQL、身份服务、网关、商户服务与回环模拟邮箱。无需 Docker，不发送真实邮件。

```sh
./mvnw -B -ntp -pl gateway-service,merchant-service,identity-service -am -Pcoverage "-Dmaven.jar.forceCreation=true" "-Dit.test=StaffAccessIT,StaffRightsIT,StaffRaceIT" "-Dfailsafe.failIfNoSpecifiedTests=false" verify
```

完整验证按 [Verify](../.github/workflows/verify.yml) 运行。Python 3.11+ 执行 `python -B -m unittest discover -s deploy/kind`。Java 全量清单和覆盖率使用同一次 `./mvnw -B -ntp -Pcoverage clean verify` 生成的报告，依次运行 `python scripts/check_tests.py` 和 `python scripts/coverage.py`。执行 clean 前需保留仍要使用的本地报告。

## 商家端接口

以下路径相对 `/api/merchant/`。网关与商户服务分别校验商家域、令牌及写范围，商户服务再向身份服务在线核对会话。POST 使用 JSON、`merchant.write` 和 `Idempotency-Key`。ID 使用小写 UUID，分页从 0 开始，每页最多 20 条。

| 操作 | 路径 | 内容与限制 |
| --- | --- | --- |
| GET | `memberships/page/{n}`、`staff/page/{n}` | 本人的有效任职及商户、代次。后者仅负责人查看本商户成员。 |
| GET | `shops/page/{n}`、`shops/{shop}` | 按 `business` 和 `id` 区分同名店，返回 `relationship`（OWNER 或 STAFF）及 `actions`。详情附类目。 |
| GET | `roles/page/{n}`、`shops/{shop}/roles/page/{n}` | 负责人管理目录。按店查询时只列当前可授予的有效角色。 |
| POST | `roles`、`roles/{role}` | 负责人用 name 和 template 或 actions 创建，可选 shop。修订传 version、enabled、actions。模板不可改。 |
| POST | `invitations` | email 及 grants 数组，每项含 shop、role、version，1 至 12 项，同一商户且不可重复。发起人与同商户收件人每分钟分别最多 20 和 5 次，含重发。 |
| POST | `invitations/{id}/cancel`、`invitations/{id}/resend` | 传邀请 version。负责人可撤销，原发起人保有权限时可重发。重发后旧凭据失效。 |
| POST | `invitations/{id}/accept` | 传模拟邮件中的 token。新员工先在商家端注册、验证、设密和登录，原有员工直接登录。返回任职 id 与 generation。 |
| POST | `staff/{id}/grant`、`staff/{id}/remove`、`staff/{id}/leave` | 仅负责人。按任职 id 增减店铺角色，传 shop、role、version。解除任职传 generation。 |
| GET / POST | `shops/{shop}/state` | 读取经营状态。员工写入传 version、action、reason，只允许已授权的 PAUSE 或 RESUME。平台限制优先，关店仍需负责人及结清核验。 |

动作集合按店取并集，所有角色都须有 VIEW。READER 只读，OPERATOR 增加 PAUSE、RESUME，ADMIN 再增加 INVITE。员工代邀逐店核对权限，不能邀请自己、超过自身能力或转授 INVITE。修改和停用角色会影响已有分配，旧版本的待接受邀请整份拒绝。撤角色时，向该成员发出的含同店同角色的待接受邀请整份失效。离职使本商户所有旧授权以及待收、代发邀请失效。重新入职使用新的任职和邀请。

响应按已撤销会话、看不见资源、看得见但缺动作、版本或幂等冲突、超频、依赖不可用分别返回 401、404、403、409、429、503。列表和详情按授权查询语句的快照判断，可执行动作仍受店铺状态约束。无权限的请求不写成功审计。

## 事务边界

- 账号注册与商户授权分库独立提交。身份服务经既有 mTLS 通道核对当前商家会话与已验证邮箱是否匹配。商户服务在持锁前完成远程检查，在事务内重新读取邀请、摘要、收件绑定、有效期和发起人能力。在线检查后发生的会话撤销不会中断已获准的在途事务。
- 邀请按数据库时间 24 小时有效。只保存凭据摘要，受邀邮箱留在商户库。提交后尝试一次回环投递。返回 PENDING 仅表明邀请已持久化。失败或丢信时原邀请人用新键重发，同键重放不会再次发信。
- 写入先锁主体，营业操作再取商户共享事务锁，授权变化取同一商户排他锁。取得锁后核权，再按域、主体、操作与命令键读历史回复。营业指纹含员工任职 id，跨代次不能复用。每次已提交营业变化记一条店铺审计，每条生效角色依据另记版本，可按请求号关联。商户粒度会让同商户的撤权等待正在提交的营业写入，未测大规模竞争吞吐。

## 实测时间线

1. [新老员工](../identity-service/src/test/java/com/nexamall/identity/StaffAccessIT.java)各用两台设备。错收件人 2 次、旧信迟到 1 次、撤销和过期各 1 次均拒绝。接受 2 次，同键重放 2 次，异键冲突 2 次。仅有 2 条任职和 2 条授权，已有账号的密码散列不变。
2. [分店权限](../identity-service/src/test/java/com/nexamall/identity/StaffRightsIT.java)先只读 A，再接受 C，另在其他商户同名 B 店任职。共享和 A 店专属角色都可暂停 A。共享角色去掉暂停后 C 不能暂停，A 仍可暂停。移除专属角色后 A 只剩查看与恢复。先写后撤为 200/200，先撤后写为 200/403。离职后两台设备各用旧令牌和重新授权令牌重放，8 次都被拒。B 店仍能暂停、恢复，同邮箱买家访问成功。A、C、B 的营业审计分别为 4、2、2 条，角色依据共 9 条，首次暂停 A 有两条来源。
3. [故障恢复](../identity-service/src/test/java/com/nexamall/identity/StaffRaceIT.java)先停止身份服务，再恢复并撤掉测试库审计插入权限。两次 503 后均无任职、授权或幂等结果，邀请仍是首版待接受。恢复权限，原请求通过 TCP 发出后完全不读响应，等数据库确认提交再重启商户和网关，重放命中同一任职。
4. [并发队列](../identity-service/src/test/java/com/nexamall/identity/StaffQueue.java)用持锁连接阻挡两个独立商户进程，观察到 PostgreSQL 中等待进程由 1 变 2 后放行。两端竞争接受为 200/409，撤销先提交为 200/409，重发先提交为 200/404，修改角色先提交为 200/409，撤去代邀者权限先提交为 200/404。该夹具最终有 2 名目标账号、1 条任职、6 份邀请、2 次接受，2 条授权仅 1 条仍有效。

## 交付核对

[代码提交 cba250b](https://github.com/HanserEteRiRi/NexaMall-Cloud/commit/cba250b83d324623b5385cc075589d5c31cb6a3b) · [Verify 51965352091](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/51965352091) · [脱敏摘要](evidence/m7-e/summary.json)

```sh
gh run download 51965352091 --dir target/audit-d-51965352091
python -B docs/evidence/m7-e/recheck.py target/audit-d-51965352091
```

在 GitHub 保留期内下载同一提交的质量及镜像产物。复算脚本比对文件 SHA-256、覆盖率、镜像身份、SBOM、扫描、商户 11 次迁移和四组 Compose 的证据。用例计数和敏感标记来自该次运行日志，脚本对归档计数断言。原日志不入库。归档提交会生成不同修订和镜像 ID，不能代替上述输入。

本次 Verify 的 quality 和 images 均通过。Java 157 项全过、跳过 0，Python 131 项全过。9,718 行日志按 [测试检查规则](../scripts/check_tests.py) 检索敏感标记，命中 0 行。商户 JaCoCo 行覆盖 655/687，分支 356/444，入口在独立进程命中 18 行。七个服务的独立进程均命中，无缺失快照。复算比对 25 份文件。

四组 Compose（m3、m4、single、both）沿用原交易与模拟支付路径。商户镜像另做隔离冒烟，UID 10001、Java PID 1、无挂载，应用账号读出 3 个类目。该镜像大小 156,056,008 字节，镜像 ID 为 `sha256:7390c271422798eee123e398a2796e5dbdef4058a64bfc2c03662bc12c4d844d`。员工用例使用独立 JVM 和真实 PostgreSQL，未在 Compose 中部署员工流程。

Java 聚合与七个镜像的可修复 CRITICAL 均为 0。按漏洞、组件、安装版本、修复版本去重，13 条 HIGH 全部继承自 M7-D，新增和移除均为 0，继续按 P1 跟踪。商户镜像单独有 12 条 HIGH。没有添加例外。敏感标记扫描只能覆盖已有规则，不能证明所有输出都不含敏感数据。

| 步骤 | 提交 | Verify |
| --- | --- | --- |
| E.1 | 095d9be | [51962126693](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/51962126693) 通过 |
| E.2 | 21704ea | 51962447246 排队期间取消 |
| E.3 | b579df2 | 51962891157 排队期间取消 |
| E.4 | a32ea94 | [51963741180](https://github.com/HanserEteRiRi/NexaMall-Cloud/actions/runs/51963741180) 通过，含 E.2、E.3 |
| E.5 | fd1221e | 51964336437 排队期间取消 |
| E.6 | f6bca47 | 51965177712 排队期间取消 |
| E.7 验证 | cba250b | 51965352091 通过，含以上全部改动 |

同一分支只保留一轮待运行 Verify。被替换的排队运行不计为通过。归档提交的运行另在交接中核对。

未接真实邮箱、集群、完整页面、商品或履约接口。未验证跨区域网络、长期邮件投递可靠性或大规模竞争。授权只在商户侧实施，未改动交易或资金结果。
