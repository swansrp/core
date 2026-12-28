package com.bidr.task;

import com.bidr.task.dao.entity.SaAsyncTask;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 在途长驻任务不吃抢占名额 / 不误判失联的机器腿（2026-12-28 prod KG_SYNC 卡死事故回归）。
 *
 * <p>事故形状：5 个 WAIT 任务（每轮 pending(5s) 退避）在途，旧 {@code drain()} 用
 * {@code claimBatch(BATCH - mine.size())} 算抢占名额 → 每轮名额恒 0，15 条 PENDING/FAILED 永远
 * 领不到；同时 {@code ownedRunning(limit=BATCH)} 让在途超过 5 个时高 id 任务永远轮不到续租，
 * 15 分钟后被租约扫描当成「实例失联」误回收。本类钉住两半修复：①在途退避任务不再挡新任务抢占；
 * ②在途超单轮上限时按 next_run_at 最旧优先轮转。</p>
 *
 * @author sharp
 */
class AsyncTaskRunnerStarvationTest {

    /** 长驻等待流程：bizRef 含 "hold" 的任务永远 pending(5s)，新任务一次收口 */
    @AsyncTaskType(value = "HOLD_FLOW", maxRetry = 2)
    static class HoldFlow {

        static final String TYPE = "HOLD_FLOW";

        final List<String> executed = new ArrayList<>();

        @AsyncStage(value = "WAIT", order = 1)
        public StageOutcome waitStage(SaAsyncTask task, AsyncStageScope scope) {
            executed.add(task.getBizRef());
            if (task.getBizRef().startsWith("hold-")) {
                return StageOutcome.pending(5_000L);
            }
            return StageOutcome.done();
        }
    }

    /**
     * 5 个 WAIT 在途任务（退避已到、每轮都该轮询）在途时提交的新任务，下一 tick 必须仍能抢占并执行。
     * 旧实现里 claimBatch 名额 = 5 - mine.size() = 0，新任务会永远停在 PENDING。
     */
    @Test
    @DisplayName("在途退避任务 ≥ BATCH 时不挡新任务抢占（旧形状会饿死）")
    void ownedPendingTasksDoNotStarveNewClaims() {
        HoldFlow flow = new HoldFlow();
        TestStack stack = new TestStack(false, 1000, flow);
        for (int i = 1; i <= 5; i++) {
            stack.service.submit(HoldFlow.TYPE, "hold-" + i, null, "E1");
        }
        stack.runner.tick();
        for (int i = 1; i <= 5; i++) {
            SaAsyncTask row = stack.service.find(HoldFlow.TYPE, "hold-" + i);
            assertEquals("RUNNING", row.getStatus());
            assertNotNull(row.getNextRunAt());
        }

        // 跳过 5s 退避：下一 tick 时 5 个在途任务全部到期（占据旧实现的全部 5 个名额）
        long jump = 6_000L;
        stack.repo.clock = () -> new Date(System.currentTimeMillis() + jump);

        stack.service.submit(HoldFlow.TYPE, "new-1", null, "E1");
        stack.runner.tick();

        SaAsyncTask fresh = stack.service.find(HoldFlow.TYPE, "new-1");
        assertEquals("SUCCESS", fresh.getStatus(), "在途 WAIT 任务再多，新任务也必须被抢占并推进");
        assertTrue(flow.executed.contains("new-1"));
        // 在途 5 个也都还在正常续跑（没被回收成 FAILED）
        for (int i = 1; i <= 5; i++) {
            assertEquals("RUNNING", stack.service.find(HoldFlow.TYPE, "hold-" + i).getStatus());
        }
    }

    /**
     * 在途超过单轮上限时按 next_run_at 最旧优先轮转（生产 SQL 同口径）：最旧的先被推，推完
     * next_run_at 后移，下一轮自然让位给未推过的——租约不会被饿过期。
     */
    @Test
    @DisplayName("ownedRunning：next_run_at 最旧优先轮转（NULL 最前），limit 截断")
    void ownedRunningOrdersOldestDueFirst() {
        Date now = new Date(1_700_000_000_000L);
        InMemoryAsyncTaskRepository repo = new InMemoryAsyncTaskRepository();
        repo.clock = () -> now;

        long base = now.getTime();
        insertRunning(repo, "ref-oldest", new Date(base - 5_000));   // id 1，最早到期
        insertRunning(repo, "ref-null", null);                       // id 2，next_run_at 为空＝最优先
        insertRunning(repo, "ref-middle", new Date(base - 1_000));   // id 3
        insertRunning(repo, "ref-newest", new Date(base - 200));     // id 4

        List<SaAsyncTask> picked = repo.ownedRunning("TYPE", "owner-1", 2);
        assertEquals(Arrays.asList("ref-null", "ref-oldest"), refs(picked),
                "NULL 排最前（MySQL ASC 语义），其次最旧 next_run_at");
        List<SaAsyncTask> all = repo.ownedRunning("TYPE", "owner-1", 10);
        assertEquals(Arrays.asList("ref-null", "ref-oldest", "ref-middle", "ref-newest"), refs(all));
    }

    private static void insertRunning(InMemoryAsyncTaskRepository repo, String bizRef, Date nextRunAt) {
        SaAsyncTask row = new SaAsyncTask();
        row.setTaskType("TYPE");
        row.setBizRef(bizRef);
        row.setStage("WAIT");
        row.setStatus(AsyncTaskStatus.RUNNING.name());
        row.setOwner("owner-1");
        row.setAttempt(0);
        row.setNextRunAt(nextRunAt);
        row.setLeaseExpire(new Date(1_700_000_900_000L));
        row.setValid("1");
        repo.insert(row);
    }

    private static List<String> refs(List<SaAsyncTask> rows) {
        List<String> out = new ArrayList<>();
        for (SaAsyncTask row : rows) {
            out.add(row.getBizRef());
        }
        return out;
    }
}
