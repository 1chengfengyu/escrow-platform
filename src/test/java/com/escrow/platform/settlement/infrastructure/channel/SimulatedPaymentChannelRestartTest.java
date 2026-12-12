package com.escrow.platform.settlement.infrastructure.channel;

import com.escrow.platform.settlement.application.PayoutRuntimeConfig;
import com.escrow.platform.settlement.domain.ChannelLedger;
import com.escrow.platform.settlement.domain.ChannelResult;
import com.escrow.platform.settlement.domain.ChannelVerification;
import com.escrow.platform.settlement.domain.PaymentChannel;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 模拟通道的查证记录必须跨进程存活。
 *
 * <p>域模型对 {@link ChannelVerification#NOT_FOUND} 的定义是「通道侧确实没有这笔」，
 * 上层据此判未出款并允许重试。若重启后被查证的单一律返回 NOT_FOUND，
 * 上层就会把「本地记录丢了」当成「通道没收到」，重试即二次出款。</p>
 *
 * <p>「重启」在这里的模型是：<b>换一个 {@link PaymentChannel} 实例，但通道侧账本
 * （{@link ChannelLedger}）还在</b>。账本代表外部系统的状态，不随我方进程消失；
 * 记录如果挂在通道实现自己的字段上，就等于把通道的账本当成了我方的缓存。</p>
 *
 * <p>本用例不依赖 Spring、不连库、不占端口。</p>
 *
 * @since V5
 */
class SimulatedPaymentChannelRestartTest {

    /** 默认参数跑通即可，本用例只关心跨实例的行为。 */
    private static PayoutRuntimeConfig config() {
        return new PayoutRuntimeConfig(3, 2, 10, 1, 1, 30, "SUCCESS", 0);
    }

    @Test
    void verifyShouldStillFindPaymentAfterProcessRestart() {
        String requestNo = "PO-RESTART-0001";
        ChannelLedger channelSideLedger = new InMemoryChannelLedger();

        PaymentChannel beforeRestart = new SimulatedPaymentChannel(config(), channelSideLedger);
        assertThat(beforeRestart.pay(requestNo, 29100L).result())
                .as("前提：出站成功，通道侧已记下这笔")
                .isEqualTo(ChannelResult.SUCCESS);
        assertThat(beforeRestart.verify(requestNo, 29100L).result())
                .as("同一实例内应查得到")
                .isEqualTo(ChannelVerification.SUCCESS);

        // 新实例 = 新的进程生命周期；账本仍是通道侧那一份
        PaymentChannel afterRestart = new SimulatedPaymentChannel(config(), channelSideLedger);
        assertThat(afterRestart.verify(requestNo, 29100L).result())
                .as("重启后仍须查到这笔已出站的钱；返回 NOT_FOUND 会被上层判成未出款并重发")
                .isEqualTo(ChannelVerification.SUCCESS);
    }

    @Test
    void repeatedPayShouldReturnFirstOutcomeEvenIfModeChanged() {
        String requestNo = "PO-IDEMPOTENT-1";
        PayoutRuntimeConfig runtimeConfig = config();
        PaymentChannel channel = new SimulatedPaymentChannel(runtimeConfig, new InMemoryChannelLedger());

        assertThat(channel.pay(requestNo, 29100L).result())
                .as("前提：首笔成功")
                .isEqualTo(ChannelResult.SUCCESS);

        runtimeConfig.apply(Map.of("gateway.mode", "FAIL"));

        assertThat(channel.pay(requestNo, 29100L).result())
                .as("同一请求号重复出站必须返回首次结果，否则改配置会让历史结果变脸")
                .isEqualTo(ChannelResult.SUCCESS);
    }

    @Test
    void channelMissingModeShouldStillVerifyAsNotFound() {
        String requestNo = "PO-MISSING-1";
        PayoutRuntimeConfig runtimeConfig = config();
        runtimeConfig.apply(Map.of("gateway.mode", "CHANNEL_MISSING"));
        PaymentChannel channel = new SimulatedPaymentChannel(runtimeConfig, new InMemoryChannelLedger());

        assertThat(channel.pay(requestNo, 29100L).result())
                .as("CHANNEL_MISSING 在出站侧表现为应答丢失")
                .isEqualTo(ChannelResult.LOST_RESPONSE);

        assertThat(channel.verify(requestNo, 29100L).result())
                .as("该模式的本意就是通道侧查不到，据此判失败重试是安全的")
                .isEqualTo(ChannelVerification.NOT_FOUND);
    }
}
