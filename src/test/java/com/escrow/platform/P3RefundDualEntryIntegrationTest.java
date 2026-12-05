package com.escrow.platform;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.escrow.platform.common.error.ApiException;
import com.escrow.platform.common.error.ErrorCode;
import com.escrow.platform.fund.application.FundAccountService;
import com.escrow.platform.fund.domain.AccountSubject;
import com.escrow.platform.fund.domain.EscrowDetailStatus;
import com.escrow.platform.fund.domain.FundAccount;
import com.escrow.platform.fund.domain.FundEscrowDetail;
import com.escrow.platform.fund.domain.FundEscrowOrder;
import com.escrow.platform.fund.domain.FundJournalBatch;
import com.escrow.platform.fund.domain.JournalBizType;
import com.escrow.platform.fund.infrastructure.mapper.FundAccountMapper;
import com.escrow.platform.fund.infrastructure.mapper.FundEscrowDetailMapper;
import com.escrow.platform.fund.infrastructure.mapper.FundEscrowOrderMapper;
import com.escrow.platform.fund.infrastructure.mapper.FundJournalBatchMapper;
import com.escrow.platform.identity.domain.IdentityType;
import com.escrow.platform.identity.domain.LoginUser;
import com.escrow.platform.identity.domain.UserRole;
import com.escrow.platform.task.application.TaskCancelService;
import com.escrow.platform.task.application.TaskExpiryService;
import com.escrow.platform.task.application.TaskPublishService;
import com.escrow.platform.task.domain.SlotStatus;
import com.escrow.platform.task.domain.Task;
import com.escrow.platform.task.domain.TaskSlot;
import com.escrow.platform.task.infrastructure.mapper.TaskMapper;
import com.escrow.platform.task.infrastructure.mapper.TaskSlotMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

