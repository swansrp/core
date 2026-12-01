package com.bidr.llm.agent.session;

import com.bidr.llm.agent.AgentLiveModels;
import com.bidr.llm.agent.AutonomousAgentDefinition;
import com.bidr.llm.flow.StaticObjectProvider;
import com.bidr.llm.model.LiveModelFactory;
import com.bidr.llm.provider.ModelConfigProvider;
import com.bidr.llm.provider.StubModelConfigProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.After;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

/**
 * Title: AgentSessionPayloadMergeTest
 * Description: 「建后未起跑」会话 resume payload 补丁的合并口径钉桩（JUnit4）：
 * 补丁键覆盖、null 值跳过、空补丁不复制原表（身份保持不变，避免无意义对象）。
 * 棒3 追加（页面级模型切换）：普通暂停恢复对框架键 modelName 单键放行。
 * 组① P-1 修复改造（2026-12）：sticky 从「merge 进 state.payload」改为独立模型覆盖控制键
 * （{@code store.saveModelOverride/readModelOverride}）——payload 不再落 modelName 键；
 * 时序回归用例模拟 run 线程以陈旧 payload 整份 saveState（旧路线的病窗），覆盖键必须存活、
 * 下一次 run 装配仍取到 override。业务键维持「普通恢复忽略」（PAUSED-only 语义不回归）。
 *
 * @author Sharp
 * @since 2026/11/17
 */
public class AgentSessionPayloadMergeTest {

    private static final String AGENT_KEY = "probe";

    private final InMemoryAgentSessionStore store = new InMemoryAgentSessionStore();

    /** 探针执行体：阻塞到 release（保持会话在跑，避免收口写快照干扰 payload 断言） */
    private final ProbeDefinition probe = new ProbeDefinition();

    /** 哨兵假模型（与 AgentLiveModelsTest 同纪律：lc4j 接口 fake 不 mock） */
    private static final ChatModel MODEL_SENTINEL = new ChatModel() {
        @Override
        public ChatResponse doChat(ChatRequest request) {
            throw new IllegalStateException("哨兵模型不应被真正调用");
        }
    };

    @After
    public void tearDown() {
        probe.release.countDown();
    }

    @Test
    public void patchOverridesAndKeepsOtherKeys() {
        Map<String, Object> base = new HashMap<>();
        base.put("logDate", "2026-11-17");
        base.put("instruction", null);
        Map<String, Object> patch = new HashMap<>();
        patch.put("instruction", "生成今天的日志");
        patch.put("baseDraft", "旧底稿");
        patch.put("ignored", null);

        Map<String, Object> merged = AgentSessionService.mergePayload(base, patch);

        assertEquals("2026-11-17", merged.get("logDate"));
        assertEquals("生成今天的日志", merged.get("instruction"));
        assertEquals("旧底稿", merged.get("baseDraft"));
        assertNull("null 值不得覆盖", merged.get("ignored"));
    }

    @Test
    public void emptyPatchKeepsBaseIdentity() {
        Map<String, Object> base = Collections.singletonMap("logDate", "2026-11-17");

        assertSame(base, AgentSessionService.mergePayload(base, null));
        assertSame(base, AgentSessionService.mergePayload(base, Collections.emptyMap()));
        assertSame(base, AgentSessionService.mergePayload(base,
                Collections.singletonMap("instruction", null)));
    }

    @Test
    public void nullBaseTreatedAsEmpty() {
        Map<String, Object> merged = AgentSessionService.mergePayload(null,
                Collections.singletonMap("instruction", "补语"));

        assertEquals(1, merged.size());
        assertEquals("补语", merged.get("instruction"));
    }

    // ---------------- P-1 修复后：普通恢复放行框架键 modelName（独立控制键 sticky）

    /** 框架 Provider 在位（清单 [m-a, m-b]、当前 m-default）的服务 */
    private AgentSessionService whitelistedService() {
        return new AgentSessionService(store, Collections.singletonList(probe),
                Mockito.mock(ObjectProvider.class),
                new StaticObjectProvider<>(null), new StaticObjectProvider<>(null),
                new StaticObjectProvider<>(null),
                new StaticObjectProvider<>(new StubModelConfigProvider("m-default",
                        Arrays.asList("m-a", "m-b"))));
    }

    /** 起会话并暂停：执行体阻塞在探针里（未到检查点也不影响 store 侧状态翻转） */
    private String startedPausedSession(AgentSessionService service) throws InterruptedException {
        Map<String, Object> payload = new HashMap<>();
        payload.put("instruction", "生成今天的监理日志");
        AgentSessionState state = service.start(AGENT_KEY, payload, "alice");
        assertTrue("执行体应已起跑（阻塞在探针）", probe.started.await(3, TimeUnit.SECONDS));
        service.pause(state.getSessionId(), null);
        return state.getSessionId();
    }

