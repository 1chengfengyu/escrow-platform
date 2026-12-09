package com.escrow.platform.fund.application;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.LambdaUpdateWrapper;
import com.escrow.platform.common.error.ApiException;
import com.escrow.platform.common.error.ErrorCode;
import com.escrow.platform.fund.api.FundBalanceView;
import com.escrow.platform.fund.domain.AccountOwnerType;
import com.escrow.platform.fund.domain.AccountSubject;
import com.escrow.platform.fund.domain.FundAccount;
import com.escrow.platform.fund.domain.JournalBizType;
import com.escrow.platform.fund.domain.JournalDirection;
import com.escrow.platform.fund.domain.JournalEventType;
import com.escrow.platform.fund.domain.JournalTriggerType;
import com.escrow.platform.fund.infrastructure.mapper.FundAccountMapper;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Comparator;
import java.util.List;

/**
 * 资金账户读写与模拟充值（FR-WALLET.ISSUE.01 / RECHARGE.01~.02，FR-ESCROW.HOLD.01~.04）。
 *
 * <p><b>并发口径（v2-c5 裁决 1B）</b>：冻结 / 退款一律用条件更新
 * {@code UPDATE ... SET balance = balance ± ? WHERE ... AND balance >= ?}，
 * 以受影响行数判断成败，不启用 {@code version} 乐观锁，也不引 Redisson——
 * V2 单库单实例，条件更新 + 库层 {@code ck_fund_account_balance} 已是双保险。</p>
 *
 * <p>账户按需创建（10A）：先查、无则插，插入撞唯一键（并发）则回查。
 * 回查必须用当前读——进入创建流程时本事务已经读过一次，快照早于并发插入的提交，
 * 普通读会看不到那一行。生成列 {@code owner_user_id} / {@code system_subject}
 * 不映射进实体，查询用普通列。</p>
 *
 * <p>记账只经 {@link JournalService}；本类只改余额，不写分录。</p>
 *
 * @since V2
 */
@Service
@RequiredArgsConstructor
public class FundAccountService {

    /** 模拟充值单笔上限：50,000 元 = 5,000,000 分（FR-WALLET.RECHARGE.01）。 */
    public static final long MAX_RECHARGE_AMOUNT = 5_000_000L;

    private static final String INVALID_AMOUNT_MESSAGE = "金额必须大于 0";
    private static final String INSUFFICIENT_MESSAGE = "可用余额不足";
    private static final String FROZEN_NOT_ENOUGH_MESSAGE = "冻结余额不足，无法退款";
    private static final String TRANSIT_NOT_ENOUGH_MESSAGE = "在途余额不足，无法结算";
    private static final String RECHARGE_LIMIT_MESSAGE = "单笔充值不能超过 50,000 元";
    private static final String UNAUTHENTICATED_MESSAGE = "未认证或登录已失效";

    private final FundAccountMapper fundAccountMapper;
    private final JournalService journalService;
    private final FundLedgerGuard fundLedgerGuard;
    /**
     * 条件更新的零行计数统一记作 {@code fund.condition_update.zero_rows}，按 scene 区分。
     *
     * <p>它数的是「UPDATE 影响 0 行」这个事实，不是「出错了」。freeze / refund / deduct
     * 三处会把余额不足一并计入，那是正常业务拒绝，抛的也是明确的 409。只有
     * {@code scene=leg_credit} 的零行指向系统异常（账户不存在或 id 传错），应恒为 0。
     * 看这个指标要按 scene 分开读，混在一起看没有意义。</p>
     *
     * <p>freeze / refund / deduct 的零行无法再区分「账户不存在」与「余额不足」：
     * 条件更新的 where 里只有 id 与 balance，影响 0 行两种原因都在里面。要区分得先查
     * 一次再更新，多一次往返，不值得——账户不存在属于 id 传错，正常链路不会走到。</p>
     */
    private final MeterRegistry meterRegistry;

    /**
     * 一次余额搬运涉及的两个账户（借方 = 流出，贷方 = 流入）。
     *
     * @param debitAccountId  流出账户 ID
     * @param debitSubject    流出科目
     * @param creditAccountId 流入账户 ID
     * @param creditSubject   流入科目
     */
    public record Transfer(Long debitAccountId, AccountSubject debitSubject,
                           Long creditAccountId, AccountSubject creditSubject) {
    }

