package com.bidr.llm.agent.session;

import com.bidr.llm.agent.AbstractToolLoopAgent;
import com.bidr.llm.agent.AgentLoopOptions;
import com.bidr.llm.agent.AutonomousAgentDefinition;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import org.junit.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Title: AgentSessionThreadContextTest
 * Description: 会话线程语义集成钉桩（棒1，plain JUnit4 + Mockito 不起 Spring 容器）：
 * <ul>
 *     <li><b>线程注入</b>：同一 session 连跑两轮（终态续跑），第二轮引擎收到的消息序列含
 *         第一轮用户句＋模型答复（垫在 System 之后、本轮 User 之前）；</li>
 *     <li><b>首轮无主干</b>：第一轮除本轮指令外不垫任何历史（首跑无旧事件）；</li>
 *     <li><b>opt-out 对照</b>：threadContext()=false 的定义第二轮不带任何第一轮内容，
 *         且整个生命周期事件流零读取（现行为不变断言）。</li>
 * </ul>
 * 说明：本模块 surefire 走 JUnit4 provider（见 AgentSessionStartPausedTest 同款说明）
 *
 * @author Sharp
 * @since 2026/12/01
 */
public class AgentSessionThreadContextTest {

    private static final String INSTRUCTION = "盘点上周巡检问题";

    /** 消息捕获假模型：记录每次请求的消息序列，按序号给结论（无工具调用，单轮收口） */
    static class CapturingModel implements ChatModel {
        final List<List<ChatMessage>> calls = new ArrayList<>();

        @Override
        public ChatResponse doChat(ChatRequest request) {
            calls.add(new ArrayList<>(request.messages()));
            return ChatResponse.builder()
                    .aiMessage(AiMessage.from("答复" + calls.size()))
                    .tokenUsage(new TokenUsage(10, 5))
                    .build();
        }
    }

    /** 事件读取计数存储（opt-out「事件流未被读取」断言取数口） */
    static class CountingStore extends InMemoryAgentSessionStore {
        final AtomicInteger eventsRead = new AtomicInteger();

        @Override
        public List<AgentEvent> events(String sessionId, long sinceSeq) {
            eventsRead.incrementAndGet();
            return super.events(sessionId, sinceSeq);
        }
    }

    /** 对话型桩定义：继承模板基类（与真实业务 agent 同通路），附件注入钩子关空保断言干净 */
    static class ThreadedStubAgent extends AbstractToolLoopAgent<Void> {
        final ChatModel model;

        ThreadedStubAgent(ChatModel model) {
            this.model = model;
        }

        @Override
        public String agentKey() {
            return "stub-threaded";
        }

        @Override
        public String displayName() {
            return "线程桩";
        }

        @Override
        public String skillCode() {
            return null;
        }

        @Override
        protected ChatModel model(Void state, AgentSessionContext ctx, Map<String, Object> payload) {
            return model;
        }

        @Override
        protected String systemPrompt(Void state, AgentSessionContext ctx, Map<String, Object> payload) {
            return "系统";
        }

        @Override
        protected String userPrompt(Void state, AgentSessionContext ctx, Map<String, Object> payload) {
            return String.valueOf(payload.get("instruction"));
        }

        @Override
        protected List<Object> tools(Void state, AgentSessionContext ctx, Map<String, Object> payload) {
            return Collections.emptyList();
        }

        @Override
        protected List<Object> frameworkTools(Void state, AgentSessionContext ctx, Map<String, Object> payload) {
            return Collections.emptyList();
        }

        @Override
        protected String attachmentContext(AgentSessionContext ctx) {
            return "";
        }

        @Override
        protected AgentLoopOptions loopOptions() {
            return new AgentLoopOptions(10, 60);
        }
    }

    /** 任务型（opt-out）桩定义：灰度期显式覆写 threadContext=false＝现行为字节不变 */
    static class OptOutStubAgent extends ThreadedStubAgent {
        OptOutStubAgent(ChatModel model) {
            super(model);
        }

        @Override
        public String agentKey() {
            return "stub-opt-out";
        }

        @Override
        public boolean threadContext() {
            return false;
        }
    }

    /**
     * 直实现桩定义（组① P-4 波及面）：不经 {@link AbstractToolLoopAgent}、直接实现接口，
     * threadContext() 保持缺省 true 不覆写——直实现者永不消费 ctx.getThreadTrunk()，
     * 会话层读侧闸应跳过读/归约（此前缺省 true 会白付每 run 一次全量事件流读＋归约）
     */
    static class DirectStubAgent implements AutonomousAgentDefinition {
        final ChatModel model;

        DirectStubAgent(ChatModel model) {
            this.model = model;
        }

        @Override
        public String agentKey() {
            return "stub-direct";
        }

        @Override
        public String displayName() {
            return "直实现桩";
        }

        @Override
        public String skillCode() {
            return null;
        }

        @Override
        public void start(AgentSessionContext ctx, Map<String, Object> payload) {
            // 与真实直实现者（epc/InkHub 桥接型）同形态：直接驱动 runner，不感知主干概念
            new com.bidr.llm.agent.ToolAgentRunner().run(model, "系统",
                    String.valueOf(payload.get("instruction")),
                    Collections.emptyList(), null, ctx.loopListener());
        }
    }