    @Test
    public void plainResumeWhitelistedModelNameWritesOverrideKey() throws Exception {
        AgentSessionService service = whitelistedService();
        String sessionId = startedPausedSession(service);
        assertNull("暂停恢复前无模型覆盖", store.readModelOverride(sessionId));

        Map<String, Object> patch = new HashMap<>();
        patch.put("modelName", " m-b ");
        service.resume(sessionId, null, patch);

        assertEquals("白名单命中 ⇒ 写模型覆盖控制键（sticky：此后执行装配与续跑据此生效）",
                "m-b", store.readModelOverride(sessionId));
        assertFalse("payload 不再落 modelName 键（P-1：sticky 全走控制键，不被快照回写吞掉）",
                store.getState(sessionId).getPayload().containsKey("modelName"));
        assertEquals("业务键原样保留", "生成今天的监理日志",
                store.getState(sessionId).getPayload().get("instruction"));
    }

    @Test
    public void plainResumeWithUnknownModelNameWritesNothing() throws Exception {
        AgentSessionService service = whitelistedService();
        String sessionId = startedPausedSession(service);

        Map<String, Object> patch = new HashMap<>();
        patch.put("modelName", "m-not-in-list");
        service.resume(sessionId, null, patch);

        assertNull("未命中 ⇒ 不写覆盖键（仅记日志）", store.readModelOverride(sessionId));
        assertEquals("业务键不受影响", "生成今天的监理日志",
                store.getState(sessionId).getPayload().get("instruction"));
    }

    @Test
    public void plainResumeWithoutModelProviderRejectsModelKey() throws Exception {
        // 六参构造（Provider 缺席，既有装配点形态）：白名单无从校验＝不通过
        AgentSessionService service = new AgentSessionService(store, Collections.singletonList(probe),
                Mockito.mock(ObjectProvider.class));
        String sessionId = startedPausedSession(service);

        Map<String, Object> patch = new HashMap<>();
        patch.put("modelName", "m-b");
        service.resume(sessionId, null, patch);

        assertNull("Provider 缺席＝校验不过，不写覆盖键", store.readModelOverride(sessionId));
    }

    @Test
    public void plainResumeStillIgnoresBusinessPatchKeys() throws Exception {
        AgentSessionService service = whitelistedService();
        String sessionId = startedPausedSession(service);

        Map<String, Object> patch = new HashMap<>();
        patch.put("instruction", "恢复时想改的指令");
        patch.put("baseDraft", "新底稿");
        service.resume(sessionId, null, patch);

        assertEquals("业务补丁键维持「普通恢复忽略」（PAUSED-only 语义不回归）",
                "生成今天的监理日志", store.getState(sessionId).getPayload().get("instruction"));
        assertFalse(store.getState(sessionId).getPayload().containsKey("baseDraft"));
        assertNull("无 modelName 键 ⇒ 覆盖键同样不写", store.readModelOverride(sessionId));
    }

    /**
     * P-1 时序回归（正是原病窗）：resume 放行 modelName 后，模拟 run 线程以起跑时的陈旧快照
     * 整份 saveState（旧路线在此时把不含 modelName 的 payload 整份写回、sticky 被静默回滚）——
     * 控制键路线下覆盖必须存活，且下一次 run 装配（{@code AgentLiveModels#forSession}）仍取到 override。
     */
    @Test
    public void 陈旧快照整份回写后覆盖键仍存活且装配仍取到() throws Exception {
        AgentSessionService service = whitelistedService();
        String sessionId = startedPausedSession(service);
        // run 线程全程持有的陈旧实例（起跑时读取，不含任何切换痕迹）
        AgentSessionState stale = store.getState(sessionId);

        Map<String, Object> patch = new HashMap<>();
        patch.put("modelName", " m-b ");
        service.resume(sessionId, null, patch);
        assertEquals("m-b", store.readModelOverride(sessionId));

        // 模拟 run 线程终态/阶段写点的整份回写（P-1 病窗动作）
        store.saveState(stale);
        assertEquals("控制键独立于状态快照：陈旧整份回写不再吞 sticky",
                "m-b", store.readModelOverride(sessionId));
        assertFalse("payload 不含 modelName 键（回写无从回滚）",
                store.getState(sessionId).getPayload().containsKey("modelName"));

        // 下一次 run 装配仍取到 override：ctx.readModelOverride 优先级最高，白名单命中走 override 包装
        LiveModelFactory factory = Mockito.mock(LiveModelFactory.class);
        Mockito.when(factory.getProvider()).thenReturn(new StubModelConfigProvider("m-default",
                Arrays.asList("m-a", "m-b")));
        Mockito.when(factory.build(Mockito.eq("AGENT"), Mockito.any(ModelConfigProvider.class),
                Mockito.any(), Mockito.any(), Mockito.isNull())).thenReturn(MODEL_SENTINEL);
        AgentSessionContext ctx = new AgentSessionContext(store.getState(sessionId), store, new HashMap<>());
        ChatModel model = AgentLiveModels.forSession(factory, ctx, () -> MODEL_SENTINEL);
        assertSame(MODEL_SENTINEL, model);
        ArgumentCaptor<ModelConfigProvider> captor = ArgumentCaptor.forClass(ModelConfigProvider.class);
        Mockito.verify(factory).build(Mockito.eq("AGENT"), captor.capture(),
                Mockito.any(), Mockito.any(), Mockito.isNull());
        assertEquals("装配期取到控制键 override（陈旧回写后 sticky 仍成立）", "m-b",
                captor.getValue().getModelName("AGENT"));
    }

