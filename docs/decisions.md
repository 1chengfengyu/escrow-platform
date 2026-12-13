# 架构决策记录

> 本文件是项目实施过程中形成的决策基线。源码与脚本注释中的 `docs/decisions.md #NN` 均指向本文对应条目。
> 只记录**已落地的决策**和**被否方案的理由**，不记录讨论过程。修改任何一条，必须先改本文，再改代码。

## 一、工程与构建

### #1 按业务域分包

`com.escrow.platform` 下按 `identity`、`task`、`engagement`、`fund`、`settlement`、`dispute`、`admin` 七个业务域分包，`common` 放跨域基础设施（统一响应、异常、安全、审计、通知、会话）。

每个域内部固定四层：`api`（Controller + 请求/响应 record）、`application`（Service、事务边界）、`domain`（实体、状态机、纯函数策略）、`infrastructure`（Mapper、外部适配器）。跨域只允许调用对方的 `application` 层 Service，不直接依赖对方的 Mapper 或实体。

不提前建空包。域首次落地时再建目录，避免仓库里出现一堆没有代码的空目录。

代价：

- 跨域只许调 `application` 层 Service，读对方一个字段也要过一次方法调用。资金守卫在每次动账时读 `fund_account` 三个科目，只能走 fund 域自己的 Mapper；任务域想拿托管金额，就得调 fund 的 Service 而不是直连表。
- 四层固定（`api` / `application` / `domain` / `infrastructure`）对只有一个查询的场景是过重的。有的域至今没有真正的状态机，`domain` 层靠「首次落地再建目录」空着，代价是包结构不能反过来当作「这里做过设计」的证据。
- 域边界靠人守。仓库里没有 ArchUnit 或任何模块边界检查（`grep archunit` 零命中），跨域直接依赖对方 Mapper 在编译期不会报错，只能在 review 时发现。

### #3 V0 不引入 Spring Security

V0 只验证「能启动、能连 MySQL/Redis、Flyway 能建表」。此时引入 Security 会把 `/actuator/health` 拦成 401，掩盖基础设施是否真正就绪。V1 实现账号域时再引入，并在同一次变更里配好 401/403 统一出口。

代价：

- V0 阶段所有接口无鉴权，只能跑在本机。`/api/ping/boom` 这类主动抛异常的端点此时没有任何保护，能证明它「仅 dev」的只有 profile，不是权限。
- 引入 Security 的那一次变更是不可拆的：401/403 统一出口、`/actuator/health` 放行、`show-details` 从 `never` 改 `when-authorized` 必须同一次做完，否则中间态会出现「健康检查被拦成 401、运维以为服务挂了」。

### #4 分页插件显式引入 jsqlparser

MyBatis-Plus 3.5.9 起把分页依赖拆成独立的 `mybatis-plus-jsqlparser`。只引 starter 时编译不报错，运行到分页查询才抛 `ClassNotFoundException`。因此显式引入，且版本必须与 starter 完全一致。

代价：

- 多一个版本必须跟 starter 完全一致的依赖。Spring Boot 升级时若只改 starter 版本而漏改这一处，症状不是编译失败而是运行到分页查询才抛 `ClassNotFoundException`，故障点与改动点隔得很远。

### #5 springdoc 延后到 V2

V1 的验收项包含「未登录访问管理端返回 401/403」。若此时开放 `/v3/api-docs` 与 `/swagger-ui/**`，会和验收路径冲突，也会把未完成的管理端接口暴露出来。V2 接口规模稳定后再引。

代价：

- V1 没有可访问的接口文档。28 个错误码与 11 个 HTTP 状态码的对应关系只存在于 `docs/decisions.md #30` `#31` 和代码里，前端联调靠读文档而不是读 Swagger。
- 延后的判断依据会随时间失效：当初的理由是「开放 `/v3/api-docs` 与 V1 验收项的 401/403 冲突」，而 V1 之后接口规模一直在长，越晚引入，一次性补齐注解的成本越高。

### #39 Lombok 使用边界

允许：`@Getter`、`@Setter`、`@RequiredArgsConstructor`、`@Slf4j`。

禁止：`@Data`、`@Builder`、`@AllArgsConstructor`、`@EqualsAndHashCode` 用在实体上。原因分别是：`@Data` 生成的 `equals/hashCode` 会破坏 MyBatis 一级缓存与实体身份语义，`toString` 会把口令哈希打进日志；`@Builder` 让 MyBatis 找不到无参构造；全参构造会让两个同类型参数的顺序错误变成编译期发现不了的 bug。

DTO、请求体、响应体一律用 Java 17 `record`，不用 Lombok。

代价：

- 禁 `@Builder` 后，字段多的实体只能写全参构造，参数顺序错误在编译期发现不了——这正是本条要避免的那种 bug，但它换成了「构造调用处参数多、易读性差」。
- 禁 `@Data` 意味着实体没有自动生成的 `equals` / `hashCode`。多数场景用不到，但一旦把实体放进 `Set` 或做去重，行为是引用相等，且不会报错。

### #40 测试依赖只引一个

只引 `spring-boot-starter-test`（test scope）。它已包含 JUnit 5、Mockito、AssertJ、JSONassert、Spring Test。单独引 JUnit 或 Mockito 会与 Boot BOM 的版本冲突，典型症状是 `NoSuchMethodError: org.junit.platform...`。

代价：

- Mockito / JUnit 的版本锁死在 Boot BOM 上，拿不到新版本特性（例如新版的 mock 静态方法或参数化测试改进）。要用就得先升 Boot。
- 反过来，一旦有人为了某个特性单独引一个测试库，冲突的表现是 `NoSuchMethodError: org.junit.platform...`，报错位置在测试运行期，与依赖声明处无关。

### #42 Mapper XML 位置

`application.yml` 里**不写** `mybatis-plus.mapper-locations`，用 MyBatis-Plus 的默认值 `classpath*:/mapper/**/*.xml`。XML 按域放在 `resources/mapper/<domain>/`，与 Java 包结构对齐。

