package com.bidr.llm.agent.session;

import com.bidr.llm.agent.session.AgentSessionThreadContextTest.CapturingModel;
import com.bidr.llm.agent.session.AgentSessionThreadContextTest.ThreadedStubAgent;
import com.bidr.llm.agent.conversation.AgentConversation;
import com.bidr.llm.agent.conversation.AgentConversationMessage;
import com.bidr.llm.agent.conversation.AgentConversationService;
import com.bidr.llm.agent.conversation.dao.repository.AgentConversationFolderRepository;
import com.bidr.llm.agent.conversation.dao.repository.AgentConversationRepository;
import org.junit.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.util.StringUtils;

import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNotNull;

/**
 * Title: AgentSessionConversationNormalizationTest
 * Description: 对话库按 session 归一钉桩（棒1#6，plain JUnit4 + Mockito 不起 Spring 容器）：
 * <ul>
 *     <li><b>归一续写</b>：同 session 两次收口（终态续跑）⇒ appendUser 复用同一 conversationId，
 *         同一条对话里落两条问答对（2 user + 2 assistant）；</li>
 *     <li><b>回退新建</b>：对话被删/过期后收口 ⇒ 自动新建并回写 state（下次继续归一到新对话）；</li>
 *     <li><b>会话隔离</b>：不同 session ⇒ 不同 conversation。</li>
 * </ul>
 * 说明：AgentConversationService 的 MySQL 存储介质以 map 后端替身替换（getConversation/appendUser
 * 覆写），create-or-reuse 语义与真实现同构；被测单元是 {@code appendSessionConversation} 的
 * 归一记账（传 state.conversationId 复用、新 id 回写落快照）
 *
 * @author Sharp
 * @since 2026/12/01
 */
public class AgentSessionConversationNormalizationTest {

    private static final String INSTRUCTION = "盘点上周巡检问题";

    /** map 后端对话服务替身：记录每次 appendUser 传入的 conversationId（复用判据取数口） */
    static class MapConversationService extends AgentConversationService {
        final Map<String, AgentConversation> conversations = new ConcurrentHashMap<>();
        /** 每次收口 appendUser 收到的 conversationId（null=首写） */
        final List<String> receivedIds = new CopyOnWriteArrayList<>();

        MapConversationService() {
            super(Mockito.mock(AgentConversationRepository.class),
                    Mockito.mock(AgentConversationFolderRepository.class),
                    Mockito.mock(ObjectProvider.class), Mockito.mock(ObjectProvider.class));
        }

        @Override
        public synchronized String appendUser(String agentCode, String conversationId, String operator,
                                              String content, Map<String, Object> ext) {
            receivedIds.add(conversationId);
            AgentConversation conversation = getConversation(conversationId);
            if (conversation == null) {
                conversation = new AgentConversation();
                conversation.setConversationId(UUID.randomUUID().toString());
                conversation.setAgentCode(StringUtils.hasText(agentCode) ? agentCode : null);
                conversation.setOperator(StringUtils.hasText(operator) ? operator : "anonymous");
                conversation.setTitle(content);
                conversation.setCreateTime(System.currentTimeMillis());
                conversations.put(conversation.getConversationId(), conversation);
            }
            AgentConversationMessage item = new AgentConversationMessage();
            item.setRole("user");
            item.setContent(content);
            item.setStatus("done");
            item.setTime(System.currentTimeMillis());
            conversation.getMessages().add(item);
            conversation.setUpdateTime(item.getTime());
            return conversation.getConversationId();
        }

        @Override
        public AgentConversation getConversation(String conversationId) {
            if (!StringUtils.hasText(conversationId)) {
                return null;
            }
            return conversations.get(conversationId);
        }

        @Override
        public void linkSession(String sessionId, String conversationId) {
            // 定位台账广播跳过（mocked ObjectProvider 的 iterator 默认返回 null，避免 NPE 干扰被测链）
        }
    }

    /** 会话桩：落对话库钩子返回指令原文（appendSessionConversation 的触发前提） */
    static class ConvStubAgent extends ThreadedStubAgent {
        ConvStubAgent(CapturingModel model) {
            super(model);
        }

        @Override
        public String conversationQuestion(Map<String, Object> payload) {
            return String.valueOf(payload.get("instruction"));
        }
    }

    @SuppressWarnings("unchecked")
    private static ObjectProvider<AgentConversationService> providerOf(MapConversationService conv) {
        ObjectProvider<AgentConversationService> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(conv);
        return provider;
    }