    /**
     * P-9 时序回归：RUNNING 中切换 m-b（控制键=m-b）→ 会话收口（控制键有意存活）→ 终态后再切 m-a
     * ⇒ resumeTerminal 必须刷新控制键为最新意图——否则旧键 m-b 在装配期静默遮蔽本次切换
     * （无回落事件流、无日志、前端 effectiveModel 与实际请求模型不一致）。
     */
    @Test
    public void 终态续跑携带modelName刷新既有覆盖键() throws Exception {
        AgentSessionService service = whitelistedService();
        String sessionId = startedPausedSession(service);

        Map<String, Object> patch1 = new HashMap<>();
        patch1.put("modelName", " m-b ");
        service.resume(sessionId, null, patch1);
        assertEquals("m-b", store.readModelOverride(sessionId));

        // 放行首轮 run 让其自然收口（终态）——控制键有意不进 clearControls，随会话存活
        probe.release.countDown();
        AgentSessionState state = store.getState(sessionId);
        long deadline = System.currentTimeMillis() + 10_000;
        while (!state.isTerminal() && System.currentTimeMillis() < deadline) {
            Thread.sleep(20);
            state = store.getState(sessionId);
        }
        assertTrue("首轮已自然收口（终态）", state.isTerminal());

        // 终态后用户再切 m-a（白名单内）：走 resumeTerminal 通路
        Map<String, Object> patch2 = new HashMap<>();
        patch2.put("modelName", "m-a");
        service.resume(sessionId, null, patch2);

        assertEquals("终态续跑刷新控制键为最新意图（P-9：旧键不得静默遮蔽）",
                "m-a", store.readModelOverride(sessionId));
        // 下一次 run 装配取到刷新后的值
        LiveModelFactory factory = Mockito.mock(LiveModelFactory.class);
        Mockito.when(factory.getProvider()).thenReturn(new StubModelConfigProvider("m-default",
                Arrays.asList("m-a", "m-b")));
        Mockito.when(factory.build(Mockito.eq("AGENT"), Mockito.any(ModelConfigProvider.class),
                Mockito.any(), Mockito.any(), Mockito.isNull())).thenReturn(MODEL_SENTINEL);
        AgentSessionContext ctx = new AgentSessionContext(store.getState(sessionId), store, new HashMap<>());
        assertSame(MODEL_SENTINEL, AgentLiveModels.forSession(factory, ctx, () -> MODEL_SENTINEL));
        ArgumentCaptor<ModelConfigProvider> captor = ArgumentCaptor.forClass(ModelConfigProvider.class);
        Mockito.verify(factory).build(Mockito.eq("AGENT"), captor.capture(),
                Mockito.any(), Mockito.any(), Mockito.isNull());
        assertEquals("装配期取到刷新后的覆盖值", "m-a", captor.getValue().getModelName("AGENT"));
    }

    /**
     * 最小执行体探针：记录 start 调用并阻塞到测试放行（避免线程收口覆盖快照干扰断言）
     */
    private static class ProbeDefinition implements AutonomousAgentDefinition {

        private final CountDownLatch started = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);

        @Override
        public String agentKey() {
            return AGENT_KEY;
        }

        @Override
        public String displayName() {
            return "探针";
        }

        @Override
        public String skillCode() {
            return null;
        }

        @Override
        public void start(AgentSessionContext ctx, Map<String, Object> payload) throws Exception {
            started.countDown();
            release.await(5, TimeUnit.SECONDS);
        }
    }
}
