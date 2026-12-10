package com.escrow.platform;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.escrow.platform.common.error.ApiException;
import com.escrow.platform.common.error.ErrorCode;
import com.escrow.platform.fund.application.FundAccountService;
import com.escrow.platform.fund.domain.AccountSubject;
import com.escrow.platform.fund.domain.FundAccount;
import com.escrow.platform.fund.infrastructure.mapper.FundAccountMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P3 测点二：资金条件更新在并发下不透支（FR-FUND.INSUFFICIENT）。
 *
 * <p>一个账户 1000 分，每次冻结 250 分，十来个线程同时抢。余额判断写在 UPDATE 的 where 里
 * （{@code ge(balance, amount)}），所以透支只能通过「影响行数为 0」来表达，不能靠先查后改。
 * 这条用例要固定四件事：</p>
 *
 * <ol>
 *   <li>成功次数不超过「余额 / 单次金额」，永远不超</li>
 *   <li>失败只有 {@code INSUFFICIENT_BALANCE}，不出现 500</li>
 *   <li>结束时可用 + 冻结守恒，等于初始余额</li>
 *   <li>指标 {@code fund.condition_update.zero_rows{scene=freeze}} 的增量等于失败次数</li>
 * </ol>
 *
 * <p>第 4 条把代码、表和指标连起来：计数与失败数对不上，说明某条零行路径没被埋点覆盖。</p>
 *
 * <p>不收尾。删掉这批账户会让 {@code ACC_ISSUED} 失去对应的余额，恒等式随即不成立，
 * 后续任何资金操作都会被 {@code FundLedgerGuard} 拦下。留在库里是守恒的。</p>
 *
 * @since P3
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class P3FundContentionIntegrationTest {

    private static final long INITIAL_BALANCE = 1_000L;
    private static final long FREEZE_AMOUNT = 250L;
    /** 余额 / 单次金额 = 4，成功次数不可能超过这个数。 */
    private static final int CAPACITY = (int) (INITIAL_BALANCE / FREEZE_AMOUNT);

    @Autowired
    private FundAccountService fundAccountService;
    @Autowired
    private FundAccountMapper fundAccountMapper;
    @Autowired
    private MeterRegistry meterRegistry;

    /**
     * N 个线程同时冻结同一账户：成功数不超过 4，其余全部余额不足。
     *
     * @param threads 并发数
     */
    @ParameterizedTest(name = "{0} 线程冻结同一账户 250 分")
    @ValueSource(ints = {2, 4, 8, 16, 64, 256})
    void concurrentFreezeShouldNeverOverdraw(int threads) throws Exception {
        long userId = 9_100_000L + Math.abs(System.nanoTime() % 100_000L);
        fundAccountService.recharge(userId, "P3-FREEZE-" + System.nanoTime(), INITIAL_BALANCE);
        double zeroRowsBefore = zeroRowsCount();

        List<Throwable> outcomes = runConcurrently(threads,
                i -> fundAccountService.freeze(userId, FREEZE_AMOUNT));

        long successes = outcomes.stream().filter(o -> o == null).count();
        List<Throwable> failures = outcomes.stream().filter(o -> o != null).toList();

        assertThat(successes).as("成功次数不能超过 余额/单次金额")
                .isLessThanOrEqualTo(CAPACITY);
        assertThat(successes + failures.size()).as("成功 + 失败必须等于线程数")
                .isEqualTo(threads);
        assertThat(failures).allSatisfy(t -> {
            assertThat(t).as("余额不足是正常拒绝，不该抛成系统异常：%s", t)
                    .isInstanceOf(ApiException.class);
            assertThat(((ApiException) t).getErrorCode()).isEqualTo(ErrorCode.INSUFFICIENT_BALANCE);
        });

        long available = balanceOf(userId, AccountSubject.ACC_AVAIL);
        long frozen = balanceOf(userId, AccountSubject.ACC_FROZEN);
        assertThat(available + frozen).as("冻结只是科目内搬运，可用 + 冻结必须守恒")
                .isEqualTo(INITIAL_BALANCE);
        assertThat(available).as("可用余额 = 初始 - 单次金额 × 成功次数")
                .isEqualTo(INITIAL_BALANCE - FREEZE_AMOUNT * successes);
        assertThat(frozen).isEqualTo(FREEZE_AMOUNT * successes);

        assertThat(zeroRowsCount() - zeroRowsBefore)
                .as("零行计数必须等于失败次数，否则说明有零行路径没埋点")
                .isEqualTo((double) failures.size());
    }

    private double zeroRowsCount() {
        Counter counter = meterRegistry.find("fund.condition_update.zero_rows")
                .tag("scene", "freeze").counter();
        return counter == null ? 0.0 : counter.count();
    }

    private long balanceOf(long userId, AccountSubject subject) {
        FundAccount account = fundAccountMapper.selectOne(new LambdaQueryWrapper<FundAccount>()
                .eq(FundAccount::getUserId, userId)
                .eq(FundAccount::getSubject, subject));
        return account == null ? 0L : account.getBalance();
    }

    /**
     * 让 N 个线程在同一刻起跑，返回每个线程的结果（null 表示正常返回）。
     *
     * <p>起跑点用 {@code CountDownLatch} 对齐，否则并发会退化成串行，测出来的「没问题」没有意义。</p>
     */
    private List<Throwable> runConcurrently(int threads, ThreadTask task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Throwable>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        task.run(index);
                        return null;
                    } catch (Throwable t) {
                        return t;
                    }
                }));
            }
            start.countDown();
            List<Throwable> results = new ArrayList<>(threads);
            for (Future<Throwable> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 一个按下标执行的并发任务。 */
    @FunctionalInterface
    private interface ThreadTask {
        void run(int index) throws Exception;
    }
}
