package com.escrow.platform.settlement.infrastructure.channel;

import com.escrow.platform.settlement.domain.ChannelLedger;
import com.escrow.platform.settlement.domain.ChannelOutcome;
import com.escrow.platform.settlement.domain.ChannelRecord;
import com.escrow.platform.settlement.domain.ChannelResult;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.function.Supplier;

/**
 * 把通道侧账本落到库（V13）。
 *
 * <p><b>这张表刻意不进 Flyway</b>。它是测试替身的一部分，真实接入通道后就不该存在；
 * 写进迁移会让「模拟注入」变成生产 schema 的一部分——正是
 * {@code ChannelMode} 注释里反对的「把注入手段当成业务状态」。
 * 因此由本类在启动时 {@code CREATE TABLE IF NOT EXISTS} 自己管理。</p>
 *
 * <p>写入用 {@code INSERT IGNORE} + 回读：并发下以先落库的为准，<b>结果</b>与
 * {@code computeIfAbsent} 一致。但<b>构造次数</b>不一致——它是「查 → 构造 → 插 → 回查」，
 * 两个进程同时打同一个请求号会各构造一次，只有一条插得进去。不为这件事加分布式锁：
 * 模拟通道的构造只是读模式再算一个结果，重复一次无害，加锁会让测试替身比被测代码还复杂。</p>
 *
 * <p>打款频率低，两次查询一次插入不成瓶颈。</p>
 *
 * @since V13
 */
@Slf4j
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(name = "escrow.payout.channel-ledger", havingValue = "jdbc")
public class JdbcChannelLedger implements ChannelLedger {

    private static final String DDL = """
            CREATE TABLE IF NOT EXISTS simulated_channel_record (
                request_no         VARCHAR(64) NOT NULL,
                channel_result     VARCHAR(20) NOT NULL,
                actual_amount      BIGINT      NOT NULL,
                duplicate_callback TINYINT(1)  NOT NULL,
                missing_at_channel TINYINT(1)  NOT NULL,
                created_at         DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
                PRIMARY KEY (request_no)
            ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
            """;

    private static final String SELECT_SQL = """
            SELECT channel_result, actual_amount, duplicate_callback, missing_at_channel
              FROM simulated_channel_record
             WHERE request_no = ?
            """;

    private static final String INSERT_IGNORE_SQL = """
            INSERT IGNORE INTO simulated_channel_record
                (request_no, channel_result, actual_amount, duplicate_callback, missing_at_channel)
            VALUES (?, ?, ?, ?, ?)
            """;

    private final JdbcTemplate jdbcTemplate;

    @PostConstruct
    void ensureTable() {
        jdbcTemplate.execute(DDL);
        log.info("模拟通道账本表就绪 simulated_channel_record");
    }

    @Override
    public ChannelRecord recordIfAbsent(String requestNo, Supplier<ChannelRecord> record) {
        ChannelRecord existing = findRaw(requestNo);
        if (existing != null) {
            return existing;
        }
        ChannelRecord created = record.get();
        jdbcTemplate.update(INSERT_IGNORE_SQL,
                requestNo,
                created.outcome().result().name(),
                created.outcome().actualAmount(),
                created.outcome().duplicateCallback() ? 1 : 0,
                created.missingAtChannel() ? 1 : 0);
        ChannelRecord landed = findRaw(requestNo);
        if (landed == null) {
            throw new IllegalStateException("通道账本写入后读不到 requestNo=" + requestNo);
        }
        return landed;
    }

    @Override
    public ChannelRecord findVisible(String requestNo) {
        ChannelRecord record = findRaw(requestNo);
        if (record == null || record.missingAtChannel()) {
            return null;
        }
        return record;
    }

    private ChannelRecord findRaw(String requestNo) {
        List<ChannelRecord> rows = jdbcTemplate.query(SELECT_SQL, (rs, rowNum) -> new ChannelRecord(
                new ChannelOutcome(
                        ChannelResult.valueOf(rs.getString("channel_result")),
                        rs.getLong("actual_amount"),
                        rs.getBoolean("duplicate_callback")),
                rs.getBoolean("missing_at_channel")), requestNo);
        return rows.isEmpty() ? null : rows.get(0);
    }
}
