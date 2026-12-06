package com.escrow.platform;

import com.escrow.platform.fund.application.FundLedgerGuard;
import com.escrow.platform.fund.infrastructure.mapper.FundAccountMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P3 测点三：恒等式全表扫描的耗时随账户行数怎么变（{@code FundLedgerGuard.assertBalanced}）。
 *
 * <p>这是五个测点里唯一「要数字」的一条，其余四条都是布尔判据。它不验证正确性，
 * 验证的是成本：每次资金操作都会把整张 {@code fund_account} 聚合一遍，
 * 账户量级决定这一次查询要多久。</p>
 *
 * <p><b>行数不由测试制造。</b>测试只测量当前库里的行数，规模靠
 * {@code scripts/seed-ledger-scale.sql} 分档准备（1 万 / 10 万）。
 * 这样三档数据来自同一条用例、同一台机器，横向可比；CI 里也不会因为插十万行而变慢。</p>
 *
 * <p><b>耗时自己算，不从指标反推。</b>{@code fund.ledger.assert.duration} 带了
 * {@code publishPercentileHistogram()}，但 Micrometer 的 {@code percentile()} 只认
 * {@code publishPercentiles} 配置；从桶边界反算 p99 会受桶划分影响，换个配置数字就变。
 * 这里直接对每次调用计时再排序取分位，同时用指标计数核对次数，两边互相印证。</p>
 *
 * <p>不做任何写入，因此不需要收尾，也不影响恒等式。</p>
 *
 * @since P3
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class P3LedgerScaleIntegrationTest {

    /** 正式计时轮数。每次调用都是一次全表聚合，200 轮在 10 万行档约几秒。 */
    private static final int ROUNDS = 200;
    /** 预热轮数：首轮要建连接、填 MyBatis 缓存，算进去会把 P99 抬高。 */
    private static final int WARMUP = 20;
    private static final String SCENE = "P3_LEDGER_SCALE";

    @Autowired
    private FundLedgerGuard fundLedgerGuard;
    @Autowired
    private FundAccountMapper fundAccountMapper;
    @Autowired
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    @org.junit.jupiter.api.Test
    void assertBalancedShouldStayBalancedAtCurrentScale() {
        long rows = fundAccountMapper.selectCount(null);
        double failuresBefore = failureCount();
        double timerCountBefore = timerCount();

        for (int i = 0; i < WARMUP; i++) {
            fundLedgerGuard.assertBalanced(SCENE, "SCALE-" + i);
        }

        long[] nanos = new long[ROUNDS];
        for (int i = 0; i < ROUNDS; i++) {
            long start = System.nanoTime();
            fundLedgerGuard.assertBalanced(SCENE, "SCALE-" + i);
            nanos[i] = System.nanoTime() - start;
        }
        Arrays.sort(nanos);

        long p50 = nanos[ROUNDS / 2];
        long p99 = nanos[Math.min(ROUNDS - 1, (int) Math.ceil(ROUNDS * 0.99) - 1)];
        long max = nanos[ROUNDS - 1];

        // 这一行是报告的数据来源，格式固定成「行数 + 三个分位」，方便直接抄进表
        System.out.printf("[测点三] rows=%d p50=%.2fms p99=%.2fms max=%.2fms rounds=%d%n",
                rows, p50 / 1e6, p99 / 1e6, max / 1e6, ROUNDS);

        assertThat(failureCount() - failuresBefore)
                .as("并发写 + 全表读期间不得出现不平衡；非 0 说明账务已经漂移")
                .isZero();
        assertThat(timerCount() - timerCountBefore)
                .as("每次调用都要落一次计时，计数对不上说明埋点被异常吞了")
                .isEqualTo((double) (WARMUP + ROUNDS));
        assertThat(p99).as("P99 必须有值，为 0 说明计时没生效").isPositive();
    }

    private double failureCount() {
        Counter counter = meterRegistry.find("fund.ledger.assert.failure").tag("scene", SCENE).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private double timerCount() {
        Timer timer = meterRegistry.find("fund.ledger.assert.duration").tag("scene", SCENE).timer();
        return timer == null ? 0.0 : timer.count();
    }
}