/**
 * P3 测点五：到期与撤单两个入口并发时，钱只能退一次（FR-SIGN.APPLY.08 / FR-PAY.REFUND.02）。
 *
 * <p>两个入口的幂等键不同——到期写 {@code taskId:EXPIRE}，撤单写 {@code taskId:CANCEL}，
 * {@code uk_fund_journal_batch_biz} 对它们互不保护。互斥完全靠 {@code task} 行上的条件更新：
 * 到期是 {@code end_time<=now AND recruiting_closed=false AND cancelled_at IS NULL}，
 * 撤单是 {@code recruiting_closed=false AND cancelled_at IS NULL}，共享后两个谓词。</p>
 *
 * <p>这条用例固定四件事：</p>
 *
 * <ol>
 *   <li>两个线程同时跑，只有一个入口成功，另一个拿 409 {@code CONCURRENT_MODIFICATION}</li>
 *   <li>可用余额只回升一次、冻结只降到一次——钱不能退两遍</li>
 *   <li>该任务的退款批次只有一条，托管明细只出现一次「已托管 → 已退款」</li>
 *   <li>全程 {@code fund.ledger.assert.failure} 不增——并发写 + 全表读不能把恒等式读花</li>
 * </ol>
 *
 * <p>顺序用例单独写两条，是因为并发用例只保证「只有一个赢」，赢家是哪一边取决于谁先抢到
 * 行锁，跑 100 次也可能一直是同一边。顺序用例把两个先后关系各固定一次，
 * 保证两条退款路径都被真的走到过。</p>
 *
 * <p>不收尾。删掉这批账户会让 {@code ACC_ISSUED} 失配，恒等式随即不成立；
 * 每轮充值与退款净额为 0，留在库里是守恒的。</p>
 *
 * @since P3
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class P3RefundDualEntryIntegrationTest {

    /** 单次充值额，等于 2 个名额 × 5000 分，刚好够一次发布。 */
    private static final long RECHARGE_AMOUNT = 10_000L;
    private static final int SLOT_COUNT = 2;
    private static final long UNIT_PRICE = 5_000L;
    /** 并发重复次数：单次金额小，重复够多才能撞上真实的行锁竞争。 */
    private static final int RACE_ROUNDS = 100;
    private static final int RACE_THREADS = 2;
    /** 每轮换号的基准值，避免与其它集成测试的 1001 / 9_1xx_xxx 撞上。 */
    private static final java.util.concurrent.atomic.AtomicLong EMPLOYER_SEQ =
            new java.util.concurrent.atomic.AtomicLong();
    /**
     * 账号基数：每次 JVM 启动换一段，段内自增。
     *
     * <p>写死基数会在重跑时复用同一批雇主——上一轮退回的可用余额还在，
     * 本轮充值再叠一次，余额断言就会把「上一轮的钱」当成本轮结果。
     * 段大小 100 万，远大于单次运行需要的 102 个号。</p>
     */
    private static final long EMPLOYER_BASE =
            8_000_000_000_000L + (System.currentTimeMillis() % 1_000_000L) * 1_000L;

    @Autowired
    private TaskMapper taskMapper;
    @Autowired
    private TaskSlotMapper taskSlotMapper;
    @Autowired
    private FundAccountMapper fundAccountMapper;
    @Autowired
    private FundEscrowOrderMapper fundEscrowOrderMapper;
    @Autowired
    private FundEscrowDetailMapper fundEscrowDetailMapper;
    @Autowired
    private FundJournalBatchMapper fundJournalBatchMapper;
    @Autowired
    private FundAccountService fundAccountService;
    @Autowired
    private TaskPublishService taskPublishService;
    @Autowired
    private TaskCancelService taskCancelService;
    @Autowired
    private TaskExpiryService taskExpiryService;
    @Autowired
    private MeterRegistry meterRegistry;

    /** 先到期再撤单：撤单必须拿 409，钱不能退第二遍。 */
    @org.junit.jupiter.api.Test
    void cancelAfterExpireShouldBeRejectedWithoutRefund() {
        long employerId = freshEmployerId();
        Long taskId = publishedExpiredTask(employerId);

        assertThat(taskExpiryService.expireTask(taskId)).as("到期应完成收口").isTrue();

        ApiException rejected = catchThrowableOfType(
                () -> taskCancelService.cancel(loginUser(employerId), taskId), ApiException.class);
        assertThat(rejected).as("到期已收口，撤单必须被拒而不是静默返回").isNotNull();
        assertThat(rejected.getErrorCode()).isEqualTo(ErrorCode.CONCURRENT_MODIFICATION);

        assertRefundedExactlyOnce(employerId, taskId);
    }

    /** 先撤单再到期：到期返回 false，同样只退一次。 */
    @org.junit.jupiter.api.Test
    void expireAfterCancelShouldBeNoOp() {
        long employerId = freshEmployerId();
        Long taskId = publishedExpiredTask(employerId);

        taskCancelService.cancel(loginUser(employerId), taskId);

        assertThat(taskExpiryService.expireTask(taskId)).as("已撤单的任务不该被到期再处理一次").isFalse();

        assertRefundedExactlyOnce(employerId, taskId);
    }

    /**
     * 到期与撤单同时起跑：每一轮只有一个入口成功，钱只退一次。
     *
     * <p>起点用 {@code CountDownLatch} 对齐。不对齐的话两个调用会退化成串行，
     * 测出来「只有一个成功」是条件更新的必然结果，与并发无关。</p>
     */
    @org.junit.jupiter.api.Test
    void concurrentExpireAndCancelShouldRefundOncePerRound() throws Exception {
        double failureBefore = ledgerFailureCount();
        List<String> winners = new ArrayList<>(RACE_ROUNDS);

        for (int round = 0; round < RACE_ROUNDS; round++) {
            long employerId = freshEmployerId();
            Long taskId = publishedExpiredTask(employerId);
            LoginUser employer = loginUser(employerId);

            List<Throwable> outcomes = runConcurrently(
                    () -> {
                        taskExpiryService.expireTask(taskId);
                        return null;
                    },
                    () -> {
                        try {
                            taskCancelService.cancel(employer, taskId);
                            return null;
                        } catch (ApiException e) {
                            return e;
                        }
                    });

            // 线程 0 = 到期（返回布尔，无异常）线程 1 = 撤单（被拒时抛 409）
            Throwable cancelOutcome = outcomes.get(1);
            boolean expireWon = taskMapper.selectById(taskId).getRecruitingClosed();
            winners.add(expireWon ? "EXPIRE" : "CANCEL");

            assertThat(expireWon ^ (cancelOutcome == null))
                    .as("第 %d 轮：到期与撤单必须恰好成功一个（到期收口=%s，撤单异常=%s）",
                            round, expireWon, cancelOutcome)
                    .isTrue();
            if (cancelOutcome != null) {
                assertThat(cancelOutcome).as("第 %d 轮：落败的撤单只能是 409 并发冲突：%s",
                        round, cancelOutcome).isInstanceOf(ApiException.class);
                assertThat(((ApiException) cancelOutcome).getErrorCode())
                        .isEqualTo(ErrorCode.CONCURRENT_MODIFICATION);
            }

            assertRefundedExactlyOnce(employerId, taskId);
            assertThat(taskFinalStateIsConsistent(taskId))
                    .as("第 %d 轮：cancelled_at 与 recruiting_closed 不能同时为空或同时有值", round)
                    .isTrue();
        }

        assertThat(ledgerFailureCount() - failureBefore)
                .as("并发退款期间恒等式不得偶发不平衡；本轮赢家分布=%s", winners)
                .isZero();
    }

    // ---------- 断言 ----------

    /**
     * 退款只发生一次：余额回到充值额、冻结归零、退款批次唯一、明细全为已退款。
     *
     * @param employerId 雇主
     * @param taskId     任务
     */
    private void assertRefundedExactlyOnce(long employerId, Long taskId) {
        assertThat(balanceOf(employerId, AccountSubject.ACC_AVAIL))
                .as("可用余额必须回到充值额，退两次会变成两倍")
                .isEqualTo(RECHARGE_AMOUNT);
        assertThat(balanceOf(employerId, AccountSubject.ACC_FROZEN))
                .as("冻结余额必须归零")
                .isZero();

        assertThat(fundJournalBatchMapper.selectCount(new LambdaQueryWrapper<FundJournalBatch>()
                .eq(FundJournalBatch::getBizType, JournalBizType.ESCROW_REFUND)
                .likeRight(FundJournalBatch::getBizNo, taskId + ":")))
                .as("两个入口的幂等键不同，唯一保护只能来自 task 行的条件更新；出现两条即重复退款")
                .isEqualTo(1L);

        FundEscrowOrder order = fundEscrowOrderMapper.selectOne(
                new LambdaQueryWrapper<FundEscrowOrder>().eq(FundEscrowOrder::getTaskId, taskId));
        assertThat(order).as("托管单必须存在").isNotNull();
        List<FundEscrowDetail> details = fundEscrowDetailMapper.selectList(
                new LambdaQueryWrapper<FundEscrowDetail>()
                        .eq(FundEscrowDetail::getEscrowOrderId, order.getId()));
        assertThat(details).hasSize(SLOT_COUNT);
        assertThat(details).extracting(FundEscrowDetail::getStatus)
                .as("明细只能从「已托管」迁到「已退款」一次")
                .containsOnly(EscrowDetailStatus.ESCROW_DETAIL_REFUNDED);

        assertThat(taskSlotMapper.selectList(new LambdaQueryWrapper<TaskSlot>()
                .eq(TaskSlot::getTaskId, taskId)))
                .extracting(TaskSlot::getStatus)
                .as("两条路径都会释放名额，释放只做一次也不该有中间态残留")
                .containsOnly(SlotStatus.SLOT_RELEASED);
    }

    /** 任务终态二选一：要么到期收口，要么已撤单，不能两边都写也不能都不写。 */
    private boolean taskFinalStateIsConsistent(Long taskId) {
        Task task = taskMapper.selectById(taskId);
        boolean closed = Boolean.TRUE.equals(task.getRecruitingClosed());
        boolean cancelled = task.getCancelledAt() != null;
        return closed ^ cancelled;
    }

    // ---------- 造数据 ----------

    /**
     * 造一个已发布、时间窗已过去的任务，并充好值。
     *
     * <p>先发布再改时间窗：发布事务不接受已过期的草稿。两个时间字段要一起挪，
     * 只改 {@code end_time} 会撞 {@code ck_task_time_range}。</p>
     *
     * @param employerId 雇主
     * @return 任务 ID
     */
    private Long publishedExpiredTask(long employerId) {
        fundAccountService.recharge(employerId, "P3-DUAL-" + System.nanoTime(), RECHARGE_AMOUNT);

        LocalDateTime now = LocalDateTime.now();
        Task task = new Task();
        task.setEmployerId(employerId);
        task.setTitle("测点五任务-" + System.nanoTime());
        task.setDescription("到期与撤单并发退款");
        task.setCategory("压测");
        task.setUnitPrice(UNIT_PRICE);
        task.setSlotCount(SLOT_COUNT);
        task.setStartTime(now.plusHours(1));
        task.setEndTime(now.plusDays(2));
        task.setWorkLocation("压测地点");
        task.setPublishedAt(null);
        task.setCancelledAt(null);
        task.setRecruitingClosed(false);
        taskMapper.insert(task);

        taskPublishService.publish(loginUser(employerId), task.getId());

        LocalDateTime elapsed = LocalDateTime.now();
        taskMapper.update(null, new LambdaUpdateWrapper<Task>()
                .eq(Task::getId, task.getId())
                .set(Task::getStartTime, elapsed.minusDays(2))
                .set(Task::getEndTime, elapsed.minusMinutes(1)));
        return task.getId();
    }

    /**
     * 每轮换一个雇主，避开上一轮遗留的余额与批次。
     *
     * <p>用自增序号而不是 {@code nanoTime} 取模：后者在同一毫秒内会撞号，
     * 撞上了两个用例共用一个账户，余额断言就变成「上一个用例退的钱」。</p>
     *
     * @return 用户 ID
     */
    private long freshEmployerId() {
        return EMPLOYER_BASE + EMPLOYER_SEQ.getAndIncrement();
    }

    private LoginUser loginUser(long userId) {
        return new LoginUser(userId, "139" + userId, UserRole.EMPLOYER, IdentityType.EMPLOYER);
    }

    private long balanceOf(long userId, AccountSubject subject) {
        FundAccount account = fundAccountMapper.selectOne(new LambdaQueryWrapper<FundAccount>()
                .eq(FundAccount::getUserId, userId)
                .eq(FundAccount::getSubject, subject));
        return account == null ? 0L : account.getBalance();
    }

    private double ledgerFailureCount() {
        return meterRegistry.find("fund.ledger.assert.failure").counters().stream()
                .mapToDouble(Counter::count).sum();
    }

    // ---------- 并发原语 ----------

    /**
     * 让两个动作在同一刻起跑，返回各自被捕获的异常（下标 0 是第一个动作）。
     *
     * @param first  第一个动作
     * @param second 第二个动作
     * @return 两个动作抛出的异常，正常返回为 {@code null}
     */
    private List<Throwable> runConcurrently(ThrowingSupplier first, ThrowingSupplier second)
            throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(RACE_THREADS);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<Throwable>> futures = new ArrayList<>(RACE_THREADS);
            for (ThrowingSupplier action : List.of(first, second)) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        return action.get();
                    } catch (Throwable t) {
                        // 连 Error 一起接住：线程里抛出的任何东西都要变成可断言的结果，
                        // 否则会被包成 ExecutionException，失败信息里只剩一层壳
                        return t;
                    }
                }));
            }
            start.countDown();
            List<Throwable> results = new ArrayList<>(RACE_THREADS);
            for (Future<Throwable> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 一个可抛异常的动作。 */
    @FunctionalInterface
    private interface ThrowingSupplier {
        Throwable get() throws Exception;
    }
}
