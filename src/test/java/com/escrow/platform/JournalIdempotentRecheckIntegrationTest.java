package com.escrow.platform;

import com.escrow.platform.fund.application.FundAccountService;
import com.escrow.platform.fund.application.JournalService;
import com.escrow.platform.fund.domain.AccountSubject;
import com.escrow.platform.fund.domain.JournalBizType;
import com.escrow.platform.fund.domain.JournalDirection;
import com.escrow.platform.fund.domain.JournalEventType;
import com.escrow.platform.fund.domain.JournalTriggerType;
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
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 记账幂等回查能否看到并发事务刚提交的批次（Q15）。
 *
 * <p>{@code JournalService.post} 的写入路径是 INSERT → 撞唯一键 → SELECT 回查。
 * 回查是普通一致性读，用的是事务的 read view；而 {@code post} 是 {@code REQUIRED}，
 * 加入调用方事务，调用方在调它之前通常已经 SELECT 过业务对象（托管单、明细、结算单），
 * read view 早已建立。此时回查读不到并发事务后来提交的那一行，拿到 {@code null}
 * 就走 {@code throw e}，调用方看到 500，而不是幂等返回既有批次。</p>
 *
 * <p>本用例构造的正是这个时序：B 先读一次表建立 read view，等 A 插入并提交之后再调
 * {@code post}，让它撞键回查。A 与 B 使用同一个 {@code bizNo}。</p>
 *
 * <p>必须真库：read view 是 InnoDB 的行为，假 Mapper 里没有事务也没有快照。</p>
 *
 * @since V2
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class JournalIdempotentRecheckIntegrationTest {

    private static final long USER_ID = 2001L;
    private static final long AMOUNT = 100L;
    private static final String BIZ_NO = "Q15-REPLAY";

    @Autowired
    private JournalService journalService;
    @Autowired
    private FundAccountService fundAccountService;
    @Autowired
    private FundAccountMapper fundAccountMapper;
    @Autowired
    private FundJournalBatchMapper fundJournalBatchMapper;
    @Autowired
    private FundJournalEntryMapper fundJournalEntryMapper;
    @Autowired
    private PlatformTransactionManager transactionManager;

    @BeforeEach
    @AfterEach
    void cleanDatabase() {
        fundJournalEntryMapper.delete(null);
        fundJournalBatchMapper.delete(null);
        fundAccountMapper.delete(null);
    }

    /**
     * 同一 bizNo 并发两次：后到的请求应幂等返回同一批次，而不是抛异常。
     */
    @Test
    void concurrentPostWithSameBizNoShouldReturnSameBatch() throws Exception {
        Long accountId = fundAccountService
                .getOrCreateUserAccount(USER_ID, AccountSubject.ACC_AVAIL).getId();
        TransactionTemplate tx = new TransactionTemplate(transactionManager);
        CountDownLatch firstInserted = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);

        Future<Long> first = pool.submit(() -> tx.execute(status -> {
            Long batchId = postOnce(accountId).getId();
            firstInserted.countDown();
            sleepQuietly(1_500L);
            return batchId;
        }));

        Future<Long> second = pool.submit(() -> tx.execute(status -> {
            // 建立 read view：调用方在调 post 之前都会先查业务对象
            fundAccountMapper.selectList(null);
            awaitQuietly(firstInserted);
            // 等 A 提交，保证 B 的 INSERT 真的撞在唯一键上
            sleepQuietly(2_000L);
            return postOnce(accountId).getId();
        }));

        Long firstId = first.get(30, TimeUnit.SECONDS);
        Long secondId = second.get(30, TimeUnit.SECONDS);
        pool.shutdown();

        assertThat(secondId)
                .as("第二次调用应命中幂等、返回同一批次")
                .isEqualTo(firstId);
        assertThat(fundJournalBatchMapper.selectCount(null))
                .as("只应留下一个批次")
                .isEqualTo(1L);
        assertThat(fundJournalEntryMapper.selectCount(null))
                .as("只应留下两条分录，第二次不再写")
                .isEqualTo(2L);
    }

    private com.escrow.platform.fund.domain.FundJournalBatch postOnce(Long accountId) {
        return journalService.post(
                JournalBizType.RECHARGE,
                BIZ_NO,
                JournalEventType.ACCOUNT_ISSUE,
                JournalTriggerType.USER,
                "幂等回查用例",
                List.of(
                        new JournalService.EntryDraft(accountId, AccountSubject.ACC_AVAIL,
                                JournalDirection.DEBIT, AMOUNT),
                        new JournalService.EntryDraft(accountId, AccountSubject.ACC_AVAIL,
                                JournalDirection.CREDIT, AMOUNT)));
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("用例被中断", e);
        }
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("等待第一笔插入超时");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("用例被中断", e);
        }
    }
}
