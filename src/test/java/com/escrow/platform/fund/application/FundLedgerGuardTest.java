package com.escrow.platform.fund.application;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.metadata.TableInfoHelper;
import com.escrow.platform.fund.domain.AccountOwnerType;
import com.escrow.platform.fund.domain.AccountSubject;
import com.escrow.platform.fund.domain.FundAccount;
import com.escrow.platform.fund.infrastructure.mapper.FundAccountMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.ibatis.builder.MapperBuilderAssistant;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 资金恒等式测试（FR-RECON.BALANCE.01，v4-c3）。
 *
 * @since V4
 */
class FundLedgerGuardTest {

    private final FundAccountMapper mapper = mock(FundAccountMapper.class);
    private final MeterRegistry registry = new SimpleMeterRegistry();
    private final FundLedgerGuard guard = new FundLedgerGuard(mapper, registry);

    /**
     * 纯单元测试没有 Spring 上下文，{@code LambdaQueryWrapper} 解析列名要靠 MyBatis-Plus
     * 的实体元数据缓存。不在这里初始化，就只能依赖「别的集成测试先跑过」这个顺序，
     * 单独运行本类会报 {@code can not find lambda cache}。
     */
    @BeforeAll
    static void initEntityMetadata() {
        TableInfoHelper.initTableInfo(
                new MapperBuilderAssistant(new MybatisConfiguration(), ""), FundAccount.class);
    }

    /** 六科目：发行 = 可用 + 冻结 + 平台 + 在途 + 已提现，应通过。 */
    @Test
    void balancedAccountsShouldPass() {
        when(mapper.selectList(any())).thenReturn(List.of(
                account(AccountOwnerType.SYSTEM, AccountSubject.ACC_ISSUED, 100_000),
                account(AccountOwnerType.USER, AccountSubject.ACC_AVAIL, 30_000),
                account(AccountOwnerType.USER, AccountSubject.ACC_FROZEN, 40_000),
                account(AccountOwnerType.SYSTEM, AccountSubject.ACC_PLATFORM, 10_000),
                account(AccountOwnerType.SYSTEM, AccountSubject.ACC_TRANSIT, 15_000),
                account(AccountOwnerType.SYSTEM, AccountSubject.ACC_WITHDRAWN, 5_000)));

        guard.assertBalanced("TEST", "B1");

        assertThat(registry.find("fund.ledger.assert.duration").tag("scene", "TEST").timer())
                .as("恒等式校验耗时必须被记录，P3 靠这条曲线找账户量的拐点")
                .isNotNull();
    }

    /** 任意科目少 1 分都必须抛异常，由事务回滚。 */
    @Test
    void unbalancedAccountsShouldThrow() {
        when(mapper.selectList(any())).thenReturn(List.of(
                account(AccountOwnerType.SYSTEM, AccountSubject.ACC_ISSUED, 100_000),
                account(AccountOwnerType.USER, AccountSubject.ACC_AVAIL, 99_999)));

        assertThatThrownBy(() -> guard.assertBalanced("TEST", "B1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("资金恒等式不平衡");

        assertThat(registry.counter("fund.ledger.assert.failure", "scene", "TEST").count())
                .as("不平次数必须真的加一，否则这个指标永远是 0，看不出账务是否漂移")
                .isEqualTo(1.0);
    }

    /** 空账本（尚无任何充值）视为平衡。 */
    @Test
    void emptyLedgerShouldPass() {
        when(mapper.selectList(any())).thenReturn(List.of());

        guard.assertBalanced("TEST", "EMPTY");
    }

    /**
     * 埋点故障不得改变资金方法的结论。
     *
     * <p>注册表在方法内部抛异常时，异常会传播到外层事务，用户的一次充值会因为
     * 「记指标」而回滚。观测是旁路，不能反向影响业务。这条同时固定了报错信息：
     * 出问题时要看到「恒等式不平衡」，而不是「注册表故障」。</p>
     */
    @Test
    void unbalancedShouldStillReportLedgerErrorWhenMetricsBreak() {
        when(mapper.selectList(any())).thenReturn(List.of(
                account(AccountOwnerType.SYSTEM, AccountSubject.ACC_ISSUED, 100_000),
                account(AccountOwnerType.USER, AccountSubject.ACC_AVAIL, 99_999)));
        FundLedgerGuard brokenGuard = new FundLedgerGuard(mapper, brokenRegistry());

        assertThatThrownBy(() -> brokenGuard.assertBalanced("TEST", "B1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("资金恒等式不平衡");
    }

    /** 账本平衡时，埋点故障不得让方法抛异常。 */
    @Test
    void balancedShouldNotFailWhenMetricsBreak() {
        when(mapper.selectList(any())).thenReturn(List.of(
                account(AccountOwnerType.SYSTEM, AccountSubject.ACC_ISSUED, 100_000),
                account(AccountOwnerType.USER, AccountSubject.ACC_AVAIL, 100_000)));
        FundLedgerGuard brokenGuard = new FundLedgerGuard(mapper, brokenRegistry());

        brokenGuard.assertBalanced("TEST", "B2");
    }

    /**
     * 只让 {@code counter(...)} 抛异常，其余方法保持可用。
     *
     * <p>直接 mock {@code MeterRegistry} 会把 {@code config()} 一起打成 null，
     * {@code Timer.start} 先就 NPE 了，测不到想测的那条路径。</p>
     */
    private static MeterRegistry brokenRegistry() {
        return new SimpleMeterRegistry() {
            @Override
            public Counter counter(String name, String... tags) {
                throw new IllegalStateException("模拟注册表故障");
            }
        };
    }

    private static FundAccount account(AccountOwnerType owner, AccountSubject subject, long balance) {
        FundAccount account = new FundAccount();
        account.setOwnerType(owner);
        account.setSubject(subject);
        account.setBalance(balance);
        return account;
    }
}
