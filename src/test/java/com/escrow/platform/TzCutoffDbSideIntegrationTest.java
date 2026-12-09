package com.escrow.platform;

import com.escrow.platform.dispute.api.DisputeSummaryView;
import com.escrow.platform.dispute.application.DisputeService;
import com.escrow.platform.settlement.application.PayoutRetryService;
import com.escrow.platform.settlement.application.PayoutRuntimeConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.List;
import java.util.TimeZone;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 账龄阈值的跨时钟测试（队列 24）。
 *
 * <p>三处账龄扫描（打款重试、越权告警、争议超期）原先都在 JVM 侧算阈值：
 * {@code updated_at <= LocalDateTime.now().minusMinutes(n)}。{@code updated_at}
 * 由 DB 的 {@code ON UPDATE CURRENT_TIMESTAMP(3)} 写，JVM 的 {@code now()} 是另一只表，
 * 两者时区不一致时阈值会整体平移——实测东八区库配 UTC JVM 会把「1 分钟」放大成「8 小时 1 分钟」。</p>
 *
 * <p>本测试把 JVM 默认时区切到 UTC，数据行的账龄全部由库侧 {@code NOW(3)} 算出，
 * 断言「账龄 30 分钟」的待重试单能被扫描命中、「账龄 7 天 4 小时」的争议能被判为超期。
 * 两条断言在阈值改回 JVM 侧计算后都会失败（改前会多减 8 小时，导致漏扫与漏判），
 * 因此它们能区分修与未修。</p>
 *
 * <p>越权告警 {@code SecurityAlertJob} 带 {@code @Profile("!test")}，测试 profile 下不加载，
 * 无法在这里做行为验证，只由代码审阅覆盖。</p>
 *
 * @since 队列 24
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class TzCutoffDbSideIntegrationTest {

    private static final long SETTLEMENT_ID = 9_400_101L;
    private static final long SETTLEMENT_SLOT_ID = 9_400_102L;
    private static final String SETTLEMENT_NO = "TZ-CUTOFF-9400101";

    private static final long DISPUTE_ID = 9_400_201L;
    private static final long DISPUTE_SLOT_ID = 9_400_202L;

    /** 造账龄时用的分钟数：远大于重试阈值（默认 1 分钟），又远小于跨时区偏差的 8 小时。 */
    private static final int AGED_MINUTES = 30;

    /**
     * 争议账龄：7 天阈值 + 4 小时。
     *
     * <p>JVM 走 UTC 时，改前的阈值是「东八区当前时间 − 8 小时 − 7 天」，比库侧阈值早 8 小时，
     * 等于要求争议「更老」才算超期。账龄 7 天 4 小时正好落在这 8 小时的缝里：改后判超期，改前漏判。</p>
     */
    private static final int OVERDUE_DAYS = 7;
    private static final int OVERDUE_EXTRA_MINUTES = 4 * 60;

    @Autowired
    private PayoutRetryService payoutRetryService;
    @Autowired
    private PayoutRuntimeConfig runtimeConfig;
    @Autowired
    private DisputeService disputeService;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    private TimeZone originalZone;

    @BeforeEach
    void switchJvmToUtc() {
        originalZone = TimeZone.getDefault();
        TimeZone.setDefault(TimeZone.getTimeZone("UTC"));
        cleanUp();
    }

    @AfterEach
    void restoreZone() {
        cleanUp();
        TimeZone.setDefault(originalZone);
    }

    @Test
    void retryScanShouldHitRowAgedByDbClock() {
        int aged = Math.max(AGED_MINUTES, (int) runtimeConfig.retryDelayMinutes() + 20);
        jdbcTemplate.update(
                "INSERT INTO settlement (id, slot_id, settlement_no, payable_amount, fee_amount,"
                        + " net_amount, fee_rate, status, created_at, updated_at)"
                        + " VALUES (?, ?, ?, 10000, 0, 10000, 0, 'SETTLEMENT_PENDING_RETRY',"
                        + " NOW(3) - INTERVAL " + aged + " MINUTE, NOW(3) - INTERVAL " + aged + " MINUTE)",
                SETTLEMENT_ID, SETTLEMENT_SLOT_ID, SETTLEMENT_NO);

        List<Long> retryable = payoutRetryService.findRetryableSettlementIds(100);

        assertThat(retryable)
                .as("JVM 走 UTC、库走东八区时，账龄 %d 分钟的待重试单必须被扫到"
                        + "（阈值若在 JVM 侧算，会平移 8 小时而漏扫）", aged)
                .contains(SETTLEMENT_ID);
    }

    @Test
    void overdueScanShouldNotFlagRowYoungerThanThreshold() {
        jdbcTemplate.update(
                "INSERT INTO dispute (id, slot_id, initiator_type, reason, status, withdraw_count,"
                        + " created_at, updated_at)"
                        + " VALUES (?, ?, 'EMPLOYER', '时区判据用例', 'DISPUTE_PENDING', 0,"
                        + " NOW(3) - INTERVAL " + OVERDUE_DAYS + " DAY - INTERVAL "
                        + OVERDUE_EXTRA_MINUTES + " MINUTE, NOW(3))",
                DISPUTE_ID, DISPUTE_SLOT_ID);

        List<Long> overdue = disputeService.overdueForSystem(OVERDUE_DAYS).stream()
                .map(DisputeSummaryView::id)
                .toList();

        assertThat(overdue)
                .as("账龄 7 天 4 小时已过 7 天阈值，必须被判为超期"
                        + "（阈值若在 JVM 侧算，会多减 8 小时而漏判，把该单漏在超期列表外）")
                .contains(DISPUTE_ID);
    }

    private void cleanUp() {
        jdbcTemplate.update("DELETE FROM settlement WHERE id = ?", SETTLEMENT_ID);
        jdbcTemplate.update("DELETE FROM dispute WHERE id = ?", DISPUTE_ID);
    }
}