    /**
     * 打款结算的一笔贷方。
     *
     * @param accountId 账户 ID
     * @param subject   科目
     * @param amount    金额（分）
     */
    public record SettlementLeg(Long accountId, AccountSubject subject, long amount) {
    }

    /**
     * 打款成功后的资金结果：在途账户整体扣减，贷方按「劳动者实付 + 平台服务费 + 雇主差额」拆分。
     *
     * @param transitAccountId 在途账户 ID（借方）
     * @param transitAmount    在途扣减总额（应结金额 S）
     * @param credits          贷方明细（金额之和必须等于 {@code transitAmount}）
     */
    public record PayoutSettlement(Long transitAccountId, long transitAmount,
                                   List<SettlementLeg> credits) {
    }

    /**
     * 按需获取用户账户；不存在则插入余额为 0 的账户。
     *
     * @param userId  用户 ID
     * @param subject 科目，USER 只允许 ACC_AVAIL / ACC_FROZEN
     * @return 账户实体
     */
    public FundAccount getOrCreateUserAccount(Long userId, AccountSubject subject) {
        FundAccount existing = selectUserAccount(userId, subject);
        return existing != null ? existing : insertUserAccount(userId, subject);
    }

    /**
     * 按需获取系统账户（全局唯一）。
     *
     * @param subject 系统科目（ACC_PLATFORM / ACC_TRANSIT / ACC_WITHDRAWN / ACC_ISSUED）
     * @return 账户实体
     */
    public FundAccount getOrCreateSystemAccount(AccountSubject subject) {
        FundAccount existing = fundAccountMapper.selectOne(new LambdaQueryWrapper<FundAccount>()
                .eq(FundAccount::getOwnerType, AccountOwnerType.SYSTEM)
                .eq(FundAccount::getSubject, subject));
        if (existing != null) {
            return existing;
        }
        FundAccount account = new FundAccount();
        account.setOwnerType(AccountOwnerType.SYSTEM);
        account.setUserId(null);
        account.setSubject(subject);
        account.setBalance(0L);
        account.setVersion(0);
        try {
            fundAccountMapper.insert(account);
            return account;
        } catch (DuplicateKeyException e) {
            // 与用户账户同理：回查要当前读，否则并发首次取同一个系统账户时返回 null。
            return fundAccountMapper.selectOne(new LambdaQueryWrapper<FundAccount>()
                    .eq(FundAccount::getOwnerType, AccountOwnerType.SYSTEM)
                    .eq(FundAccount::getSubject, subject)
                    .last("FOR UPDATE"));
        }
    }

    /**
     * 查询用户某科目余额；账户不存在按 0 处理（读路径不建账户）。
     *
     * @param userId  用户 ID
     * @param subject 科目
     * @return 余额（分）
     */
    public long balanceOf(Long userId, AccountSubject subject) {
        FundAccount account = selectUserAccount(userId, subject);
        return account == null ? 0L : account.getBalance();
    }

    /**
     * 查询本人可用 / 冻结余额（FR-WALLET.QUERY.01）。
     *
     * @param userId 用户 ID
     * @return 两个科目余额
     */
    public FundBalanceView balances(Long userId) {
        return new FundBalanceView(
                balanceOf(userId, AccountSubject.ACC_AVAIL),
                balanceOf(userId, AccountSubject.ACC_FROZEN));
    }

