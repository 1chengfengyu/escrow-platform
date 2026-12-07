package com.escrow.platform;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.escrow.platform.common.error.ApiException;
import com.escrow.platform.common.error.ErrorCode;
import com.escrow.platform.task.application.TaskSlotOccupancyService;
import com.escrow.platform.task.domain.SlotStatus;
import com.escrow.platform.task.domain.Task;
import com.escrow.platform.task.domain.TaskSlot;
import com.escrow.platform.task.infrastructure.mapper.TaskMapper;
import com.escrow.platform.task.infrastructure.mapper.TaskSlotMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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

/**
 * P3 测点一：单名额并发抢占（FR-SIGN.HIRE.01 / HIRE.03）。
 *
 * <p>与 {@code V3MultiSlotConcurrencyIntegrationTest} 的区别：那个测的是「录用整条链路
 * 不超卖」，而录用会先取任务行的排他锁，把并发串行化了，名额层真正的竞争被盖住。
 * 这里直接调 {@link TaskSlotOccupancyService#occupyForHire}，只压这一条条件更新：</p>
 *
 * <pre>UPDATE task_slot SET status='SLOT_OCCUPIED', application_id=?
 *  WHERE task_id=? AND status='SLOT_AVAILABLE' ORDER BY seq_no LIMIT 1</pre>
 *
 * <p>要回答的问题不是「会不会超卖」——条件更新本身保证了不超卖——而是
 * <b>并发加到多少时会出现第三种结果</b>（死锁、锁等待超时）。所以判据里有一条
 * 「成功数 + 409 数必须等于线程数」：凑不满就说明有失败没被 409 接住。</p>
 *
 * <p>只在 {@code ESCROW_IT=true} 时运行，且必须指向压测/测试库，不能指向开发库。</p>
 *
 * @since P3
 */
@SpringBootTest
@ActiveProfiles("test")
@EnabledIfEnvironmentVariable(named = "ESCROW_IT", matches = "true")
class P3SlotContentionIntegrationTest {

    @Autowired
    private TaskSlotOccupancyService occupancyService;
    @Autowired
    private TaskMapper taskMapper;
    @Autowired
    private TaskSlotMapper taskSlotMapper;

    @AfterEach
    void cleanDatabase() {
        taskSlotMapper.delete(null);
        taskMapper.delete(null);
    }

    /**
     * N 个线程抢 1 个名额：恰好 1 个成功，其余全部 409。
     *
     * @param threads 并发数
     */
    @ParameterizedTest(name = "{0} 线程抢 1 个名额")
    @ValueSource(ints = {2, 4, 8, 16, 64, 256})
    void concurrentOccupyShouldNeverOversell(int threads) throws Exception {
        Long taskId = insertTaskWithSlots(1);
        List<Long> applicationIds = new ArrayList<>(threads);
        for (int i = 0; i < threads; i++) {
            applicationIds.add(IdWorker.getId());
        }

        // null 表示成功，其余是抛出的异常。不吞异常，第三种失败要能看见。
        List<Throwable> outcomes = runConcurrently(threads,
                i -> occupancyService.occupyForHire(taskId, applicationIds.get(i)));

        List<Throwable> successes = outcomes.stream().filter(o -> o == null).toList();
        List<Throwable> failures = outcomes.stream().filter(o -> o != null).toList();

        assertThat(successes).as("1 个名额只能被占 1 次").hasSize(1);
        assertThat(failures).as("成功 + 失败必须等于线程数，凑不满说明有失败没被接住")
                .hasSize(threads - 1);
        assertThat(failures).allSatisfy(t -> {
            assertThat(t).as("抢不到名额只应该是 SLOT_TAKEN，出现别的类型说明并发下暴露了新问题")
                    .isInstanceOf(ApiException.class);
            assertThat(((ApiException) t).getErrorCode()).isEqualTo(ErrorCode.SLOT_TAKEN);
        });

        assertThat(countSlots(taskId, SlotStatus.SLOT_AVAILABLE)).as("名额应全部被占走").isZero();
        assertThat(countSlots(taskId, SlotStatus.SLOT_OCCUPIED)).as("只能有 1 个名额被占用")
                .isEqualTo(1L);

        List<TaskSlot> occupied = taskSlotMapper.selectList(new LambdaQueryWrapper<TaskSlot>()
                .eq(TaskSlot::getTaskId, taskId)
                .eq(TaskSlot::getStatus, SlotStatus.SLOT_OCCUPIED));
        assertThat(occupied).hasSize(1);
        assertThat(applicationIds).as("占位的报名 ID 必须来自这 N 个线程之一")
                .contains(occupied.get(0).getApplicationId());
    }

    private long countSlots(Long taskId, SlotStatus status) {
        return taskSlotMapper.selectCount(new LambdaQueryWrapper<TaskSlot>()
                .eq(TaskSlot::getTaskId, taskId)
                .eq(TaskSlot::getStatus, status));
    }

    private Long insertTaskWithSlots(int slotCount) {
        Task task = new Task();
        task.setId(IdWorker.getId());
        task.setEmployerId(1001L);
        task.setTitle("P3 名额抢占测点");
        task.setDescription("单名额并发抢占，验证条件更新在竞争下不超卖、且失败只有 409 一种");
        task.setCategory("压测");
        task.setUnitPrice(1_000L);
        task.setSlotCount(slotCount);
        task.setStartTime(LocalDateTime.now().plusHours(1));
        task.setEndTime(LocalDateTime.now().plusDays(1));
        task.setWorkLocation("压测地点");
        task.setPublishedAt(LocalDateTime.now().minusHours(1));
        task.setRecruitingClosed(false);
        taskMapper.insert(task);

        for (int seqNo = 1; seqNo <= slotCount; seqNo++) {
            TaskSlot slot = new TaskSlot();
            slot.setId(IdWorker.getId());
            slot.setTaskId(task.getId());
            slot.setSeqNo(seqNo);
            slot.setStatus(SlotStatus.SLOT_AVAILABLE);
            taskSlotMapper.insert(slot);
        }
        return task.getId();
    }

    /**
     * 让 N 个线程在同一刻起跑，返回每个线程的结果（null 表示正常返回）。
     *
     * <p>用 {@code CountDownLatch} 对齐起跑点：不这么做的并发测试会退化成串行，
     * 测出来的「没问题」没有意义。</p>
     */
    private List<Throwable> runConcurrently(int threads, ThreadTask task) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Throwable>> futures = new ArrayList<>(threads);
        try {
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        task.run(index);
                        return null;
                    } catch (Throwable t) {
                        return t;
                    }
                }));
            }
            start.countDown();
            List<Throwable> results = new ArrayList<>(threads);
            for (Future<Throwable> future : futures) {
                results.add(future.get(60, TimeUnit.SECONDS));
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /** 一个按下标执行的并发任务。 */
    @FunctionalInterface
    private interface ThreadTask {
        void run(int index) throws Exception;
    }
}
