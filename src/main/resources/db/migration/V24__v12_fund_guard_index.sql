-- V12-a：资金恒等式聚合的覆盖索引（docs/decisions.md #55；FR-RECON.BALANCE.01）
-- 只加索引，不改列、不改约束、不建表
-- idx_fund_account_guard：给 FundLedgerGuard.totals() 的
--   SELECT subject, owner_type, SUM(balance) ... GROUP BY subject, owner_type 用
-- 列序与 GROUP BY 一致，balance 放最后使其成为覆盖列，执行计划从 ALL + Using temporary
-- 变成 Using index（索引内扫描，不回表）。

ALTER TABLE fund_account
    ADD KEY idx_fund_account_guard (subject, owner_type, balance);
