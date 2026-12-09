package com.escrow.platform.common.log;

import ch.qos.logback.classic.pattern.ClassicConverter;
import ch.qos.logback.classic.spi.ILoggingEvent;

import java.util.regex.Pattern;

/**
 * 日志脱敏 Converter（v1-c6，NFR-SEC.04）。
 *
 * <p>在 logback-spring.xml 里以 {@code %maskedMsg} 注册，替换掉默认的 {@code %msg}。
 * 这样脱敏发生在「日志事件 → 文本」这一步，任何 appender（控制台 / 文件 / 将来的日志平台）
 * 拿到的都已经是打码后的内容，不依赖业务代码逐处处理。</p>
 *
 * <p>三条规则、顺序固定：<b>身份证 → 银行卡 → 手机号</b>。先长后短，
 * 否则银行卡规则会先吃掉身份证，手机号规则又会吃掉长数字串的尾部。</p>
 *
 * <p>三条 {@link Pattern} 都是 {@code static final}：{@code convert} 每条日志都会调用，
 * 在里面 {@code Pattern.compile} 等于给每条日志加一次正则编译，是典型的性能事故。</p>
 *
 * @since V1
 */
public class DesensitizingConverter extends ClassicConverter {

    /** 身份证 18 位：留前 6 后 4（末位可能是 X）。 */
    private static final Pattern ID_CARD = Pattern.compile("(?<!\\d)(\\d{6})(\\d{8})(\\d{3}[\\dXx])(?!\\d)");
    private static final String ID_CARD_REPLACEMENT = "$1********$3";

    /**
     * 银行卡：只在键名之后取值，支持空格与连字符分组。
     *
     * <p>旧规则按「16~19 位连续数字」判定，等于用位数代替语义，两个方向同时出错：
     * 19 位雪花 ID（{@code payoutId=2130203218409328641}）被打成 {@code 2130********8641}，
     * 排障时无法与库里的行对应；而 {@code cardNo=6222 1234 5678 9012} 被空格断开，
     * 一个字都不打码。改判据后前者不再被碰，后者能被吃下。</p>
     *
     * <p>代价是<b>不带键名的裸卡号不会被脱敏</b>。这条约定写在 {@code docs/limitations.md}，
     * 因为它是调用方要遵守的，只写在这里没人看得到。</p>
     */
    private static final Pattern BANK_CARD = Pattern.compile(
            "(?i)\\b(cardNo|card_no|bankCard|bank_card|acctNo|acct_no|card)"
                    + "(\\s*[=:]\\s*)(\\d{4})[\\d\\h-]{8,20}(\\d{4})\\b");
    private static final String BANK_CARD_REPLACEMENT = "$1$2$3********$4";

    /** 手机号 11 位：{@code 138****5678}。 */
    private static final Pattern PHONE = Pattern.compile("(?<!\\d)(1[3-9]\\d)(\\d{4})(\\d{4})(?!\\d)");
    private static final String PHONE_REPLACEMENT = "$1****$3";

    /**
     * 把一条日志消息里的敏感数字打码。
     *
     * @param event 日志事件
     * @return 打码后的消息；原消息为 {@code null} 或空串时返回空串（不抛异常）
     */
    @Override
    public String convert(ILoggingEvent event) {
        String message = event.getFormattedMessage();
        if (message == null || message.isEmpty()) {
            return "";
        }
        String masked = ID_CARD.matcher(message).replaceAll(ID_CARD_REPLACEMENT);
        masked = BANK_CARD.matcher(masked).replaceAll(BANK_CARD_REPLACEMENT);
        return PHONE.matcher(masked).replaceAll(PHONE_REPLACEMENT);
    }
}
