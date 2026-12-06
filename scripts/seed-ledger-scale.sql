-- ============================================================
-- 恒等式全表扫描的规模背景账户（P3 · 测点三 · 造数据）
--
-- 用途：给 fund_account 补一批「零余额」用户账户，把行数抬到 1 万 / 10 万量级，
--       用于观察 FundLedgerGuard.assertBalanced 的全表聚合耗时如何随行数变化。
--
-- 为什么零余额是安全的：恒等式校验 ACC_ISSUED 余额 == 所有非 ISSUED 科目余额之和。
--   零余额账户对这侧和的贡献是 0，补多少都不改变平衡，末尾的校验会把它钉住。
--
-- 用法：
--   mysql -h<host> -u<user> -p --default-character-set=utf8mb4 <db> < scripts/seed-ledger-scale.sql
--   先按第一档执行（@TARGET = 10000），量完再改第二档（@TARGET = 100000）重跑。
--   脚本幂等：按固定 ID 段判重，重复执行只补差额，不会重复插。
--
-- 目标库：只能用于独立压测库。这批账户会占掉 8900 亿号段的 account id，
--   在演示库执行会污染既有数据。
--
-- 清理：DELETE FROM fund_account WHERE id BETWEEN 890000000000000000 AND 890000999999999999;
--   零余额行删除不影响恒等式；但若这些账户已被压测动过余额，删除会让恒等式失配。
-- ============================================================

-- 本次要补到的背景账户总数（第二档改成 100000）
SET @TARGET = 10000;
-- ID 段与用户段都取独立区间，避开 seed-benchmark.sql 用的 9.5e17 / 9.6e17 与 910/920 号段
SET @BASE_ID = 890000000000000000;
SET @BASE_USER = 7800000000000;

-- ---------- 0. 序号表 ----------
-- 用两列交叉而不是递归 CTE：information_schema.columns 在本机有三千多行，
-- 平方够 10 万；递归 CTE 要调 cte_max_recursion_depth，换台机器容易忘。
-- LIMIT 不认用户变量，只能拼进预处理语句；拼的是整数参数，没有注入面。
DROP TABLE IF EXISTS scale_seq;
CREATE TABLE scale_seq (n INT PRIMARY KEY);
SET @r = 0;
SET @sql = CONCAT('INSERT INTO scale_seq (n) SELECT @r := @r + 1 ',
                  'FROM information_schema.columns a, information_schema.columns b ',
                  'LIMIT ', @TARGET);
PREPARE seq_stmt FROM @sql;
EXECUTE seq_stmt;
DEALLOCATE PREPARE seq_stmt;

-- ---------- 1. 补差额 ----------
INSERT INTO fund_account (id, owner_type, user_id, subject, balance)
SELECT @BASE_ID + s.n, 'USER', @BASE_USER + s.n, 'ACC_AVAIL', 0
FROM scale_seq s
WHERE NOT EXISTS (SELECT 1 FROM fund_account a WHERE a.id = @BASE_ID + s.n);

DROP TABLE IF EXISTS scale_seq;

-- ---------- 2. 校验 ----------
-- 期望：issued = others，balanced = OK（补零余额不改变恒等式）
--       rows = 本段行数，应等于 @TARGET
SELECT (SELECT balance FROM fund_account WHERE subject = 'ACC_ISSUED') AS issued,
       (SELECT SUM(balance) FROM fund_account WHERE subject <> 'ACC_ISSUED') AS others,
       IF((SELECT balance FROM fund_account WHERE subject = 'ACC_ISSUED')
          = (SELECT SUM(balance) FROM fund_account WHERE subject <> 'ACC_ISSUED'),
          'OK', 'BROKEN') AS balanced;

SELECT COUNT(*) AS background_rows,
       SUM(balance) AS background_sum,
       (SELECT COUNT(*) FROM fund_account) AS total_rows
FROM fund_account
WHERE id BETWEEN @BASE_ID + 1 AND @BASE_ID + 1000000;
