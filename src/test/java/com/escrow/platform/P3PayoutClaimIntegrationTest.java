package com.escrow.platform;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.escrow.platform.engagement.application.AcceptanceService;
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
import com.escrow.platform.settlement.application.PayoutService;
import com.escrow.platform.settlement.application.PayoutTxService;
import com.escrow.platform.settlement.domain.PayoutOrder;
import com.escrow.platform.settlement.domain.PayoutStatus;
import com.escrow.platform.settlement.domain.Settlement;
import com.escrow.platform.settlement.domain.SettlementStatus;
import com.escrow.platform.settlement.infrastructure.mapper.PayoutOrderMapper;
import com.escrow.platform.settlement.infrastructure.mapper.SettlementMapper;
import com.escrow.platform.task.application.TaskPublishService;
import com.escrow.platform.task.domain.Task;
import com.escrow.platform.task.infrastructure.mapper.TaskMapper;
import com.escrow.platform.task.infrastructure.mapper.TaskSlotMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.function.IntFunction;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P3 测点四：打款出站抢占，一张打款单只能出站一次（FR-PAY.ONCE）。
 *
 * <p>抢占点是 {@code PayoutTxService.claimForDispatch:97-105} 的条件更新
 * 「待执行 → 执行中」。抢不到返回 {@code null}，由 {@code PayoutService.dispatch:51-54}
 * 记一次 {@code skipped} 并直接放弃——这条链上没有任何重试。</p>
 *
 * <p>用例固定三件事：</p>
 *
 * <ol>
 *   <li>N 个线程同时调 {@code claimForDispatch}，只有一个拿到快照，其余全为 {@code null}</li>
 *   <li>N 个线程同时调 {@code dispatch}，{@code payout.dispatch} 只有一次非 skipped 事件，
 *       skipped 恰好 N-1 次</li>
 *   <li>在途资金不变、{@code store_error} 为 0——钱停在 ACC_TRANSIT 说明一次也没出款</li>
 * </ol>
 *
 * <p><b>通道为什么固定 FAIL</b>：{@code escrow.payout.gateway-mode} 默认 SUCCESS，
 * 而验收 {@code acceptanceService.accept} 会同步把打款推到终态（成功即分账），
 * 拿不到「待执行」这个中间态。用 FAIL 把链路停在「资金到在途、结算待重试」，
 * 再用与 V5 重试完全相同的方式把打款单置回「待执行」，得到的是真实可出站状态，
 * 不是伪造字段。代价是赢家走的是失败分支，所以断言看 {@code fail} 而不是 {@code success}；
 * 两者的抢占点是同一个 {@code claimForDispatch}。</p>
 *
 * @since P3
 */
