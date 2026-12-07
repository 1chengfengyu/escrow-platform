package com.escrow.platform.settlement.infrastructure.channel;

import com.escrow.platform.settlement.application.PayoutRuntimeConfig;
import com.escrow.platform.settlement.domain.ChannelResult;
import com.escrow.platform.settlement.domain.ChannelVerification;
import com.escrow.platform.settlement.domain.PaymentChannel;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 模拟通道的查证记录必须跨进程存活。
 *
 * <p>域模型对 {@link ChannelVerification#NOT_FOUND} 的定义是「通道侧确实没有这笔」，
 * 上层据此判未出款并允许重试。若重启后被查证的单一律返回 NOT_FOUND，
 * 上层就会把「本地记录丢了」当成「通道没收到」，重试即二次出款。</p>
 *
 * <p>本用例用「新建一次实例」模拟一次进程重启：不依赖 Spring、不连库、不占端口。</p>
 *
 * @since V5
 */
class SimulatedPaymentChannelRestartTest {

    /** 默认参数跑通即可，本用例只关心跨实例的行为。 */
    private static PayoutRuntimeConfig config() {
        return new PayoutRuntimeConfig(3, 2, 10, 1, 1, 30, "SUCCESS");
    }

    @Test
    void verifyShouldStillFindPaymentAfterProcessRestart() {
        String requestNo = "PO-RESTART-0001";

        PaymentChannel beforeRestart = new SimulatedPaymentChannel(config());
        assertThat(beforeRestart.pay(requestNo, 29100L).result())
                .as("前提：出站成功，通道侧已记下这笔")
                .isEqualTo(ChannelResult.SUCCESS);
        assertThat(beforeRestart.verify(requestNo, 29100L).result())
                .as("同一实例内应查得到")
                .isEqualTo(ChannelVerification.SUCCESS);

        // 新建实例 = 新的进程生命周期：内存里的 answered 被清空
        PaymentChannel afterRestart = new SimulatedPaymentChannel(config());
        assertThat(afterRestart.verify(requestNo, 29100L).result())
                .as("重启后仍须查到这笔已出站的钱；返回 NOT_FOUND 会被上层判成未出款并重发")
                .isEqualTo(ChannelVerification.SUCCESS);
    }
}
