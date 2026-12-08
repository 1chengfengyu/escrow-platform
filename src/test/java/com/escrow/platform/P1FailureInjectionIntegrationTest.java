package com.escrow.platform;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.escrow.platform.engagement.application.AcceptanceService;
import com.escrow.platform.engagement.application.AcceptanceTxService;
import com.escrow.platform.engagement.application.ContractService;
import com.escrow.platform.engagement.application.HireService;
import com.escrow.platform.engagement.domain.AcceptanceDecision;
import com.escrow.platform.engagement.domain.ApplicationStatus;
import com.escrow.platform.engagement.domain.DeliverableSubmission;
import com.escrow.platform.engagement.domain.EngagementApplication;
import com.escrow.platform.engagement.infrastructure.mapper.EngagementApplicationMapper;
import com.escrow.platform.engagement.infrastructure.mapper.EngagementContractMapper;
import com.escrow.platform.engagement.infrastructure.mapper.EngagementDeliverableMapper;
import com.escrow.platform.engagement.infrastructure.mapper.EngagementPerformanceRecordMapper;
import com.escrow.platform.fund.application.FundAccountService;
import com.escrow.platform.fund.domain.AccountOwnerType;
import com.escrow.platform.fund.domain.AccountSubject;
import com.escrow.platform.fund.domain.FundAccount;
import com.escrow.platform.fund.infrastructure.mapper.FundAccountMapper;
import com.escrow.platform.fund.infrastructure.mapper.FundEscrowDetailMapper;
import com.escrow.platform.fund.infrastructure.mapper.FundEscrowOrderMapper;
import com.escrow.platform.fund.infrastructure.mapper.FundJournalBatchMapper;
import com.escrow.platform.fund.infrastructure.mapper.FundJournalEntryMapper;
import com.escrow.platform.identity.domain.IdentityType;
import com.escrow.platform.identity.domain.LoginUser;
import com.escrow.platform.identity.domain.UserRole;
import com.escrow.platform.settlement.application.PayoutRuntimeConfig;
import com.escrow.platform.settlement.application.PayoutService;
import com.escrow.platform.settlement.application.PayoutTxService;
import com.escrow.platform.settlement.application.PayoutVerificationService;
import com.escrow.platform.settlement.domain.ChannelMode;
import com.escrow.platform.settlement.domain.ChannelResult;
import com.escrow.platform.settlement.domain.ChannelVerification;
import com.escrow.platform.settlement.domain.PayoutOrder;
import com.escrow.platform.settlement.domain.PayoutStatus;
import com.escrow.platform.settlement.domain.PayoutVerificationRecord;
import com.escrow.platform.settlement.domain.Settlement;
import com.escrow.platform.settlement.domain.SettlementStatus;
import com.escrow.platform.settlement.infrastructure.mapper.PayoutOrderMapper;
import com.escrow.platform.settlement.infrastructure.mapper.PayoutVerificationMapper;
import com.escrow.platform.settlement.infrastructure.mapper.SettlementMapper;
import com.escrow.platform.task.application.TaskPublishService;
import com.escrow.platform.task.domain.Task;
import com.escrow.platform.task.infrastructure.mapper.TaskMapper;
import com.escrow.platform.task.infrastructure.mapper.TaskSlotMapper;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P1 故障注入：场景 1（超时 → 待查证）与场景 3（重复回调 → 钱只分一次）。
 *
 * <p><b>场景 1 的判据</b>：{@code ChannelMode.TIMEOUT} 下打款单必须停在
 * {@link PayoutStatus#PAYOUT_PENDING_VERIFICATION}、通道结果记为 {@link ChannelResult#TIMEOUT}，
 * 结算单停在打款中，钱全部留在 {@code ACC_TRANSIT}，工人与平台账户都是零，
 * 且这张单不能再被抢占出站。变异点明确：把 {@code PayoutTxService#handleUnknown} 改成空实现，
 * 打款单就留在 {@code PAYOUT_EXECUTING}，第一条断言立刻转红。这条用例证明的就是那个跃迁。</p>
 *
 * <p><b>为什么不判「没抛异常」</b>：超时路径本来就不抛，抛了才是 bug。会错的是「把未知当失败」，
 * 后果是同一笔钱出两次。能判真假的是钱停在哪，以及这张单还能不能被重新抢占。</p>
 *
 * <p><b>场景 2 的注入方式</b>不是 mock 异常，而是让落库的前置条件不成立：打款单抢占出站后把结算单推到
 * 「待重试」，通道照常返回成功，{@code completeSuccess} 在结算状态校验处抛出，事务整体回滚。
 * 判据落在两处：落库失败当时 {@code dispatch} 必须返回 {@code false} 且单据留在执行中、
 * 通道结果为空；补偿之后转为待查证且不得再出站。</p>
 *
 * <p><b>场景 3 的注入方式</b>是 {@code ChannelMode.DUPLICATE_CALLBACK}——通道返回「明确成功」
 * 但同时声明会再投一次回调。{@code PayoutService.dispatch:69-75} 收到这个标志后会再调一次
 * {@code handleSuccess}，断言点就在这第二次调用上：它必须被状态机挡住。</p>
 *
 * <p>模式不靠 {@code @SpringBootTest(properties=...)} 固定。{@code PayoutRuntimeConfig}
 * 的字段是 volatile，{@code apply()} 可运行期改，所以一个上下文能覆盖多种模式——这条
 * 让 P1 剩下的几个场景不必各起一套 Spring 上下文。</p>
 *
 * <p><b>为什么断言余额而不是断言「没抛异常」</b>：重复分账的后果是工人账户多一笔钱，
 * 异常、日志、状态码都可能看起来正常。唯一能判真假的是余额与恒等式。</p>
 *
 * <p><b>变异实验的结论（2026-12-06）</b>：拆掉打款层的两道守卫——{@code completeSuccess:162}
 * 的状态短路与 {@code :189} 条件更新里的 {@code eq(status)}——本条用例仍然全绿，余额没有翻倍。
 * 说明真正兜底的是记账层的 {@code biz_no} 唯一约束，打款层那两道是冗余的第二道。
 * 因此本条用例钉住的是「结果不会错」，<b>不能</b>用来证明打款层守卫有效：要证明那一层，
 * 得在单元级直接调两次 {@code handleSuccess} 并断言第二次抛出或零行，而不是走完整链路。
 * 那一层的证明在 {@code PayoutTxServiceTest}（两道守卫各一条用例，删哪道就只有哪条转红）。
 * 记在这里，免得以后有人看到这条用例绿了，就以为打款层的幂等被它保住了。</p>
 *
 * <p><b>场景 4 是参数化的两张表</b>：一张把六种通道模式的落点逐一钉住（同一上下文内反复切模式），
 * 一张把「待查证 → 查证 → 补分账 / 转人工」两个出口钉住。<b>本类没覆盖到的</b>是查证的
 * {@code ERROR} 分支——{@code SimulatedPaymentChannel.verify} 不会抛异常，要覆盖它得换一个会抛的通道实现，
 * 属单元级而不是集成级。它由 {@code PayoutVerificationServiceTest#verificationErrorShouldKeepUnknownState}
 * 覆盖（桩抛 {@code IllegalStateException}，断言 {@code verifyNoInteractions(payoutTxService)}）。
 * 记在这里，免得把「11 条全绿」误读成「查证五条出口都测过了」，也免得反过来误读成「ERROR 分支没人管」。</p>
 *
 * @since P1
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class P1FailureInjectionIntegrationTest {

    private static final long OWNER_ID = 1_001L;
    private static final LoginUser OWNER =
            new LoginUser(OWNER_ID, "owner@example.com", UserRole.EMPLOYER, IdentityType.EMPLOYER);
    private static final long WORKER_ID = 2_001L;
    private static final LoginUser WORKER =
            new LoginUser(WORKER_ID, "worker1@example.com", UserRole.WORKER, IdentityType.WORKER);
    private static final long UNIT_PRICE = 1_000L;
    private static final long RECHARGE_AMOUNT = 10_000L;

    @Autowired
    private TaskPublishService taskPublishService;
    @Autowired
    private HireService hireService;
    @Autowired
    private ContractService contractService;
    @Autowired
    private AcceptanceService acceptanceService;
    @Autowired
    private AcceptanceTxService acceptanceTxService;
    @Autowired
    private PayoutService payoutService;
    @Autowired
    private PayoutVerificationService payoutVerificationService;
    @Autowired
    private FundAccountService fundAccountService;
    @Autowired
    private PayoutRuntimeConfig payoutRuntimeConfig;
    @Autowired
    private PayoutTxService payoutTxService;
    @Autowired
    private MeterRegistry meterRegistry;
    @Autowired
    private TaskMapper taskMapper;
    @Autowired
    private TaskSlotMapper taskSlotMapper;
    @Autowired
    private EngagementApplicationMapper applicationMapper;
    @Autowired
    private EngagementContractMapper contractMapper;
    @Autowired
    private EngagementDeliverableMapper deliverableMapper;
    @Autowired
    private EngagementPerformanceRecordMapper performanceRecordMapper;
    @Autowired
    private FundAccountMapper fundAccountMapper;
    @Autowired
    private FundEscrowOrderMapper fundEscrowOrderMapper;
    @Autowired
    private FundEscrowDetailMapper fundEscrowDetailMapper;
    @Autowired
    private FundJournalBatchMapper fundJournalBatchMapper;
    @Autowired
    private FundJournalEntryMapper fundJournalEntryMapper;
    @Autowired
    private SettlementMapper settlementMapper;
    @Autowired
    private PayoutOrderMapper payoutOrderMapper;
    @Autowired
    private PayoutVerificationMapper payoutVerificationMapper;

    /**
     * 恢复运行期参数。{@code PayoutRuntimeConfig} 是单例，一条用例改了模式会漏到下一 条；
     * {@code application-test.yml} 没有覆盖 {@code escrow.payout.*}，这里写的值就是 {@code @Value} 默认值。
     */
    @BeforeEach
    @AfterEach
    void resetRuntimeConfig() {
        payoutRuntimeConfig.apply(Map.of(
                "gateway.mode", "SUCCESS",
                "stuck-minutes", "10",
                "max-attempts", "3"));
    }

    @BeforeEach
    @AfterEach
    void cleanDatabase() {
        payoutVerificationMapper.delete(null);
        fundJournalEntryMapper.delete(null);
        fundJournalBatchMapper.delete(null);
        fundEscrowDetailMapper.delete(null);
        fundEscrowOrderMapper.delete(null);
        fundAccountMapper.delete(null);
        payoutOrderMapper.delete(null);
        settlementMapper.delete(null);
        deliverableMapper.delete(null);
        performanceRecordMapper.delete(null);
        contractMapper.delete(null);
        applicationMapper.delete(null);
        taskSlotMapper.delete(null);
        taskMapper.delete(null);
    }

    /**
     * 通道声明「会再投一次回调」，分账必须只发生一次。
     *
     * <p>判据三条：工人到手等于一次结算的净额、平台手续费只收一次、在途清零。
     * 若第二次 {@code handleSuccess} 真的分了账，工人余额会翻倍，第一条立刻红。</p>
     */
    @Test
    void duplicateCallbackShouldSettleOnce() {
        payoutRuntimeConfig.apply(Map.of("gateway.mode", "DUPLICATE_CALLBACK"));

        Long taskId = publishTask();
        Long contractId = hireAndDeliver(taskId);
        var outcome = acceptanceService.accept(OWNER, contractId, AcceptanceDecision.PASS, null);

        Settlement settlement = settlementMapper.selectById(outcome.settlementId());
        long netToWorker = settlement.getPayableAmount() - settlement.getFeeAmount();

        assertThat(payoutOrderMapper.selectById(outcome.payoutId()).getStatus())
                .isEqualTo(PayoutStatus.PAYOUT_SUCCESS);
        assertThat(settlement.getStatus()).isEqualTo(SettlementStatus.SETTLEMENT_COMPLETED);

        assertThat(balanceOfUser(WORKER_ID, AccountSubject.ACC_AVAIL))
                .as("重复回调不得二次分账：工人余额必须等于一次结算的净额")
                .isEqualTo(netToWorker);
        assertThat(balanceOfSystem(AccountSubject.ACC_PLATFORM))
                .as("平台手续费只收一次")
                .isEqualTo(settlement.getFeeAmount());
        assertThat(balanceOfSystem(AccountSubject.ACC_TRANSIT))
                .as("结算完成后在途必须清零")
                .isZero();
        assertLedgerIdentity();

        assertThat(dispatchCount("duplicate"))
                .as("重复投递必须被记录下来，否则这条路径等于没测过")
                .isEqualTo(1.0);
    }

    /**
     * 场景 1：通道超时，钱只能停在在途，打款单进待查证且不得重发。
     *
     * <p>最后一条断言（不能再被抢占）才是这条场景真正防的事：把超时当失败重试，同一笔钱会出两次。
     * 余额断言只在第二次出款真的发生时才会红，而「抢占失败」在第一次就越界时立刻红。</p>
     */
    @Test
    void timeoutShouldParkInPendingVerificationWithoutRedispatch() {
        payoutRuntimeConfig.apply(Map.of("gateway.mode", "TIMEOUT"));
        double unknownBefore = dispatchCount("unknown");

        Long taskId = publishTask();
        Long contractId = hireAndDeliver(taskId);
        var outcome = acceptanceService.accept(OWNER, contractId, AcceptanceDecision.PASS, null);

        Settlement settlement = settlementMapper.selectById(outcome.settlementId());
        PayoutOrder payout = payoutOrderMapper.selectById(outcome.payoutId());

        assertThat(payout.getStatus())
                .as("超时属未知，不能当失败，必须进待查证")
                .isEqualTo(PayoutStatus.PAYOUT_PENDING_VERIFICATION);
        assertThat(payout.getChannelResult()).isEqualTo(ChannelResult.TIMEOUT);
        assertThat(payout.getAttemptSeq()).isEqualTo(1);
        assertThat(payout.getActualAmount()).as("未确认出款前不得有实际金额").isNull();

        assertThat(settlement.getStatus())
                .as("未知态不动结算单，留在打款中")
                .isEqualTo(SettlementStatus.SETTLEMENT_PAYING);

        assertThat(balanceOfUser(WORKER_ID, AccountSubject.ACC_AVAIL)).isZero();
        assertThat(balanceOfSystem(AccountSubject.ACC_PLATFORM)).isZero();
        assertThat(balanceOfSystem(AccountSubject.ACC_TRANSIT))
                .as("钱只能停在在途，金额等于应付")
                .isEqualTo(settlement.getPayableAmount());
        assertLedgerIdentity();

        assertThat(payoutTxService.claimForDispatch(outcome.payoutId()))
                .as("待查证的单不得再次出站，否则同一笔钱会出两次")
                .isNull();
        assertThat(payoutOrderMapper.selectById(outcome.payoutId()).getStatus())
                .as("抢占失败不得改动状态")
                .isEqualTo(PayoutStatus.PAYOUT_PENDING_VERIFICATION);

        assertThat(dispatchCount("unknown") - unknownBefore)
                .as("未知分支必须被计数，否则这条路径等于没测过")
                .isEqualTo(1.0);
    }

    /**
     * 场景 2：通道明确成功，但打款结果落库失败。
     *
     * <p>注入方式不是「把异常 mock 掉」，而是让 {@code completeSuccess} 的前置条件不成立：
     * 打款单已抢占出站后，结算单被另一条路径推到「待重试」。真实竞态就是这条——
     * 重试链路 {@code PayoutRetryService.startNextAttempt} 与迟到回调改的是同一行结算单，
     * 谁先提交决定回调能不能落库。</p>
     *
     * <p>判据分两段。<b>落库失败当时</b>：{@code dispatch} 返回 {@code false}，事务整体回滚，
     * 打款单留在执行中且通道结果为空——这一条是关键，若通道结果残留成 {@code SUCCESS}，
     * 后续补查证就会误判成「已出款」。钱全部仍在在途。<b>补偿之后</b>：
     * 执行中超期由 {@code recoverStuck} 转待查证，转完这张单不能再被抢占，
     * 否则同一笔钱会出两次。</p>
     *
     * <p><b>这条用例证明了什么、没证明什么</b>：它钉住的是 {@code PayoutService.dispatch:91-97}
     * 的兜底分支与随后的补偿跃迁，不证明某个跨进程时序真的会发生；要证明时序，得在通道调用
     * 与落库之间插一个可控的暂停点，那是场景 6/7（停中间件、断进程）的活。</p>
     */
    @Test
    void storeFailureShouldStayExecutingThenRecoverWithoutRedispatch() {
        payoutRuntimeConfig.apply(Map.of("gateway.mode", "SUCCESS"));

        Long taskId = publishTask();
        Long contractId = hireAndDeliver(taskId);
        // 只走事务内的验收，不触发出站，从而能先把结算单推进待重试
        var outcome = acceptanceTxService.decide(OWNER, contractId, AcceptanceDecision.PASS, null);
        Settlement settlement = settlementMapper.selectById(outcome.settlementId());
        pushToPendingRetry(settlement.getId());

        double storeErrorBefore = dispatchCount("store_error");
        assertThat(payoutService.dispatch(outcome.payoutId()))
                .as("落库失败不能报成功")
                .isFalse();

        PayoutOrder afterFailure = payoutOrderMapper.selectById(outcome.payoutId());
        assertThat(afterFailure.getStatus())
                .as("事务回滚，打款单必须停在执行中，等补偿而不能重发")
                .isEqualTo(PayoutStatus.PAYOUT_EXECUTING);
        assertThat(afterFailure.getChannelResult())
                .as("回滚后通道结果不得残留，否则查证会误判成已出款")
                .isNull();
        assertThat(balanceOfUser(WORKER_ID, AccountSubject.ACC_AVAIL)).isZero();
        assertThat(balanceOfSystem(AccountSubject.ACC_TRANSIT))
                .as("钱必须全部仍在在途")
                .isEqualTo(settlement.getPayableAmount());
        assertThat(dispatchCount("store_error") - storeErrorBefore)
                .as("落库失败必须单独计数，不能混进 success / fail")
                .isEqualTo(1.0);

        // 补偿：执行中超期 → 待查证。阈值调 0 分钟即可当场触发，不必等 10 分钟
        payoutRuntimeConfig.apply(Map.of("stuck-minutes", "0"));
        assertThat(payoutService.recoverStuck(1)).isEqualTo(1);

        assertThat(payoutOrderMapper.selectById(outcome.payoutId()).getStatus())
                .isEqualTo(PayoutStatus.PAYOUT_PENDING_VERIFICATION);
        assertThat(payoutTxService.claimForDispatch(outcome.payoutId()))
                .as("转待查证后不得再出站")
                .isNull();
        assertThat(balanceOfUser(WORKER_ID, AccountSubject.ACC_AVAIL)).isZero();
        assertLedgerIdentity();
    }

    /**
     * 场景 4 之一：六种通道模式在同一上下文里逐一切换，落点必须各自到位。
     *
     * <p>这张表是「模式注入」这件事本身的判据：{@code PayoutRuntimeConfig.gatewayMode} 是 volatile，
     * 一个上下文能反复改，所以六种模式不必起六套 Spring 上下文，也不必各自一个测试类
     * （V4 / V5 是按启动期 {@code @Value} 分家的，那种做法每多一个模式就多一次上下文启动）。</p>
     *
     * <p>表里的落点不是抄注释，是从 {@code PayoutStatus} 与 {@code SettlementStatus} 的跃迁表推的：
     * 明确成功 → 打款成功 / 结算完成；明确失败 → 打款失败 / 结算待重试；
     * 三种未知（超时、应答丢失、通道无记录）→ 打款待查证 / 结算留在打款中；
     * 金额不一致 → 打款待人工 / 结算留在打款中。四种落点共用「钱停在在途」这一条底线。</p>
     */
    @ParameterizedTest(name = "{0}")
    @EnumSource(value = ChannelMode.class,
            names = {"SUCCESS", "FAIL", "TIMEOUT", "LOST_RESPONSE", "CHANNEL_MISSING", "AMOUNT_MISMATCH"})
    void eachModeShouldLandOnDesignedStatus(ChannelMode mode) {
        payoutRuntimeConfig.apply(Map.of("gateway.mode", mode.name()));

        Long taskId = publishTask();
        Long contractId = hireAndDeliver(taskId);
        var outcome = acceptanceService.accept(OWNER, contractId, AcceptanceDecision.PASS, null);

        PayoutOrder payout = payoutOrderMapper.selectById(outcome.payoutId());
        Settlement settlement = settlementMapper.selectById(outcome.settlementId());
        long net = settlement.getPayableAmount() - settlement.getFeeAmount();

        switch (mode) {
            case SUCCESS -> {
                assertThat(payout.getStatus()).isEqualTo(PayoutStatus.PAYOUT_SUCCESS);
                assertThat(payout.getActualAmount()).isEqualTo(net);
                assertThat(payout.getChannelResult()).isEqualTo(ChannelResult.SUCCESS);
                assertThat(settlement.getStatus()).isEqualTo(SettlementStatus.SETTLEMENT_COMPLETED);
                assertThat(balanceOfUser(WORKER_ID, AccountSubject.ACC_AVAIL)).isEqualTo(net);
                assertThat(balanceOfSystem(AccountSubject.ACC_PLATFORM))
                        .isEqualTo(settlement.getFeeAmount());
                assertThat(balanceOfSystem(AccountSubject.ACC_TRANSIT)).isZero();
            }
            case FAIL -> {
                assertThat(payout.getStatus()).isEqualTo(PayoutStatus.PAYOUT_FAIL);
                assertThat(payout.getChannelResult()).isEqualTo(ChannelResult.FAIL);
                assertThat(settlement.getStatus())
                        .isEqualTo(SettlementStatus.SETTLEMENT_PENDING_RETRY);
            }
            case TIMEOUT, LOST_RESPONSE, CHANNEL_MISSING -> {
                assertThat(payout.getStatus())
                        .as("未知不能当失败，一律进待查证")
                        .isEqualTo(PayoutStatus.PAYOUT_PENDING_VERIFICATION);
                assertThat(settlement.getStatus())
                        .as("未知态不动结算单")
                        .isEqualTo(SettlementStatus.SETTLEMENT_PAYING);
            }
            case AMOUNT_MISMATCH -> {
                assertThat(payout.getStatus()).isEqualTo(PayoutStatus.PAYOUT_MANUAL_REVIEW);
                assertThat(payout.getActualAmount())
                        .as("通道实际金额要落库，人工才有依据")
                        .isEqualTo(net - 1);
                assertThat(payout.getChannelResult()).isEqualTo(ChannelResult.SUCCESS);
                assertThat(settlement.getStatus()).isEqualTo(SettlementStatus.SETTLEMENT_PAYING);
            }
            default -> throw new IllegalStateException("枚举源里不该出现 " + mode);
        }

        if (mode != ChannelMode.SUCCESS) {
            assertThat(balanceOfUser(WORKER_ID, AccountSubject.ACC_AVAIL))
                    .as("%s 下钱不能到劳动者", mode)
                    .isZero();
            assertThat(balanceOfSystem(AccountSubject.ACC_TRANSIT))
                    .as("%s 下钱必须全部仍在在途", mode)
                    .isEqualTo(settlement.getPayableAmount());
        }
        assertLedgerIdentity();
    }

    /**
     * 场景 4 之二：待查证的单被查证确认成功，整条链路才真正收口。
     *
     * <p>构造顺序是完整的：通道成功 → 落库失败留在执行中 → 补偿转待查证 → 查证返回成功 → 补分账。
     * 这条把场景 2 与查证接成了一个闭环，也是这套设计存在的理由——<b>落库失败不等于钱没出，
     * 也不能重发，只能查证后补记</b>。</p>
     */
    @Test
    void verifySuccessShouldCompleteTheSettlementAfterStoreFailure() {
        Parked parked = parkInVerification();

        assertThat(payoutVerificationService.verify(parked.payoutId()))
                .isEqualTo(ChannelVerification.SUCCESS);

        PayoutOrder payout = payoutOrderMapper.selectById(parked.payoutId());
        Settlement settlement = settlementMapper.selectById(parked.settlementId());
        assertThat(payout.getStatus()).isEqualTo(PayoutStatus.PAYOUT_SUCCESS);
        assertThat(payout.getActualAmount()).isEqualTo(parked.net());
        assertThat(settlement.getStatus()).isEqualTo(SettlementStatus.SETTLEMENT_COMPLETED);
        assertThat(balanceOfUser(WORKER_ID, AccountSubject.ACC_AVAIL)).isEqualTo(parked.net());
        assertThat(balanceOfSystem(AccountSubject.ACC_PLATFORM)).isEqualTo(settlement.getFeeAmount());
        assertThat(balanceOfSystem(AccountSubject.ACC_TRANSIT)).isZero();
        assertThat(verificationRecordsOf(parked.payoutId()))
                .as("查证流水要先落库，人工排查时才有证据")
                .isEqualTo(1L);
        assertLedgerIdentity();
    }

    /**
     * 场景 4 之三：查证发现本地请求金额与通道实际金额不一致 → 待人工，不按任何一方自动落账。
     *
     * <p>注入方式是把打款单的请求金额改掉——这正是该分支的输入定义（本地金额 ≠ 通道金额），
     * 不是改代码。判据：结论记 {@code AMOUNT_MISMATCH}、打款单进待人工、实际金额按通道记录落库、
     * 钱仍在在途，一分钱都没有自己动。</p>
     */
    @Test
    void verifyAmountMismatchShouldParkForManualReview() {
        Parked parked = parkInVerification();
        payoutOrderMapper.update(null, new LambdaUpdateWrapper<PayoutOrder>()
                .eq(PayoutOrder::getId, parked.payoutId())
                .set(PayoutOrder::getAmount, parked.net() + 100));

        assertThat(payoutVerificationService.verify(parked.payoutId()))
                .isEqualTo(ChannelVerification.AMOUNT_MISMATCH);

        PayoutOrder payout = payoutOrderMapper.selectById(parked.payoutId());
        assertThat(payout.getStatus()).isEqualTo(PayoutStatus.PAYOUT_MANUAL_REVIEW);
        assertThat(payout.getActualAmount())
                .as("落的是通道实际金额，不是被改过的请求金额")
                .isEqualTo(parked.net());
        assertThat(settlementMapper.selectById(parked.settlementId()).getStatus())
                .isEqualTo(SettlementStatus.SETTLEMENT_PAYING);
        assertThat(balanceOfUser(WORKER_ID, AccountSubject.ACC_AVAIL)).isZero();
        assertThat(balanceOfSystem(AccountSubject.ACC_TRANSIT)).isEqualTo(parked.payable());
        assertLedgerIdentity();
    }

    /** 造一张停在待查证的单：通道成功 → 落库失败留在执行中 → 补偿转待查证 → 复位结算状态。 */
    private Parked parkInVerification() {
        payoutRuntimeConfig.apply(Map.of("gateway.mode", "SUCCESS"));
        Long taskId = publishTask();
        Long contractId = hireAndDeliver(taskId);
        var outcome = acceptanceTxService.decide(OWNER, contractId, AcceptanceDecision.PASS, null);
        Settlement settlement = settlementMapper.selectById(outcome.settlementId());
        pushToPendingRetry(settlement.getId());
        assertThat(payoutService.dispatch(outcome.payoutId())).isFalse();
        payoutRuntimeConfig.apply(Map.of("stuck-minutes", "0"));
        assertThat(payoutService.recoverStuck(1)).isEqualTo(1);
        // 复位注入时被推走的结算状态：待查证期间结算单本就该停在打款中（见场景 1 的断言）
        settlementMapper.update(null, new LambdaUpdateWrapper<Settlement>()
                .eq(Settlement::getId, settlement.getId())
                .eq(Settlement::getStatus, SettlementStatus.SETTLEMENT_PENDING_RETRY)
                .set(Settlement::getStatus, SettlementStatus.SETTLEMENT_PAYING)
                .set(Settlement::getUpdatedAt, LocalDateTime.now()));
        assertThat(payoutOrderMapper.selectById(outcome.payoutId()).getStatus())
                .isEqualTo(PayoutStatus.PAYOUT_PENDING_VERIFICATION);
        return new Parked(outcome.payoutId(), settlement.getId(),
                settlement.getPayableAmount(), settlement.getFeeAmount());
    }

    /**
     * 造好的一张待查证单及其金额。
     *
     * @param payoutId     打款单 ID
     * @param settlementId 结算单 ID
     * @param payable      应付金额（分）
     * @param fee          平台手续费（分）
     */
    private record Parked(Long payoutId, Long settlementId, long payable, long fee) {

        /** 该到劳动者手里的净额。 */
        long net() {
            return payable - fee;
        }
    }

    private long verificationRecordsOf(Long payoutId) {
        return payoutVerificationMapper.selectCount(new LambdaQueryWrapper<PayoutVerificationRecord>()
                .eq(PayoutVerificationRecord::getPayoutId, payoutId));
    }

    private void pushToPendingRetry(Long settlementId) {
        settlementMapper.update(null, new LambdaUpdateWrapper<Settlement>()
                .eq(Settlement::getId, settlementId)
                .eq(Settlement::getStatus, SettlementStatus.SETTLEMENT_PAYING)
                .set(Settlement::getStatus, SettlementStatus.SETTLEMENT_PENDING_RETRY)
                .set(Settlement::getUpdatedAt, LocalDateTime.now()));
    }

    private double dispatchCount(String result) {
        var counter = meterRegistry.find("payout.dispatch").tag("result", result).counter();
        return counter == null ? 0.0 : counter.count();
    }

    private Long publishTask() {
        fundAccountService.recharge(OWNER_ID, "P1-SETUP-" + System.nanoTime(), RECHARGE_AMOUNT);
        Task task = new Task();
        task.setEmployerId(OWNER_ID);
        task.setTitle("P1 重复回调测试任务-" + System.nanoTime());
        task.setDescription("通道路径故障注入");
        task.setCategory("地推");
        task.setUnitPrice(UNIT_PRICE);
        task.setSlotCount(1);
        task.setStartTime(LocalDateTime.now().plusHours(1));
        task.setEndTime(LocalDateTime.now().plusDays(2));
        task.setWorkLocation("北京市朝阳区");
        task.setPublishedAt(null);
        task.setCancelledAt(null);
        task.setRecruitingClosed(false);
        taskMapper.insert(task);
        taskPublishService.publish(OWNER, task.getId());
        return task.getId();
    }

    private Long hireAndDeliver(Long taskId) {
        EngagementApplication application = new EngagementApplication();
        application.setId(IdWorker.getId());
        application.setTaskId(taskId);
        application.setWorkerId(WORKER_ID);
        application.setStatus(ApplicationStatus.APPLY_PENDING);
        applicationMapper.insert(application);
        Long contractId = hireService.hire(OWNER, taskId, application.getId());
        contractService.start(WORKER, contractId);
        contractService.deliver(WORKER, contractId,
                DeliverableSubmission.from(List.of("https://img.example.com/p1-duplicate.jpg"), "已完成"));
        return contractId;
    }

    private long balanceOfUser(Long userId, AccountSubject subject) {
        FundAccount account = fundAccountMapper.selectOne(new LambdaQueryWrapper<FundAccount>()
                .eq(FundAccount::getOwnerType, AccountOwnerType.USER)
                .eq(FundAccount::getUserId, userId)
                .eq(FundAccount::getSubject, subject));
        return account == null ? 0L : account.getBalance();
    }

    private long balanceOfSystem(AccountSubject subject) {
        FundAccount account = fundAccountMapper.selectOne(new LambdaQueryWrapper<FundAccount>()
                .eq(FundAccount::getOwnerType, AccountOwnerType.SYSTEM)
                .eq(FundAccount::getSubject, subject));
        return account == null ? 0L : account.getBalance();
    }

    private void assertLedgerIdentity() {
        List<FundAccount> accounts = fundAccountMapper.selectList(null);
        long issued = 0L;
        long rest = 0L;
        for (FundAccount account : accounts) {
            if (account.getSubject() == AccountSubject.ACC_ISSUED) {
                issued += account.getBalance();
            } else {
                rest += account.getBalance();
            }
        }
        assertThat(issued).as("六科目恒等式").isEqualTo(rest);
    }
}