没有真实 SQL 时不提前建空目录。

代价：

- 扫描规则不在仓库里。默认值 `classpath*:/mapper/**/*.xml` 的星号是必需的（去掉它，打成 jar 后只扫第一个匹配目录），而这一条只能去框架文档确认。现有 4 个 XML 分布在 `mapper/common/` 与 `mapper/task/` 两个目录，正好依赖这个星号。
- 启动时要遍历所有 classpath 根下的 `mapper/**`。XML 越多，启动扫描越慢，这个开销在冷启动时可见。
- SQL 存在两个位置：注解（`@Select`）与 XML。同一条语句写在哪一处没有强制规则，读代码时必须两处都找。

### #43 应用名与日志

`spring.application.name=escrow-platform`。日志 pattern 必须包含 `%X{traceId:-}`，其中 `:-` 不能省——MDC 没有值时输出空串而不是字面量 `traceId`。`TraceIdFilter` 在 `finally` 里 `MDC.clear()`，否则线程池复用会把上一个请求的 traceId 串到下一个请求。

代价：

- `TraceIdFilter` 在 `finally` 里 `MDC.clear()`，每请求一次。开销可忽略，但漏掉的后果是把上一个请求的 `traceId` 串到下一个请求上 —— 线程池复用时这个错误的表现是「日志里两条不相干的操作同 traceId」，比没有 traceId 更难查。

### #44 启动类位置

`com.escrow.platform.EscrowPlatformApplication` 放在所有业务包的共同父包下，依靠 `@SpringBootApplication` 默认扫描子包。不写 `scanBasePackages`，避免包迁移后漏扫。

代价：

- 不写 `scanBasePackages`，扫描范围完全由启动类所在的包决定。好处是包迁移不会漏扫，代价是**想扫描范围外的东西就必须移动启动类**，没有配置层面的出口。
- 启动类的位置因此变成一条隐式约束：任何把 `EscrowPlatformApplication` 挪到子包里的重构都会静默减少扫描范围，症状是「某个 Bean 找不到」，而不是「扫描配置错了」。

## 二、持久化与数据模型

### #14 主键与单据号

主键统一用雪花 ID（MyBatis-Plus `assign_id`），全局配置，实体上不写注解。

雪花 ID 是 19 位，超过 JavaScript `Number.MAX_SAFE_INTEGER`（16 位）。因此 Jackson 全局把 `Long` / `long` 序列化为 JSON 字符串。副作用是金额（以分存储的 `long`）也变成字符串，这是有意的：前端不应直接对金额做浮点运算。

`_id` 结尾的列一律是 `BIGINT` 主键或逻辑外键；`_no` 结尾的列一律是 `VARCHAR(32)` 业务单据号（全局唯一、生成后不变）。

不建物理 `FOREIGN KEY`。批量插入、幂等重放、将来拆库都会被外键约束限制；一致性由服务层保证，并用契约测试与校验脚本兜底。

代价：

- Jackson 全局把 `Long` / `long` 序列化成字符串（`JacksonConfig.java:37-38`），副作用是**金额也变成字符串**。`unit_price`、`amount`、`payable` 在 JSON 里全是 `"1200"` 这样的形式，客户端必须显式转数值才能计算，任何一处漏转都会变成字符串拼接。
- 不建物理外键（`V1__baseline.sql` 起全部表无 `FOREIGN KEY`），一致性只由服务层与校验脚本保证。跨表引用的孤儿行在数据库层面拦不住，只能靠 `FundLedgerGuard` 这类不变量检查在业务侧发现。
- 雪花 ID 是 19 位，超过 `Number.MAX_SAFE_INTEGER` 的 16 位，所以任何直接读表的报表工具、导出脚本都要按字符串处理主键，否则末位精度丢失。

### #15 不启用逻辑删除

不配 `logic-delete-field`，表里不加 `deleted` 列。三个理由：

1. 全局逻辑删除会污染每一条 SQL，包括手写 XML 和 `@Select`，排查成本极高。
2. 逻辑删除与唯一索引冲突：注销用户仍占用 `uk_phone`，无法用原手机号重新注册。
3. 资金系统不该有「删除」动作。有账的实体永远不物理删除，也不该用半吊子的逻辑删除，而应该用**状态**表达。

账号注销用 `status='CLOSED'`，历史流水、分录、对账记录仍可查，只是禁止登录。

代价：

- 注销账号用 `status='CLOSED'` 表达，行还在，`uk_phone`（`V1__baseline.sql:22`）与 `uk_email`（`:23`）依然被占用。**同一个手机号注销后无法重新注册**，这是这条决策最直接的用户侧后果，绕过的唯一办法是注销时把 `phone` 改写成一个不冲突的占位值，而那又破坏了「历史流水仍可查」的前提。
- 没有 `deleted` 列，所有「查所有」的语义都是「查全部含已注销」。每个查询都要自己决定要不要过滤 `status`，漏一处就是把已注销账号算进统计。
- 反过来，这条决策省掉的是全局逻辑删除插件对每一条手写 XML 与 `@Select` 的污染——那个代价一旦发生，排查成本按 SQL 条数线性增长。

### #16 Actuator 暴露范围

暴露 `health`、`info`、`prometheus` 三项，绝不写 `*`。`/actuator/env` 会吐数据库口令，`/actuator/heapdump` 能下载整个堆内存。

`show-details` 在 V0 用 `never`（此时没有「已授权」语义）；V1 引入 Security 后改 `when-authorized`。开启 `probes.enabled`，保留 liveness/readiness 探针路径。

代价：

- `prometheus` 不能像 `health` 那样匿名放行（`application.yml:85` 的 `include` 里第三项）。指标里的 `payout.dispatch{result=...}`、`fund.journal.*` 这类计数直接反映业务量与失败率，等于把经营数据开在公网上。抓取方因此必须持有平台账号凭据，换一台机器就要重配一次。
- 排障时没有 `/actuator/env`、`/actuator/heapdump`。要确认一个环境变量到底生效没有，必须登机器看进程环境或翻启动日志，不能远程读。
- `show-details` 在 V0 是 `never`，所以 `health` 只回 `UP`/`DOWN`，不回是哪一项挂了。要看组件级状态，得先过 V1 那次不可拆的 Security 变更。

