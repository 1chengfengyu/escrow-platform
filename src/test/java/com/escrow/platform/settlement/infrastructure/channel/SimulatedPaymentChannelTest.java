package com.escrow.platform.settlement.infrastructure.channel;

import com.escrow.platform.settlement.application.PayoutRuntimeConfig;
import com.escrow.platform.settlement.domain.ChannelResult;
import com.escrow.platform.settlement.domain.ChannelVerification;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 模拟通道七模式测试（v5-c1）。
 *
 * <p>模式从 {@link PayoutRuntimeConfig} 读取，改配置不需要重建通道——这一条是
 * 「不重启切换模式」的最小证明（完整 Nacos 演示在 v5-c6）。</p>
 *
 * @since V5
 */
class SimulatedPaymentChannelTest {

    private static PayoutRuntimeConfig config(String mode) {
        return new PayoutRuntimeConfig(3, 2, 10, 1, 1, 30, mode, 0);
    }

    private static PayoutRuntimeConfig config() {
        return config("SUCCESS");
    }

    /**
     * 每个用例一个独立账本，与 V13 之前「每个实例自带一张 map」的语义一致。
     * 跨进程可见性由 {@link SimulatedPaymentChannelRestartTest} 专门覆盖。
     */
    private static SimulatedPaymentChannel newChannel(PayoutRuntimeConfig config) {
        return new SimulatedPaymentChannel(config, new InMemoryChannelLedger());
    }

    @Test
    void successShouldReturnRequestedAmount() {
        SimulatedPaymentChannel channel = newChannel(config());
        assertThat(channel.pay("PO1", 10_000L).result()).isEqualTo(ChannelResult.SUCCESS);
        assertThat(channel.pay("PO1", 10_000L).actualAmount()).isEqualTo(10_000L);
        assertThat(channel.pay("PO1", 10_000L).duplicateCallback()).isFalse();
    }

    /**
     * 延迟是造「执行中」卡单的手段（队列 #14）。
     *
     * <p>七种模式原本全部立即返回，{@code kill -9} 永远落不到出站中间，
     * 造不出 {@code PAYOUT_EXECUTING}。设了延迟之后出站会在窗口内停住。</p>
     */
    @Test
    void gatewayDelayShouldBlockForConfiguredMillis() {
        SimulatedPaymentChannel channel = newChannel(
                new PayoutRuntimeConfig(3, 2, 10, 1, 1, 30, "SUCCESS", 300));

        long startedAt = System.nanoTime();
        channel.pay("PO-DELAY", 10_000L);
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;

        assertThat(elapsedMs)
                .as("设了 300ms 延迟，出站至少要停这么久（留 40ms 容差给调度抖动）")
                .isGreaterThanOrEqualTo(260L);
    }

    /** 默认 0 时不延迟：这条守住「不改配置就等于没改行为」。 */
    @Test
    void zeroDelayShouldNotBlock() {
        SimulatedPaymentChannel channel = newChannel(config());

        long startedAt = System.nanoTime();
        channel.pay("PO-NODELAY", 10_000L);
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;

        assertThat(elapsedMs).as("默认延迟为 0，出站应立即返回").isLessThan(200L);
    }

    @Test
    void failShouldBeExplicitFailure() {
        assertThat(newChannel(config("fail")).pay("PO2", 1L).result())
                .isEqualTo(ChannelResult.FAIL);
    }

    @Test
    void timeoutAndLostResponseShouldBeUnknownNotFail() {
        assertThat(newChannel(config("TIMEOUT")).pay("PO3", 1L).result())
                .isEqualTo(ChannelResult.TIMEOUT);
        assertThat(newChannel(config("LOST_RESPONSE")).pay("PO3", 1L).result())
                .isEqualTo(ChannelResult.LOST_RESPONSE);
    }

    @Test
    void duplicateCallbackShouldBeFlagged() {
        var outcome = newChannel(config("DUPLICATE_CALLBACK")).pay("PO4", 100L);
        assertThat(outcome.result()).isEqualTo(ChannelResult.SUCCESS);
        assertThat(outcome.duplicateCallback()).isTrue();
    }

    @Test
    void amountMismatchShouldReportActualAmount() {
        var outcome = newChannel(config("AMOUNT_MISMATCH")).pay("PO5", 100L);
        assertThat(outcome.result()).isEqualTo(ChannelResult.SUCCESS);
        assertThat(outcome.actualAmount()).isEqualTo(99L);
        assertThat(outcome.matches(100L)).isFalse();
    }

    @Test
    void channelMissingShouldLookUnknownAndVerifyNotFound() {
        SimulatedPaymentChannel channel = newChannel(config("CHANNEL_MISSING"));
        assertThat(channel.pay("PO6", 100L).result()).isEqualTo(ChannelResult.LOST_RESPONSE);
        assertThat(channel.verify("PO6", 100L).result()).isEqualTo(ChannelVerification.NOT_FOUND);
    }

    @Test
    void verifyShouldDistinguishSuccessFailAndAmountMismatch() {
        SimulatedPaymentChannel success = newChannel(config());
        success.pay("PO7", 100L);
        assertThat(success.verify("PO7", 100L).result()).isEqualTo(ChannelVerification.SUCCESS);
        assertThat(success.verify("PO7", 101L).result()).isEqualTo(ChannelVerification.AMOUNT_MISMATCH);

        SimulatedPaymentChannel fail = newChannel(config("FAIL"));
        fail.pay("PO8", 100L);
        assertThat(fail.verify("PO8", 100L).result()).isEqualTo(ChannelVerification.FAIL);

        assertThat(success.verify("PO-NOT-EXIST", 100L).result()).isEqualTo(ChannelVerification.NOT_FOUND);
    }

    @Test
    void sameRequestNoShouldReturnFirstResult() {
        SimulatedPaymentChannel channel = newChannel(config());
        assertThat(channel.pay("PO4", 1L).actualAmount()).isEqualTo(1L);
        assertThat(channel.pay("PO4", 999L).actualAmount()).isEqualTo(1L);
    }

    @Test
    void gatewayModeShouldBeReadPerCall() {
        PayoutRuntimeConfig runtime = config("SUCCESS");
        SimulatedPaymentChannel channel = newChannel(runtime);
        assertThat(channel.pay("PO9", 10L).result()).isEqualTo(ChannelResult.SUCCESS);

        runtime.apply(java.util.Map.of("gateway.mode", "FAIL"));
        assertThat(channel.pay("PO10", 10L).result()).isEqualTo(ChannelResult.FAIL);
    }

    @Test
    void invalidModeShouldFailFast() {
        assertThatThrownBy(() -> newChannel(config("MAYBE")))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("gateway-mode");
    }
}
