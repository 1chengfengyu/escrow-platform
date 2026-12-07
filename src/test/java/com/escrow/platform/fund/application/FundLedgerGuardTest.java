package com.escrow.platform.fund.application;

import com.escrow.platform.fund.domain.AccountOwnerType;
import com.escrow.platform.fund.domain.AccountSubject;
import com.escrow.platform.fund.infrastructure.mapper.FundAccountMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;

import java.math.BigDecimal;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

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

    /** 六科目：发行 = 可用 + 冻结 + 平台 + 在途 + 已提现，应通过。 */
    @Test
    void balancedAccountsShouldPass() {
        when(mapper.selectMaps(any())).thenReturn(List.of(
                sum(AccountOwnerType.SYSTEM, AccountSubject.ACC_ISSUED, 100_000),
                sum(AccountOwnerType.USER, AccountSubject.ACC_AVAIL, 30_000),
                sum(AccountOwnerType.USER, AccountSubject.ACC_FROZEN, 40_000),
                sum(AccountOwnerType.SYSTEM, AccountSubject.ACC_PLATFORM, 10_000),
                sum(AccountOwnerType.SYSTEM, AccountSubject.ACC_TRANSIT, 15_000),
                sum(AccountOwnerType.SYSTEM, AccountSubject.ACC_WITHDRAWN, 5_000)));

        guard.assertBalanced("TEST", "B1");

        assertThat(registry.find("fund.ledger.assert.duration").tag("scene", "TEST").timer())
                .as("恒等式校验耗时必须被记录，P3 靠这条曲线找账户量的拐点")
                .isNotNull();
    }

    /** 任意科目少 1 分都必须抛异常，由事务回滚。 */
    @Test
    void unbalancedAccountsShouldThrow() {
        when(mapper.selectMaps(any())).thenReturn(List.of(
                sum(AccountOwnerType.SYSTEM, AccountSubject.ACC_ISSUED, 100_000),
                sum(AccountOwnerType.USER, AccountSubject.ACC_AVAIL, 99_999)));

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
        when(mapper.selectMaps(any())).thenReturn(List.of());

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
        when(mapper.selectMaps(any())).thenReturn(List.of(
                sum(AccountOwnerType.SYSTEM, AccountSubject.ACC_ISSUED, 100_000),
                sum(AccountOwnerType.USER, AccountSubject.ACC_AVAIL, 99_999)));
        FundLedgerGuard brokenGuard = new FundLedgerGuard(mapper, brokenRegistry());

        assertThatThrownBy(() -> brokenGuard.assertBalanced("TEST", "B1"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("资金恒等式不平衡");
    }

    /** 账本平衡时，埋点故障不得让方法抛异常。 */
    @Test
    void balancedShouldNotFailWhenMetricsBreak() {
        when(mapper.selectMaps(any())).thenReturn(List.of(
                sum(AccountOwnerType.SYSTEM, AccountSubject.ACC_ISSUED, 100_000),
                sum(AccountOwnerType.USER, AccountSubject.ACC_AVAIL, 100_000)));
        FundLedgerGuard brokenGuard = new FundLedgerGuard(mapper, brokenRegistry());

        brokenGuard.assertBalanced("TEST", "B2");
    }

    /**
     * 单个科目合计超出 BIGINT 必须抛，不能回绕。
     *
     * <p>{@code SUM(BIGINT)} 在 MySQL 侧返回 DECIMAL，合计到 9.22e18 以上照样算得出来。
     * 原来 Java 里用 {@code Math.addExact} 累加，溢出即抛；改成聚合下推后这层保护由
     * {@code longValueExact()} 承担。少了它，溢出的合计会被截成一个负数，而六科目同时
     * 溢出时负数可能凑巧相等，恒等式反而放行——这是「把聚合搬进 SQL」最容易丢的一条。</p>
     */
    @Test
    void sumBeyondLongRangeShouldThrow() {
        when(mapper.selectMaps(any())).thenReturn(List.of(
                sum(AccountOwnerType.SYSTEM, AccountSubject.ACC_ISSUED, 100_000),
                sum(AccountOwnerType.USER, AccountSubject.ACC_AVAIL, new BigDecimal("9223372036854775808"))));

        assertThatThrownBy(() -> guard.assertBalanced("TEST", "OVERFLOW"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("超出 BIGINT 范围");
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

    /**
     * 造一行聚合结果，形状与 `GROUP BY subject, owner_type` 的返回一致。
     *
     * <p>{@code SUM(BIGINT)} 在 MySQL 返回 DECIMAL，所以这里给的是 BigDecimal，
     * 与真实驱动的行为对齐；给 Long 会漏掉「转 long 时溢出」那条路径。</p>
     */
    private static Map<String, Object> sum(AccountOwnerType owner, AccountSubject subject, long balance) {
        return sum(owner, subject, BigDecimal.valueOf(balance));
    }

    private static Map<String, Object> sum(AccountOwnerType owner, AccountSubject subject, BigDecimal total) {
        Map<String, Object> row = new HashMap<>();
        row.put("subject", subject.name());
        row.put("owner_type", owner.name());
        row.put("total", total);
        return row;
    }
}
