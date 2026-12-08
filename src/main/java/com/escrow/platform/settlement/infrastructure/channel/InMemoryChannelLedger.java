package com.escrow.platform.settlement.infrastructure.channel;

import com.escrow.platform.settlement.domain.ChannelLedger;
import com.escrow.platform.settlement.domain.ChannelRecord;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * 进程内账本（V13）：单测与无库环境用。
 *
 * <p>它的生命周期跟着进程，所以<b>不能</b>用来验证「重启后查证仍可信」——那条要用
 * {@link JdbcChannelLedger}。留在这里是为了让纯单测不必连库：传同一个实例给两个
 * {@code SimulatedPaymentChannel}，就等价于「进程换了、通道侧的账本还在」。</p>
 *
 * <p>默认装配它（{@code matchIfMissing = true}）：CI 的 unit job 没有数据库，
 * 默认指向 jdbc 会让整批用例起不来。要跨重启语义就显式配
 * {@code escrow.payout.channel-ledger=jdbc}。</p>
 *
 * @since V13
 */
@Component
@ConditionalOnProperty(name = "escrow.payout.channel-ledger",
        havingValue = "memory", matchIfMissing = true)
public class InMemoryChannelLedger implements ChannelLedger {

    private final Map<String, ChannelRecord> records = new ConcurrentHashMap<>();

    @Override
    public ChannelRecord recordIfAbsent(String requestNo, Supplier<ChannelRecord> record) {
        return records.computeIfAbsent(requestNo, no -> record.get());
    }

    @Override
    public ChannelRecord findVisible(String requestNo) {
        ChannelRecord record = records.get(requestNo);
        if (record == null || record.missingAtChannel()) {
            return null;
        }
        return record;
    }
}
