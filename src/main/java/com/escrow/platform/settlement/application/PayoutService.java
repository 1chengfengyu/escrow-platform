package com.escrow.platform.settlement.application;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.escrow.platform.settlement.domain.ChannelOutcome;
import com.escrow.platform.settlement.domain.ChannelResult;
import com.escrow.platform.settlement.domain.PaymentChannel;
import com.escrow.platform.settlement.domain.PayoutOrder;
import com.escrow.platform.settlement.domain.PayoutStatus;
import com.escrow.platform.settlement.infrastructure.mapper.PayoutOrderMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

import java.util.List;

/**
 * 打款出站编排（SRS A.4 T2）：通道调用严格在事务外。
 *
 * <p>流程固定为「事务 1 抢占并落执行中 → 事务外调用通道 → 事务 2 落结果」。
 * 通道抛异常按 TIMEOUT 处理，绝不按失败重试（规则 §6：未知不能当失败）。</p>
 *
 * <p>V5 增加两条分支：通道成功但<b>金额不一致</b>转人工（不允许按请求金额落账，
 * 也不允许按实际金额自动落账）；通道要求<b>重复回调</b>时再调一次 T3，
 * 由状态机与条件更新把第二次吞掉，用于证明回调幂等。</p>
 *
 * @since V4
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PayoutService {

    /** 单次扫描上限，避免一次把全部积压读进内存。 */
    private static final int MAX_SCAN = 100;

    private final PayoutTxService payoutTxService;
    private final PaymentChannel paymentChannel;
    private final PayoutOrderMapper payoutOrderMapper;
    private final PayoutRuntimeConfig runtimeConfig;
    private final MeterRegistry meterRegistry;

    /**
     * 对一张打款单执行 T2 + T3。
     *
     * <p><b>必须在业务事务提交之后调用。</b>本方法自身不声明事务，但它也不阻止加入调用方
     * 已经开启的事务：{@code JdbcTemplate} 只要线程上绑着事务就会跟着走。通道账本
     * （{@code ChannelLedger}，V13）的出站记录就是在这里写的——若把本方法挪进
     * {@code AcceptanceTxService} / {@code DisputeTxService} 的事务内部，业务回滚会连同账本
     * 记录一起回滚，「重启后查证不再一律 NOT_FOUND」就地失效，而且看不出来。
     * 现有两个调用方都先让 TxService 返回、再调本方法，是刻意这么排的。</p>
     *
     * @param payoutId 打款单 ID
     * @return 本次是否已确认打款成功（未知态、失败、未抢到执行权均为 {@code false}）
     */
    public boolean dispatch(Long payoutId) {
        PayoutTxService.PayoutDispatch dispatch = payoutTxService.claimForDispatch(payoutId);
        if (dispatch == null) {
            countDispatch("skipped");
            return false;
        }
        ChannelOutcome outcome;
        try {
            outcome = paymentChannel.pay(dispatch.requestNo(), dispatch.amount());
        } catch (RuntimeException ex) {
            log.error("通道调用异常，按未知处理 payoutId={} requestNo={}",
                    payoutId, dispatch.requestNo(), ex);
            outcome = ChannelOutcome.of(ChannelResult.TIMEOUT);
        }
        try {
            switch (outcome.result()) {
                case SUCCESS -> {
                    if (outcome.matches(dispatch.amount())) {
                        payoutTxService.handleSuccess(payoutId, outcome.actualAmount());
                        countDispatch("success");
                        if (outcome.duplicateCallback()) {
                            // 模拟通道重复投递：第二次必须被状态机与条件更新忽略，不得二次分账
                            countDispatch("duplicate");
                            log.warn("模拟重复回调，再次落库 payoutId={} requestNo={}",
                                    payoutId, dispatch.requestNo());
                            payoutTxService.handleSuccess(payoutId, outcome.actualAmount());
                        }
                        return true;
                    } else {
                        payoutTxService.handleAmountMismatch(payoutId, outcome.actualAmount());
                        countDispatch("amount_mismatch");
                    }
                }
                case FAIL -> {
                    payoutTxService.handleFail(payoutId);
                    countDispatch("fail");
                }
                case TIMEOUT, LOST_RESPONSE -> {
                    payoutTxService.handleUnknown(payoutId, outcome.result());
                    countDispatch("unknown");
                }
            }
        } catch (RuntimeException ex) {
            // 落库本身失败：上面的分支计数此时还没加，单独记一笔，避免把「结果没落成」
            // 算成对应分支的成功数。
            countDispatch("store_error");
            // 通道可能已经出款，事务回滚后打款单仍是执行中；交给调度补偿转待查证，禁止重发。
            log.error("打款结果落库失败，留在执行中等待补偿 payoutId={}", payoutId, ex);
        }
        return false;
    }

    /**
     * 记录一次打款分发产生的结果事件。
     *
     * <p>粒度是事件，不是单据：模拟重复回调的单子会先记 {@code success} 再记
     * {@code duplicate}，同一张单产生两条。要统计「分发过多少次」不能把各 result
     * 相加，那个数是事件数；单据数看 {@code payout_order} 的状态分布。</p>
     *
     * @param result skipped / success / duplicate / amount_mismatch / fail / unknown / store_error
     */
    private void countDispatch(String result) {
        try {
            meterRegistry.counter("payout.dispatch", "result", result).increment();
        } catch (RuntimeException e) {
            log.warn("打款结果计数失败，result={}", result, e);
        }
    }

    /**
     * 查询「待执行」超期的打款单 ID（扫描本身不加锁，锁在单据上，FR-JOB.LOCK.01）。
     *
     * @param limit 本次最多返回数量（1~{@value #MAX_SCAN}）
     * @return 打款单 ID 列表，按账龄升序
     */
    public List<Long> findDispatchableIds(int limit) {
        List<PayoutOrder> orders = payoutOrderMapper.selectList(
                new LambdaQueryWrapper<PayoutOrder>()
                        .select(PayoutOrder::getId)
                        .eq(PayoutOrder::getStatus, PayoutStatus.PAYOUT_PENDING_EXECUTE)
                        .le(PayoutOrder::getStatusEnteredAt, runtimeConfig.pendingCutoff())
                        .orderByAsc(PayoutOrder::getStatusEnteredAt)
                        .last("LIMIT " + safeLimit(limit)));
        return orders.stream().map(PayoutOrder::getId).toList();
    }

    /**
     * 扫描「执行中」超时并转待查证（不重发）。
     *
     * @param limit 本次最多处理数量（1~{@value #MAX_SCAN}）
     * @return 实际转为待查证的数量
     */
    public int recoverStuck(int limit) {
        List<PayoutOrder> orders = payoutOrderMapper.selectList(
                new LambdaQueryWrapper<PayoutOrder>()
                        .select(PayoutOrder::getId)
                        .eq(PayoutOrder::getStatus, PayoutStatus.PAYOUT_EXECUTING)
                        .le(PayoutOrder::getStatusEnteredAt, runtimeConfig.stuckCutoff())
                        .orderByAsc(PayoutOrder::getStatusEnteredAt)
                        .last("LIMIT " + safeLimit(limit)));
        int recovered = 0;
        for (PayoutOrder order : orders) {
            if (payoutTxService.markStuckUnknown(order.getId(), runtimeConfig.stuckCutoff())) {
                recovered++;
                countStuckRecovered();
            }
        }
        return recovered;
    }

    /** 记录一次「执行中」超时被转待查证。该值反映补偿机制的触发频率。 */
    private void countStuckRecovered() {
        try {
            meterRegistry.counter("payout.stuck.recovered").increment();
        } catch (RuntimeException e) {
            log.warn("卡死补偿计数失败", e);
        }
    }

    private static int safeLimit(int limit) {
        return Math.max(1, Math.min(MAX_SCAN, limit));
    }
}
