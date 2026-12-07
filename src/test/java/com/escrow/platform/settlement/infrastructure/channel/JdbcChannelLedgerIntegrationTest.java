package com.escrow.platform.settlement.infrastructure.channel;

import com.escrow.platform.settlement.domain.ChannelOutcome;
import com.escrow.platform.settlement.domain.ChannelRecord;
import com.escrow.platform.settlement.domain.ChannelResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.ActiveProfiles;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 通道账本落库后的跨实例可见性（V13）。
 *
 * <p>单测只能证明「账本不挂在通道实例上」，不能证明「账本真的在进程之外」。
 * 这条用真库：同一 {@code JdbcTemplate} 造两个 {@link JdbcChannelLedger} 实例，
 * 第一个写入、第二个读出。两个实例之间没有任何共享字段，能读到就说明记录在库里。</p>
 *
 * <p>只在 {@code ESCROW_IT=true} 时运行，且必须指向测试库。</p>
 *
 * @since V13
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class JdbcChannelLedgerIntegrationTest {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private final List<String> createdRequestNos = new ArrayList<>();

    @AfterEach
    void cleanUp() {
        for (String requestNo : createdRequestNos) {
            jdbcTemplate.update(
                    "DELETE FROM simulated_channel_record WHERE request_no = ?", requestNo);
        }
        createdRequestNos.clear();
    }

    @Test
    void recordWrittenByOneInstanceShouldBeVisibleToAnother() {
        JdbcChannelLedger writer = newWriter();
        JdbcChannelLedger reader = newReader();

        String requestNo = nextRequestNo("PO-V13-VISIBLE");
        writer.recordIfAbsent(requestNo,
                () -> new ChannelRecord(ChannelOutcome.success(29100L), false));

        ChannelRecord found = reader.findVisible(requestNo);

        assertThat(found)
                .as("两个账本实例之间没有共享字段，读得到就说明记录在库里")
                .isNotNull();
        assertThat(found.outcome().result()).isEqualTo(ChannelResult.SUCCESS);
        assertThat(found.outcome().actualAmount()).isEqualTo(29100L);
    }

    @Test
    void recordIfAbsentShouldKeepFirstOutcome() {
        JdbcChannelLedger ledger = newWriter();

        String requestNo = nextRequestNo("PO-V13-IDEMPOTENT");
        ledger.recordIfAbsent(requestNo,
                () -> new ChannelRecord(ChannelOutcome.of(ChannelResult.SUCCESS), false));
        ChannelRecord landed = ledger.recordIfAbsent(requestNo,
                () -> new ChannelRecord(ChannelOutcome.of(ChannelResult.FAIL), false));

        assertThat(landed.outcome().result())
                .as("第二次构造不应覆盖第一次；INSERT IGNORE 之后要回读先落库的那条")
                .isEqualTo(ChannelResult.SUCCESS);
    }

    @Test
    void missingAtChannelShouldStayInvisible() {
        JdbcChannelLedger ledger = newWriter();

        String requestNo = nextRequestNo("PO-V13-MISSING");
        ledger.recordIfAbsent(requestNo,
                () -> new ChannelRecord(ChannelOutcome.of(ChannelResult.LOST_RESPONSE), true));

        assertThat(ledger.findVisible(requestNo))
                .as("CHANNEL_MISSING 的语义就是通道侧查不到，不能因为落库了就变成查得到")
                .isNull();
    }

    private JdbcChannelLedger newWriter() {
        JdbcChannelLedger ledger = new JdbcChannelLedger(jdbcTemplate);
        ledger.ensureTable();
        return ledger;
    }

    private JdbcChannelLedger newReader() {
        return new JdbcChannelLedger(jdbcTemplate);
    }

    private String nextRequestNo(String prefix) {
        String requestNo = prefix + "-" + System.nanoTime();
        createdRequestNos.add(requestNo);
        return requestNo;
    }
}
