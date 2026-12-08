package com.escrow.platform.settlement.application;

import com.escrow.platform.common.notification.NotificationDispatcher;
import com.escrow.platform.engagement.application.ContractQueryService;
import com.escrow.platform.fund.application.EscrowService;
import com.escrow.platform.fund.application.FundAccountService;
import com.escrow.platform.fund.application.FundLedgerGuard;
import com.escrow.platform.fund.application.JournalService;
import com.escrow.platform.settlement.domain.PayoutOrder;
import com.escrow.platform.settlement.domain.PayoutStatus;
import com.escrow.platform.settlement.domain.Settlement;
import com.escrow.platform.settlement.domain.SettlementStatus;
import com.escrow.platform.settlement.infrastructure.mapper.PayoutOrderMapper;
import com.escrow.platform.settlement.infrastructure.mapper.SettlementMapper;
import com.escrow.platform.task.application.TaskQueryService;
import com.escrow.platform.task.application.TaskSlotOccupancyService;
import com.escrow.platform.task.domain.TaskSlot;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 打款层两道幂等守卫的单元级证明（v5-c1 补测）。
 *
 * <p>{@code P1FailureInjectionIntegrationTest} 的场景 3 走完整链路（通道 → 编排 → 落库 → 分账），
 * 它证明的是「钱不会多分」这个结果，<b>不能</b>证明打款层那两道守卫有效：
 * 拆掉 {@code completeSuccess} 的状态短路与条件更新里的 {@code eq(status)} 之后，
 * 那条集成用例仍然全绿，真正兜底的是记账层 {@code uk_fund_journal_batch_biz}。
 * 所以守卫的证明必须落到单元级——直接调 {@code handleSuccess}，把两道路径分别造出来。</p>
 *
 * <p>两道守卫对应两条用例，且互不覆盖：</p>
 * <ol>
 *   <li>{@link #secondSuccessCallbackShouldBeIgnoredWhenPayoutAlreadySucceeded()} 造「单据已成功」，
 *       命中的是 {@code completeSuccess} 开头的状态短路；</li>
 *   <li>{@link #successCallbackLosingTheConditionalUpdateShouldAbortBeforePosting()} 造
 *       「读到执行中、但条件更新零行」（并发下另一线程先跃迁），命中的是
 *       {@code payoutRows != 1} 那条异常。</li>
 * </ol>
 *
 * <p><b>变异实验（2026-12-08）</b>：删掉状态短路后只有第 1 条转红；删掉 {@code payoutRows != 1}
 * 的抛异常后只有第 2 条转红。两条用例分别钉住一道守卫，不同源。</p>
 *
 * @since V5
 */
@ExtendWith(MockitoExtension.class)
class PayoutTxServiceTest {

    private static final long PAYOUT_ID = 7L;
    private static final long SETTLEMENT_ID = 8L;
    private static final long SLOT_ID = 9L;
    private static final long TASK_ID = 10L;
    private static final long WORKER_ID = 2_001L;
    private static final long AMOUNT = 9_700L;

    @Mock
    private PayoutOrderMapper payoutOrderMapper;
    @Mock
    private SettlementMapper settlementMapper;
    @Mock
    private TaskSlotOccupancyService taskSlotOccupancyService;
    @Mock
    private EscrowService escrowService;
    @Mock
    private FundAccountService fundAccountService;
    @Mock
    private JournalService journalService;
    @Mock
    private FundLedgerGuard fundLedgerGuard;
    @Mock
    private ContractQueryService contractQueryService;
    @Mock
    private TaskQueryService taskQueryService;
    @Mock
    private PayoutRuntimeConfig runtimeConfig;
    @Mock
    private NotificationDispatcher notificationDispatcher;

    @InjectMocks
    private PayoutTxService service;

    /** LambdaUpdateWrapper 需要实体元数据，纯单测里显式初始化（与 AiFeedbackServiceTest 同法）。 */
    @BeforeAll
    static void initTableInfo() {
        MapperBuilderAssistant assistant = new MapperBuilderAssistant(new MybatisConfiguration(), "");
        TableInfoHelper.initTableInfo(assistant, PayoutOrder.class);
        TableInfoHelper.initTableInfo(assistant, Settlement.class);
    }

    private PayoutOrder payout(PayoutStatus status) {
        PayoutOrder order = new PayoutOrder();
        order.setId(PAYOUT_ID);
        order.setSettlementId(SETTLEMENT_ID);
        order.setRequestNo("PO7");
        order.setAmount(AMOUNT);
        order.setAttemptSeq(1);
        order.setStatus(status);
        return order;
    }

    /** 把守卫之后的读取全部备好，让流程能走到条件更新那一步。 */
    private void stubReadsAfterStatusGuard() {
        Settlement settlement = new Settlement();
        settlement.setId(SETTLEMENT_ID);
        settlement.setSlotId(SLOT_ID);
        settlement.setSettlementNo("ST8");
        settlement.setPayableAmount(AMOUNT);
        settlement.setFeeAmount(0L);
        settlement.setStatus(SettlementStatus.SETTLEMENT_PAYING);
        when(settlementMapper.selectById(SETTLEMENT_ID)).thenReturn(settlement);

        when(contractQueryService.contractOfSlot(SLOT_ID))
                .thenReturn(new ContractQueryService.ContractBrief(1L, TASK_ID, SLOT_ID, WORKER_ID));

        TaskSlot slot = new TaskSlot();
        slot.setId(SLOT_ID);
        slot.setTaskId(TASK_ID);
        when(taskSlotOccupancyService.slotOf(SLOT_ID)).thenReturn(slot);

        when(taskQueryService.employerIdOf(TASK_ID)).thenReturn(1_001L);
    }

    /**
     * 守卫一：重复回调。通道投递两次，第二次进来时单据已经是成功态。
     *
     * <p>断言不是「没抛异常」——它本来就不该抛；断言的是<b>一行都没写</b>：
     * 打款单没被再更新一次、结算单没被动、分账与分录都没发生。</p>
     */
    @Test
    void secondSuccessCallbackShouldBeIgnoredWhenPayoutAlreadySucceeded() {
        when(payoutOrderMapper.selectById(PAYOUT_ID)).thenReturn(payout(PayoutStatus.PAYOUT_SUCCESS));

        service.handleSuccess(PAYOUT_ID, AMOUNT);

        verify(payoutOrderMapper, never()).update(any(), any());
        verifyNoInteractions(settlementMapper, fundAccountService, journalService,
                notificationDispatcher);
    }

    /**
     * 守卫二：条件更新零行。读到的还是执行中，但跃迁时另一线程已经先改掉了状态。
     *
     * <p>这条路径下钱一分都不能动：必须抛出来让事务回滚，而不是继续往下分账。
     * 判据是「抛 + 后续一步没走」，不是「抛了就行」——只断言异常类型的话，
     * 把抛异常挪到分账之后也照样绿。</p>
     */
    @Test
    void successCallbackLosingTheConditionalUpdateShouldAbortBeforePosting() {
        when(payoutOrderMapper.selectById(PAYOUT_ID))
                .thenReturn(payout(PayoutStatus.PAYOUT_EXECUTING));
        stubReadsAfterStatusGuard();
        when(payoutOrderMapper.update(any(), any())).thenReturn(0);

        assertThatThrownBy(() -> service.handleSuccess(PAYOUT_ID, AMOUNT))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("打款单成功跃迁失败");

        verify(settlementMapper, never()).update(any(), any());
        verifyNoInteractions(fundAccountService, journalService, escrowService,
                notificationDispatcher);
    }
}
