# 变更记录

格式参考 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/)，版本号遵循 [语义化版本](https://semver.org/lang/zh-CN/)。

## [1.1.0] - 2026-12-13

`v1.0.0` 之后的 35 条 PR 收口。没有新增业务功能，补的是可验证性与可部署性：测试、故障注入、容器化、文档。

### 修复

- 通道账本移出进程内存（V13）：重启后对已成功的 `requestNo` 查证仍答 `SUCCESS`，不再因为「查不到就当未出款」而第二次出站。
- `freeze` 与 `refund` 的取锁顺序统一为一条语句按账户 id 升序，消除 ABBA 环。
- 账龄阈值改由库侧 `NOW(3) - INTERVAL` 计算：容器不设 `TZ` 时，原先 JVM 与 MySQL 的 8 小时时钟差会把「1 分钟」放大成「8 小时 1 分钟」。
- 日志脱敏改键名锚定：雪花 ID 不再被误伤，带空格或连字符的卡号不再漏打。
- 容器级错误出口统一返回 JSON，错误页不再二次访问 Redis；停 Redis 后会话请求由 500 HTML 6.04 s 变为 503 JSON 2.02 s。
- 打款调度扫描按「确认成功」计数，空转周期也留指标；`dispatched` 不再统计「拿到锁」。
- 测试档启动前校验 `SELECT DATABASE()` 是否在白名单，`TEST_DB_NAME` 打错不再静默连到别的库并把它升级。

### 性能

- `FundLedgerGuard` 的恒等式校验从「三列全拉回 JVM 累加」改为聚合下推 + 覆盖索引：10 万行 p99 从 677.70 ms 降到 31.22 ms，p99/p50 从 3.65 收到 1.24。
- 任务详情缓存命中路径不再占用数据库连接：同池、同脚本下 64 并发的吞吐提升 3.9 倍。

### 测试与验证

- 默认档 `Tests run: 1137, Skipped: 135`；集成档 `1157, Skipped: 5`。两档总数差来自参数化用例跳过时不展开。
- 故障注入覆盖六个面：通道超时、落库失败、重复回调、Kafka 不可达（黑洞下 1038 ms 截断）、Redis 宕机、MySQL 主从切换。
- 三条浏览器端到端用例跑在真实后端上：路由守卫、登录失败提示、劳动者注册。
- 新增 [docs/security-selfcheck.md](docs/security-selfcheck.md)：注入面、CSRF、会话、越权、脱敏逐项给坐标，并列出明知没防的部分。
- 新增 [docs/benchmark-report.md](docs/benchmark-report.md)：五个测点、拐点归因、复跑命令。

### 交付

- 生产镜像 461 MB，非 root（`uid=1001`）运行，中间件端口不对外发布。
- `docker-compose.prod.yml` 一键起「应用 + MySQL 主从 + Redis」，通道账本钉死 `jdbc`。

### 文档

- 新增 [docs/retrospective.md](docs/retrospective.md)：经住检验的四个决定、被推翻的四个判断、验证本身出过的四类错。
- README 补性能节与适用范围；`limitations.md`、`verification.md` 的数字按当日实测重写。

## [1.0.1] - 2026-11-24

### 修复

- CI 的 `integration` job 不再静默通过：去掉 `continue-on-error`，真库用例失败即整条 workflow 变红。

## [1.0.0] - 2026-11-22

首个公开版本。发布点与关键取舍见 [docs/version-history.md](docs/version-history.md)。

### 新增

- 账号体系：注册、登录、会话、双身份（雇主/劳动者）、资质提交与人工审核。
- 任务与托管：任务草稿、发布即托管、名额管理、任务检索、发布与冻结同事务。
- 履约闭环：报名、录用、合同快照、交付物、验收、驳回与重交、履约记录。
- 结算与打款：服务费计算、结算单、打款单与尝试记录、通道超时查询、人工复核。
- 对账与争议：日终对账、差异单、冲正、MongoDB 报文归档、争议立案与仲裁执行。
- 治理：四级授权、审计留痕、安全事件、响应与日志脱敏、限流与治理看板。
- 异步与容量：Kafka 站内信、死信与重放、发送失败降级写库、Caffeine + Redis 两级缓存、ShedLock 定时任务互斥。
- AI 应用：槽位解析、中文二元切分检索、确定性融合打分与可选模型重排、抽取式问答与引用校验、调用轨迹与成本台账、stub/live 双模与降级标记。
- 前端控制台：Vue 3 + TypeScript，劳动者端、雇主端、管理端共 53 个页面、59 条路由。
- 工程配套：Docker Compose 本地环境、Flyway 迁移、GitHub Actions 双 job（单元与真库集成）、端到端校验脚本。

### 说明

- 支付通道为模拟实现，不接真实资金渠道。
- 关键词检索基于 `LIKE` + 词法匹配，没有向量召回。
- 97 条集成测试默认跳过，需 `ESCROW_IT=true` 且具备真实 MySQL/Redis。

已知限制的完整清单见 [docs/limitations.md](docs/limitations.md)。