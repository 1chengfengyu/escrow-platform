package com.escrow.platform.settlement.domain;

import java.util.function.Supplier;

/**
 * 通道侧账本（V13）：出站记录必须跨进程存活。
 *
 * <p>放在 domain 而不是 infrastructure，因为它是通道契约的一部分：
 * {@link PaymentChannel#verify} 能不能给出可信结论，取决于这份记录是否还在。
 * 记录放在实现类的字段里，等于把「通道那边的账本」当成「我方的缓存」——
 * 进程一重启，所有查证都会答「通道没有这笔」，上层据此判未出款并重试。</p>
 *
 * <p>这也正是 {@code docs/requirements.md:158} 那条建模约束的落点：
 * 模拟通道必须作为<b>外部实体</b>建模，因为它是「通道账」的来源、是日终对账的另一方；
 * 把它做成一个持有内存表的组件，对账就成自证了。</p>
 *
 * <p>{@code recordIfAbsent} 必须保证同一 {@code requestNo} 只<b>落</b>第一条结果，
 * 并发下以先落库的为准。注意它不保证{@code record} 只被<b>调用</b>一次：
 * 内存实现用 {@code computeIfAbsent}，同键下是原子的；落库实现是「查 → 构造 → 插 → 回查」，
 * 多进程同时打同一个请求号时各构造一次。因此传进来的构造逻辑不能有额外副作用，
 * 重复构造一次也必须得到同一结果——真实通道按 {@code requestNo} 幂等去重，
 * 模拟实现靠这条约束对齐。</p>
 *
 * @since V13
 */
public interface ChannelLedger {

    /**
     * 同一请求号只记第一次。
     *
     * @param requestNo 打款请求号
     * @param record    记录不存在时才调用的构造函数（可能触发一次模拟出站）
     * @return 最终生效的那条，绝不返回 null
     */
    ChannelRecord recordIfAbsent(String requestNo, Supplier<ChannelRecord> record);

    /**
     * 通道侧可见的记录。
     *
     * @param requestNo 打款请求号
     * @return 记录；不存在或被标记为「通道侧无记录」时返回 {@code null}
     */
    ChannelRecord findVisible(String requestNo);
}
