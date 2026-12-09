package com.escrow.platform.common.log;

import ch.qos.logback.classic.spi.ILoggingEvent;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 日志脱敏 Converter 单测（v1-c6 §8 第 1 条，NFR-SEC.04）。
 *
 * <p>不启动 Spring、不碰日志框架初始化：只把 {@link ILoggingEvent} 打成替身，
 * 验证「一条日志消息进 → 打码后的消息出」这一条纯函数契约。</p>
 *
 * @since V1
 */
class DesensitizingConverterTest {

    /** 用替身事件跑一次转换，避免为一条日志消息起整个 Logback 上下文。 */
    private static String convert(String message) {
        ILoggingEvent event = mock(ILoggingEvent.class);
        when(event.getFormattedMessage()).thenReturn(message);
        return new DesensitizingConverter().convert(event);
    }

    /** 手机号：留前 3 后 4。 */
    @Test
    void phoneShouldBeMasked() {
        assertThat(convert("登录手机号 13800138000")).isEqualTo("登录手机号 138****8000");
    }

    /** 身份证 18 位：留前 6 后 4。 */
    @Test
    void idCardShouldBeMasked() {
        assertThat(convert("证件号 110101199001011234")).isEqualTo("证件号 110101********1234");
    }

    /** 银行卡 19 位：留前 4 后 4。卡号必须带键名，裸数字串不再被当成卡号。 */
    @Test
    void bankCardShouldBeMasked() {
        assertThat(convert("cardNo=6222021234567890123")).isEqualTo("cardNo=6222********0123");
    }

    /** 三类混在一行：各自被打码，且原文不再出现（验证规则顺序没有互相吃掉）。 */
    @Test
    void mixedLineShouldMaskAllThree() {
        String masked = convert("phone=13800138000 id=110101199001011234 card=6222021234567890123");

        assertThat(masked)
                .contains("138****8000")
                .contains("110101********1234")
                .contains("6222********0123")
                .doesNotContain("13800138000")
                .doesNotContain("110101199001011234")
                .doesNotContain("6222021234567890123");
    }

    /** 空消息：返回空串，不抛异常（Converter 在每条日志上都会跑，抛异常会炸掉日志线程）。 */
    @Test
    void emptyMessageShouldReturnEmptyString() {
        assertThat(convert(null)).isEmpty();
        assertThat(convert("")).isEmpty();
    }

    /**
     * 雪花 ID 与订单号不该被当成卡号。
     *
     * <p>主键是 19 位雪花 ID，恰好落在旧规则的「16~19 位连续数字」区间里。旧规则下
     * {@code payoutId=2130203218409328641} 被打成 {@code 2130********8641}，
     * 日志里的 ID 再也对不上库里的行。</p>
     */
    @Test
    void snowflakeIdsShouldNotBeMasked() {
        assertThat(convert("payoutId=2130203218409328641"))
                .isEqualTo("payoutId=2130203218409328641");
        assertThat(convert("settlementId=2130203218409328642"))
                .isEqualTo("settlementId=2130203218409328642");
        assertThat(convert("requestNo=20261209000012345"))
                .isEqualTo("requestNo=20261209000012345");
    }

    /**
     * 带分隔符的卡号必须被打码。
     *
     * <p>旧规则只认连续数字，{@code 6222 1234 5678 9012} 被空格断开后一个字都不打，
     * 卡号明文进日志——这是脱敏失效，比过度打码严重。</p>
     */
    @Test
    void bankCardWithSeparatorsShouldBeMasked() {
        assertThat(convert("cardNo=6222 1234 5678 9012"))
                .isEqualTo("cardNo=6222********9012");
        assertThat(convert("cardNo=6222-1234-5678-9012"))
                .isEqualTo("cardNo=6222********9012");
    }

    /** 不回归：无分隔符的 16 位卡号仍按前 4 后 4 打码。 */
    @Test
    void bankCardWithoutSeparatorShouldStillBeMasked() {
        assertThat(convert("cardNo=6222021234567890")).isEqualTo("cardNo=6222********7890");
    }

    /** 不回归：身份证与手机号两条规则不受银行卡规则改动影响。 */
    @Test
    void idCardAndPhoneShouldStillBeMasked() {
        assertThat(convert("idCard=110101199003078888"))
                .isEqualTo("idCard=110101********8888");
        assertThat(convert("phone=13800138011")).isEqualTo("phone=138****8011");
    }
}
