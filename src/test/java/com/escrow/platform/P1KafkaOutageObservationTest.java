package com.escrow.platform;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.escrow.platform.common.infrastructure.mapper.NotificationInboxMapper;
import com.escrow.platform.common.infrastructure.mapper.NotificationDeadLetterMapper;
import com.escrow.platform.common.notification.NotificationInbox;
import com.escrow.platform.common.notification.NotificationMessage;
import com.escrow.platform.common.notification.NotificationPublisher;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;

import java.time.LocalDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * P1 场景 6 的观测用例：broker 不可达时，站内信必须降级直写收件箱，不能丢、也不能拖垮主流程。
 *
 * <p><b>为什么不用 HTTP 打接口</b>：站内信只有打款成功一个触发点（{@code PayoutTxService:234}），
 * 走完整链路一次要造任务、报名、录用、开工、交付、验收。而本场景要验证的是<b>发布器的失败分支</b>，
 * 直接调 {@link NotificationPublisher#publish} 就是把这一段单独拿出来测，不掺业务时序。</p>
 *
 * <p><b>判据三条</b>：{@code publish} 不抛异常（失败被接住）；收件箱最终出现该事件（消息没丢）；
 * 死信表不增加（死信是消费侧失败才写的，broker 停了消费侧根本没有消息，
 * 所以「死信表为空」在这条场景里是句废话，判不动任何东西——这是把它写成收件箱行的原因）。</p>
 *
 * <p><b>前置</b>：{@code SPRING_PROFILES_ACTIVE} 含 {@code kafka}，且 broker 已停止。用法：</p>
 * <pre>
 * docker stop escrow-kafka
 * ESCROW_KAFKA_IT=true DB_HOST=... TEST_DB_NAME=... \
 *   mvn -Dtest=P1KafkaOutageObservationTest test
 * </pre>
 *
 * <p>耗时会被 {@code max.block.ms} 影响：broker 完全不可达时 {@code send} 先在元数据阶段阻塞，
 * 这个数字要记下来——它决定「停 Kafka 时打款成功回调会被卡多久」。</p>
 *
 * @since P1
 */
@SpringBootTest
@ActiveProfiles({"test", "kafka"})
@EnabledIfEnvironmentVariable(named = "ESCROW_KAFKA_IT", matches = "true")
class P1KafkaOutageObservationTest {

    private static final long USER_ID = 9102L;
    private static final long AWAIT_TIMEOUT_MS = 30_000L;

    @Autowired
    private NotificationPublisher notificationPublisher;

    @Autowired
    private NotificationInboxMapper notificationInboxMapper;

    @Autowired
    private NotificationDeadLetterMapper notificationDeadLetterMapper;

    /**
     * broker 不可达时发布一条站内信：不能抛、不能丢、不能谎报成功。
     */
    @Test
    void publishShouldFallbackToInboxWhenBrokerIsDown() throws Exception {
        String eventId = "p1-kafka-down-" + UUID.randomUUID();
        long deadLettersBefore = notificationDeadLetterMapper.selectCount(null);

        long startedAt = System.nanoTime();
        assertThatCode(() -> notificationPublisher.publish(message(eventId)))
                .as("发布失败必须被接住并降级，不能让通知异常冒到资金链路")
                .doesNotThrowAnyException();
        long elapsedMs = (System.nanoTime() - startedAt) / 1_000_000L;

        long inboxRows = awaitInboxRows(eventId);
        long deadLetterDelta = notificationDeadLetterMapper.selectCount(null) - deadLettersBefore;

        System.out.println("[场景6] publish elapsedMs=" + elapsedMs
                + " inboxRows=" + inboxRows + " deadLetterDelta=" + deadLetterDelta);

        assertThat(inboxRows)
                .as("broker 不可达时消息必须降级写进收件箱，用户仍然查得到")
                .isEqualTo(1L);
        assertThat(deadLetterDelta)
                .as("死信表只在消费侧失败时写入，停 broker 时不该增加")
                .isZero();
    }

    private long awaitInboxRows(String eventId) throws InterruptedException {
        long rows = 0L;
        long deadline = System.currentTimeMillis() + AWAIT_TIMEOUT_MS;
        while (System.currentTimeMillis() < deadline) {
            rows = notificationInboxMapper.selectCount(new LambdaQueryWrapper<NotificationInbox>()
                    .eq(NotificationInbox::getEventId, eventId));
            if (rows >= 1L) {
                return rows;
            }
            Thread.sleep(500L);
        }
        return rows;
    }

    private static NotificationMessage message(String eventId) {
        return new NotificationMessage(eventId, USER_ID, "PAYOUT", "P1-S6",
                "打款已完成", "场景 6 停 broker 观测", LocalDateTime.now());
    }
}
