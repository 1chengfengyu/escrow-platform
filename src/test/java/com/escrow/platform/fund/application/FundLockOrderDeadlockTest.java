package com.escrow.platform.fund.application;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DeadlockLoserDataAccessException;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 队列 #3 / Q10：{@code freeze} 与 {@code refund} 的加锁顺序相反，并发下构成 ABBA。
 *
 * <p>{@code freeze} 先条件扣 {@code ACC_AVAIL}（{@link FundAccountService#freeze} 的第一个
 * UPDATE），再给 {@code ACC_FROZEN} 加等额；{@code refund} 反过来，先扣 {@code ACC_FROZEN}
 * 再给 {@code ACC_AVAIL} 加。同一用户并发走这两条路径时，两个事务各自持有对方要的锁，
 * 形成 ABBA。</p>
 *
 * <p>这条用例要固定一件事：<b>并发 freeze + refund 不出现死锁</b>。
 * 判据是「没有任何一次调用抛 {@link DeadlockLoserDataAccessException} 或其它
 * {@link ConcurrencyFailureException}」——余额不足属于正常拒绝，单独放行。</p>
 *
 * <p>写它的时候先跑过一遍：改之前应当转红（能抓到死锁），改之后应当全绿。
 * 抓不到死锁也不代表没问题——只说明窗口太窄，那时退化为「锁序统一」的静态判据，
 * 不能把「没抓到」当成「不存在」。</p>
 *
 * @since 队列 #3
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class FundLockOrderDeadlockTest {

    /** 初始充值额：留足余量，保证循环中不会因为余额不足而失败。 */
    private static final long INITIAL_BALANCE = 20_000L;
    /** 先冻结一笔，让 refund 侧有余额可扣。 */
    private static final long SEED_FROZEN = 10_000L;
    /** 每轮只搬 1 分，避免余额被搬空导致后半程全是余额不足。 */
    private static final long STEP = 1L;
    /** 轮数：太少抓不到窗口，太多会让用例跑成分钟级。 */
    private static final int ROUNDS = 300;

    @Autowired
    private FundAccountService fundAccountService;

    @Test
    void concurrentFreezeAndRefundShouldNotDeadlock() throws Exception {
        long userId = 9_300_000L + Math.abs(System.nanoTime() % 100_000L);
        fundAccountService.recharge(userId, "DL-SEED-" + System.nanoTime(), INITIAL_BALANCE);
        fundAccountService.freeze(userId, SEED_FROZEN);

        List<Throwable> concurrencyFailures = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                CyclicBarrier barrier = new CyclicBarrier(2);
                Future<?> freezer = pool.submit(() ->
                        runOne(barrier, () -> fundAccountService.freeze(userId, STEP), concurrencyFailures));
                Future<?> refunder = pool.submit(() ->
                        runOne(barrier, () -> fundAccountService.refund(userId, STEP), concurrencyFailures));
                freezer.get(30, TimeUnit.SECONDS);
                refunder.get(30, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(concurrencyFailures)
                .as("freeze 与 refund 锁序相反，并发下不应出现死锁或锁等待失败")
                .isEmpty();
    }

    private void runOne(CyclicBarrier barrier, Runnable action, List<Throwable> concurrencyFailures) {
        try {
            barrier.await(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            concurrencyFailures.add(e);
            return;
        }
        try {
            action.run();
        } catch (ConcurrencyFailureException e) {
            concurrencyFailures.add(e);
        } catch (RuntimeException e) {
            // 余额不足、状态非法都属于正常拒绝，不计入死锁判据
        }
    }
}
