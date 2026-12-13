package com.escrow.platform.settlement.application;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockingTaskExecutor;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 打款调度扫描的周期级计数（队列 #20 / #25）。
 *
 * <p>三个判据分别对应三件事：</p>
 * <ol>
 *   <li>{@code dispatch} 返回 {@code false} 时不能算 {@code dispatched}——否则这个数退化成
 *       「拿到锁的次数」，双实例下会虚高（队列 #25 实测 mi-a 报 18、实际出站 16）。</li>
 *   <li>锁没抢到时记 {@code skipped}，且一次 {@code dispatch} 都不该发生。</li>
 *   <li>空转周期五个标签仍然存在且为 0——没有这条，「实例在跑但没活」与
 *       「实例没在跑」在监控上分不开（队列 #20：2026-12-10 多实例实测里 mi-b 空转那一轮
 *       日志一行没有，排查时确实被读成了「实例没在跑」）。</li>
 * </ol>
 *
 * @since 队列 20 / 25
 */
class PayoutDispatchJobTest {

    private static final List<String> CYCLE_RESULTS =
            List.of("dispatched", "skipped", "notSettled", "failed", "recovered");

    private PayoutService payoutService;
    private LockingTaskExecutor lockingTaskExecutor;
    private SimpleMeterRegistry registry;
    private PayoutDispatchJob job;

    @BeforeEach
    void setUp() {
        payoutService = mock(PayoutService.class);
        lockingTaskExecutor = mock(LockingTaskExecutor.class);
        registry = new SimpleMeterRegistry();
        job = new PayoutDispatchJob(payoutService, lockingTaskExecutor, registry);
        when(payoutService.recoverStuck(anyInt())).thenReturn(0);
    }

    /** 锁抢到、但 dispatch 明确返回「没确认成功」：不能计入 dispatched。 */
    @Test
    void notSettledDispatchShouldNotCountAsDispatched() throws Throwable {
        when(payoutService.findDispatchableIds(anyInt())).thenReturn(List.of(7L));
        when(payoutService.dispatch(7L)).thenReturn(false);
        runTaskWhenLockAcquired();

        job.scan();

        assertThat(counter("dispatched")).isZero();
        assertThat(counter("notSettled")).isEqualTo(1.0);
    }

    /** 锁抢到且确认成功：计入 dispatched。与上一条构成对照，证明判据能分真假。 */
    @Test
    void settledDispatchShouldCountAsDispatched() throws Throwable {
        when(payoutService.findDispatchableIds(anyInt())).thenReturn(List.of(7L));
        when(payoutService.dispatch(7L)).thenReturn(true);
        runTaskWhenLockAcquired();

        job.scan();

        assertThat(counter("dispatched")).isEqualTo(1.0);
        assertThat(counter("notSettled")).isZero();
    }

    /** 锁没抢到：记 skipped，且不许调 dispatch。 */
    @Test
    void lockContentionShouldBeSkippedWithoutDispatch() throws Throwable {
        when(payoutService.findDispatchableIds(anyInt())).thenReturn(List.of(9L));
        doNothing().when(lockingTaskExecutor)
                .executeWithLock(any(Runnable.class), any(LockConfiguration.class));

        job.scan();

        assertThat(counter("skipped")).isEqualTo(1.0);
        assertThat(counter("dispatched")).isZero();
        verify(payoutService, never()).dispatch(9L);
    }

    /** 空转周期：五个标签全部存在且为 0。 */
    @Test
    void idleCycleShouldStillRegisterEveryResultLabel() {
        when(payoutService.findDispatchableIds(anyInt())).thenReturn(List.of());

        job.scan();

        for (String result : CYCLE_RESULTS) {
            assertThat(registry.find("payout.dispatch.cycle").tag("result", result).counter())
                    .as("空转周期也必须注册 %s，否则监控上分不清「在跑但没活」与「没在跑」", result)
                    .isNotNull();
            assertThat(counter(result)).isZero();
        }
    }

    /** dispatch 抛异常：记 failed，不中断整轮扫描。 */
    @Test
    void dispatchFailureShouldBeCountedAndNotBreakTheCycle() throws Throwable {
        when(payoutService.findDispatchableIds(anyInt())).thenReturn(List.of(11L));
        when(payoutService.dispatch(11L)).thenThrow(new IllegalStateException("通道不可用"));
        runTaskWhenLockAcquired();

        job.scan();

        assertThat(counter("failed")).isEqualTo(1.0);
        assertThat(counter("dispatched")).isZero();
    }

    private void runTaskWhenLockAcquired() throws Throwable {
        doAnswer(invocation -> {
            ((Runnable) invocation.getArgument(0)).run();
            return null;
        }).when(lockingTaskExecutor)
                .executeWithLock(any(Runnable.class), any(LockConfiguration.class));
    }

    private double counter(String result) {
        Counter found = registry.find("payout.dispatch.cycle").tag("result", result).counter();
        return found == null ? -1.0 : found.count();
    }
}