### #17 时区与字符集

JVM、JDBC、Jackson、MySQL 统一 `Asia/Shanghai`；库表统一 `utf8mb4` / `utf8mb4_0900_ai_ci`。时间列用 `DATETIME(3)`，毫秒精度——秒级精度不足以判定「打款执行中→超时」和先到先得的并发场景。

### #18 表名规范

全库表名 `<域前缀>_<实体>`，全小写蛇形，不加 `t_` / `tb_` 前缀。

| 域 | 前缀 |
|---|---|
| identity | `platform_` |
| task | `task_` |
| engagement | `engagement_` |
| fund | `fund_` |
| settlement | `settlement_` |
| dispute | `dispute_` |
| admin | `admin_` |

identity 用 `platform_` 而不是 `identity_`：`platform_user` 表达「平台账号」，且避免与 `platform_user_identity` 的语义打架。

### #19 platform_user 字段清单

九个字段：`id`、`phone`、`email`、`nickname`、`password_hash`、`role`、`status`、`created_at`、`updated_at`。

- `phone` / `email` 可空，但 `CHECK (phone IS NOT NULL OR email IS NOT NULL)` 阻止「既无手机也无邮箱」的脏账号。
- `uk_phone` / `uk_email` 唯一索引允许多个 NULL——MySQL 的唯一索引对 NULL 互不冲突，正好实现「可空但填了必须唯一」。
- `role` 只表示注册时选择的默认身份。V1 建 `platform_user_identity` 后，业务授权一律以身份表为准。
- `password_hash VARCHAR(100)`：BCrypt 固定 60 字符，留余量给 Argon2id（约 96 字符）。绝不能用 32——那是 MD5 时代的长度。
- 不加 `deleted`（见 #15），不加 `version`（非资金表，不需要乐观锁）。

代价：

- 每个账号插入要过两个唯一索引（`uk_phone`、`uk_email`），且两列都允许 NULL —— 代价是「可空但填了必须唯一」这条语义完全依赖 MySQL 对 NULL 的处理，换任何不支持 NULL 互不冲突的存储都要重写。
- `CHECK (phone IS NOT NULL OR email IS NOT NULL)` 在 MySQL 8.0.16 之前只解析不执行。当前环境是 8.0.42 所以有效，但这条约束的成立依赖引擎版本，不是靠建表语句本身。

### #20 枚举与状态列

`VARCHAR` 存大写枚举名，Java 侧 `enum` + `@EnumValue`，不用 MySQL `ENUM`，也不用 `TINYINT` 数字码。理由：看表自解释、加值不改表结构、MyBatis-Plus 原生支持。

不配全局 `default-enum-type-handler`，只使用 `@EnumValue`。全局 handler 会接管没有注解的枚举，行为不可预测。

V2 起新建表的状态列统一 `VARCHAR(32)`；`platform_user.role` / `status` 保持 `VARCHAR(20)`。状态名与错误码不得超过 28 字符，超了先改本条再改表。

代价：

- `varchar` 存枚举名不校验值域。拼错的状态值能写进表，要到读取时经 `@EnumValue` 反序列化才暴露成未知状态，写入那一刻没有任何一层拦。`TINYINT` 同样不校验，所以这条不是「换类型就解决」——它是字符串存储的固有代价，状态值的正确性只能由代码侧保证。
- 空间不是代价：`escrow_p3.task_slot` 11470 行实测状态列 14 字节/行（最长 24），换 `TINYINT` 省 13 字节/行、合计约 149 KB，百万行量级也只有十几 MB。

### #21 password_hash 长度

`VARCHAR(100)`。BCrypt 输出固定 60 字符；Argon2id 的 PHC 字符串约 96 字符。用 `VARCHAR(32)` 说明设计者还停留在 MD5 时代。

代价：

- 每行多留 40 字节（`VARCHAR(100)` 对 BCrypt 的固定 60 字符）。量小可忽略。
- 余量只剩 4 字符：Argon2id 的 PHC 字符串约 96 字符，一旦参数调高（盐或输出长度变大）就会撞到 100 的上界，届时改列宽要动一次迁移。

### #22 不写业务种子数据

仓库不提交任何业务种子数据。测试语料只放 `src/test/resources/ai/`，画像来源标 `FIXTURE`。生产与演示数据由使用者在本地自行创建，不随仓库分发。

代价：

- 仓库克隆下来是一个空业务库。要看到任何非空页面，必须自己注册账号、自己发任务、自己走一遍托管与结算。演示与验收都建立在一段手工操作之上，不能一键复现。
- 测试语料只放 `src/test/resources/ai/`（`candidate-corpus.jsonl`、`query-set.jsonl`、`reason-set.jsonl`、`relevance-set.jsonl`、`rule-qa-set.jsonl` 五份），业务侧没有任何固定语料，所以「同一个输入得到同一个输出」只在 AI 域可复现，其余域不可。
- 好处是不把演示数据当契约：种子数据一旦进仓库，字段变更就要连带改种子，而种子从来不是需求。

### #55 恒等式聚合下推与覆盖索引

`FundLedgerGuard.totals()` 原来把 `fund_account` 的 `subject` / `owner_type` / `balance` 三列全表拉进 JVM，再用 `Math.addExact` 累加。十万账户时 p50 185ms、p99 678ms，而它挂在九处资金事务内部——充值、冻结、退款、结算、争议退款每笔都要付一次。改成 `selectMaps` + `GROUP BY subject, owner_type`，只回六行合计，p50 52.54ms、p99 70.94ms。

p99/p50 由 3.65 收到 1.35，压测报告里标「未定位」的长尾跟着消失了：**它不是 GC，是三十万个字段逐行过 JDBC 的固定成本**。报告当初把这条长尾归到「行对象分配引发的 GC 或连接排队」，依据只有分档曲线、没有 GC 日志；这次把聚合搬走后长尾同时消失，能区分两种解释的证据才出现。

