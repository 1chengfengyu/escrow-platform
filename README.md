# 灵活用工任务结算与报酬托管平台

面向灵活用工场景的一体化平台：雇主发布任务并托管报酬，劳动者报名、签约、履约，验收后自动结算；争议进入平台仲裁，资金全程可追溯。

项目按生产系统的标准实现，重点在**资金一致性、状态机闭环、权限边界与可验证性**：资金变动只有复式分录一个入口，状态迁移都是条件更新加受影响行数判定，对外承诺都有测试或验收脚本对应。

## 业务闭环

```
发布任务 → 冻结托管 → 报名 → 录用 → 签约 → 履约 → 验收 → 结算 → 打款
                │                                      │
                └──────── 撤单 / 到期退款 ─────────────┘
                                                       │
                                                  争议 → 仲裁 → 退款 / 放款
```

| 阶段 | 关键规则 |
|---|---|
| 发布 | 发布即托管：生成名额、冻结报酬、写托管单与分录在同一本地事务完成 |
| 报名 | 名额先到先得，条件更新保证并发下不超卖 |
| 录用 | 同一名额只能有一个有效录用；重复录用返回明确业务码 |
| 签约 | 合同条款快照，后续变更不回溯修改已签内容 |
| 履约 | 交付物、验收、驳回、重交形成完整记录 |
| 结算 | 服务费按万分比向下取整，与数据库 CHECK 约束对齐，差 1 分即失败 |
| 打款 | 打款单、尝试记录、通道结果、重试与人工复核分离 |
| 对账 | 日终对账、差异单、冲正、归档；差异必须有人处理，不自动抹平 |
| 争议 | 仲裁可冻结结算、调取聊天证据、执行退款或放款 |

## 界面

| 首页 | 雇主台 |
|---|---|
| ![首页](docs/screenshots/home.jpg) | ![雇主台](docs/screenshots/employer-dashboard.jpg) |

| 劳动者台 | AI 找活 |
|---|---|
| ![劳动者台](docs/screenshots/worker-dashboard.jpg) | ![AI 找活](docs/screenshots/ai-find-work.jpg) |

## 技术栈

| 层 | 选型 |
|---|---|
| 语言与框架 | Java 17、Spring Boot 3.5.16 |
| 持久化 | MyBatis-Plus 3.5.18、MySQL 8.0.42、Flyway 24 个迁移 |
| 缓存与会话 | Redis 7.4、Spring Session、Caffeine 两级缓存 |
| 安全 | Spring Security、BCrypt、Redis 限流、四级授权 |
| 消息与异步 | Kafka（KRaft）、死信管理、发送失败降级写库 |
| 文档归档 | MongoDB 7（对账报文） |
| AI | Spring AI 1.1.8、DeepSeek 兼容接入、可切换 stub/live |
| 前端 | Vue 3.5、TypeScript 5.9、Vite 7、Pinia 3、Naive UI、Tailwind CSS 4 |
| 可观测性 | Actuator、结构化日志、traceId 全链路、AI 调用轨迹与成本台账 |

## 架构

```mermaid
flowchart TB
  subgraph Web["Vue 3 控制台"]
    W["劳动者端"]; E["雇主端"]; A["管理端"]
  end
  subgraph API["Spring Boot 单体（按域分包）"]
    I["identity"]; T["task"]; G["engagement"]
    F["fund"]; S["settlement"]; D["dispute"]
    AI["ai"]; C["common"]
  end
  subgraph Data["数据与基础设施"]
    M[(MySQL)]; R[(Redis)]; K[(Kafka)]; MG[(MongoDB)]
  end
  Web --> API
  API --> M
  API --> R
  API --> K
  API --> MG
```

七个业务域按 `api / application / domain / infrastructure` 四层组织，跨域只调用对方 `application` 层 Service。`common` 承载统一响应、异常映射、安全过滤器链、审计、通知、会话与聊天。