    /**
     * 托管冻结：可用 → 冻结（FR-ESCROW.HOLD.01 / .02 / .04）。
     *
     * <p>先条件扣可用余额，受影响行数不为 1 即余额不足；再给冻结账户加等额。
     * 两步在同一事务内，任何一步失败都整体回滚。</p>
     *
     * <p><b>加锁顺序：先 {@code ACC_AVAIL}、后 {@code ACC_FROZEN}。</b>
     * {@link #refund} 必须遵循同一顺序，否则两者构成 ABBA（详见 refund 的注释）。</p>
     *
     * @param userId 雇主用户 ID
     * @param amount 冻结金额（分）
     * @return 二元搬运（借方 ACC_AVAIL，贷方 ACC_FROZEN）
     * @throws ApiException 409 {@code INSUFFICIENT_BALANCE}
     */
    @Transactional
    public Transfer freeze(Long userId, long amount) {
        requirePositive(amount);

        // 先按固定顺序锁住两个账户，再搬钱。顺序与 refund 一致，见 lockUserAccountPair。
        lockUserAccountPair(userId);

        int rows = fundAccountMapper.update(null, new LambdaUpdateWrapper<FundAccount>()
                .eq(FundAccount::getOwnerType, AccountOwnerType.USER)
                .eq(FundAccount::getUserId, userId)
                .eq(FundAccount::getSubject, AccountSubject.ACC_AVAIL)
                .ge(FundAccount::getBalance, amount)
                .setSql("balance = balance - " + amount));
        if (rows != 1) {
            meterRegistry.counter("fund.condition_update.zero_rows", "scene", "freeze").increment();
            throw new ApiException(ErrorCode.INSUFFICIENT_BALANCE, INSUFFICIENT_MESSAGE);
        }

        FundAccount frozen = getOrCreateUserAccount(userId, AccountSubject.ACC_FROZEN);
        fundAccountMapper.update(null, new LambdaUpdateWrapper<FundAccount>()
                .eq(FundAccount::getId, frozen.getId())
                .setSql("balance = balance + " + amount));

        FundAccount avail = selectUserAccount(userId, AccountSubject.ACC_AVAIL);
        return new Transfer(avail.getId(), AccountSubject.ACC_AVAIL,
                frozen.getId(), AccountSubject.ACC_FROZEN);
    }

    /**
     * 退款：冻结 → 可用（FR-ESCROW.REFUND.01）。
     *
     * <p><b>加锁顺序必须与 {@link #freeze} 一致：先 {@code ACC_AVAIL}、后 {@code ACC_FROZEN}。</b>
     * 本方法要扣的是冻结、要加的是可用，直觉上会先锁冻结；但那样与 freeze 的
     * 「先锁可用、后锁冻结」构成 ABBA，同一用户并发走两条路径时 MySQL 会判死锁。
     * 实测：300 轮双线程交替，改之前稳定撞出 {@code Deadlock found when trying to get lock}。
     * 所以这里先对可用账户取一次排他锁（只锁不读余额），把顺序对齐。</p>
     *
     * @param userId 雇主用户 ID
     * @param amount 退款金额（分）
     * @return 二元搬运（借方 ACC_FROZEN，贷方 ACC_AVAIL）
     * @throws ApiException 409 {@code INVALID_STATE_TRANSITION} 冻结余额不足（说明账实已不一致）
     */
    @Transactional
    public Transfer refund(Long userId, long amount) {
        requirePositive(amount);

        // 先按固定顺序锁住两个账户，再搬钱。顺序与 freeze 一致，见 lockUserAccountPair。
        lockUserAccountPair(userId);

        int rows = fundAccountMapper.update(null, new LambdaUpdateWrapper<FundAccount>()
                .eq(FundAccount::getOwnerType, AccountOwnerType.USER)
                .eq(FundAccount::getUserId, userId)
                .eq(FundAccount::getSubject, AccountSubject.ACC_FROZEN)
                .ge(FundAccount::getBalance, amount)
                .setSql("balance = balance - " + amount));
        if (rows != 1) {
            meterRegistry.counter("fund.condition_update.zero_rows", "scene", "refund").increment();
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, FROZEN_NOT_ENOUGH_MESSAGE);
        }

        FundAccount avail = getOrCreateUserAccount(userId, AccountSubject.ACC_AVAIL);
        fundAccountMapper.update(null, new LambdaUpdateWrapper<FundAccount>()
                .eq(FundAccount::getId, avail.getId())
                .setSql("balance = balance + " + amount));