    private static Map<String, Object> payload() {
        Map<String, Object> payload = new HashMap<>();
        payload.put("instruction", INSTRUCTION);
        return payload;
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

    private static String textOf(ChatMessage m) {
        if (m instanceof SystemMessage) {
            return ((SystemMessage) m).text();
        }
        if (m instanceof UserMessage) {
            return ((UserMessage) m).singleText();
        }
        if (m instanceof AiMessage) {
            return ((AiMessage) m).text();
        }
        return String.valueOf(m);
    }

    // ---------------- 线程注入：两轮连跑 ----------------

    @Test
    public void 第二轮垫入第一轮用户句与答复() throws Exception {
        CountingStore store = new CountingStore();
        CapturingModel model = new CapturingModel();
        ThreadedStubAgent agent = new ThreadedStubAgent(model);
        AgentSessionService service = new AgentSessionService(store,
                Collections.singletonList(agent), Mockito.mock(ObjectProvider.class));

        AgentSessionState state = service.start(agent.agentKey(), payload(), "alice");
        waitStatus(store, state.getSessionId(), AgentSessionState.FINISHED);

        // 第一轮：无历史事件，消息=System+本轮指令（主干为空）
        assertEquals(1, model.calls.size());
        List<String> first = texts(model.calls.get(0));
        assertEquals(2, first.size());
        assertEquals("S:系统", first.get(0));
        assertEquals("U:" + INSTRUCTION, first.get(1));

        // 终态续跑（FINISHED 就地续跑）：第二轮必须看见第一轮问答
        service.resume(state.getSessionId(), null);
        waitStatus(store, state.getSessionId(), AgentSessionState.FINISHED);
        assertEquals(2, model.calls.size());
        List<String> second = texts(model.calls.get(1));
        // [S:系统, U:盘点上周巡检问题, A:答复1, U:盘点上周巡检问题, U:【续跑】...]
        assertEquals(5, second.size());
        assertEquals("S:系统", second.get(0));
        assertEquals("主干含第一轮用户句（垫在本轮 User 之前）", "U:" + INSTRUCTION, second.get(1));
        assertEquals("主干含第一轮模型答复", "A:答复1", second.get(2));
        assertEquals("本轮新 User 在主干之后", "U:" + INSTRUCTION, second.get(3));
        assertTrue("续跑说明仍是普通注入消息", second.get(4).startsWith("U:【续跑】"));
    }

    // ---------------- opt-out 对照：现行为不变 ----------------

    @Test
    public void optOut定义不带主干且事件流零读取() throws Exception {
        CountingStore store = new CountingStore();
        CapturingModel model = new CapturingModel();
        OptOutStubAgent agent = new OptOutStubAgent(model);
        AgentSessionService service = new AgentSessionService(store,
                Collections.singletonList(agent), Mockito.mock(ObjectProvider.class));

        AgentSessionState state = service.start(agent.agentKey(), payload(), "alice");
        waitStatus(store, state.getSessionId(), AgentSessionState.FINISHED);
        int readsAfterRun1 = store.eventsRead.get();

        service.resume(state.getSessionId(), null);
        waitStatus(store, state.getSessionId(), AgentSessionState.FINISHED);

        assertEquals(2, model.calls.size());
        List<String> second = texts(model.calls.get(1));
        // 无主干：System+本轮指令+续跑说明，不含第一轮任何内容
        assertEquals(3, second.size());
        assertEquals("S:系统", second.get(0));
        assertEquals("U:" + INSTRUCTION, second.get(1));
        assertTrue(second.get(2).startsWith("U:【续跑】"));
        assertTrue("第二轮消息不得含第一轮答复", !String.join("|", second).contains("答复1"));
        assertEquals("opt-out 生命周期事件流零读取（首轮基线）", 0, readsAfterRun1);
        assertEquals("opt-out 生命周期事件流零读取（两轮合计）", 0, store.eventsRead.get());
    }

    // ---------------- P-4 对照：直实现定义（缺省 true 不覆写）同样零读取 ----------------

    /**
     * 组① P-4：直实现 AutonomousAgentDefinition（不经模板基类）+ threadContext 缺省 true
     * ⇒ 读侧闸按 {@code instanceof AbstractToolLoopAgent} 跳过——事件流零读取（与显式 opt-out 同开销面）
     */
    @Test
    public void 直实现定义缺省threadContext不再白付事件流读取() throws Exception {
        CountingStore store = new CountingStore();
        CapturingModel model = new CapturingModel();
        DirectStubAgent agent = new DirectStubAgent(model);
        AgentSessionService service = new AgentSessionService(store,
                Collections.singletonList(agent), Mockito.mock(ObjectProvider.class));

        AgentSessionState state = service.start(agent.agentKey(), payload(), "alice");
        waitStatus(store, state.getSessionId(), AgentSessionState.FINISHED);
        assertEquals(1, model.calls.size());

        service.resume(state.getSessionId(), null);
        waitStatus(store, state.getSessionId(), AgentSessionState.FINISHED);

        assertEquals(2, model.calls.size());
        List<String> second = texts(model.calls.get(1));
        assertTrue("直实现者不消费主干：第二轮不得含第一轮内容",
                !String.join("|", second).contains("答复1"));
        assertEquals("P-4：直实现定义即使 threadContext 缺省 true，生命周期事件流也零读取",
                0, store.eventsRead.get());
    }

    private static List<String> texts(List<ChatMessage> messages) {
        List<String> out = new ArrayList<>();
        for (ChatMessage m : messages) {
            out.add((m instanceof UserMessage ? "U:" : m instanceof AiMessage ? "A:" : "S:") + textOf(m));
        }
        return out;
    }
}
