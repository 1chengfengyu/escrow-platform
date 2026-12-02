package com.escrow.platform;

import com.escrow.platform.fund.api.FundBalanceView;
import com.escrow.platform.fund.application.FundAccountService;
import com.escrow.platform.fund.domain.AccountSubject;
import com.escrow.platform.fund.domain.FundAccount;
import com.escrow.platform.fund.infrastructure.mapper.FundAccountMapper;
import com.escrow.platform.fund.infrastructure.mapper.FundJournalBatchMapper;
import com.escrow.platform.fund.infrastructure.mapper.FundJournalEntryMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 撞键后回查的可见性：账户创建（{@code FundAccountService.insertUserAccount}）。
 *
 * <p>时序是确定的，不靠并发概率：</p>
 * <ol>
 *   <li>线程 B 在事务里先做一次一致性读，建立 read view；</li>
 *   <li>线程 A 在另一个连接上创建同一用户的可用账户并提交；</li>
 *   <li>线程 B 才调用 {@code recharge}，它内部的 {@code getOrCreateUserAccount}
 *       先查返回空、再插入撞 {@code uk_fund_account_user}、catch 里的回查仍用步骤 1 的快照。</li>
 * </ol>
 *
 * <p>因此步骤 3 的回查读不到 A 已提交的那一行，返回 null，调用方取 {@code getId()} 时失败。
 * 这与 {@code JournalService.post} 的撞键回查是同一个形状，那边的修法是把回查换成加锁读。</p>
 *
 * <p>为什么必须真库：read view 的可见性规则只有 InnoDB 能提供，假 Mapper 没有事务快照。</p>
 *
 * <p>隔离方式与 {@code RechargeIdempotencyIntegrationTest} 一致，每个方法前后清空资金三表。</p>
 *
 * @since V2
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class AccountCreateRecheckIntegrationTest {

    private static final long USER_ID = 3001L;
    private static final long RECHARGE_AMOUNT = 100L;
    private static final String REQUEST_ID = "first-recharge-3001";

    @Autowired
    private FundAccountService fundAccountService;
    @Autowired
    private FundAccountMapper fundAccountMapper;
    @Autowired
    private FundJournalBatchMapper fundJournalBatchMapper;
    @Autowired
    private FundJournalEntryMapper fundJournalEntryMapper;
    @Autowired
    private TransactionTemplate transactionTemplate;

    @BeforeEach
    @AfterEach
    void cleanDatabase() {
        fundJournalEntryMapper.delete(null);
        fundJournalBatchMapper.delete(null);
        fundAccountMapper.delete(null);
    }

    /**
     * 首次充值：并发方已经建好并提交了可用账户，本次 {@code recharge} 不应失败。
     */
    @Test
    void firstRechargeShouldNotFailWhenAccountWasCreatedByAnotherTransaction() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch readViewBuilt = new CountDownLatch(1);
        CountDownLatch accountCommitted = new CountDownLatch(1);

        Future<FundAccount> creator = pool.submit(() -> {
            await(readViewBuilt);
            FundAccount created =
                    fundAccountService.getOrCreateUserAccount(USER_ID, AccountSubject.ACC_AVAIL);
            accountCommitted.countDown();
            return created;
        });

        Future<FundBalanceView> recharger = pool.submit(() -> transactionTemplate.execute(status -> {
            // 步骤 1：建立 read view。生产路径上这一步由 recharge 之前的前置查询完成，
            // 效果相同——快照早于并发插入的提交。
            assertThat(fundAccountService.balanceOf(USER_ID, AccountSubject.ACC_AVAIL)).isZero();
            readViewBuilt.countDown();

            // 步骤 2：等对方提交
            await(accountCommitted);

            // 步骤 3：查不到 → 插入撞键 → 回查仍用步骤 1 的快照
            return fundAccountService.recharge(USER_ID, REQUEST_ID, RECHARGE_AMOUNT);
        }));

        FundAccount createdByAnother = creator.get(30, TimeUnit.SECONDS);
        try {
            FundBalanceView view = recharger.get(30, TimeUnit.SECONDS);
            assertThat(view.available())
                    .as("并发方已提交可用账户，本次充值应正常入账")
                    .isEqualTo(RECHARGE_AMOUNT);
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(fundAccountMapper.selectById(createdByAnother.getId()).getBalance())
                .as("充值金额应落在并发方创建的那个账户上")
                .isEqualTo(RECHARGE_AMOUNT);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(30, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待并发步骤超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