搬进 SQL 之后开销全落在扫描上，`EXPLAIN` 是 `type=ALL` + `Using temporary`，同一查询 49–58ms。补 `idx_fund_account_guard (subject, owner_type, balance)` 后变 `Using index`，21–28ms；端到端 p50 25.09ms、p99 31.22ms。

代价：

索引的写放大也量了：十万行整表 `balance = balance + 1`，带索引中位 3.15s、不带 1.42s，折合 31µs/行对 14µs/行。`balance` 每笔动账都变，索引项必然重写，写放大真实存在。但守卫一笔事务只调一次、每次省 27ms，而一笔事务动两到四个账户、多付五十微秒上下，差两个数量级以上，所以加。

**这条索引不减复杂度。** `SUM` 仍随账户数线性增长，按实测斜率外推，百万账户在 250ms 量级，那时该把校验移出资金事务、交给独立对账批次，而不是继续堆索引。「有索引」不等于「能随规模走」，边界写在这里，免得后面有人看见索引就以为这条路可以一直走下去。

被否的方案是把三科目合计维护成单行滚动汇总表：读是 O(1)，但每次动账要多写一行且必须与分录同事务，等于给最热路径再加一次写；更要紧的是汇总表自身出错时没有独立口径能发现它——拿派生数据校验派生数据，恒等式就失去意义。

## 三、接口契约

### #29 统一响应体

```json
{ "code": "SUCCESS", "message": "ok", "data": {}, "traceId": "3f8a2c1e9b4d47a6" }
```

- `code` 是字符串，不是数字。SRS 的错误码本身就是字符串常量，用数字要维护双向映射表。
- 不加 `success`：它与 `code` 表达同一信息，不一致时必出 bug。
- 不加 `timestamp`：日志里有时间，`traceId` 才是能串起链路的字段。
- `traceId` 必须有值。`TraceIdFilter` 读 `X-Trace-Id`，没有则生成 32 位 UUID，写入 MDC 与响应头。

代价：

- 每个响应多 4 个字段（`code` / `message` / `data` / `traceId`），列表接口的分页信息还要再包一层，客户端解析路径固定为 `data.data`。
- `traceId` 必须有值（`TraceIdFilter` 无 `X-Trace-Id` 时生成 32 位 UUID），意味着**每个请求都要生成一次 UUID 并写 MDC 与响应头**。这是纯开销，不产生业务价值，换的是排障时能从响应直接拿到链路号。
- 不加 `success` 字段的代价是客户端不能只判一个布尔，必须比对 `code == "SUCCESS"`；不加 `timestamp` 的代价是客户端无法用响应体自身判断数据新鲜度。

### #30 错误码

`common/error/ErrorCode` 用 enum。协议级九个：`SUCCESS`、`VALIDATION_FAILED`、`UNAUTHENTICATED`、`FORBIDDEN`、`RESOURCE_NOT_FOUND`、`METHOD_NOT_ALLOWED`、`CONFLICT`、`INTERNAL_ERROR`、`DEPENDENCY_UNAVAILABLE`。

业务错误码三条铁律：

1. 名字与 SRS 逐字一致，不改写、不翻译。
2. 一个业务场景一个码，不复用。`TASK_HAS_ACTIVE_SLOT` 与 `TASK_NOT_CANCELABLE`、`INSUFFICIENT_BALANCE` 与 `CONCURRENT_MODIFICATION` 必须分开。
3. 不用 `CONFLICT` / `INTERNAL_ERROR` 兜底业务失败。前端需要靠错误码区分「可重试」与「不可重试」。

`VALIDATION_FAILED` 只用于请求体无法解析、参数类型错误、框架级校验失败；业务字段校验用 `INVALID_PARAMETER`，并在 `data.fields` 指明出错字段。

代价：

- 码表已经 28 条（`ErrorCode.java` 计数），且按「一场景一码、不复用」的规则只增不减。前端要维护这 28 条的完整映射才能给出对的提示文案，新增一个码就是前端一次发版。
- 码表按「一场景一码、不复用」只增不减，所以每个新的业务分支都必须想一个名字。拿 `CONFLICT` / `INTERNAL_ERROR` 这类通用码兜业务失败是被本条禁止的，想不出名字的时候正确做法是停下来看边界，而不是复用相近的码。
- 名字必须与 SRS 逐字一致，意味着 SRS 改名就是一次跨仓库的联动。

### #31 HTTP 状态码策略

按 HTTP 语义返回，不做「永远 200」。

| 结果 | HTTP | body.code |
|---|---|---|
| 成功 | 200 / 201 | `SUCCESS` |
| 框架级参数错误 | 400 | `VALIDATION_FAILED` |
| 业务字段不合法 | 400 | `INVALID_PARAMETER` |
| 未认证 | 401 | `UNAUTHENTICATED` |
| 无权限 / 身份不可用 | 403 | `FORBIDDEN` / `IDENTITY_NOT_AVAILABLE` |
| 不存在 | 404 | `RESOURCE_NOT_FOUND` |
| 方法不支持 | 405 | `METHOD_NOT_ALLOWED` |
| 冲突 / 已存在 | 409 | 具体业务码 / `ACCOUNT_EXISTS` |
| 账号锁定 | 423 | `ACCOUNT_LOCKED` |
| 限流 | 429 + `Retry-After` | `RATE_LIMITED` |
| 服务错误 | 500 | `INTERNAL_ERROR` |
| 依赖不可用 | 503 | `DEPENDENCY_UNAVAILABLE` |

「永远 200」会让监控、告警、客户端重试全部失效：余额不足与通道超时长得一模一样，而前者绝不能重试。

代价：