        FundAccount frozen = selectUserAccount(userId, AccountSubject.ACC_FROZEN);
        return new Transfer(frozen.getId(), AccountSubject.ACC_FROZEN,
                avail.getId(), AccountSubject.ACC_AVAIL);
    }

    /**
     * 模拟充值：发行总额 → 可用余额，并写一个凭证批次（FR-WALLET.RECHARGE.01~.02）。
     *
     * <p>只校验单笔 ≤ 50,000 元；V2 不做单日累计限额（用户裁决 6A）。
     * 必须写流水，否则 V6 对账的「发行总额 = Σ 用户余额」恒等式对不上。</p>
     *
     * <p>顺序是「先占位、后搬钱」：{@code postIfAbsent} 占不上位说明同一笔充值已经
     * 记过账，此时直接返回、一分钱不动。若反过来先 {@code increase} 再记账，撞键只会让
     * {@code post} 正常返回（它是幂等返回，不抛异常、不回滚），钱已经加了两次而凭证只有一条。</p>
     *
     * @param userId    用户 ID
     * @param requestId 幂等键，1~32 字符；同一笔充值意图的重试必须复用同一个值
     * @param amount    充值金额（分）
     * @return 充值后的余额视图
     * @throws ApiException 400 {@code INVALID_PARAMETER} 金额非正；
     *                      409 {@code RECHARGE_LIMIT_EXCEEDED} 超过单笔限额
     */
    @Transactional
    public FundBalanceView recharge(Long userId, String requestId, long amount) {
        if (userId == null) {
            throw new ApiException(ErrorCode.UNAUTHENTICATED, UNAUTHENTICATED_MESSAGE);
        }
        requirePositive(amount);
        if (amount > MAX_RECHARGE_AMOUNT) {
            throw new ApiException(ErrorCode.RECHARGE_LIMIT_EXCEEDED, RECHARGE_LIMIT_MESSAGE);
        }

        // 分录要 accountId，所以两个账户必须先拿到；这两个调用只建空账户，不动余额
        FundAccount avail = getOrCreateUserAccount(userId, AccountSubject.ACC_AVAIL);
        FundAccount issued = getOrCreateSystemAccount(AccountSubject.ACC_ISSUED);

        boolean posted = journalService.postIfAbsent(
                JournalBizType.RECHARGE,
                requestId,
                JournalEventType.ACCOUNT_ISSUE,
                JournalTriggerType.USER,
                "模拟充值",
                List.of(
                        new JournalService.EntryDraft(issued.getId(), AccountSubject.ACC_ISSUED,
                                JournalDirection.DEBIT, amount),
                        new JournalService.EntryDraft(avail.getId(), AccountSubject.ACC_AVAIL,
                                JournalDirection.CREDIT, amount)));
        if (!posted) {
            // 幂等命中：本次没有产生新的资金变动，余额保持原样
            return balances(userId);
        }

        // 余额变动的顺序与上面分录的顺序一致：先发行总额、后用户可用。
        // 两者对齐后，读代码不必在「分录怎么记」和「余额怎么动」之间来回换算。
        //
        // 代价是所有充值都会先拿 ACC_ISSUED 这只系统账户的行锁，形成串行点。
        // 充值不在高频路径上（V2 明确不做单日累计限额），这点争抢可以接受；
        // 若将来充值变成热点，应改回「先用户、后系统」，让争抢落在用户各自的账户行上。
        increase(issued.getId(), amount);
        increase(avail.getId(), amount);
        fundLedgerGuard.assertBalanced("RECHARGE", "userId=" + userId);
        return balances(userId);
    }

    /**
     * 验收释放：冻结 → 在途（FR-ESCROW.RELEASE.01）。
     *
     * @param employerId 雇主用户 ID
     * @param amount     释放金额（分），等于该名额的应结金额 S
     * @return 二元搬运（借方 ACC_FROZEN，贷方 ACC_TRANSIT）
     * @throws ApiException 409 冻结余额不足（账实不一致）
     */
    @Transactional
    public Transfer releaseToTransit(Long employerId, long amount) {
        requirePositive(amount);
        FundAccount frozen = deductUserBalance(employerId, AccountSubject.ACC_FROZEN, amount,
                FROZEN_NOT_ENOUGH_MESSAGE);
        FundAccount transit = getOrCreateSystemAccount(AccountSubject.ACC_TRANSIT);
        increase(transit.getId(), amount);
        return new Transfer(frozen.getId(), AccountSubject.ACC_FROZEN,
                transit.getId(), AccountSubject.ACC_TRANSIT);
    }

    /**
     * 零实付结算：冻结 → 平台收入（FR-SETTLE.FEE.03）。
     *
     * @param employerId 雇主用户 ID
     * @param amount     应结金额（分），全部为服务费
     * @return 二元搬运（借方 ACC_FROZEN，贷方 ACC_PLATFORM）
     * @throws ApiException 409 冻结余额不足（账实不一致）
     */
    @Transactional
    public Transfer settleZeroPay(Long employerId, long amount) {
        requirePositive(amount);
        FundAccount frozen = deductUserBalance(employerId, AccountSubject.ACC_FROZEN, amount,
                FROZEN_NOT_ENOUGH_MESSAGE);
        FundAccount platform = getOrCreateSystemAccount(AccountSubject.ACC_PLATFORM);
        increase(platform.getId(), amount);
        return new Transfer(frozen.getId(), AccountSubject.ACC_FROZEN,
                platform.getId(), AccountSubject.ACC_PLATFORM);
    }

    /**
     * 打款成功：在途资金结清（FR-PAY.CONFIRM.01）。
     *
     * <p>借方恒为在途账户的应结金额 S；贷方按实际出款 Y、平台服务费 F、
     * 雇主差额（S−Y−F）拆分，金额为 0 的腿不生成。调用方必须先保证三者相加等于 S，
     * 本方法再做一次 {@link Math#addExact} 校验，防止分录模板算错。</p>
     *
     * @param workerId        劳动者用户 ID
     * @param employerId      雇主用户 ID
     * @param transitAmount   在途扣减总额（分）
     * @param actualAmount    劳动者实付（分）
     * @param feeAmount       平台服务费（分），可为 0
     * @param employerRefund  退回雇主可用余额的差额（分），可为 0
     * @return 借贷双方账户与金额
     */
    @Transactional
    public PayoutSettlement settlePayout(Long workerId, Long employerId, long transitAmount,
                                         long actualAmount, long feeAmount, long employerRefund) {
        requirePositive(transitAmount);
        long creditsSum = Math.addExact(Math.addExact(actualAmount, feeAmount), employerRefund);
        if (creditsSum != transitAmount) {
            throw new IllegalStateException("打款结算不平：在途 " + transitAmount
                    + " ≠ 实付 " + actualAmount + " + 服务费 " + feeAmount + " + 差额 " + employerRefund);
        }
        if (actualAmount < 0 || feeAmount < 0 || employerRefund < 0) {
            throw new IllegalArgumentException("打款结算金额不能为负");
        }

        FundAccount transit = getOrCreateSystemAccount(AccountSubject.ACC_TRANSIT);
        List<BalanceLeg> legs = new java.util.ArrayList<>(4);
        legs.add(new BalanceLeg(transit.getId(), transitAmount, false, TRANSIT_NOT_ENOUGH_MESSAGE));

        List<SettlementLeg> credits = new java.util.ArrayList<>(3);
        if (actualAmount > 0) {
            FundAccount worker = getOrCreateUserAccount(workerId, AccountSubject.ACC_AVAIL);
            legs.add(new BalanceLeg(worker.getId(), actualAmount, true, null));
            credits.add(new SettlementLeg(worker.getId(), AccountSubject.ACC_AVAIL, actualAmount));
        }
        if (feeAmount > 0) {
            FundAccount platform = getOrCreateSystemAccount(AccountSubject.ACC_PLATFORM);
            legs.add(new BalanceLeg(platform.getId(), feeAmount, true, null));
            credits.add(new SettlementLeg(platform.getId(), AccountSubject.ACC_PLATFORM, feeAmount));
        }
        if (employerRefund > 0) {
            FundAccount employer = getOrCreateUserAccount(employerId, AccountSubject.ACC_AVAIL);
            legs.add(new BalanceLeg(employer.getId(), employerRefund, true, null));
            credits.add(new SettlementLeg(employer.getId(), AccountSubject.ACC_AVAIL, employerRefund));
        }
        applyLegsInAccountIdOrder(legs);
        return new PayoutSettlement(transit.getId(), transitAmount, List.copyOf(credits));
    }

    /**
     * 冲正的一笔借方。
     *
     * @param accountId 账户 ID
     * @param subject   科目
     * @param amount    金额（分）
     */
    public record ReverseLeg(Long accountId, AccountSubject subject, long amount) {
    }

    /**
     * 冲正结果：劳动者 / 平台 / 雇主三笔借方，在途一笔贷方。
     *
     * @param transitAccountId 在途账户 ID（贷方）
     * @param transitAmount    在途增加总额（分）
     * @param debits           借方明细
     */
    public record PayoutReverse(Long transitAccountId, long transitAmount, List<ReverseLeg> debits) {
    }

    /**
     * 对账冲正：把已结算出去的钱退回在途，等待重新出站（V6，FR-RECON.HANDLE.01）。
     *
     * <p>借方为打款成功时贷方的镜像：劳动者可用（实付）、平台收入（服务费）、
     * 雇主可用（雇主差额）。任何一腿余额不足都抛 {@code INVALID_STATE_TRANSITION}，
     * 由调用方把差异单保持「待处理」，绝不透支。</p>
     *
     * @param workerId       劳动者用户 ID
     * @param employerId     雇主用户 ID
     * @param workerAmount   劳动者需退回金额（分）
     * @param feeAmount      平台需退回服务费（分）
     * @param employerRefund 雇主需退回差额（分）
     * @return 借贷账户与金额
     */
    @Transactional
    public PayoutReverse reversePayout(Long workerId, Long employerId, long workerAmount,
                                       long feeAmount, long employerRefund) {
        if (workerAmount < 0 || feeAmount < 0 || employerRefund < 0) {
            throw new IllegalArgumentException("冲正金额不能为负");
        }
        long total = Math.addExact(Math.addExact(workerAmount, feeAmount), employerRefund);
        requirePositive(total);

        List<ReverseLeg> debits = new java.util.ArrayList<>(3);
        List<BalanceLeg> legs = new java.util.ArrayList<>(4);
        if (workerAmount > 0) {
            FundAccount worker = getOrCreateUserAccount(workerId, AccountSubject.ACC_AVAIL);
            legs.add(new BalanceLeg(worker.getId(), workerAmount, false,
                    "劳动者可用余额不足，无法冲正"));
            debits.add(new ReverseLeg(worker.getId(), AccountSubject.ACC_AVAIL, workerAmount));
        }
        if (feeAmount > 0) {
            FundAccount platform = getOrCreateSystemAccount(AccountSubject.ACC_PLATFORM);
            legs.add(new BalanceLeg(platform.getId(), feeAmount, false,
                    "平台服务费余额不足，无法冲正"));
            debits.add(new ReverseLeg(platform.getId(), AccountSubject.ACC_PLATFORM, feeAmount));
        }
        if (employerRefund > 0) {
            FundAccount employer = getOrCreateUserAccount(employerId, AccountSubject.ACC_AVAIL);
            legs.add(new BalanceLeg(employer.getId(), employerRefund, false,
                    "雇主可用余额不足，无法冲正"));
            debits.add(new ReverseLeg(employer.getId(), AccountSubject.ACC_AVAIL, employerRefund));
        }
        FundAccount transit = getOrCreateSystemAccount(AccountSubject.ACC_TRANSIT);
        legs.add(new BalanceLeg(transit.getId(), total, true, null));

        applyLegsInAccountIdOrder(legs);
        return new PayoutReverse(transit.getId(), total, List.copyOf(debits));
    }

    /**
     * 对账差额调整：把本地与通道的差额在劳动者与雇主之间搬运（V6，FR-RECON.HANDLE.01）。
     *
     * <p>{@code delta > 0} 表示劳动者多记，借方为劳动者、贷方为雇主；
     * {@code delta < 0} 方向相反。差额为 0 抛参数错误。</p>
     *
     * @param workerId   劳动者用户 ID
     * @param employerId 雇主用户 ID
     * @param delta      劳动者应调减金额（分），负数为调增
     * @return 借贷双方账户
     */
    @Transactional
    public Transfer adjustDifference(Long workerId, Long employerId, long delta) {
        if (delta == 0) {
            throw new ApiException(ErrorCode.INVALID_PARAMETER, "差额为 0，无需调整");
        }
        long amount = Math.abs(delta);
        FundAccount worker = getOrCreateUserAccount(workerId, AccountSubject.ACC_AVAIL);
        FundAccount employer = getOrCreateUserAccount(employerId, AccountSubject.ACC_AVAIL);

        // 腿的加入顺序按业务方向写（delta > 0 是劳动者付给雇主），不决定锁序；
        // 实际执行顺序由 applyLegsInAccountIdOrder 按账户 ID 决定。
        FundAccount from;
        FundAccount to;
        List<BalanceLeg> legs = new java.util.ArrayList<>(2);
        if (delta > 0) {
            from = worker;
            to = employer;
            legs.add(new BalanceLeg(worker.getId(), amount, false, "劳动者可用余额不足，无法调整差额"));
            legs.add(new BalanceLeg(employer.getId(), amount, true, null));
        } else {
            from = employer;
            to = worker;
            legs.add(new BalanceLeg(worker.getId(), amount, true, null));
            legs.add(new BalanceLeg(employer.getId(), amount, false, "雇主可用余额不足，无法调整差额"));
        }
        applyLegsInAccountIdOrder(legs);
        return new Transfer(from.getId(), AccountSubject.ACC_AVAIL,
                to.getId(), AccountSubject.ACC_AVAIL);
    }

    private FundAccount deductUserBalance(Long userId, AccountSubject subject, long amount,
                                          String insufficientMessage) {
        FundAccount account = getOrCreateUserAccount(userId, subject);
        int rows = fundAccountMapper.update(null, new LambdaUpdateWrapper<FundAccount>()
                .eq(FundAccount::getId, account.getId())
                .ge(FundAccount::getBalance, amount)
                .setSql("balance = balance - " + amount));
        if (rows != 1) {
            meterRegistry.counter("fund.condition_update.zero_rows", "scene", "deduct").increment();
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, insufficientMessage);
        }
        return account;
    }

    private FundAccount selectUserAccount(Long userId, AccountSubject subject) {
        return fundAccountMapper.selectOne(new LambdaQueryWrapper<FundAccount>()
                .eq(FundAccount::getOwnerType, AccountOwnerType.USER)
                .eq(FundAccount::getUserId, userId)
                .eq(FundAccount::getSubject, subject));
    }

    /**
     * 按固定顺序锁住同一用户的可用与冻结两个账户。
     *
     * <p>{@code freeze} 与 {@code refund} 搬的是同一对账户，方向相反。如果各自用
     * 「先扣哪个就先锁哪个」的写法，两个事务会以相反顺序取锁，构成 ABBA——实测 300 轮
     * 双线程交替可稳定撞出 MySQL 1213。只在其中一方前面补一把锁不够：{@code UPDATE} 的
     * 隐式锁与 {@code SELECT ... FOR UPDATE} 的 next-key 锁不是同一种加锁形态，
     * 两条路径扫描同一索引区间时仍会成环（实测补锁后仍偶发）。</p>
     *
     * <p>所以两条路径都先调本方法：一条语句、{@code ORDER BY id}、一次锁住两行。
     * 取锁集合与顺序完全一致，就不可能形成环。之后各自的 {@code UPDATE} 只碰已持有的行锁，
     * 不再产生新的加锁。</p>
     *
     * <p>不创建缺失的账户。冻结账户不存在时退款本来就该失败（没有冻结余额），
     * 而 {@code freeze} 会在扣减成功后自行创建。</p>
     */
    private void lockUserAccountPair(Long userId) {
        fundAccountMapper.selectList(new LambdaQueryWrapper<FundAccount>()
                .eq(FundAccount::getOwnerType, AccountOwnerType.USER)
                .eq(FundAccount::getUserId, userId)
                .in(FundAccount::getSubject,
                        List.of(AccountSubject.ACC_AVAIL, AccountSubject.ACC_FROZEN))
                .orderByAsc(FundAccount::getId)
                .last("FOR UPDATE"));
    }

    /**
     * 按用户与科目查询账户，并对命中行加排他锁。
     *
     * <p>只用于撞唯一键之后的回查。普通查询读的是事务第一次一致性读时建立的快照，
     * 看不到并发事务在快照建立之后提交的插入，回查会得到 null。加锁读不读快照，
     * 取最新已提交版本，因此一定能看到那条导致撞键的行。</p>
     */
    private FundAccount selectUserAccountForUpdate(Long userId, AccountSubject subject) {
        return fundAccountMapper.selectOne(new LambdaQueryWrapper<FundAccount>()
                .eq(FundAccount::getOwnerType, AccountOwnerType.USER)
                .eq(FundAccount::getUserId, userId)
                .eq(FundAccount::getSubject, subject)
                .last("FOR UPDATE"));
    }

    private FundAccount insertUserAccount(Long userId, AccountSubject subject) {
        FundAccount account = new FundAccount();
        account.setOwnerType(AccountOwnerType.USER);
        account.setUserId(userId);
        account.setSubject(subject);
        account.setBalance(0L);
        account.setVersion(0);
        try {
            fundAccountMapper.insert(account);
            return account;
        } catch (DuplicateKeyException e) {
            // 并发首次建账户：撞 uk_fund_account_user 后回查。
            // 回查必须是当前读：本事务在进入这里之前已经做过一次 select，read view 已建立，
            // 普通 select 看不到并发事务在快照之后提交的那一行，会返回 null，调用方取 id 时空指针。
            return selectUserAccountForUpdate(userId, subject);
        }
    }

    /**
     * 余额入账。
     *
     * <p>必须校验影响行数：{@code balance = balance + n} 没有 {@code ge} 条件，
     * 账户 ID 传错或账户被删时会静默影响 0 行。而两个科目同时漏加时总账恒等式仍然成立，
     * {@link FundLedgerGuard} 看不出来——这就是它不再报错的原因。</p>
     */
    private void increase(Long accountId, long amount) {
        applyLeg(new BalanceLeg(accountId, amount, true, null));
    }

    /**
     * 一笔余额变动。
     *
     * @param accountId      账户 ID
     * @param amount         金额（分）
     * @param credit         true 为加、false 为减
     * @param failureMessage 扣减失败时抛给调用方的消息；加款腿传 null
     */
    private record BalanceLeg(long accountId, long amount, boolean credit, String failureMessage) {
    }

    /**
     * 按账户 ID 升序执行一组余额变动。
     *
     * <p>涉及多个账户的方法都走这里，取锁顺序才只有一处决定。任意两笔操作落在
     * 同一组账户上时，都以同一个顺序取锁，不会形成 ABBA（Issue #6）。</p>
     *
     * <p>入参顺序不参与决定锁序，调用方按业务可读性排列即可。</p>
     *
     * @param legs 待执行的腿
     */
    private void applyLegsInAccountIdOrder(List<BalanceLeg> legs) {
        legs.stream()
                .sorted(Comparator.comparingLong(BalanceLeg::accountId))
                .forEach(this::applyLeg);
    }

    private void applyLeg(BalanceLeg leg) {
        LambdaUpdateWrapper<FundAccount> wrapper = new LambdaUpdateWrapper<FundAccount>()
                .eq(FundAccount::getId, leg.accountId())
                .setSql("balance = balance " + (leg.credit() ? "+" : "-") + leg.amount());
        if (!leg.credit()) {
            wrapper.ge(FundAccount::getBalance, leg.amount());
        }
        int rows = fundAccountMapper.update(null, wrapper);
        if (rows != 1) {
            // leg_debit 是正常的业务拒绝（余额不足）；leg_credit 意味着账户不存在或 id 传错，
            // 属于系统异常，应恒为 0。两者分开计数，避免把 bug 混进正常拒绝里。
            meterRegistry.counter("fund.condition_update.zero_rows", "scene",
                    leg.credit() ? "leg_credit" : "leg_debit").increment();
            if (leg.credit()) {
                throw new IllegalStateException(
                        "余额入账失败，accountId=" + leg.accountId() + " rows=" + rows);
            }
            throw new ApiException(ErrorCode.INVALID_STATE_TRANSITION, leg.failureMessage());
        }
    }

    private static void requirePositive(long amount) {
        if (amount <= 0) {
            throw new ApiException(ErrorCode.INVALID_PARAMETER, INVALID_AMOUNT_MESSAGE,
                    java.util.Map.of("fields", java.util.Map.of("amount", INVALID_AMOUNT_MESSAGE)));
        }
    }
}
