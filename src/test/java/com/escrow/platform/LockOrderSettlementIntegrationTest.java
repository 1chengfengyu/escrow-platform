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
 * 结算与冲正的加锁顺序（Issue #6）。
 *
 * <p>两笔操作走同一组账户，但取锁次序相反：
 * {@code settlePayout} 是 TRANSIT → worker → PLATFORM → employer，
 * {@code reversePayout} 是 worker → PLATFORM → employer → TRANSIT。
 * 所有语句都是 {@code UPDATE ... WHERE id = ?}，主键单行锁，
 * 不经过优化器选索引，所以这不是「谓词写法的偶然」，只要两个事务交错到
 * 「各自持有对方下一步要的行」就会撞。</p>
 *
 * <p>必须真库的原因：死锁由 InnoDB 的锁等待图检测，假 Mapper 没有锁，
 * 也无法证明两个事务真的互相等待。</p>
 *
 * <p>为什么用多轮并发而不是 {@code CountDownLatch} 精确插队：方法内部的语句之间
 * 没有可插入的等待点，单轮只在调度恰好交错时才触发。跑 50 轮把交错机会累加起来，
 * 改前应稳定出现 1213，改后 50 轮全过。</p>
 *
 * <p>隔离方式与 {@code RechargeIdempotencyIntegrationTest} 一致，每个方法前后清空资金三表。</p>
 *
 * @since V2
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class LockOrderSettlementIntegrationTest {

    private static final long WORKER_ID = 1001L;
    private static final long EMPLOYER_ID = 1002L;
    private static final long TRANSIT_AMOUNT = 1_000L;
    private static final long ACTUAL_AMOUNT = 500L;
    private static final long FEE_AMOUNT = 300L;
    private static final long EMPLOYER_REFUND = 200L;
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

    /** 结算与冲正并发：不应出现死锁回滚。 */
    @Test
    void concurrentSettleAndReverseShouldNotDeadlock() throws Exception {
        long workerAccount = account(WORKER_ID, AccountSubject.ACC_AVAIL);
        long employerAccount = account(EMPLOYER_ID, AccountSubject.ACC_AVAIL);
        long platformAccount = fundAccountService
                .getOrCreateSystemAccount(AccountSubject.ACC_PLATFORM).getId();
        long transitAccount = fundAccountService
                .getOrCreateSystemAccount(AccountSubject.ACC_TRANSIT).getId();
        for (long id : new long[]{workerAccount, employerAccount, platformAccount, transitAccount}) {
            fundAccountMapper.update(null, new LambdaUpdateWrapper<FundAccount>()
                    .eq(FundAccount::getId, id)
                    .setSql("balance = " + INITIAL_BALANCE));
        }

        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);

        Future<?> settleFuture = pool.submit(() -> {
            start.await();
            for (int i = 0; i < ITERATIONS; i++) {
                fundAccountService.settlePayout(WORKER_ID, EMPLOYER_ID,
                        TRANSIT_AMOUNT, ACTUAL_AMOUNT, FEE_AMOUNT, EMPLOYER_REFUND);
            }
            return null;
        });
        Future<?> reverseFuture = pool.submit(() -> {
            start.await();
            for (int i = 0; i < ITERATIONS; i++) {
                fundAccountService.reversePayout(WORKER_ID, EMPLOYER_ID,
                        ACTUAL_AMOUNT, FEE_AMOUNT, EMPLOYER_REFUND);
            }
            return null;
        });

        start.countDown();
        try {
            settleFuture.get(120, TimeUnit.SECONDS);
            reverseFuture.get(120, TimeUnit.SECONDS);
        } catch (ExecutionException e) {
            throw new AssertionError(
                    "并发结算与冲正发生死锁回滚，说明两个事务的取锁次序相反：" + e.getCause(), e.getCause());
        } finally {
            pool.shutdown();
            assertThat(pool.awaitTermination(10, TimeUnit.SECONDS)).isTrue();
        }

        assertThat(fundAccountMapper.selectById(workerAccount).getBalance())
                .as("劳动者账户：结算加 50 次、冲正减 50 次，应回到初始余额")
                .isEqualTo(INITIAL_BALANCE);
        assertThat(fundAccountMapper.selectById(employerAccount).getBalance())
                .as("雇主账户：结算加 50 次、冲正减 50 次，应回到初始余额")
                .isEqualTo(INITIAL_BALANCE);
        assertThat(fundAccountMapper.selectById(platformAccount).getBalance())
                .as("平台账户：结算加 50 次、冲正减 50 次，应回到初始余额")
                .isEqualTo(INITIAL_BALANCE);
        assertThat(fundAccountMapper.selectById(transitAccount).getBalance())
                .as("在途账户：结算减 50 次、冲正加 50 次，应回到初始余额")
                .isEqualTo(INITIAL_BALANCE);
    }

    private long account(long userId, AccountSubject subject) {
        return fundAccountService.getOrCreateUserAccount(userId, subject).getId();
    }
}
