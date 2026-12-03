package com.escrow.platform.settlement.infrastructure.config;

import com.escrow.platform.settlement.application.PayoutAdminService;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 打款积压类指标的绑定（P2）。
 *
 * <p>用 {@link MeterBinder} 而不是在业务类里注册：Gauge 只需登记一次，数值在每次抓取时现算。
 * 放进业务流程会变成「每次都判断注册过没有」，把一个常量动作变成每请求一次分支。</p>
 *
 * <p>代价是每次 Prometheus 抓取都会执行一次 count 查询。按默认 15~60 秒的抓取间隔，
 * 该查询走 {@code idx_payout_order_status(status, status_entered_at)} 的等值前缀
 * （{@code V4__v2_core_tables.sql:151}），成本可接受。若将来抓取频率提到秒级，
 * 再改成定时任务写入 AtomicLong，由 Gauge 读那个数。</p>
 *
 * @since P2
 */
@Configuration
public class PayoutMetricsConfig {

    /**
     * 待人工处置的打款单数量。
     *
     * @param payoutAdminService 提供只读计数的方法
     * @return 每次抓取时现查库的 Gauge
     */
    @Bean
    MeterBinder payoutPendingManualGauge(PayoutAdminService payoutAdminService) {
        return registry -> Gauge
                .builder("payout.pending_manual", payoutAdminService,
                        service -> (double) service.countManualReview())
                .description("待人工处置的打款单数量（status = PAYOUT_MANUAL_REVIEW）")
                .register(registry);
    }
}
