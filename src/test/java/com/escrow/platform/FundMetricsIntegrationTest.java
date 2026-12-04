package com.escrow.platform;

import com.escrow.platform.common.error.ApiException;
import com.escrow.platform.fund.application.FundAccountService;
import com.escrow.platform.fund.domain.AccountSubject;
import com.escrow.platform.fund.infrastructure.mapper.FundAccountMapper;
import com.escrow.platform.fund.infrastructure.mapper.FundJournalBatchMapper;
import com.escrow.platform.fund.infrastructure.mapper.FundJournalEntryMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Timer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.client.TestRestTemplate;
import org.springframework.http.ResponseEntity;
import org.springframework.test.context.ActiveProfiles;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 资金链路的三个指标是否真的产出数据。
 *
 * <p>断言分两层：</p>
 * <ol>
 *   <li>{@code MeterRegistry} 里有对应的时间序列，且数值随业务动作变化——
 *       这层不看 HTTP，避免把「端点开没开」和「指标埋没埋」混在一起；</li>
 *   <li>{@code /actuator/prometheus} 在未认证时不可读——指标里有账户余额相关的派生量，
 *       不该和 {@code /actuator/health} 一样公开。</li>
 * </ol>
 *
 * <p>两个计数器都用「执行前后做差」断言，不依赖绝对值：同一个 Spring 上下文里其他用例
 * 也会累加同一批指标，断言固定值会互相干扰。</p>
 *
 * @since V2
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@ActiveProfiles("test")
@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class FundMetricsIntegrationTest {

    private static final long USER_ID = 4001L;
    private static final long RECHARGE_AMOUNT = 100L;

    @Autowired
    private FundAccountService fundAccountService;
    @Autowired
    private FundAccountMapper fundAccountMapper;
    @Autowired
    private FundJournalBatchMapper fundJournalBatchMapper;
    @Autowired
    private FundJournalEntryMapper fundJournalEntryMapper;
    @Autowired
    private TestRestTemplate restTemplate;
    @Autowired
    private io.micrometer.core.instrument.MeterRegistry meterRegistry;

    @BeforeEach
    @AfterEach
    void cleanDatabase() {
        fundJournalEntryMapper.delete(null);
        fundJournalBatchMapper.delete(null);
        fundAccountMapper.delete(null);
    }

    /** 一次成功充值应记录恒等式校验耗时，且标签带 scene。 */
    @Test
    void rechargeShouldRecordLedgerAssertDuration() {
        Timer before = meterRegistry.find("fund.ledger.assert.duration")
                .tag("scene", "RECHARGE").timer();
        long countBefore = before == null ? 0L : before.count();

        fundAccountService.recharge(USER_ID, "metrics-assert-1", RECHARGE_AMOUNT);

        Timer after = meterRegistry.find("fund.ledger.assert.duration")
                .tag("scene", "RECHARGE").timer();
        assertThat(after).as("恒等式校验耗时必须有 scene=RECHARGE 的时间序列").isNotNull();
        assertThat(after.count()).isEqualTo(countBefore + 1);
        assertThat(after.totalTime(java.util.concurrent.TimeUnit.NANOSECONDS)).isPositive();
    }

    /**
     * 余额不足的冻结会让 {@code condition_update.zero_rows{scene=freeze}} 加一。
     *
     * <p>这条用例同时固定了该指标的语义边界：它数的是「更新影响 0 行」这个事实，
     * 而不是「出错了」。余额不足是正常业务拒绝，同样会走到这里。</p>
     */
    @Test
    void insufficientFreezeShouldIncrementConditionUpdateZeroRows() {
        Counter before = meterRegistry.find("fund.condition_update.zero_rows")
                .tag("scene", "freeze").counter();
        double countBefore = before == null ? 0.0 : before.count();

        assertThatThrownBy(() -> fundAccountService.freeze(USER_ID, 999_999L))
                .isInstanceOf(ApiException.class);

        Counter after = meterRegistry.find("fund.condition_update.zero_rows")
                .tag("scene", "freeze").counter();
        assertThat(after).as("零行更新必须有 scene=freeze 的计数").isNotNull();
        assertThat(after.count()).isEqualTo(countBefore + 1.0);
    }

    /** 指标端点不能像 health 一样公开。 */
    @Test
    void prometheusEndpointShouldRequireAuthentication() {
        ResponseEntity<String> response = restTemplate.getForEntity("/actuator/prometheus", String.class);
        assertThat(response.getStatusCode().value())
                .as("未认证访问指标端点应被拒绝，不能返回 200")
                .isEqualTo(401);
    }

    /** health 仍然公开，避免为了关指标把探活一起关掉。 */
    @Test
    void healthEndpointShouldStayPublic() {
        ResponseEntity<String> response = restTemplate.getForEntity("/actuator/health", String.class);
        assertThat(response.getStatusCode().value()).isEqualTo(200);
    }
}