### 资金一致性

- 复式记账：批次 + 分录，批内借贷必平，分录只追加不修改。
- 余额是分录的派生结果，业务代码不直接更新余额列。
- 不变量校验：可用 + 冻结 = 总额；托管明细与名额一一对应。
- 幂等：业务单据号全局唯一，重复请求命中幂等键返回原结果。
- 并发：条件更新（`WHERE balance >= ?`），影响行数为 0 即失败；不启用版本号乐观锁。
- 对账：日终批次、差异单、冲正、人工复核四段分离。

### 状态机

任务、名额、报名、合同、托管单、打款单、争议各有显式状态机。状态只表达事实，**不作为业务守卫**；守卫直接判定名额集合、时间与资金状态，避免「状态字段写错导致越权操作」。

### 权限

- 一个账号可同时拥有雇主与劳动者身份，业务授权以身份表为准。
- 管理端按角色分级：客服、财务、仲裁、超级管理员，敏感操作二次校验。
- 401 与 403 分离；账号锁定返回 423，限流返回 429 + `Retry-After`。
- 管理端所有写操作留审计记录，包含操作人、对象、前后值与 traceId。

## AI 应用能力

AI 不是外挂的聊天框，而是嵌在「找人」和「问答」两条业务路径里的检索与生成链路：

```
口语查询 → 槽位解析 → 词法检索 → 规则/模型重排 → 抽取式答案 → 引用校验 → 轨迹与成本
```

| 能力 | 实现 |
|---|---|
| 查询理解 | 把「找个会装空调的，周末有空，三百以内」解析为结构化槽位 |
| 候选人检索 | 中文二元切分 + 同义词扩展 + 字段加权 |
| 重排 | 确定性融合分基线，模型重排可灰度；位移守卫超阈值整次作废 |
| 规则问答 | 只允许引用知识库片段原文，引用为空即弃答 |
| 推荐理由 | 模板化生成，每个字段可回溯到画像来源 |
| 降级 | 无 key / 模型异常时走 stub，接口照常返回并标 `degraded=true` |
| 成本 | 每次调用记录 token、耗时、是否回退、是否命中缓存；按日原子累加 |

离线评测的八项指标与复现方式见 [docs/ai-engineering.md](docs/ai-engineering.md)。核心结果：槽位 micro-F1 0.9948、NDCG@5 0.9898、HitRate@3 1.0、引用准确率 0.95、幻觉率 0、Judge 4.72（20 条 × 3 轮，`deepseek-chat`）。这些数字基于 10 人 fixture，只用于同语料、同 prompt 版本的回归对比，不代表线上效果。

## 测试与验证

```
mvn test
Tests run: 1137, Failures: 0, Errors: 0, Skipped: 135
```

- **1002 条默认执行**：单元测试、Web 层契约测试、状态机与纯函数测试、schema 契约测试。
- **135 条集成测试**：由 `ESCROW_IT=true` 门控，需要真实 MySQL/Redis；默认跳过。设了 `ESCROW_IT=true` 是 `Tests run: 1157, Skipped: 5`——参数化用例跳过时不展开、执行时按参数展开，所以两档总数不同。
- **前端**：`npm run typecheck` + `npm run build`，53 个页面组件全部参与类型检查。
- **端到端**：`scripts/verify-v12-e2e.ps1` 共 10 项检查——3 项前端（53 个路由组件存在、typecheck、build）+ 7 项 HTTP 冒烟（`/api/ping`、注册、登录带会话、`/api/identity/me`、任务分页契约、通知未读数、劳动者访问管理端 403）。
- **AI 评测**：`AiEvalTest` 固定语料回归；`AiLiveEvalTest` 在配置 key 后回填 Judge 分数。

CI 分两个 job：`test` 跑默认测试与前端构建，`integration` 起 MySQL + Redis 跑真库测试。两个 job 都必过，任一失败整条 workflow 变红。