    /** 终态尾段（onFinish/对话落库/runThreads 摘除）异步收口：稍等就绪再续跑，避免瞬时「收口中」竞态 */
    private static void resumeWhenReady(AgentSessionService service, String sessionId)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (true) {
            try {
                service.resume(sessionId, null);
                return;
            } catch (RuntimeException e) {
                String msg = String.valueOf(e.getMessage());
                if (!msg.contains("收口中") || System.currentTimeMillis() >= deadline) {
                    throw e;
                }
                Thread.sleep(20);
            }
        }
    }

    private static void waitStatus(InMemoryAgentSessionStore store, String sessionId,
                                   String expected) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            AgentSessionState current = store.getState(sessionId);
            if (current != null && expected.equals(current.getStatus())) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("状态未在超时内变为 " + expected);
    }

    /**
     * 组① P-7 消窗：FINISHED 快照先于对话落库（终态 saveState 在 appendSessionConversation 之前），
     * waitStatus 直接断言 conversationId 存在先读后写的 flake 窗——断言前以 store 快照轮询
     * conversationId 非空（落库完成的真实信号），返回含回写 id 的最新快照
     */
    private static AgentSessionState waitConversationId(InMemoryAgentSessionStore store,
                                                        String sessionId) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            AgentSessionState current = store.getState(sessionId);
            if (current != null && current.getConversationId() != null) {
                return current;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("conversationId 未在超时内落快照");
    }

    /** 通用条件轮询（终态之后的尾段写点对账：FINISHED 可见 ≠ 尾段已写完） */
    private static void waitFor(String what, java.util.function.BooleanSupplier condition)
            throws InterruptedException {
        long deadline = System.currentTimeMillis() + 5000;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError(what + " 未在超时内满足");
    }

    private static Map<String, Object> payload() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("instruction", INSTRUCTION);
        return payload;
    }

    private static int countByRole(AgentConversation conversation, String role) {
        int n = 0;
        for (AgentConversationMessage m : conversation.getMessages()) {
            if (role.equals(m.getRole())) {
                n++;
            }
        }
        return n;
    }

    @Test
    public void 同session两次收口归一同一对话() throws Exception {
        InMemoryAgentSessionStore store = new InMemoryAgentSessionStore();
        MapConversationService conv = new MapConversationService();
        ConvStubAgent agent = new ConvStubAgent(new CapturingModel());
        AgentSessionService service = new AgentSessionService(store,
                Collections.singletonList(agent), providerOf(conv));

        AgentSessionState state = service.start(agent.agentKey(), payload(), "alice");
        waitStatus(store, state.getSessionId(), AgentSessionState.FINISHED);

        // 首写：appendUser 收到 null（新建），新 id 回写 state 并落快照
        // （P-7 消窗：FINISHED 先于对话落库，先轮询 conversationId 再断言）
        AgentSessionState settled = waitConversationId(store, state.getSessionId());
        String id1 = settled.getConversationId();
        assertNotNull(id1);
        assertEquals(Collections.singletonList(null), conv.receivedIds);
        AgentConversation conversation = conv.conversations.get(id1);
        assertEquals("首条问答对落同一条对话", 1, countByRole(conversation, "user"));
        assertEquals(1, countByRole(conversation, "assistant"));

        // 终态续跑再收口：appendUser 收到既有 id（复用），同一条对话两条问答对
        resumeWhenReady(service, state.getSessionId());
        waitStatus(store, state.getSessionId(), AgentSessionState.FINISHED);
        waitFor("第二次收口对话落库", () -> conv.receivedIds.size() >= 2);
        assertEquals("第二次收口必须复用既有对话 id", 2, conv.receivedIds.size());
        assertEquals(id1, conv.receivedIds.get(1));
        assertEquals("归一不换线：store 快照仍是同一对话 id", id1,
                store.getState(state.getSessionId()).getConversationId());
        assertEquals("同一条对话落两条问答对", 2, countByRole(conv.conversations.get(id1), "user"));
        assertEquals(2, countByRole(conv.conversations.get(id1), "assistant"));
    }

    @Test
    public void 对话被删后收口回退新建并回写state() throws Exception {
        InMemoryAgentSessionStore store = new InMemoryAgentSessionStore();
        MapConversationService conv = new MapConversationService();
        ConvStubAgent agent = new ConvStubAgent(new CapturingModel());
        AgentSessionService service = new AgentSessionService(store,
                Collections.singletonList(agent), providerOf(conv));

        AgentSessionState state = service.start(agent.agentKey(), payload(), "alice");
        waitStatus(store, state.getSessionId(), AgentSessionState.FINISHED);
        String id1 = waitConversationId(store, state.getSessionId()).getConversationId();
        assertNotNull(id1);

        // 对话过期/被删（TTL 先到同形态）：从存储里消失
        conv.conversations.remove(id1);

        resumeWhenReady(service, state.getSessionId());
        waitStatus(store, state.getSessionId(), AgentSessionState.FINISHED);

        assertEquals("appendUser 仍先尝试既有 id", id1, conv.receivedIds.get(1));
        // 回退新建：轮询到快照 conversationId 变为非既有 id（新 id 已回写落快照）再断言
        waitFor("回退新建的 conversationId 回写", () -> {
            AgentSessionState current = store.getState(state.getSessionId());
            return current.getConversationId() != null && !id1.equals(current.getConversationId());
        });
        String id2 = store.getState(state.getSessionId()).getConversationId();
        assertNotNull("回退新建后 state 必须更新为新 id", id2);
        assertNotEquals(id1, id2);
        assertEquals(1, countByRole(conv.conversations.get(id2), "user"));
        assertEquals(1, countByRole(conv.conversations.get(id2), "assistant"));
    }

    @Test
    public void 不同session落到不同对话() throws Exception {
        InMemoryAgentSessionStore store = new InMemoryAgentSessionStore();
        MapConversationService conv = new MapConversationService();
        ConvStubAgent agent = new ConvStubAgent(new CapturingModel());
        AgentSessionService service = new AgentSessionService(store,
                Collections.singletonList(agent), providerOf(conv));

        AgentSessionState s1 = service.start(agent.agentKey(), payload(), "alice");
        waitStatus(store, s1.getSessionId(), AgentSessionState.FINISHED);
        AgentSessionState s2 = service.start(agent.agentKey(), payload(), "alice");
        waitStatus(store, s2.getSessionId(), AgentSessionState.FINISHED);

        String id1 = waitConversationId(store, s1.getSessionId()).getConversationId();
        String id2 = waitConversationId(store, s2.getSessionId()).getConversationId();
        assertNotNull(id1);
        assertNotNull(id2);
        assertNotEquals("不同 session 不得归一到同一条对话", id1, id2);
        assertEquals("第二次收口（新 session 首写）仍传 null", null, conv.receivedIds.get(1));
        assertNotEquals(id1, conv.conversations.get(id2).getConversationId());
    }
}
