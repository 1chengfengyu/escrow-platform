package com.escrow.platform;

import com.escrow.platform.common.error.ApiException;
import com.escrow.platform.fund.application.FundAccountService;
import com.escrow.platform.settlement.application.PayoutAdminService;
import com.escrow.platform.settlement.application.PayoutService;
import com.escrow.platform.settlement.domain.PayoutOrder;
import com.escrow.platform.settlement.domain.PayoutStatus;
import com.escrow.platform.settlement.infrastructure.mapper.PayoutOrderMapper;
import com.escrow.platform.task.infrastructure.cache.TaskDetailCache;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.prometheusmetrics.PrometheusMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P2 后半段的四个指标是否真的产出数据：缓存层级、打款去向、卡死补偿、人工积压。
 *
 * <p>断言一律用「执行前后做差」而不是绝对值——同一个 Spring 上下文里其他用例
 * 会累加同一批指标，写死数字只会互相干扰。</p>
 *
 * <p>缓存那条用 {@code loader} 返回 {@code null} 来触发两条路径：首次回源记
 * {@code database} 并写入空值标记，第二次由空值标记拦下记 {@code remote_missing}。
 * 这样不需要构造 {@code TaskDetailSnapshot}（它字段多且与观察者投影相关）。</p>
 *
 * @since P2
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@AutoConfigureObservability
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class P2MetricsIntegrationTest {

    /** 自动插入的打款单前缀，用于清理。 */
    private static final String REQUEST_PREFIX = "IT-STUCK-";

    @Autowired
    private TaskDetailCache taskDetailCache;
    @Autowired
    private PayoutService payoutService;
    @Autowired
    private PayoutAdminService payoutAdminService;
    @Autowired
    private PayoutOrderMapper payoutOrderMapper;
    @Autowired
    private FundAccountService fundAccountService;
    @Autowired
    private MeterRegistry meterRegistry;
    @Autowired
    private TestRestTemplate restTemplate;

    private final List<Long> insertedPayoutIds = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (Long id : insertedPayoutIds) {
            payoutOrderMapper.deleteById(id);
        }
        insertedPayoutIds.clear();
    }

    /** 首次回源记 database，第二次被空值标记拦下记 remote_missing。 */
    @Test
    void cacheLookupShouldRecordDatabaseThenRemoteMissing() {
        long taskId = 8_800_000_000L + Math.abs(System.nanoTime() % 100_000L);
        double databaseBefore = lookupCount("database");
        double remoteMissingBefore = lookupCount("remote_missing");

        assertThat(taskDetailCache.get(taskId, () -> null)).isNull();
        assertThat(lookupCount("database")).as("首次读取应记 database").isEqualTo(databaseBefore + 1);

        assertThat(taskDetailCache.get(taskId, () -> null)).isNull();
        assertThat(lookupCount("remote_missing")).as("空值标记命中应记 remote_missing")
                .isEqualTo(remoteMissingBefore + 1);
        // 只断言 remote_missing 加一是不够的：实现若在空值命中后又记了一次 database，
        // 那条断言照样绿。「第二次不回源」才是要固定的事实，所以 database 不许再涨。
        assertThat(lookupCount("database")).as("空值标记命中后不得再回源")
                .isEqualTo(databaseBefore + 1);
    }

    /** 抢占不到执行权（单据不存在）必须记 skipped，且不调用通道。 */
    @Test
    void dispatchOnMissingPayoutShouldCountSkipped() {
        double before = dispatchCount("skipped");

        boolean confirmed = payoutService.dispatch(999_999_999_001L);

        assertThat(confirmed).isFalse();
        assertThat(dispatchCount("skipped")).isEqualTo(before + 1);
    }

    /** 执行中超期的单子被扫到，必须让 recovery 计数增加。 */
    @Test
    void stuckExecutingShouldIncrementRecovered() {
        long payoutId = insertStuckOrder();

        double before = counterValue("payout.stuck.recovered");

        int recovered = payoutService.recoverStuck(100);

        assertThat(recovered).isGreaterThanOrEqualTo(1);
        assertThat(counterValue("payout.stuck.recovered")).isGreaterThanOrEqualTo(before + 1);
        assertThat(payoutOrderMapper.selectById(payoutId).getStatus())
                .as("卡死补偿只转待查证，不得重发")
                .isEqualTo(PayoutStatus.PAYOUT_PENDING_VERIFICATION);
    }

    /** 人工积压 Gauge 必须已注册，且值等于当前待人工单数。 */
    @Test
    void manualReviewGaugeShouldReflectCurrentCount() {
        Gauge gauge = meterRegistry.find("payout.pending_manual").gauge();

        assertThat(gauge).as("payout.pending_manual 必须由 MeterBinder 注册").isNotNull();
        assertThat(gauge.value()).isEqualTo((double) payoutAdminService.countManualReview());
    }

    /**
     * P2 的八个指标必须都出现在抓取结果里。
     *
     * <p>不照搬计划里的 {@code grep -c} 判据：那数的是输出行数不是指标数，
     * 一个 Counter 输出 {@code _total} 与 {@code _created} 两行、Timer 输出
     * {@code _count/_sum/_max} 三行，埋三个就能凑够八行。这里点名检查家族名。</p>
     */
    @Test
    void allP2MetricsShouldBeExposed() {
        long userId = 9_001_000L + Math.abs(System.nanoTime() % 1000L);
        fundAccountService.recharge(userId, "P2-IT-" + System.nanoTime(), 100L);
        assertThatThrownBy(() -> fundAccountService.freeze(userId, 999_999L))
                .isInstanceOf(ApiException.class);

        taskDetailCache.get(8_900_000_000L + Math.abs(System.nanoTime() % 100_000L), () -> null);
        payoutService.dispatch(999_999_999_002L);
        insertStuckOrder();
        payoutService.recoverStuck(100);
        restTemplate.getForEntity("/actuator/health", String.class);

        String text = ((PrometheusMeterRegistry) meterRegistry).scrape();

        assertThat(text).as("P2 的八个指标家族都要有输出").contains(
                "fund_ledger_assert_duration_seconds",
                "fund_ledger_assert_failure_total",
                "fund_condition_update_zero_rows_total",
                "cache_task_detail_lookup_total",
                "payout_dispatch_total",
                "payout_stuck_recovered_total",
                "payout_pending_manual",
                "http_server_requests_seconds");

        // application.yml 里 management.metrics.tags.application 这行配置没有别的覆盖点：
        // 属性名写错时指标照常产出，只是缺少区分实例的标签，没有断言就查不出来。
        assertThat(text).as("公共标签 application 必须出现在每个指标上")
                .contains("application=\"escrow-platform\"");
    }

    /**
     * 插入一条「执行中且账龄 30 分钟」的打款单，供卡死补偿扫到。
     *
     * @return 插入的 ID，测试结束后由 {@code cleanUp} 删除
     */
    private long insertStuckOrder() {
        long payoutId = 7_600_000_000L + Math.abs(System.nanoTime() % 100_000L);
        PayoutOrder stuck = new PayoutOrder();
        stuck.setId(payoutId);
        stuck.setSettlementId(9_800_000L + Math.abs(payoutId % 1000L));
        stuck.setRequestNo(REQUEST_PREFIX + payoutId);
        stuck.setAttemptSeq(1);
        stuck.setAmount(100L);
        stuck.setStatus(PayoutStatus.PAYOUT_EXECUTING);
        stuck.setStatusEnteredAt(LocalDateTime.now().minusMinutes(30));
        payoutOrderMapper.insert(stuck);
        insertedPayoutIds.add(payoutId);
        return payoutId;
    }

    private double lookupCount(String layer) {
        Counter counter = meterRegistry.find("cache.task_detail.lookup")
                .tag("layer", layer).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private double dispatchCount(String result) {
        Counter counter = meterRegistry.find("payout.dispatch")
                .tag("result", result).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private double counterValue(String name) {
        Counter counter = meterRegistry.find(name).counter();
        return counter == null ? 0.0 : counter.count();
    }
}
