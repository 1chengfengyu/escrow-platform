# 压测报告 · P3

只记实测，不写预期。每个数字对应一条可复跑的用例，复跑命令在文末。

## 一、测点三：恒等式全表扫描

入口 `FundLedgerGuard.assertBalanced:47`，每次资金操作都会调用一次。三档行数、同一台机器、同一库，200 轮取分位：

| 账户行数 | p50 | p99 | max |
|---|---|---|---|
| 1,044 | 4.90 ms | 10.89 ms | 23.23 ms |
| 11,044 | 24.10 ms | 45.17 ms | 57.08 ms |
| 101,044 | 185.54 ms | 677.70 ms | 758.21 ms |

行数 9.7 倍（1 万 → 10 万），p50 涨 7.7 倍、p99 涨 15 倍。**接近线性，尾部劣于均值。**

判据是「10 万行时 p99 超过 50 ms 即为瓶颈」。实测 677 ms，超判据 13 倍。

### 为什么慢

`totals():133-154` 没有用 SQL 聚合，而是 `fundAccountMapper.selectList(...)` 把 `subject / balance / owner_type` 三列**全部行拉进 JVM**，再在 Java 里 `Math.addExact` 累加。10 万行意味着每次调用要传 30 万个字段值过 JDBC。

p99 是 p50 的 3.6 倍，说明尾部不是同一条慢 SQL，更像行对象分配引发的 GC 或连接上排队；这一条只有分档数据，没有 GC 日志，属于**未定位**。

### 代价的另一面

选 `selectList` 不是随手写的：Java 侧 `Math.addExact` 能在溢出时抛异常，而 SQL 的 `SUM()` 超过 BIGINT 会静默回绕（严格模式下报错，取决于 `sql_mode`）。这不是「写错了」，是「用性能换溢出可见性」。

改法是把聚合下推（`SELECT subject, owner_type, SUM(balance) ... GROUP BY`），代价是要么接受 BIGINT 回绕，要么加一道 `CAST`/溢出检查。**这条留给决策回检，本报告不改代码。**

## 二、其余四个测点

四条都是布尔判据，不出曲线。结论与复跑命令：

| 测点 | 判据 | 实测 |
|---|---|---|
| 一 名额抢占 | 非 AVAILABLE 行数 = 1 | 2/4/8/16 档全部恰好 1 成功 + N-1 个 `SLOT_TAKEN` |
| 二 资金条件更新 | 成功数 ≤ 余额/金额 | 余额 1000、单次 250 时上限 4，8/16 档恰好 4 成功，AVAIL+FROZEN 守恒 |
| 四 打款抢占 | 非 skipped 事件 = 1 | 8 线程 `skipped+7 fail+1 success+0 store_error+0` |
| 五 双入口退款 | 只退一次 | 100 轮双线程，102 任务对应 102 条退款批次，赢家 87 到期 / 15 撤单 |

四条都做过变异验证：拆掉实现里的关键谓词后，用例转红且失败信息指向具体断言（详见各用例的 Javadoc 与 PR 记录）。

## 三、复跑

```bash
# 准备规模数据（1 万档；第二档把脚本里 @TARGET 改成 100000 重跑，幂等）
mysql -h<host> -u<user> -p --default-character-set=utf8mb4 <db> < scripts/seed-ledger-scale.sql

# 测点三
ESCROW_IT=true DB_HOST=<host> TEST_DB_NAME=<db> mvn -Dtest=P3LedgerScaleIntegrationTest test

# 测点一/二/四/五
ESCROW_IT=true DB_HOST=<host> TEST_DB_NAME=<db> \
  mvn -Dtest='P3SlotContentionIntegrationTest,P3FundContentionIntegrationTest,P3PayoutClaimIntegrationTest,P3RefundDualEntryIntegrationTest' test
```

测点三的用例不写数据，只测量当前行数，所以三档之间要手动跑一次补数脚本、量完再补下一档。

## 四、这套数字不能说明什么

- **不是吞吐**。应用在宿主机、MySQL 在 VM，中间隔着虚拟网卡，测出来的耗时包含网络往返，不能当作生产环境的接口延迟。
- **不是容量上限**。并发数只用于触发争用，没有做加压找饱和点。
- **多实例未验证**。所有数据来自单实例单库。
- 测点三的 10 万行是零余额背景账户，真实用户账户的索引厚度和它不同，只能看量级不能看绝对值。
