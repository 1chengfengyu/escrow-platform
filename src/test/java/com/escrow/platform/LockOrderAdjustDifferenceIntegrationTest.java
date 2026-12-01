package com.escrow.platform;

import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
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

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 对账差额调整的加锁顺序（Issue #6 的同一形状）。
 *
 * <p>{@code adjustDifference} 的 {@code delta} 正负两条分支作用于同一对账户，方向相反：
 * {@code delta > 0} 是 worker 扣、employer 加；{@code delta < 0} 是 employer 扣、worker 加。
 * 两个线程一正一负并发时，各自持有对方下一步要的行，形成 ABBA。</p>
 *
 * <p>与 {@code LockOrderSettlementIntegrationTest} 的区别：那一条的取锁次序相反发生在
 * 两个方法之间，这一条发生在同一个方法的两条分支之间，所以只修排序入口不够，
 * 还要把两条分支合并成同一个腿列表。</p>
 *
 * <p>必须真库的原因：死锁由 InnoDB 的锁等待图检测。方法内部的语句之间没有可插入的
 * 等待点，单轮只在调度恰好交错时才触发，所以跑多轮把交错机会累加起来。</p>
 *
 * @since V2
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class LockOrderAdjustDifferenceIntegrationTest {

    private static final long WORKER_ID = 2001L;
    private static final long EMPLOYER_ID = 2002L;
    private static final long AMOUNT = 100L;
    private static final long INITIAL_BALANCE = 1_000_000L;
    private static final int ITERATIONS = 50;

    @Autowired
    private FundAccountService fundAccountService;
    @Autowired
    private FundAccountMapper fundAccountMapper;
    @Autowired
    private FundJournalBatchMapper fundJournalBatchMapper;
    @Autowired
    private FundJournalEntryMapper fundJournalEntryMapper;

    @BeforeEach
    @AfterEach
    void cleanDatabase() {
        fundJournalEntryMapper.delete(null);
        fundJournalBatchMapper.delete(null);
        fundAccountMapper.delete(null);
    }

    /** 差额一正一负并发：不应出现死锁回滚。 */
    @Test
    void concurrentPositiveAndNegativeAdjustShouldNotDeadlock() throws Exception {
        long workerAccount = fundAccountService
                .getOrCreateUserAccount(WORKER_ID, AccountSubject.ACC_AVAIL).getId();
        long employerAccount = fundAccountService
                .getOrCreateUserAccount(EMPLOYER_ID, AccountSubject.ACC_AVAIL).getId();
        for (long id : new long[]{workerAccount, employerAccount}) {
            fundAccountMapper.update(null, new LambdaUpdateWrapper<FundAccount>()
                    .eq(FundAccount::getId, id)
                    .setSql("balance = " + INITIAL_BALANCE));
        }

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);

        Future<?> decreaseFuture = pool.submit(() -> {
            start.await();
            for (int i = 0; i < ITERATIONS; i++) {
                fundAccountService.adjustDifference(WORKER_ID, EMPLOYER_ID, AMOUNT);
            }
            return null;
        });
        Future<?> increaseFuture = pool.submit(() -> {
            start.await();
            for (int i = 0; i < ITERATIONS; i++) {
                fundAccountService.adjustDifference(WORKER_ID, EMPLOYER_ID, -AMOUNT);
            }
            return null;
        });

        start.countDown();
        try {
            decreaseFuture.get(120, TimeUnit.SECONDS);
            increaseFuture.get(120, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw new AssertionError(
                    "并发一正一负调整发生回滚，说明两条分支的取锁次序相反：" + e.getCause(), e.getCause());
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(fundAccountMapper.selectById(workerAccount).getBalance())
                .as("劳动者账户：调减 50 次、调增 50 次，应回到初始余额")
                .isEqualTo(INITIAL_BALANCE);
        assertThat(fundAccountMapper.selectById(employerAccount).getBalance())
                .as("雇主账户：调增 50 次、调减 50 次，应回到初始余额")
                .isEqualTo(INITIAL_BALANCE);
    }
}
