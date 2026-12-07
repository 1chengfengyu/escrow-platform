package com.escrow.platform;

import com.escrow.platform.common.chat.api.SendMessageRequest;
import com.escrow.platform.common.chat.application.ChatMessageService;
import com.escrow.platform.common.chat.infrastructure.mapper.ChatConversationMapper;
import com.escrow.platform.common.chat.infrastructure.mapper.ChatMessageMapper;
import com.escrow.platform.common.config.CacheConfig;
import com.escrow.platform.common.redis.RateLimiter;
import com.escrow.platform.identity.domain.IdentityType;
import com.escrow.platform.identity.domain.LoginUser;
import com.escrow.platform.identity.domain.UserRole;
import com.escrow.platform.task.infrastructure.cache.RedisTaskDetailCacheEvictionBroadcaster;
import com.escrow.platform.task.infrastructure.cache.RedisTaskDetailCacheStore;
import com.escrow.platform.task.infrastructure.cache.TaskDetailCacheStore;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * P1 场景 5 的补刀：停 Redis 时，三处非会话用途各自该怎样，用桩直接打，不经 HTTP。
 *
 * <p><b>为什么必须单独测</b>：停 Redis 那次实测里，所有带会话的请求在 Spring Session 过滤器里
 * 就以 500 倒下了，缓存/广播/幂等三处根本没轮到执行；不带会话的受保护接口又直接被 401 挡住。
 * 也就是说「停 Redis + 打接口」这条路<b>无法</b>验证这三处的失效语义，只能在这一层测。</p>
 *
 * <p><b>钉的是什么</b>：不是「Redis 挂了会怎样」这个笼统问题，而是四处具体的实现选择——
 * 缓存读降级为未命中、缓存写与删降级为无操作、广播失败只记日志、聊天幂等<b>不</b>降级
 * （拿不到幂等键就不发，宁可不发也不能双发）。任何一处把 {@code catch} 删掉，这里都会转红。</p>
 *
 * <p><b>没覆盖的</b>：任务详情缓存的上层 {@code TaskDetailCache} 还有一层 Caffeine 本地缓存，
 * 本地命中时根本不会走 Redis——那是「故障被上一层掩盖」的另一种形态，已在 `P1故障注入记录.md`
 * 场景 5 里写明，不在本类重复。</p>
 *
 * @since P1
 */
@ExtendWith(MockitoExtension.class)
class P1RedisDegradeTest {

    private static final long TASK_ID = 8_001L;
    private static final long USER_ID = 9_001L;
    private static final LoginUser USER =
            new LoginUser(USER_ID, "worker@example.com", UserRole.WORKER, IdentityType.WORKER);

    @Mock
    private StringRedisTemplate redis;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private ChatMessageMapper messageMapper;
    @Mock
    private ChatConversationMapper conversationMapper;
    @Mock
    private com.escrow.platform.identity.application.AccountStatusQueryService accountStatusQueryService;
    @Mock
    private RateLimiter rateLimiter;

    private final CacheConfig.JsonCodec codec =
            new CacheConfig().taskDetailJsonCodec(new ObjectMapper());

    /** Redis 读失败 → 缓存层必须报「未命中」，让上层回源，而不是把异常抛出去。 */
    @Test
    void cacheReadShouldReportMissWhenRedisFails() {
        given(redis.opsForValue()).willReturn(valueOps);
        given(valueOps.get(anyString())).willThrow(new RedisConnectionFailureException("redis down"));
        RedisTaskDetailCacheStore store = new RedisTaskDetailCacheStore(redis, codec);

        TaskDetailCacheStore.Lookup lookup = store.get(TASK_ID);

        assertThat(lookup.hit())
                .as("读失败必须降级成未命中，回源由上层做；抛异常会把缓存故障放大成接口 5xx")
                .isFalse();
    }

    /** Redis 写与删失败 → 无操作，不抛。 */
    @Test
    void cacheWritesAndInvalidateShouldSwallowRedisFailure() {
        given(redis.opsForValue()).willReturn(valueOps);
        willThrow(new RedisConnectionFailureException("redis down"))
                .given(valueOps).set(anyString(), anyString(), anyLong(), any(TimeUnit.class));
        willThrow(new RedisConnectionFailureException("redis down"))
                .given(redis).delete(anyString());
        RedisTaskDetailCacheStore store = new RedisTaskDetailCacheStore(redis, codec);

        assertThatCode(() -> {
            store.putMissing(TASK_ID, 60L);
            store.invalidate(TASK_ID);
        }).as("缓存写与删失败只该记 warn，不能冒到调用方").doesNotThrowAnyException();
    }

    /** 失效广播失败 → 只记 warn。其他实例的脏数据靠本地 TTL 兜底，所以这里允许丢广播。 */
    @Test
    void evictionBroadcastShouldSwallowRedisFailure() {
        willThrow(new RedisConnectionFailureException("redis down"))
                .given(redis).convertAndSend(anyString(), anyString());
        RedisTaskDetailCacheEvictionBroadcaster broadcaster =
                new RedisTaskDetailCacheEvictionBroadcaster(redis);

        assertThatCode(() -> broadcaster.broadcast(TASK_ID))
                .as("广播是发后即忘，失败不能阻断正在提交的业务写")
                .doesNotThrowAnyException();
    }

    /**
     * 聊天发送：拿不到幂等键时**必须失败**，且失败发生在会话校验之前。
     *
     * <p>后一条同样重要：它解释了为什么实测里「假会话 + Redis 正常」返回 404 而「假会话 + Redis 停」
     * 会先撞 503——幂等键的抢占排在会话校验前面（{@code ChatMessageService:104} 早于 {@code :111}）。</p>
     */
    @Test
    void chatSendShouldFailClosedAndBeforeConversationLookup() {
        given(redis.opsForValue()).willReturn(valueOps);
        given(valueOps.setIfAbsent(anyString(), anyString(), any(java.time.Duration.class)))
                .willThrow(new RedisConnectionFailureException("redis down"));
        ChatMessageService service = new ChatMessageService(messageMapper, conversationMapper,
                accountStatusQueryService, rateLimiter, redis);

        assertThatThrownBy(() -> service.send(USER, 1L,
                new SendMessageRequest("停 Redis 期间发送", "p1-redis-down")))
                .as("幂等键拿不到就必须拒绝，宁可不发也不能双发")
                .isInstanceOf(RedisConnectionFailureException.class);

        verify(conversationMapper, never()).selectById(any(Long.class));
    }
}