- 客户端要按状态码分支处理，不能只判 `res.ok`。`ErrorCode` 的 28 个码落在 11 个 HTTP 状态上（200、400、401、403、404、405、409、423、429、500、503），每一类都要有对应的重试或提示策略，其中 429 还要读 `Retry-After`。
- 不做「永远 200」换来的是一层耦合：HTTP 状态与 `body.code` 必须同时正确。写错一处（例如业务失败返回 200）会让监控的按状态码聚合直接失真，而这种错在功能测试里通常看不出来。
- 423（账号锁定）与 429（限流）是低频路径，本地开发和大部分测试都碰不到，等于这两条分支长期缺乏真实流量验证。

### #32 /api/ping 的三条通路

| 接口 | 触发 | 期望 |
|---|---|---|
| `GET /api/ping` | — | 200 + `SUCCESS` |
| `GET /api/ping/echo?name=` | `@NotBlank` 失败 | 400 + `VALIDATION_FAILED` |
| `GET /api/ping/boom` | 主动抛异常，仅 `dev` profile | 500 + `INTERNAL_ERROR`，响应体不含堆栈 |

404 必须被统一响应体接管。Boot 3.2+ 静态资源未命中抛 `NoResourceFoundException`，要与 `NoHandlerFoundException` 一起处理，否则 404 返回 Whitelabel JSON，格式与其它响应不一致。

代价：

- `/api/ping/boom` 是主动抛异常的端点，只靠 profile 限制在 `dev`。它的存在本身就是一条「故意制造 500」的路径，任何 profile 配置失误都会把它带上生产。
- 404 要靠统一响应体接管（`NoResourceFoundException` 与 `NoHandlerFoundException` 一起处理），多一个框架异常类型就要多一处处理，Boot 升级时新增的资源异常类型会先表现为「404 返回格式不一致」，而不是报错。
- 三条通路是给冒烟测试用的，不覆盖任何业务语义。它们能证明「HTTP 栈通」，证明不了「依赖通」。

### #33 测试切片不加载数据源

`@WebMvcTest`、纯单元测试不启动完整上下文，不加载数据源。需要 Spring 上下文但不碰数据库的测试，用 `@SpringBootTest` + 排除数据源自动配置，或直接用 Mockito 构造 Service。只有 `ESCROW_IT=true` 的集成测试才连真库。

代价：

- 集成测试默认跳过。不设 `ESCROW_IT` 时全量 `mvn test` 跑 1109 条、其中 131 条 skipped，全部来自 `@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")`（37 个类级注解，无方法级；仓库里没有 `@Disabled`，也没有 `assumeTrue`，所以 skip 只有一个来源）。设 `ESCROW_IT=true` 后跑出 1123 条、skipped 剩 4——实际执行的从 978 涨到 1119，多 141 条：131 − 4 = 127 条解除跳过，另 14 条是参数化用例在跳过时不展开、跑起来才逐个计数（`P1FailureInjectionIntegrationTest` 6→11、`P3FundContentionIntegrationTest` 1→4、`P3PayoutClaimIntegrationTest` 2→5、`P3SlotContentionIntegrationTest` 1→4），说明「跳过 131 条」这个数低于实际被挡住的用例数，真实缺口更大。没设环境变量的机器上这些用例永远不跑，覆盖率数字里它们等于不存在。
- 「需要 Spring 上下文但不碰数据库」的中间态要靠排除数据源自动配置来构造，比单纯的 `@WebMvcTest` 或纯 Mockito 都绕。这个中间态用得越多，测试上下文的配置就越容易和生产的装配产生偏差。
- CI 必须单独一个 integration job 才能覆盖这批用例，等于维护两套执行路径与两套失败判定。

## 四、基础设施

### #26 Docker 持久化用 named volume

MySQL、Redis、MongoDB 的数据卷用 named volume，不用 Windows 目录 bind mount。Windows 共享目录的权限与 I/O 性能都会让数据库不稳定。

代价：

- 数据文件在 Docker 的卷目录里（Windows 下通常是 WSL2 的虚拟磁盘内），不能用资源管理器直接浏览、复制或挂到备份工具。要备份只能 `docker exec` 出逻辑备份，或者整体备份卷。
- 想直接看某个表文件（例如确认 `ibd` 大小）必须进容器或找到卷的物理路径，跨了一层抽象。`#55` 里那条「十万行整表更新 3.15s」就是在容器内测的，宿主机上量不到同一组数。
- 卷不随 `docker compose down` 删除，好处是数据不丢，代价是「重装环境」不等于「干净环境」，残留的旧库会一直影响 Flyway 校验。

### #27 端口绑定

本地开发默认绑 `0.0.0.0`，便于宿主机与容器互访。共享环境改为 `127.0.0.1:3306:3306` 并通过 SSH 隧道访问；生产环境不直接暴露数据库端口。

代价：

- 本地开发默认绑 `0.0.0.0`，MySQL / Redis / Kafka 在局域网内可见。开发机的网络环境（例如连了公共 Wi-Fi）直接决定这些端口暴露给谁，而这一点没有任何一层在拦。
- 共享环境要改成 `127.0.0.1:3306:3306` 加 SSH 隧道，也就是说「本地能连」与「共享环境能连」是两套连接方式，连接串不能通用，切换环境必须改配置。
- 生产不暴露数据库端口这条只写在文档里，没有对应的部署检查脚本强制。

### #28 建库脚本

`docker/mysql/initdb/01-init.sql` 只做三件事：建 `escrow` 与 `escrow_test` 两个库、建应用账号、授权。不建表、不写业务数据——表结构全部由 Flyway 管理。

`escrow_test` 必须独立于 `escrow`，集成测试永远不指向开发库。

代价：

- `escrow` 与 `escrow_test` 两个库各自独立迁移。改了迁移脚本要两个库都跑一遍才能验证，只跑一个会漏掉「另一个库的 `flyway_schema_history` 与本地脚本不一致」这类问题——这个现象真实发生过（克隆库带 `R__demo_seed.sql` 的 repeatable 记录，本地 `flyway.locations` 只有 `classpath:db/migration`，启动即报 `Detected applied migration not resolved locally`）。
- `01-init.sql` 只建库不建表，所以「应用能不能起来」完全取决于 Flyway 是否成功。initdb 阶段通过不代表 schema 就位，两个阶段的失败现象要分开看。
- 集成测试永远指向 `escrow_test` 的约定靠 `TEST_DB_NAME` 环境变量，不是靠配置硬编码。传错变量名（写成 `DB_NAME`）不会报错，只会静默连到默认库上跑，表现为 `Migration checksum mismatch` 而不是「连错库」。

