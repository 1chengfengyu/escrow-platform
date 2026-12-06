-- ============================================================
-- 压测基线数据（P3 · 造数据）
--
-- 用法：
--   mysql -h<host> -u<user> -p<pwd> <db> < scripts/seed-benchmark.sql
--   然后执行末尾的「校验」两段，两行都应返回 OK
--
-- 规模：20 雇主 / 1000 劳动者 / 1000 任务 / 每任务 3~20 名额
--       每雇主 100 万元额度，全部用于托管后仍有剩余
--
-- 幂等：按固定 ID 段先删后插，可重复执行
--
-- 目标库：独立的压测库（本机新建的 escrow_bench）。本脚本会向 task / platform_user /
--   fund_account 批量写入固定 ID 段的记录，在演示库或生产库上执行会污染既有数据。
--   开头没有加库名守卫，执行前自己确认命令行里的库名。
--
-- 重要限制：本脚本不写 fund_journal_batch / fund_journal_entry。
--   恒等式只校验科目余额（FundLedgerGuard.totals），不校验分录完整性，
--   因此压测可用；但这批数据不能用于对账 / 审计场景。
--   若将来需要，按 JournalService.post 的分录结构补齐即可。
--
-- 密码：所有账号统一 bench123（BCrypt，10 轮，与项目 BCryptPasswordEncoder 同算法）
-- ============================================================

SET SESSION cte_max_recursion_depth = 20000;
SET @PWD = '$2a$10$ZweXivZFBApYnUnzpeOrseUB8wfRs8sHujxCkLTAGSqQyF4tm.Rq.';
SET @EMPLOYER_CREDIT = 100000000;   -- 100 万元 / 雇主（分）
SET @FEE_RATE = 300;                -- 3%，万分数

-- ---------- 0. 序号表 ----------
DROP TABLE IF EXISTS bench_seq;
CREATE TABLE bench_seq (n INT PRIMARY KEY);
SET @r = 0;
INSERT INTO bench_seq (n)
SELECT @r := @r + 1 FROM information_schema.columns LIMIT 1000;

-- ---------- 1. 清理（按依赖倒序） ----------
DELETE FROM fund_escrow_detail WHERE id BETWEEN 980000000000000000 AND 980000000000999999;
DELETE FROM fund_escrow_order  WHERE id BETWEEN 970000000000000000 AND 970000000000001999;
DELETE FROM task_slot          WHERE id BETWEEN 940000000000000000 AND 940000000000999999;
DELETE FROM task               WHERE id BETWEEN 930000000000000000 AND 930000000000001999;
DELETE FROM platform_employer_qualification WHERE id BETWEEN 915000000000000000 AND 915000000000000099;
DELETE FROM platform_user_identity WHERE id BETWEEN 916000000000000000 AND 916999999999999999;
DELETE FROM platform_user      WHERE id BETWEEN 910000000000000000 AND 910000000000000099;
DELETE FROM platform_user      WHERE id BETWEEN 920000000000000000 AND 920000000000999999;
DELETE FROM fund_account       WHERE id BETWEEN 950000000000000000 AND 950000000000000099;
DELETE FROM fund_account       WHERE id BETWEEN 951000000000000000 AND 951000000000000099;
DELETE FROM fund_account       WHERE id BETWEEN 960000000000000000 AND 960000000000999999;
DELETE FROM fund_account       WHERE id BETWEEN 999000000000000001 AND 999000000000000009;

-- ---------- 2. 账号：20 雇主 + 1000 劳动者 ----------
INSERT INTO platform_user (id, phone, email, nickname, password_hash, role, status)
SELECT 910000000000000000 + n, CONCAT('1990000', LPAD(n, 5, '0')), NULL,
       CONCAT('bench-employer-', n), @PWD, 'EMPLOYER', 'ACTIVE'
FROM bench_seq WHERE n <= 20;

INSERT INTO platform_user (id, phone, email, nickname, password_hash, role, status)
SELECT 920000000000000000 + n, CONCAT('1991000', LPAD(n, 5, '0')), NULL,
       CONCAT('bench-worker-', n), @PWD, 'WORKER', 'ACTIVE'
FROM bench_seq;

-- 身份：业务授权以 platform_user_identity 为准，role 只是注册时的默认身份
INSERT INTO platform_user_identity (id, user_id, identity_type, status)
SELECT 916000000000000000 + n, 910000000000000000 + n, 'EMPLOYER', 'ACTIVE'
FROM bench_seq WHERE n <= 20;

INSERT INTO platform_user_identity (id, user_id, identity_type, status)
SELECT 916500000000000000 + n, 920000000000000000 + n, 'WORKER', 'ACTIVE'
FROM bench_seq;

-- 资质：发布闸门默认关闭（QualificationGate.required），这里造 APPROVED
-- 是为了打开 ESCROW_QUALIFICATION_REQUIRED 时同一份数据仍可用
INSERT INTO platform_employer_qualification
    (id, user_id, subject_type, subject_name, id_last4, review_status, submitted_at, reviewed_at)
SELECT 915000000000000000 + n, 910000000000000000 + n, 'INDIVIDUAL',
       CONCAT('压测主体-', n), '0000', 'APPROVED',
       NOW() - INTERVAL 2 DAY, NOW() - INTERVAL 1 DAY
FROM bench_seq WHERE n <= 20;

-- ---------- 3. 任务：1000 个，发布态，未过期 ----------
-- unit_price 500~5000 分，slot_count 3~20，均匀分布便于观察不同规模下的抢占行为
INSERT INTO task (id, employer_id, title, description, category, unit_price, slot_count,
                  start_time, end_time, work_location, settlement_note, fee_rate, published_at)