@SpringBootTest(properties = "escrow.payout.gateway-mode=FAIL")
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class P3PayoutClaimIntegrationTest {

    private static final long OWNER_ID = 1_001L;
    private static final LoginUser OWNER =
            new LoginUser(OWNER_ID, "owner@example.com", UserRole.EMPLOYER, IdentityType.EMPLOYER);
    private static final long WORKER_ID = 2_001L;
    private static final LoginUser WORKER =
            new LoginUser(WORKER_ID, "worker1@example.com", UserRole.WORKER, IdentityType.WORKER);
    private static final long UNIT_PRICE = 1_000L;
    private static final long RECHARGE_AMOUNT = 10_000L;
    /** 第 2 次尝试：小于上限 3，失败后进「待重试」而不是「待人工」。 */
    private static final int RETRY_ATTEMPT_SEQ = 2;

    @Autowired
    private TaskPublishService taskPublishService;
    @Autowired
    private HireService hireService;
    @Autowired
    private ContractService contractService;
    @Autowired
    private AcceptanceService acceptanceService;
    @Autowired
    private PayoutTxService payoutTxService;
    @Autowired
    private PayoutService payoutService;
    @Autowired
    private FundAccountService fundAccountService;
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

    @BeforeEach
    @AfterEach
    void cleanDatabase() {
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
     * 抢占本身：N 个线程同时抢同一张打款单，只有一个拿到快照。
     *
     * @param threads 并发数
     */
    @ParameterizedTest(name = "{0} 线程抢同一张打款单的执行权")
    @ValueSource(ints = {2, 4, 8, 16, 64, 256})
    void concurrentClaimShouldLetOnlyOneWin(int threads) throws Exception {
        Chain chain = preparePendingExecute();

        List<PayoutTxService.PayoutDispatch> results = runConcurrently(threads,
                i -> payoutTxService.claimForDispatch(chain.payoutId()));

        assertThat(results).filteredOn(Objects::nonNull)
                .as("一张打款单只能被一个线程抢到，抢到两次就会出两次款")
                .hasSize(1);
        assertThat(results).as("成功 + 未抢到必须等于线程数，凑不满说明有异常没被接住")
                .hasSize(threads);
        System.out.println("[测点四] claim threads=" + threads
                + " winners=" + results.stream().filter(Objects::nonNull).count());

        PayoutOrder payout = payoutOrderMapper.selectById(chain.payoutId());
        assertThat(payout.getStatus()).as("抢到之后单据必须停在执行中").isEqualTo(PayoutStatus.PAYOUT_EXECUTING);
        assertThat(payout.getAttemptSeq()).as("抢占不改尝试次数").isEqualTo(RETRY_ATTEMPT_SEQ);
        assertThat(settlementMapper.selectById(chain.settlementId()).getStatus())
                .as("抢占阶段不动结算单").isEqualTo(SettlementStatus.SETTLEMENT_PAYING);
        assertThat(transitBalance()).as("抢占不搬钱，在途仍是托管额").isEqualTo(UNIT_PRICE);
        assertThat(successRowsOf(chain.settlementId())).as("抢占阶段不该有成功落库").isZero();
    }

    /**
     * 整条出站链路：N 个线程同时调 {@code dispatch}，只有一次真正出站。
     *
     * <p>通道固定 FAIL，所以赢家记 {@code fail}；四个计数一起看才能确认没有第二种结果——
     * 只看 skipped 等于 N-1 是不够的，赢家可能既没成功也没失败（比如异常被吞）。</p>
     */
    @Test
    void concurrentDispatchShouldSendOutExactlyOnce() throws Exception {
        Chain chain = preparePendingExecute();
        int threads = 8;

        double skippedBefore = dispatchCount("skipped");
        double failBefore = dispatchCount("fail");
        double successBefore = dispatchCount("success");
        double storeErrorBefore = dispatchCount("store_error");

        List<Boolean> results = runConcurrently(threads, i -> payoutService.dispatch(chain.payoutId()));

        System.out.println("[测点四] threads=" + threads
                + " skipped+" + (dispatchCount("skipped") - skippedBefore)
                + " fail+" + (dispatchCount("fail") - failBefore)
                + " success+" + (dispatchCount("success") - successBefore)
                + " store_error+" + (dispatchCount("store_error") - storeErrorBefore));

        assertThat(results).as("失败分支的 dispatch 一律返回 false，数量必须等于线程数").hasSize(threads);
        assertThat(dispatchCount("skipped") - skippedBefore)
                .as("除赢家外全部 skipped").isEqualTo(threads - 1);
        assertThat(dispatchCount("fail") - failBefore)
                .as("只有一次真正出站；出现 2 说明抢占失效，会重复出款").isEqualTo(1);
        assertThat(dispatchCount("success") - successBefore)
                .as("通道固定失败，不该有成功计数").isZero();
        assertThat(dispatchCount("store_error") - storeErrorBefore)
                .as("store_error 表示钱可能已出但记录没落成，这里必须为 0").isZero();

        PayoutOrder payout = payoutOrderMapper.selectById(chain.payoutId());
        assertThat(payout.getStatus()).as("第 2 次失败仍可重试，应停在失败态").isEqualTo(PayoutStatus.PAYOUT_FAIL);
        assertThat(payout.getAttemptSeq()).as("一次出站只能产生一次尝试").isEqualTo(RETRY_ATTEMPT_SEQ);
        assertThat(settlementMapper.selectById(chain.settlementId()).getStatus())
                .as("失败后结算转待重试").isEqualTo(SettlementStatus.SETTLEMENT_PENDING_RETRY);

        assertThat(transitBalance()).as("明确失败时钱停在在途，不进劳动者").isEqualTo(UNIT_PRICE);
        assertThat(balanceOfUser(AccountSubject.ACC_AVAIL)).as("劳动者未收款").isZero();
        assertThat(assertLedgerIdentity()).as("六科目恒等式").isTrue();
    }

    // ---------- 造数据 ----------

    /**
     * 造一张可出站的打款单：发布 → 报名 → 签约 → 交付 → 验收（通道失败，钱到在途）→ 置回待执行。
     *
     * @return 链路三个 ID
     */
    private Chain preparePendingExecute() {
        fundAccountService.recharge(OWNER_ID, "P3-PAYOUT-" + System.nanoTime(), RECHARGE_AMOUNT);

        Task task = new Task();
        task.setEmployerId(OWNER_ID);
        task.setTitle("测点四打款任务-" + System.nanoTime());
        task.setDescription("打款抢占");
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

        EngagementApplication application = new EngagementApplication();
        application.setId(IdWorker.getId());
        application.setTaskId(task.getId());
        application.setWorkerId(WORKER_ID);
        application.setStatus(ApplicationStatus.APPLY_PENDING);
        applicationMapper.insert(application);
        Long contractId = hireService.hire(OWNER, task.getId(), application.getId());
        contractService.start(WORKER, contractId);
        contractService.deliver(WORKER, contractId,
                DeliverableSubmission.from(List.of("https://img.example.com/p3-payout.jpg"), "已完成"));

        var outcome = acceptanceService.accept(OWNER, contractId, AcceptanceDecision.PASS, null);
        Long payoutId = outcome.payoutId();
        Long settlementId = outcome.settlementId();

        // 通道 FAIL：钱进了在途，结算待重试。这里按 V5 重试链路的做法把单据置回待执行，
        // 状态与「重试调度即将出站」完全一致，不是伪造一个不可能出现的组合。
        payoutOrderMapper.update(null, new LambdaUpdateWrapper<PayoutOrder>()
                .eq(PayoutOrder::getId, payoutId)
                .set(PayoutOrder::getStatus, PayoutStatus.PAYOUT_PENDING_EXECUTE)
                .set(PayoutOrder::getAttemptSeq, RETRY_ATTEMPT_SEQ)
                .set(PayoutOrder::getStatusEnteredAt, LocalDateTime.now()));
        settlementMapper.update(null, new LambdaUpdateWrapper<Settlement>()
                .eq(Settlement::getId, settlementId)
                .set(Settlement::getStatus, SettlementStatus.SETTLEMENT_PAYING));

        return new Chain(task.getId(), contractId, settlementId, payoutId);
    }

    // ---------- 断言辅助 ----------

    private long transitBalance() {
        FundAccount account = fundAccountMapper.selectOne(new LambdaQueryWrapper<FundAccount>()
                .eq(FundAccount::getOwnerType, AccountOwnerType.SYSTEM)
                .eq(FundAccount::getSubject, AccountSubject.ACC_TRANSIT));
        return account == null ? 0L : account.getBalance();
    }

    private long balanceOfUser(AccountSubject subject) {
        FundAccount account = fundAccountMapper.selectOne(new LambdaQueryWrapper<FundAccount>()
                .eq(FundAccount::getUserId, WORKER_ID)
                .eq(FundAccount::getSubject, subject));
        return account == null ? 0L : account.getBalance();
    }

    private long successRowsOf(Long settlementId) {
        return payoutOrderMapper.selectCount(new LambdaQueryWrapper<PayoutOrder>()
                .eq(PayoutOrder::getSettlementId, settlementId)
                .eq(PayoutOrder::getStatus, PayoutStatus.PAYOUT_SUCCESS));
    }

    private boolean assertLedgerIdentity() {
        long issued = 0L;
        long rest = 0L;
        for (FundAccount account : fundAccountMapper.selectList(null)) {
            if (account.getSubject() == AccountSubject.ACC_ISSUED) {
                issued += account.getBalance();
            } else {
                rest += account.getBalance();
            }
        }
        return issued == rest;
    }

    private double dispatchCount(String result) {
        Counter counter = meterRegistry.find("payout.dispatch").tag("result", result).counter();
        return counter == null ? 0.0 : counter.count();
    }

    // ---------- 并发原语 ----------

    /**
     * 让 N 个线程在同一刻起跑，返回每个线程的返回值。
     *
     * <p>不做 {@code CountDownLatch} 对齐的话，后启动的线程会看到前面已经改完的状态，
     * 「只有一个成功」就成了串行的必然结果，与抢占无关。</p>
     */
    private <T> List<T> runConcurrently(int threads, IntFunction<T> action) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<T>> futures = new ArrayList<>(threads);
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    return action.apply(index);
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>(threads);
            for (Future<T> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 一条可出站的打款链路。 */
    private record Chain(Long taskId, Long contractId, Long settlementId, Long payoutId) {
    }
}