## 五、任务域

### #47 task / task_slot 落库口径

`task` 表**不建** `status` 列，也**不建** `remaining_slots` 列。任务状态由 `f(名额状态集合, 招募开关, 撤单标志)` 实时派生（优先级 R0–R12），剩余名额由名额集合实时计算。两者都是展示量，落库就是第二真相源。

草稿事实用 `published_at IS NULL` 表示；撤单用 `cancelled_at`；`recruiting_closed` 是独立属性（撤单或到期），与进度状态正交。

名额在**发布事务内**生成，草稿阶段没有 `task_slot` 行。`task_slot` 不冗余冻结金额——金额唯一真相源是 `fund_escrow_detail.amount`，任务域需要金额时调 fund 域 Service。

服务费一律 `Math.floorDiv(payable * rate, 10000)`，禁止 `Math.round`、禁止先转 `double`，与数据库 `CHECK (fee = FLOOR(payable * rate / 10000))` 对齐。

代价：

- 列表查询的派生成本已实测（`escrow_p3`：1000 task / 11470 task_slot，MySQL 8.0.42，`EXPLAIN ANALYZE`，n=3 取中位）：完整派生 11.7 ms（11.2 / 11.7 / 19.3），把 `remaining_slots` 换成字面量后 6.85 ms（6.44 / 6.85 / 7.26），完全不带子查询 0.35 ms（0.334 / 0.349 / 0.381）。单个 `remaining_slots` 的 `COUNT(*)` 派生约 **4.9 µs/行**，全部派生对无派生是 **33 倍**。
- **`ORDER BY ... LIMIT 20` 不减少派生次数。** 执行计划里 `Sort` 在 `Limit` 之下，必须先把 1000 行全部物化才能取前 20，子查询因此是 `loops=1000` 而不是 20。分页只截断传输，不截断计算。
- 落列换来的读收益要付写代价：11470 个 slot 对 1000 个 task，若 `remaining_slots` 落列，每次 slot 状态迁移都要多一次 task 行 UPDATE，写放大至少 11 倍。这一步的耗时没有实测，所以只写结构不写数字。
- 状态也是派生的（`f(名额状态集合, 招募开关, 撤单标志)` 优先级 R0–R12），所以「任务状态」在任何地方都不是一个可查的列。想按状态筛选只能用 `EXISTS` 表达，且必须与派生函数保持同一套优先级，两边不一致时列表与详情会给出不同结论。

### #48 任务列表检索口径

五个筛选条件：关键词、类别、报酬区间、时间范围、分页。

- 关键词：`title LIKE %kw% OR description LIKE %kw%`，trim 后为空视为不筛。
- 类别：等值匹配，自由文本 ≤32 字。
- 报酬：`unit_price` 单边或双边区间，单位分；`min > max` 返回 400。
- 时间：任务时间窗与查询区间**有交集**（`start_time <= to AND end_time >= from`，含端点）。
- 排序：默认按发布时间倒序，可选单价排序。

索引只建两条：`(recruiting_closed, published_at, id)` 与 `(recruiting_closed, unit_price, id)`。不为 `category`、`work_location`、`title` 单独建索引：低选择性列与 `LIKE '%x%'` 都用不上索引，多建只会拖慢写入。

详情可见性：草稿对非本人返回 404（不暴露存在性）；已发布任务对任何已登录用户可读；非当事人视图不含托管金额、雇主余额、结算明细、名额明细。

代价：

- 关键词是 `title LIKE '%kw%' OR description LIKE '%kw%'`（`TaskMapper.xml:28-29`），前置通配符用不上索引，只能全表扫。这条与 `D-08` 第一条是同一个事实，此处不重复展开。
- 索引只建 `(recruiting_closed, published_at, id)` 与 `(recruiting_closed, unit_price, id)` 两条，所以按 `category` / `work_location` 筛选时，这两个条件的过滤发生在回表之后。选择性低的类别值（例如「其它」占了大部分行）等于没有过滤。
- 时间窗用「有交集」判断（`end_time >= from AND start_time <= to`，含端点），不是「包含于」。这个口径下**跨月任务会在两个月的查询里各出现一次**，做月度统计时不能直接对结果求和。
- 草稿对非本人返回 404 而不是 403，代价是「存在性」被刻意隐藏——调用方无法区分「没这个任务」与「有但不是你的」，这对前端文案与客服查询都是额外负担。

### #49 任务详情三级缓存

读路径固定 `Caffeine → Redis → DB`。

- Caffeine：`taskId` 为键，`maximumSize=1000`，TTL 60s + 抖动。
- Redis：`task:detail:{taskId}`，TTL 30min + 抖动。
- 空值标记只写 Redis，TTL 60s + 抖动。

缓存对象是 `TaskDetailSnapshot`（与观察者无关的展示字段 + 名额计数），**不缓存** `TaskDetailView`。后者是否包含名额明细取决于当事人身份，按 taskId 缓存会导致越权。

写路径：事务提交后 `evict` 三层——本实例 Caffeine、Redis、其它实例的 Caffeine（Redis Pub/Sub
广播 `escrow:cache:task-detail:evict`，订阅方只清本地层，Redis 层发起方已经删过）。
不做延迟双删，不用 `@Cacheable` / `@CacheEvict`。
`evict` 必须能清掉空值标记，否则「查询不存在 → 创建 → 再查」会在 60s 内继续 404。
广播是发后即忘：失败只记 warn 不阻断业务，订阅方断线期间靠本地 60 秒 TTL 兜底。

