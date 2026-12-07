package com.escrow.platform.fund.application;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.escrow.platform.fund.domain.AccountOwnerType;
import com.escrow.platform.fund.domain.AccountSubject;
import com.escrow.platform.fund.domain.FundAccount;
import com.escrow.platform.fund.infrastructure.mapper.FundAccountMapper;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 资金恒等式校验（FR-RECON.BALANCE.01）。
 *
 * <p>{@code ACC_ISSUED = Σ ACC_AVAIL + Σ ACC_FROZEN + ACC_PLATFORM + ACC_TRANSIT + ACC_WITHDRAWN}。
 * 每次资金动作写完凭证后在同一事务内调用；不平即抛异常回滚本次操作。</p>
 *
 * <p>只做全表聚合，账户数量是用户量级而不是流水量级；不做对账差异分析（V7）。</p>
 *
 * <p><b>聚合在 SQL 里做</b>：{@code GROUP BY subject, owner_type} 只回十行以内的合计，
 * 不再把整表行拉进 JVM。改之前 10 万账户时 p50 185ms / p99 678ms（P3 测点三实测），
 * 每笔资金操作都要付一次这个成本。溢出保护没有丢：{@code SUM} 的 DECIMAL 结果转 long
 * 时用 {@code longValueExact()} 卡范围。</p>
 *
 * @since V4
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class FundLedgerGuard {

    private final FundAccountMapper fundAccountMapper;
    private final MeterRegistry meterRegistry;

    /**
     * 校验六科目恒等式。
     *
     * <p>顺带记录两个指标：耗时（{@code fund.ledger.assert.duration}）与不平次数
     * （{@code fund.ledger.assert.failure}）。耗时取全表聚合这一次查询，账户量级决定它；
     * 不平次数应恒为 0，一旦非 0 说明账务已经漂移。</p>
     *
     * <p>标签只放 {@code scene}，不放 {@code bizNo}——后者每笔不同，会把时间序列基数打爆。</p>
     *
     * @param scene 场景标识（日志用，如 ACCEPT / PAYOUT / RECHARGE）
     * @param bizNo 业务单据号（日志用）
     * @throws IllegalStateException 恒等式不平衡（事务必须回滚）
     */
    public void assertBalanced(String scene, String bizNo) {
        Timer.Sample sample = startTimer();
        try {
            Totals totals = totals();
            if (!totals.balanced()) {
                countFailure(scene);
                log.error("资金恒等式不平衡 scene={} bizNo={} issued={} total={} user={} system={}",
                        scene, bizNo, totals.issued(), totals.total(), totals.user(), totals.system());
                throw new IllegalStateException("资金恒等式不平衡 scene=" + scene + " bizNo=" + bizNo
                        + " issued=" + totals.issued() + " total=" + totals.total());
            }
            // 成功路径也必须调一次 counter()（不 increment）。Micrometer 在 counter() 这一句
            // 就把指标注册进去了，问题在于这个调用只在失败分支里存在——没进过失败分支就没人
            // 建过它，抓取结果里是整行缺失，不是 0。缺失要写 absent()，为 0 写 == 0，
            // 两种告警规则不能互换，所以让成功路径把指标建出来。
            registerFailureCounter(scene);
            log.debug("资金恒等式通过 scene={} bizNo={} total={}", scene, bizNo, totals.total());
        } finally {
            stopTimer(sample, scene);
        }
    }

    /**
     * 下面四个方法负责埋点，一律吞掉自身异常。
     *
     * <p>它们都在资金事务内部执行。任何一个把异常抛出去，外层事务会跟着回滚，用户的一次
     * 充值就失败在「记指标」上；{@code finally} 里的计时如果抛，还会把原始的业务异常盖掉，
     * 让人看到一个 metrics 错误而不是「恒等式不平衡」。观测是旁路，出问题只许降级成一条 warn。</p>
     */
    private Timer.Sample startTimer() {
        try {
            return Timer.start(meterRegistry);
        } catch (RuntimeException e) {
            log.warn("恒等式耗时计时启动失败", e);
            return null;
        }
    }

    private void stopTimer(Timer.Sample sample, String scene) {
        if (sample == null) {
            return;
        }
        try {
            sample.stop(Timer.builder("fund.ledger.assert.duration")
                    .tag("scene", scene)
                    .publishPercentileHistogram()
                    .register(meterRegistry));
        } catch (RuntimeException e) {
            log.warn("恒等式耗时计时失败，scene={}", scene, e);
        }
    }

    private void countFailure(String scene) {
        try {
            meterRegistry.counter("fund.ledger.assert.failure", "scene", scene).increment();
        } catch (RuntimeException e) {
            log.warn("恒等式失败计数失败，scene={}", scene, e);
        }
    }

    private void registerFailureCounter(String scene) {
        try {
            meterRegistry.counter("fund.ledger.assert.failure", "scene", scene);
        } catch (RuntimeException e) {
            log.warn("恒等式失败计数登记失败，scene={}", scene, e);
        }
    }

    /**
     * 只判断恒等式是否平衡，不抛异常（对账批次把结果落成 {@code identity_ok} 用）。
     *
     * @return 六科目是否平衡
     */
    public boolean isBalanced() {
        return totals().balanced();
    }

    /**
     * 六科目余额合计（平衡时等于 ACC_ISSUED）。
     *
     * @return 全部账户余额之和（分）
     */
    public long totalBalance() {
        return totals().total();
    }

    private Totals totals() {
        List<Map<String, Object>> rows = fundAccountMapper.selectMaps(
                new QueryWrapper<FundAccount>()
                        .select("subject", "owner_type", "SUM(balance) AS total")
                        .groupBy("subject", "owner_type"));
        long issued = 0L;
        long userTotal = 0L;
        long systemTotal = 0L;
        for (Map<String, Object> row : rows) {
            long sum = toLongExact(lookup(row, "total"), "余额合计");
            if (sum == 0L) {
                continue;
            }
            if (AccountSubject.ACC_ISSUED.name().equals(lookup(row, "subject"))) {
                issued = Math.addExact(issued, sum);
            } else if (AccountOwnerType.USER.name().equals(lookup(row, "owner_type"))) {
                userTotal = Math.addExact(userTotal, sum);
            } else {
                systemTotal = Math.addExact(systemTotal, sum);
            }
        }
        return new Totals(issued, userTotal, systemTotal);
    }

    /**
     * 取列值并统一成字符串。
     *
     * <p>不同驱动返回的列名大小写不一致（有的按 SQL 里的写法，有的转大写），按两种写法各取一次，
     * 取不到就抛——静默返回 null 会让恒等式把这个科目当 0，等于放过一次不平。</p>
     *
     * @param row   一行聚合结果
     * @param column 列名
     * @return 列值
     */
    private static String lookup(Map<String, Object> row, String column) {
        Object value = row.get(column);
        if (value == null) {
            value = row.get(column.toUpperCase(Locale.ROOT));
        }
        if (value == null) {
            throw new IllegalStateException("恒等式聚合结果缺列 " + column + "，实际列=" + row.keySet());
        }
        return String.valueOf(value);
    }

    /**
     * 把 SUM 的返回值转成 long，溢出直接抛。
     *
     * <p>MySQL 的 {@code SUM(BIGINT)} 返回 DECIMAL，先按 BigDecimal 收，
     * 再用 {@code longValueExact()} 卡范围：超出 BIGINT 时报错而不是回绕。
     * 这是原来 Java 侧 {@code Math.addExact} 提供的那层保护，改聚合下推时不能丢。</p>
     *
     * @param value 聚合值
     * @param what  出错时的字段说明
     * @return 合计值
     */
    private static long toLongExact(String value, String what) {
        try {
            return new BigDecimal(value).longValueExact();
        } catch (ArithmeticException | NumberFormatException e) {
            throw new IllegalStateException(what + "超出 BIGINT 范围：" + value, e);
        }
    }

    private record Totals(long issued, long user, long system) {

        long total() {
            return Math.addExact(user, system);
        }

        boolean balanced() {
            return issued == total();
        }
    }
}
