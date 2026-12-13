package com.escrow.platform.settlement.application;

import com.escrow.platform.common.web.TraceContext;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.javacrumbs.shedlock.core.LockConfiguration;
import net.javacrumbs.shedlock.core.LockingTaskExecutor;
import org.springframework.context.annotation.Profile;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 打款调度补偿（FR-JOB.PAYOUT.01、JOB.LOCK.01）。
 *
 * <p><b>扫描无锁、锁到单据</b>：查询待执行 ID 不加锁；真正出站前用动态锁名
 * {@code payout-dispatch-{id}} 抢锁，多实例下同一张打款单只会有一个实例调用通道。
 * 锁最多 10 分钟，与单笔打款的超时窗口一致。</p>
 *
 * <p><b>执行中超时不重发</b>：超过 {@code escrow.payout.stuck-minutes} 仍停在执行中的，
 * 一律转「待查证」，由 V5 的查证任务处理，绝不重新出站（规则 §6）。</p>
 *
 * <p><b>两个指标不是一套口径，别相加</b>：{@code payout.dispatch} 由
 * {@link PayoutService} 按<b>事件</b>打点（一张单可能先记 {@code success} 再记
 * {@code duplicate}），回答「分发产生过哪些结果」；{@code payout.dispatch.cycle}
 * 由本类按<b>扫描周期</b>打点，每个标签每周期最多加一次，回答「这一轮扫到了多少张单」。
 * 前者求和是事件数，后者求和是单据数，混用会得出「一晚上打款三千次」这种数。</p>
 *
 * @since V4
 */
@Slf4j
@Component
@Profile("!test")
@RequiredArgsConstructor
public class PayoutDispatchJob {

    private static final int SCAN_LIMIT = 100;

    /** 周期级结果标签。空转期也要注册，否则「在跑但没活」会被读成「没在跑」（队列 #20）。 */
    private static final List<String> CYCLE_RESULTS =
            List.of("dispatched", "skipped", "notSettled", "failed", "recovered");

    private final PayoutService payoutService;
    private final LockingTaskExecutor lockingTaskExecutor;
    private final MeterRegistry meterRegistry;

    /** 每分钟扫描一次（可用 {@code escrow.job.payout-scan-interval-ms} 覆盖）。 */
    @Scheduled(fixedDelayString = "${escrow.job.payout-scan-interval-ms:60000}",
            initialDelayString = "${escrow.job.payout-scan-initial-delay-ms:30000}")
    public void scan() {
        TraceContext.runWithNewTrace("payout-dispatch", this::scanOnce);
    }

    private void scanOnce() {
        // 周期一开始就把五个标签注册成 0。空转时日志整行不打印，但指标在，
        // 「实例在跑」这件事就有了正向证据，不必靠「今天没报错」反推（队列 #20）。
        for (String result : CYCLE_RESULTS) {
            meterRegistry.counter("payout.dispatch.cycle", "result", result);
        }

        List<Long> payoutIds = payoutService.findDispatchableIds(SCAN_LIMIT);
        int dispatched = 0;
        int skipped = 0;
        int notSettled = 0;
        int failed = 0;
        for (Long payoutId : payoutIds) {
            try {
                AtomicBoolean executed = new AtomicBoolean(false);
                AtomicBoolean settled = new AtomicBoolean(false);
                lockingTaskExecutor.executeWithLock((Runnable) () -> {
                    executed.set(true);
                    // dispatch 的返回值是「本次是否已确认打款成功」，必须接出来：
                    // 丢掉它，dispatched 就退化成「拿到锁的次数」，与真出款无关（队列 #25）。
                    settled.set(payoutService.dispatch(payoutId));
                }, new LockConfiguration(Instant.now(), "payout-dispatch-" + payoutId,
                        Duration.ofMinutes(10), Duration.ZERO));
                if (!executed.get()) {
                    skipped++;
                } else if (settled.get()) {
                    dispatched++;
                } else {
                    // 拿到锁但没确认成功：可能撞键被别的线程推进过，也可能进了待查证。
                    // 这两种都不该算 dispatched，但也不等于失败，单列出来才看得见。
                    notSettled++;
                }
            } catch (RuntimeException e) {
                failed++;
                log.warn("打款调度补偿失败 payoutId={}", payoutId, e);
            }
        }
        int recovered = payoutService.recoverStuck(SCAN_LIMIT);
        countCycle("dispatched", dispatched);
        countCycle("skipped", skipped);
        countCycle("notSettled", notSettled);
        countCycle("failed", failed);
        countCycle("recovered", recovered);
        if (dispatched > 0 || failed > 0 || recovered > 0 || skipped > 0 || notSettled > 0) {
            log.info("打款调度扫描完成 pending={} dispatched={} skipped={} notSettled={} failed={} recovered={}",
                    payoutIds.size(), dispatched, skipped, notSettled, failed, recovered);
        }
    }

    /** 0 不进位——周期开头已把标签注册成 0，这里再加 0 没有信息量。 */
    private void countCycle(String result, int count) {
        if (count > 0) {
            meterRegistry.counter("payout.dispatch.cycle", "result", result).increment(count);
        }
    }
}