缓存异常一律 catch 成 warn 日志后回源，缓存故障不得让详情接口返回 5xx。

代价：

- 空值标记只写 Redis（TTL 60s），所以「查询不存在 → 创建 → 再查」在 60 秒内仍然 404，除非 `evict` 能清掉这个标记。写路径必须清掉 Redis 层的空值标记：清不掉就是 404 复现，而本地层清不掉只造成读到旧标题、不会 404——两个层的失效后果不同。漏清标记的 bug 只在「先查空、再创建、立刻再查」这个序列里出现。
- 缓存异常一律 catch 成 warn 后回源，换的是「缓存故障不让详情接口 5xx」，代价是缓存故障在接口层面完全静默 —— 只能从日志和命中率看出来。
- 缓存的是 `TaskDetailSnapshot` 而不是 `TaskDetailView`，因为后者是否含名额明细取决于当事人身份。按 `taskId` 缓存视图会导致越权，所以每个请求仍要在缓存结果上再算一次身份相关的裁剪。

### #51 治理看板

`admin` 域的治理看板不在 SRS 的 FR 清单内，属于运营支撑功能。它只读聚合：用户与身份数量、任务与名额状态分布、托管与结算余额、争议与超时单量、近期审计事件。看板不提供任何写操作，所有写操作仍走各自的领域接口并留审计。

代价：

- 看板只读聚合，但它聚合的是五个域的表（identity / task / fund / settlement / dispute）。一个页面跨五个域读，等于绕过了「跨域只调 `application` 层」的约定，或者是调五个域的 Service 各一次再在内存里合并，两种做法都有代价：前者破坏分包纪律，后者把一致性判断放到看板这一层。
- 看板不在 SRS 的 FR 清单内（`FR-ADMIN` 下九条分别是用户、资质、争议、差异单、打款单、审计、配置，没有聚合看板；`FR-PAY.MANUAL.06` 提到的「运营看板」只按四种打款状态统计账龄，与这条跨五域的聚合看板不是一回事），所以它没有验收项，也没有对应的错误码。它出错时既不会被验收测试发现，也没有预定义的失败语义。
- 只读不等于零成本：每次打开看板都是若干条聚合查询，`#55` 已经把全表聚合的代价量过一次（十万账户 `GROUP BY` p50 52.54ms），看板的聚合口径比它更宽，没有索引兜底。

### #52 复式记账与唯一记账入口

资金变动一律走 `JournalService`，按复式记账写 `fund_journal_batch`（批次）与 `fund_journal_entry`（分录）。同一批次内借贷必平，批次号全局唯一，分录只追加不修改。

业务代码不得直接更新余额列。余额是分录的派生结果，由记账服务在同一事务内更新账户余额，并用 `FundLedgerGuard` 校验「可用 + 冻结 = 总额」等不变量。

代价：

- 每笔资金变动固定写 **1 个批次 + 2 条分录**（借贷各一条）；结算类固定 **3 条**。`escrow` 库实测 80 个批次 / 176 条分录，按类型：`ESCROW_HOLD` 24×2、`RECHARGE` 19×2、`ESCROW_RELEASE` 16×2、`PAYOUT_SETTLE` 16×3、`ESCROW_REFUND` 5×2。
- 分录只追加不修改，所以这个写放大是**净增长**，不像余额列可以原地覆盖。它和 `#55` 的索引写放大（31µs/行 vs 14µs/行）叠加在同一笔事务里，一笔结算实际付出的写成本是两者的乘积级叠加。
- 业务代码不得直接更新余额列，所以任何一个「只改一个字段」的诉求都要变成一次完整的记账。修一个错账不能 UPDATE，只能再记一笔反向分录，账面上因此永远保留错误痕迹。
- 唯一入口意味着 `JournalService` 是单点：它的签名变更影响所有资金场景（充值、冻结、退款、结算、争议退款五类），没有可以局部替换的余地。

## 六、技术选型偏离

### D-04 应用与中间件的部署拓扑

应用进程跑在开发机，MySQL / Redis / Kafka / MongoDB 跑在 Docker Compose。这样应用可以直接用 IDE 调试，中间件用容器保证版本一致。生产部署时应用也容器化，拓扑差异由环境变量吸收。

代价：

- 每次数据库往返都过一次虚拟网卡。压测报告里 25 ms 的恒等式耗时含这段往返，所以那些数字只能比相对量，不能当生产接口延迟看（`docs/benchmark-report.md` 第四节已写明）。
- 应用与中间件的运行时不统一：IDE 里的 JVM 堆参数与容器内不同，P5 容器化之后同一段代码的性能数字会变，届时不能拿开发机的数当基线。
- 中间件停机直接冲击开发机的调试进程。P1 场景 5 / 6 就是在这个拓扑下做的（停 Redis、停 Kafka 各约 40 秒），换到"应用也在容器里"的拓扑，这两次观测的操作方式要重写。

### D-06 本地缓存的多实例陈旧

Caffeine 本地层在单实例部署下没有一致性问题。多实例部署时，本实例的驱逐只清自己的本地层，
其它实例要靠 Redis Pub/Sub 广播（`escrow:cache:task-detail:evict`）清掉，
最长陈旧仍按 60 秒的本地 TTL 兜底。V9 起已实现广播（`TaskDetailCache.evict` 第三步，
订阅方 `TaskDetailCacheEvictionListener`），2026-12-08 双实例实测 0.38 秒内跨实例生效。

残留的代价是广播本身不可靠：`convertAndSend` 发后即忘，订阅方在广播那一刻断线就收不到，
只能等本地 TTL 自然过期；也没有确认机制，所以这条链路只能承诺「最终一致，上界 60 秒」，
不能承诺「强一致失效」。

代价：