SELECT 930000000000000000 + n,
       910000000000000000 + ((n - 1) % 20) + 1,
       CONCAT('压测任务-', n),
       CONCAT('压测基线数据，第 ', n, ' 条；用于名额抢占与资金条件更新两个测点。'),
       '压测',
       500 + (n % 10) * 500,
       3 + (n % 18),
       NOW() + INTERVAL 1 DAY,
       NOW() + INTERVAL 30 DAY,
       '压测地点',
       '验收后结算',
       @FEE_RATE,
       NOW() - INTERVAL 1 HOUR
FROM bench_seq;

-- ---------- 4. 名额：每任务 slot_count 条，全部待占用 ----------
INSERT INTO task_slot (id, task_id, seq_no, status)
SELECT 940000000000000000 + (t.n - 1) * 100 + s.n,
       930000000000000000 + t.n,
       s.n,
       'SLOT_AVAILABLE'
FROM bench_seq t
JOIN bench_seq s ON s.n <= 3 + (t.n % 18);

-- ---------- 5. 托管单与明细 ----------
INSERT INTO fund_escrow_order (id, task_id, total_amount, fee_rate, status)
SELECT 970000000000000000 + n, 930000000000000000 + n,
       (500 + (n % 10) * 500) * (3 + (n % 18)),
       @FEE_RATE, 'ESCROW_ORDER_HELD'
FROM bench_seq;

INSERT INTO fund_escrow_detail (id, escrow_order_id, slot_id, amount, status)
SELECT 980000000000000000 + (t.n - 1) * 100 + s.n,
       970000000000000000 + t.n,
       940000000000000000 + (t.n - 1) * 100 + s.n,
       500 + (t.n % 10) * 500,
       'ESCROW_DETAIL_HELD'
FROM bench_seq t
JOIN bench_seq s ON s.n <= 3 + (t.n % 18);

-- ---------- 6. 资金账户 ----------
-- 恒等式（FundLedgerGuard.totals）：ACC_ISSUED 余额 == 所有非 ISSUED 科目余额之和
-- 托管冻结只是 ACC_AVAIL → ACC_FROZEN，两个科目都是 USER 归属，总额不变

-- 雇主可用 = 额度 - 自己名下任务的托管总额
INSERT INTO fund_account (id, owner_type, user_id, subject, balance)
SELECT 950000000000000000 + n, 'USER', 910000000000000000 + n, 'ACC_AVAIL',
       @EMPLOYER_CREDIT - COALESCE((
           SELECT SUM(unit_price * slot_count) FROM task
           WHERE id BETWEEN 930000000000000000 AND 930000000000001999
             AND employer_id = 910000000000000000 + n), 0)
FROM bench_seq WHERE n <= 20;

-- 雇主冻结 = 名下任务托管总额
INSERT INTO fund_account (id, owner_type, user_id, subject, balance)
SELECT 951000000000000000 + n, 'USER', 910000000000000000 + n, 'ACC_FROZEN',
       COALESCE((
           SELECT SUM(unit_price * slot_count) FROM task
           WHERE id BETWEEN 930000000000000000 AND 930000000000001999
             AND employer_id = 910000000000000000 + n), 0)
FROM bench_seq WHERE n <= 20;

-- 劳动者可用：0（压测只抢占名额，不要求劳动者先有余额）
INSERT INTO fund_account (id, owner_type, user_id, subject, balance)
SELECT 960000000000000000 + n, 'USER', 920000000000000000 + n, 'ACC_AVAIL', 0
FROM bench_seq;

-- 系统科目：ISSUED 等于总发行额，其余为 0
INSERT INTO fund_account (id, owner_type, user_id, subject, balance) VALUES
    (999000000000000001, 'SYSTEM', NULL, 'ACC_ISSUED', 20 * @EMPLOYER_CREDIT),
    (999000000000000002, 'SYSTEM', NULL, 'ACC_PLATFORM', 0),
    (999000000000000003, 'SYSTEM', NULL, 'ACC_TRANSIT', 0),
    (999000000000000004, 'SYSTEM', NULL, 'ACC_WITHDRAWN', 0);

-- ---------- 7. 校验 ----------
-- 期望：issued = 2000000000，user_total = 2000000000，balanced = OK
SELECT (SELECT balance FROM fund_account WHERE subject = 'ACC_ISSUED') AS issued,
       (SELECT SUM(balance) FROM fund_account
        WHERE owner_type = 'USER' AND subject <> 'ACC_ISSUED') AS user_total,
       IF((SELECT balance FROM fund_account WHERE subject = 'ACC_ISSUED')
          = (SELECT SUM(balance) FROM fund_account WHERE subject <> 'ACC_ISSUED'),
          'OK', 'BROKEN') AS balanced;

-- 期望：tasks = 1000，slots = 任务数与名额数之和一致，escrow_detail = slots
SELECT (SELECT COUNT(*) FROM task WHERE id BETWEEN 930000000000000000 AND 930000000000001999) AS tasks,
       (SELECT COUNT(*) FROM task_slot WHERE id BETWEEN 940000000000000000 AND 940000000000999999) AS slots,
       (SELECT COUNT(*) FROM fund_escrow_detail WHERE id BETWEEN 980000000000000000 AND 980000000000999999) AS escrow_details,
       (SELECT COUNT(*) FROM platform_user WHERE id BETWEEN 910000000000000000 AND 920999999999999999) AS users;

-- 序号表用完即删（用普通表而非临时表：临时表在 MySQL 里不能在同一个查询中被引用两次）
DROP TABLE IF EXISTS bench_seq;
