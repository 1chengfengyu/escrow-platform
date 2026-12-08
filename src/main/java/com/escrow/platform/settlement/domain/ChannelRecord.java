package com.escrow.platform.settlement.domain;

/**
 * 通道侧的出站记录（V13）。
 *
 * <p>真实通道在它自己那边留有账本，所以重启我方进程不影响查证。
 * {@code missingAtChannel} 单独记，因为「通道侧确实没有这笔」与「我方丢了记录」
 * 必须能分开：前者可以判失败并重试，后者只是本地数据没了，重试就是二次出款。</p>
 *
 * @param outcome          出站结果
 * @param missingAtChannel 是否属于「通道侧查不到」的注入模式
 * @since V13
 */
public record ChannelRecord(ChannelOutcome outcome, boolean missingAtChannel) {

    public ChannelRecord {
        if (outcome == null) {
            throw new IllegalArgumentException("通道记录不能为空");
        }
    }
}