- 那个 60 秒来自常量 `CacheConfig.LOCAL_TTL_SECONDS = 60L`，是**上限被 TTL 兜住**，不是"一定会一致"。驱逐广播已在 V9 补上（`RedisTaskDetailCacheEvictionBroadcaster`），但订阅侧断线期间的脏数据仍只能靠 TTL 兜底，广播本身不承诺强一致。
- 单实例下这层看着是白拿的，代价是**它会掩盖远端故障**：本地命中时根本不会走 Redis，所以停 Redis 那一刻读缓存的人可能毫无感知。P1 场景 5 的实测就是这个现象——这不是 bug，但排查时容易把"缓存没受影响"当成"Redis 没挂"。
- 多实例下要接受两件事：广播有传播窗口（实测 0.38 秒），订阅侧断线期间只能等 TTL。这个决定与 P5 的多实例验证撞在一起，结论是**保留本地层、用广播加 TTL 兜**——去掉本地层的话，详情读每次都过 Redis，与「缓存命中路径不占数据库连接」那条优化的前提直接冲突。

### D-07 撤单 / 到期后的托管金额展示

任务撤单或到期后，详情页仍显示**原托管金额**，而不是退款后的剩余额。这是展示口径的选择：原托管额是历史事实，剩余额是资金域的内部状态。两者都不影响账务正确性。

代价：

- 同一个任务在不同页面上的"金额"含义不同：详情页是历史托管额，资金流水是实际动帐额，报表要分别取。前端与报表各写一遍口径，就多一处不一致的风险。
- 用户视角是矛盾的：单子已撤、钱已退回，详情页仍显示托管金额，容易被读成"钱还没退"。这个歧义没有代码能消掉，只能靠文案或加一列"已退回"来区分。
- 对账时若要按任务汇总托管额与实际出款额，必须显式区分这两列，不能直接拿详情页的字段求和。

### D-08 已知代价汇总

- 关键词检索用 `LIKE '%kw%'`，数据量上来后需要全文索引或搜索引擎。
- 任务详情缓存两级（Caffeine + Redis），跨实例失效靠 Pub/Sub 广播，广播发后即忘、订阅方断线时只能等本地 60 秒 TTL 兜底。
- 集成测试需要真实 MySQL/Redis，默认跳过，由 CI 的 integration job 单独执行。

规范类条目（`#17` 时区与字符集、`#18` 表名规范）不参与代价评估：它们没有备选方案，代价为零不是因为代价小，而是因为不存在取舍。把「没有第二种做法」写成代价，只会稀释上面这些真有成本的条目。

## 七、可观测性

### #53 测试上下文默认关闭指标导出

`@SpringBootTest` 的测试类如果没有 `@AutoConfigureObservability`，Spring Boot 的测试支持会向测试上下文注入 `management.defaults.metrics.export.enabled=false`（属性源名为 `test`）。条件评估报告里对应的一行是 `management.defaults.metrics.export.enabled is considered false`。

后果是 `PrometheusMeterRegistry` 根本不被创建，注入得到的 `MeterRegistry` 是 `SimpleMeterRegistry`，强转 `PrometheusMeterRegistry` 抛 `ClassCastException`。需要抓取文本或断言端点行为的测试类必须显式加 `@AutoConfigureObservability`。

这一点顺带说明了一条一直通过、但什么也没证明的断言。`FundMetricsIntegrationTest.prometheusEndpointShouldRequireAuthentication` 断言 `/actuator/prometheus` 返回 `401`，看着像"端点存在且受保护"，而当时端点根本没有注册：安全过滤链在路由之前就拦掉了未认证请求，路径存不存在都返回 `401`。这条用例本身保留，它要验证的"未认证不可读"是成立的；但它不能用来证明端点在。能证明端点存在的只有抓到文本这一步——把注入的 `MeterRegistry` 强转成 `PrometheusMeterRegistry` 并调 `scrape()`，转不过去就说明注册表根本不是 Prometheus 的。凡是拿状态码证明端点存在的用例，都要先确认端点真的注册了。

指标存在性的断言也不要数抓取结果的行数。一个 Counter 输出 `_total` 与 `_created` 两行、一个 Timer 输出 `_count/_sum/_max` 三行，数行数只要埋三个指标就能凑够八行，判据与指标个数无关。按家族名逐个点名。

代价：

- 每个要抓指标文本的测试类都必须显式加 `@AutoConfigureObservability`。漏加的失败形式是 `ClassCastException`（注入到的是 `SimpleMeterRegistry`），报错位置在强转那一行，与「忘了加注解」相差很远。
- 这条默认值来自 Spring Boot 测试支持注入的属性源（`management.defaults.metrics.export.enabled=false`，属性源名 `test`），不是项目配置。Boot 改默认值时这条约束会静默失效或反转。

### #54 指标缺失与指标为 0 是两种状态

Micrometer 的 `registry.counter(name, tags)` 在调用的那一刻就完成注册，注册过的 Counter 即使一次都没有 `increment()`，抓取结果里也会出现该行且计数为 0。

但注册发生在代码**走到** `counter()` 的那一刻。只在失败分支里埋点时，从未失败过的场景从来没有建过这个指标，抓取结果里是整行缺失。这两种情况在告警规则里写法不同：缺失要写 `absent()` 或 `unless`，为 0 用 `== 0`，互换会得到一条永远不触发或永远触发的规则。

因此"失败才计数"语义的指标，成功路径也要调一次 `counter()`，只注册不 `increment()`，把"没出事"表达成 0 而不是缺失。落点见 `FundLedgerGuard.java:70` 的 `registerFailureCounter(scene)`。

反例是 `payout.dispatch` 这类按 `result` 分标签的指标：每个出口都会 `increment()`，无论走哪条分支指标都会出现，不需要额外登记。这条只适用于"只有失败时才有计数动作"的指标。

代价：

- 「失败才计数」语义的指标必须在成功路径也调一次 `counter()`（只注册不 `increment()`，落点 `FundLedgerGuard.java:70`），每处埋点多一次无业务意义的调用。
- 这条不能推广到所有指标：按 `result` 分标签的指标（例如 `payout.dispatch`）每个出口都会 `increment()`，不需要额外登记。判断依据是「是否存在只有失败时才发生的计数动作」，判断错了就会得到一条永远不触发或永远触发的告警规则。