## 性能

三个数字，都来自 [docs/benchmark-report.md](docs/benchmark-report.md)（同机、同库，复跑命令在报告文末）：

- **资金守卫的开销**。`FundLedgerGuard` 在九处资金事务里各调一次。10 万账户行时 p50 / p99 是 185.54 / 677.70 ms；把聚合下推到 SQL 后 52.54 / 70.94 ms；再补覆盖索引后 25.09 / 31.22 ms，p99 与 p50 的比值从 3.65 收到 1.24。代价是 `fund_account` 的写放大 2.2 倍（十万行整表更新 3.15 s 对 1.42 s），取舍依据是守卫每次省 27 ms、而一笔事务动两到四个账户只多付五十微秒。
- **并发下的正确性**。名额抢占、资金条件更新、打款抢占、双入口退款四处，档位从 2 扩到 256，赢家恒为 1、成功数恒为余额允许的上限。这不等于「扛住了 256 并发」：连接池取 Spring Boot 默认 10 条，256 个线程是排队穿过这 10 条连接，扩档验的是原子性，不是容量。
- **任务详情接口的拐点**。32 并发就顶到连接池上限，扩池到 64 只把等待从池搬回数据库。根因是缓存命中路径仍然占着一条连接；把事务收窄后，同池、同脚本下 64 并发的吞吐提到 3.9 倍、P99 降到五分之一，数据库不再出现在这条路径上。

没有 QPS 列：前四处的判据都是布尔量（恰好 1 个赢家、不超过上限、只退一次），第三处测的是单条 SQL 的耗时而不是接口吞吐。要报吞吐，得先有饱和点、拐点与瓶颈归因（CPU / GC / 连接池 / 锁），这三样都没有。报告第四节列了六条「这套数字不能说明什么」，包括压测机与应用同机、只压了一个读接口。

## 快速开始

### 依赖

- JDK 17、Maven 3.9+
- Node.js 22+、npm 10+
- Docker Desktop 或 Docker Engine + Compose v2

### 启动中间件

```bash
docker compose --profile core up -d
```

默认启动 MySQL 8.0.42 与 Redis 7.4。需要 Kafka 或 MongoDB 归档时追加 `--profile kafka` / `--profile v6`。

### 启动后端

```bash
mvn spring-boot:run
```

默认监听 `8080`，Flyway 自动建表。健康检查：

```bash
curl http://localhost:8080/actuator/health
```

### 启动前端

```bash
cd frontend
npm ci
npm run dev
```

默认监听 `5173`，开发代理指向 `http://localhost:8080`。

### 环境变量

复制 `.env.example` 为 `.env` 后按需修改。所有口令都有本地演示默认值（`dev_` 前缀），**不得用于任何真实环境**。真实口令只写在本地 `.env` 或部署环境变量里，仓库不保存任何凭据。

## 目录结构

```
src/main/java/com/escrow/platform/
├── identity/        账号、身份、资质、登录与会话
├── task/            任务草稿、发布、名额、检索
├── engagement/      报名、录用、合同、履约、验收、评价
├── fund/            账户、托管、分录、余额不变量
├── settlement/      结算、打款、重试、对账、差异处理
├── dispute/         争议、证据、仲裁、执行
├── admin/           治理看板、用户与资质管理
├── ai/              查询理解、检索、重排、问答、轨迹、成本
└── common/          响应体、异常、安全、审计、通知、聊天、缓存

src/main/resources/db/migration/   Flyway 迁移（24 个）
src/test/java/                     单元、契约、集成测试（182 个文件）
frontend/src/                      Vue 3 控制台（74 个组件，53 个页面、59 条路由）
scripts/                           本地验收与演示脚本
docs/                              需求、架构、AI、验证与决策记录
```

## 设计文档

