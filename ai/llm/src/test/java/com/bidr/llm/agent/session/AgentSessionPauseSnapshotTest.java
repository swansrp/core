package com.bidr.llm.agent.session;

import org.junit.Before;
import org.junit.Test;
import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Title: AgentSessionPauseSnapshotTest
 * Description: 暂停态快照投影与 {@code stageDetail} 语义钉桩（plain JUnit4 + Mockito，不起 Spring 容器）：
 * <ul>
 *     <li><b>暂停可见</b>：Redis 整快照回写形态下 run 线程持有的是私有副本，暂停期间任一持久写点
 *         （阶段详情刷新即其一）落快照必须带 PAUSED，否则 HTTP 侧 pause 写入的暂停态被顶掉＝永不显示；</li>
 *     <li><b>恢复自愈</b>：恢复后首个写点自动回 RUNNING——长阶段（如流式撰写报告）不经过
 *         {@link AgentSessionContext#awaitResumeIfPaused()}，只靠醒查处回落会把快照永久卡在 PAUSED；</li>
 *     <li><b>投影不越界</b>：终态（FINISHED/STOPPED/FAILED）不参与投影，防整快照回写把终态顶回运行态；</li>
 *     <li><b>stageDetail 三条腿</b>：刷新 detail 但不重置 startedAt；仅对 running 段生效
 *         （pending/done 段一律忽略，防「还没开始」或「已完成」被刷成进行中）；</li>
 *     <li><b>stageStart 计时基线</b>：同一 running 段重复 stageStart ＝ 进度刷新，不重置 startedAt
 *         （消费方既有写法不会把阶段条 elapsed 打回零）；从终态重新起跑才重新打戳。</li>
 * </ul>
 * 桩以 {@code saveState} 入参的状态值为读数（等价 Redis 序列化那一刻的快照），
 * 若 store 与研究对象同引用则测不出本机制——内存形态共享引用，故此处用 mock 复刻整快照回写。
 * 说明：本模块 surefire 走 JUnit4 provider，写成 JUnit5 会被静默跳过（Tests run: 0）。
 *
 * @author Sharp
 * @since 2026/12/5
 */
public class AgentSessionPauseSnapshotTest {

    private static final String SESSION_ID = "pause-probe-session";

    private final AtomicBoolean paused = new AtomicBoolean(false);

    /** saveState 调用时刻的快照状态序列（最后一项＝最近一次落快照） */
    private final List<String> persisted = new ArrayList<>();

    private AgentSessionState state;

    private AgentSessionContext ctx;

    @Before
    public void setUp() {
        AgentSessionStore store = Mockito.mock(AgentSessionStore.class);
        Mockito.doAnswer(inv -> {
            persisted.add(((AgentSessionState) inv.getArgument(0)).getStatus());
            return null;
        }).when(store).saveState(Mockito.any(AgentSessionState.class));
        Mockito.when(store.isPaused(SESSION_ID)).thenAnswer(inv -> paused.get());
        state = new AgentSessionState();
        state.setSessionId(SESSION_ID);
        state.setStatus(AgentSessionState.RUNNING);
        ctx = new AgentSessionContext(state, store, new HashMap<>());
        ctx.defineStages(AgentStage.of("dept-a", "部门A"), AgentStage.of("dept-b", "部门B"));
    }

    private String lastPersisted() {
        return persisted.get(persisted.size() - 1);
    }

    @Test
    public void runningStagePersistWritesRunning() {
        ctx.stageStart("dept-a", "准备判分…");
        assertEquals(AgentSessionState.RUNNING, lastPersisted());
    }

    @Test
    public void pauseIsProjectedOntoSnapshotWrittenByRunThread() {
        ctx.stageStart("dept-a", "第 1/8 项判分中…");
        paused.set(true);
        ctx.stageDetail("dept-a", "第 2/8 项判分中…");
        assertEquals("暂停期间 run 线程的整快照回写必须带 PAUSED（否则暂停态永不显示）",
                AgentSessionState.PAUSED, lastPersisted());
    }

    @Test
    public void resumeSelfHealsOnNextWriteWithoutCheckpoint() {
        ctx.stageStart("dept-a", "第 1/8 项判分中…");
        paused.set(true);
        ctx.stageDetail("dept-a", "第 2/8 项判分中…");
        assertEquals(AgentSessionState.PAUSED, lastPersisted());
        // 用户恢复：run 线程此刻正卡在长阶段（报告流式撰写）里，不会走到 awaitResumeIfPaused
        paused.set(false);
        ctx.stageDetail("dept-a", "汇总判分结果，撰写分析报告…");
        assertEquals("恢复后首个写点须自动回 RUNNING（暂停事实不得烙进私有副本）",
                AgentSessionState.RUNNING, lastPersisted());
    }

    @Test
    public void terminalStatusIsNotProjectedBackToRunning() {
        ctx.stageStart("dept-a", "判分中…");
        state.setStatus(AgentSessionState.FINISHED);
        paused.set(true);
        ctx.stageDetail("dept-a", "尾巴刷新");
        assertEquals("终态不参与 RUNNING⇄PAUSED 投影", AgentSessionState.FINISHED, lastPersisted());
    }

    @Test
    public void stageDetailRefreshesTextWithoutRestartingTimer() {
        ctx.stageStart("dept-a", "第 1/8 项判分中…");
        Long startedAt = stage("dept-a").getStartedAt();
        assertNotNull("stageStart 须打计时基线", startedAt);
        ctx.stageDetail("dept-a", "第 2/8 项判分中…");
        assertEquals("第 2/8 项判分中…", stage("dept-a").getDetail());
        assertEquals("stageDetail 只刷文案，不得重置 startedAt（否则长阶段 elapsed 反复归零）",
                startedAt, stage("dept-a").getStartedAt());
        assertEquals(AgentStage.RUNNING, stage("dept-a").getStatus());
    }

    @Test
    public void stageDetailIgnoresNonRunningStages() {
        ctx.stageDetail("dept-b", "未开跑就刷详情");
        assertNull("pending 段不受理刷新", stage("dept-b").getDetail());
        ctx.stageStart("dept-a", "判分中…");
        ctx.stageDone("dept-a", "完成");
        ctx.stageDetail("dept-a", "已完成还刷");
        assertEquals("完成", stage("dept-a").getDetail());
        ctx.stageDetail("dept-missing", "未声明的段");
        assertEquals(AgentSessionState.RUNNING, lastPersisted());
    }

    @Test
    public void repeatedStageStartKeepsElapsedBaseline() throws InterruptedException {
        ctx.stageStart("dept-a", "第 1/8 项判分中…");
        Long first = stage("dept-a").getStartedAt();
        // 跨毫秒再刷：否则「重置」与「保留」在时间戳上不可分辨，本针咬不到旧实现
        Thread.sleep(5);
        ctx.stageStart("dept-a", "第 2/8 项判分中…");
        assertEquals("同一 running 段重复 stageStart ＝ 进度刷新，不得把 elapsed 打回零",
                first, stage("dept-a").getStartedAt());
        assertEquals("第 2/8 项判分中…", stage("dept-a").getDetail());
    }

    @Test
    public void restartFromTerminalRestampsBaseline() throws InterruptedException {
        ctx.stageStart("dept-a", "判分中…");
        Long first = stage("dept-a").getStartedAt();
        ctx.stageDone("dept-a", "完成");
        Thread.sleep(5);
        ctx.stageStart("dept-a", "重跑该段…");
        assertTrue("从终态重新起跑才重新打戳（重试/续跑的计时属于新一轮）",
                stage("dept-a").getStartedAt() > first);
        assertEquals(AgentStage.RUNNING, stage("dept-a").getStatus());
        assertNull(stage("dept-a").getEndedAt());
    }

    private AgentStage stage(String key) {
        for (AgentStage s : state.getStages()) {
            if (key.equals(s.getKey())) {
                return s;
            }
        }
        throw new AssertionError("阶段清单里找不到 " + key);
    }
}
