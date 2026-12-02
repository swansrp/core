package com.bidr.llm.agent.session;

import com.bidr.llm.agent.session.AgentSessionStore;
import org.junit.Test;
import org.mockito.Mockito;

import java.util.Collections;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Title: AgentSessionOrphanConvergenceTest
 * Description: 「执行实例失联」的僵尸会话收敛钉桩（plain JUnit4 + Mockito，不起 Spring 容器；
 * 本模块 surefire 走 JUnit4 provider，写成 JUnit5 会被静默跳过）。
 * <p>钉的口径（2026-12-02 用户拍板：失联了、没进程的，就不要了）：
 * <ul>
 *     <li>{@code /sessions/active} 不再原样返回心跳已停的 RUNNING——先就地收敛成 STOPPED，
 *         再从在途列表剔除，前端「在途找回」不会重挂空壳会话；</li>
 *     <li>收敛动作与 status 查询侧同一把尺（写终态＋落快照＋补 STOPPED 事件），历史里也不会
 *         凭空多出一张「全程 2 小时 5 分」的空壳结论卡。</li>
 * </ul>
 *
 * @author Sharp
 * @since 2026/12/02
 */
public class AgentSessionOrphanConvergenceTest {

    private static final String AGENT_KEY = "probe";

    private static final String SESSION_ID = "s-orphan";

    /** 造一个「心跳停在 3 分钟前」的 RUNNING 快照（＝执行实例已宕，进程不在了） */
    private AgentSessionState zombieRunning() {
        AgentSessionState state = new AgentSessionState();
        state.setSessionId(SESSION_ID);
        state.setAgentKey(AGENT_KEY);
        state.setOperator("alice");
        state.setStatus(AgentSessionState.RUNNING);
        // heartbeat=0 且 runTime 未刷（下面 mock 返 0）⇒ 双超 180s 阈值
        state.setHeartbeat(0L);
        return state;
    }

    @Test
    public void activeSessionsConvergesLostInstanceAndExcludesIt() {
        AgentSessionStore store = Mockito.mock(AgentSessionStore.class);
        AgentSessionState zombie = zombieRunning();
        Mockito.when(store.listSessionIds()).thenReturn(Collections.singletonList(SESSION_ID));
        Mockito.when(store.getState(SESSION_ID)).thenReturn(zombie);
        Mockito.when(store.runTime(SESSION_ID)).thenReturn(0L);

        AgentSessionService service = new AgentSessionService(store, Collections.emptyList(), null);

        List<AgentSessionState> active = service.activeSessions("alice", AGENT_KEY);

        assertTrue("失联会话不得再作为在途返回（否则前端重挂空壳）", active.isEmpty());
        assertEquals("列在途时同把尺收敛：就地改写 STOPPED", AgentSessionState.STOPPED, zombie.getStatus());
        assertTrue("失联终态要有收口时刻", zombie.getEndedAt() != null && zombie.getEndedAt() > 0);
        Mockito.verify(store).saveState(zombie);
        Mockito.verify(store).appendEvent(Mockito.eq(SESSION_ID), Mockito.eq(AgentEvent.STOPPED), Mockito.any());
    }

    @Test
    public void activeSessionsKeepsAliveInstance() {
        AgentSessionStore store = Mockito.mock(AgentSessionStore.class);
        AgentSessionState alive = zombieRunning();
        alive.setHeartbeat(System.currentTimeMillis());
        Mockito.when(store.listSessionIds()).thenReturn(Collections.singletonList(SESSION_ID));
        Mockito.when(store.getState(SESSION_ID)).thenReturn(alive);
        Mockito.when(store.runTime(SESSION_ID)).thenReturn(0L);

        AgentSessionService service = new AgentSessionService(store, Collections.emptyList(), null);

        List<AgentSessionState> active = service.activeSessions("alice", AGENT_KEY);

        assertEquals("心跳新鲜的在途会话照常返回（收敛不误伤）", 1, active.size());
        assertEquals(AgentSessionState.RUNNING, active.get(0).getStatus());
        Mockito.verify(store, Mockito.never()).saveState(alive);
    }
}