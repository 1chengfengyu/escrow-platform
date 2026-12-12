package com.escrow.platform.settlement.infrastructure.channel;

import com.escrow.platform.settlement.application.PayoutRuntimeConfig;
import com.escrow.platform.settlement.domain.ChannelLedger;
import com.escrow.platform.settlement.domain.ChannelMode;
import com.escrow.platform.settlement.domain.ChannelOutcome;
import com.escrow.platform.settlement.domain.ChannelRecord;
import com.escrow.platform.settlement.domain.ChannelResult;
import com.escrow.platform.settlement.domain.ChannelVerificationResult;
import com.escrow.platform.settlement.domain.PaymentChannel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * 模拟支付通道（V4 四模式 → V5 七模式）。
 *
 * <p>模式从 {@link PayoutRuntimeConfig} <b>每次调用时读取</b>，因此改配置后下一笔打款
 * 立即按新模式执行，不需要重启（CR-13）。</p>
 *
 * <p><b>请求号去重</b>：同一 {@code requestNo} 重复 {@code pay} 返回首次结果，模拟真实通道
 * 按幂等键去重；{@code verify} 只读这份记录，绝不产生新出款。</p>
 *
 * <p><b>记录不放在本类字段里（V13）</b>。原先 {@code answered} 是进程内存，
 * 重启后 {@code verify} 对任何请求号都答 {@code NOT_FOUND}，上层据此判「未出款」
 * 并重试——重试即二次出款。通道侧的账本属于外部系统，必须跨进程存活，
 * 所以搬到 {@link ChannelLedger}。真实通道不需要这份抽象，它自己就有账本。</p>
 *
 * <p><b>CHANNEL_MISSING</b> 的语义：出站时像「应答丢失」一样拿不到结果，且通道侧也查不到记录；
 * 查证返回 {@code NOT_FOUND}，据此判失败并重试是安全的。真正的「本地成功而通道无记录」
 * 只能靠 V6 对账发现，本类不伪造这种情况。</p>
 *
 * @since V4
 */
@Slf4j
@Component
public class SimulatedPaymentChannel implements PaymentChannel {

    private final PayoutRuntimeConfig runtimeConfig;
    private final ChannelLedger ledger;

    /**
     * @param runtimeConfig 运行期参数（含 {@code gateway.mode}）
     * @param ledger        通道侧账本；必须跨进程存活，否则查证结论不可信
     */
    public SimulatedPaymentChannel(PayoutRuntimeConfig runtimeConfig, ChannelLedger ledger) {
        this.runtimeConfig = runtimeConfig;
        this.ledger = ledger;
        log.info("模拟支付通道已启用 mode={} ledger={}",
                runtimeConfig.gatewayMode(), ledger.getClass().getSimpleName());
    }

    @Override
    public ChannelOutcome pay(String requestNo, long amount) {
        ChannelRecord record = ledger.recordIfAbsent(requestNo, () -> simulate(requestNo, amount));
        ChannelOutcome outcome = record.outcome();
        if (outcome.duplicateCallback()) {
            log.info("模拟通道将重复投递回调 requestNo={}", requestNo);
        }
        return outcome;
    }

    @Override
    public ChannelVerificationResult verify(String requestNo, long expectedAmount) {
        ChannelRecord record = ledger.findVisible(requestNo);
        if (record == null) {
            return ChannelVerificationResult.notFound();
        }
        ChannelOutcome outcome = record.outcome();
        return switch (outcome.result()) {
            case SUCCESS -> outcome.actualAmount() == expectedAmount
                    ? ChannelVerificationResult.success(outcome.actualAmount())
                    : ChannelVerificationResult.amountMismatch(outcome.actualAmount());
            case FAIL -> ChannelVerificationResult.fail();
            // 这两种记录虽然已经落库（V13），仍然按「查不到」回答：账本证明的是
            // 「我们发过、结果未知」，不是「通道确认失败」。上层据此判未出款并重试，
            // 与落库前一致。要让账本这份信息真正起作用，得先给 ChannelVerification
            // 加一个「结果未知」的取值，属另一件事。
            case TIMEOUT, LOST_RESPONSE -> ChannelVerificationResult.notFound();
        };
    }

    private ChannelRecord simulate(String requestNo, long amount) {
        ChannelMode mode = runtimeConfig.gatewayMode();
        // 延迟是为了让「执行中」这个状态真实存在一段时间：七种模式原本全部立即返回，
        // kill -9 永远落不到出站中间，造不出 PAYOUT_EXECUTING 卡单（队列 #14）。
        // 默认 0，此时行为与改动前逐字节一致。
        long delayMs = runtimeConfig.gatewayDelayMs();
        if (delayMs > 0) {
            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("模拟通道延迟被中断 requestNo=" + requestNo, ex);
            }
        }
        log.info("模拟通道出站 requestNo={} amount={} mode={}", requestNo, amount, mode);
        return switch (mode) {
            case SUCCESS -> new ChannelRecord(ChannelOutcome.success(amount), false);
            case FAIL -> new ChannelRecord(ChannelOutcome.of(ChannelResult.FAIL), false);
            case TIMEOUT -> new ChannelRecord(ChannelOutcome.of(ChannelResult.TIMEOUT), false);
            case LOST_RESPONSE -> new ChannelRecord(ChannelOutcome.of(ChannelResult.LOST_RESPONSE), false);
            case DUPLICATE_CALLBACK ->
                    new ChannelRecord(ChannelOutcome.duplicateSuccess(amount), false);
            case CHANNEL_MISSING ->
                    new ChannelRecord(ChannelOutcome.of(ChannelResult.LOST_RESPONSE), true);
            case AMOUNT_MISMATCH -> new ChannelRecord(
                    ChannelOutcome.amountMismatch(amount > 0 ? amount - 1 : 0), false);
        };
    }
}