| 文档 | 内容 |
|---|---|
| [docs/requirements.md](docs/requirements.md) | 154 条功能需求 + 33 条非功能需求，含验收标准 |
| [docs/tech-stack.md](docs/tech-stack.md) | 版本锁定与偏离规则 |
| [docs/version-history.md](docs/version-history.md) | 三个发布点、需求覆盖、六处关键取舍 |
| [docs/architecture.md](docs/architecture.md) | 模块、数据模型、资金链路、状态机、权限 |
| [docs/ai-engineering.md](docs/ai-engineering.md) | AI 链路、评测口径、降级与成本 |
| [docs/verification.md](docs/verification.md) | 测试分层、运行方式、验收记录 |
| [docs/benchmark-report.md](docs/benchmark-report.md) | 压测：五个测点、拐点归因、复跑命令 |
| [docs/security-selfcheck.md](docs/security-selfcheck.md) | 安全自查：逐项给坐标，附明知没防的部分 |
| [docs/decisions.md](docs/decisions.md) | 架构决策记录（ADR） |
| [docs/limitations.md](docs/limitations.md) | 已知限制与后续演进 |
| [docs/retrospective.md](docs/retrospective.md) | 复盘：经住检验的决定、被推翻的判断、如果重来 |

## 适用范围

- **资金链路可复现，渠道是模拟的。** 充值、打款、回调走本地通道；打款侧有七种注入模式（`ChannelMode`：成功 / 失败 / 超时 / 应答丢失 / 重复回调 / 通道漏记 / 金额不符），验的是状态机与账本，不是外部通道的真实行为。接真实渠道要换 `PaymentChannel` 实现，并补对账文件解析。
- **检索是词法匹配。** 任务标题与描述走 `LIKE` + 中文二元切分 + 同义词 + 字段加权，按容量口径的 10 万任务规模实现（[requirements.md](docs/requirements.md) A-01）；要语义召回得加向量索引，接口契约不用改。
- **任务详情两级缓存，写后广播驱逐。** 读路径 `Caffeine → Redis → DB`，本地层 TTL 60 秒兜底，跨实例靠 Redis Pub/Sub；广播发后即忘，所以承诺的是「最终一致，上界 60 秒」。
- **AI 评测是回归口径。** 固定 10 人 fixture，指标用于比较两次改动的差异，不预测线上分布；评测的目的是「这次改动有没有把上一版变差」。
- **验证范围。** 默认档 1002 条不依赖中间件；135 条真库用例由 CI 的 `integration` job 执行。多实例验到会话共享、缓存跨实例失效、定时任务互斥、充值幂等、打款扫描互斥五处；压测定位到任务详情接口的拐点（32 并发顶到连接池）；MySQL 主从做过主库停机与手工提升演练。

展开与代价见 [docs/limitations.md](docs/limitations.md)。

## 项目状态与来源

本仓库以 **v1.0.0** 为起点；之后的改动都走分支 + PR 合并，提交信息写现象、证据、改法与验收，这部分历史完整可查。

开发过程记录在仓库内容里，可逐条查证（计数均为 `src/main/java` 中的出现次数，2026-12-13 统计）：

| 证据 | 数量 | 说明 |
|---|---:|---|
| Flyway 迁移 | 24 | `db/migration/` 下按 `V1` → `V24` 严格递增，每个迁移只增不改 |
| `@since Vn` 标注 | 440 | 标注每个类、方法引入的版本 |
| 需求编号引用 | 430 | `FR-*` / `NFR-*`，可定位到 [需求规格](docs/requirements.md) 的 154 条功能需求与 33 条非功能需求 |
| 决策引用 | 141 | `decisions.md #N`，指向 [架构决策记录](docs/decisions.md) 的 38 条：34 条编号决策 + 4 条技术选型偏离（`D-04` / `D-06` / `D-07` / `D-08`） |
| 发布记录 | — | [docs/version-history.md](docs/version-history.md) 记录三个发布点与六处关键取舍 |

## License

[MIT](LICENSE)
