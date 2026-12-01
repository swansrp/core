package com.bidr.llm.agent.session;

import com.bidr.llm.agent.AutonomousAgentDefinition;
import com.bidr.llm.flow.StaticObjectProvider;
import com.bidr.llm.provider.StubModelConfigProvider;
import org.junit.After;
import org.junit.Test;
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
 * 棒3 追加（页面级模型切换）：普通暂停恢复对框架键 modelName 单键放行——
 * 白名单命中 ⇒ 键覆盖进会话参数快照（sticky）；未命中/Provider 缺席 ⇒ 仅记日志不更新；
 * 其余键维持「普通恢复忽略」（PAUSED-only 语义不回归）。
 *
 * @author Sharp
 * @since 2026/11/17
 */
public class AgentSessionPayloadMergeTest {

    private static final String AGENT_KEY = "probe";

    private final InMemoryAgentSessionStore store = new InMemoryAgentSessionStore();

    /** 探针执行体：阻塞到 release（保持会话在跑，避免收口写快照干扰 payload 断言） */
    private final ProbeDefinition probe = new ProbeDefinition();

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

    // ------------------------------------ 棒3：普通恢复放行框架键 modelName（sticky）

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
    public void plainResumeMergesWhitelistedModelNameIntoPayload() throws Exception {
        AgentSessionService service = whitelistedService();
        String sessionId = startedPausedSession(service);
        assertNull("暂停恢复前无框架键", store.getState(sessionId).getPayload().get("modelName"));

        Map<String, Object> patch = new HashMap<>();
        patch.put("modelName", " m-b ");
        service.resume(sessionId, null, patch);

        assertEquals("白名单命中 ⇒ 键覆盖进会话参数快照（sticky：此后执行装配与终态续跑据此生效）",
                "m-b", store.getState(sessionId).getPayload().get("modelName"));
        assertEquals("业务键原样保留", "生成今天的监理日志",
                store.getState(sessionId).getPayload().get("instruction"));
    }

    @Test
    public void plainResumeWithUnknownModelNameDoesNotTouchPayload() throws Exception {
        AgentSessionService service = whitelistedService();
        String sessionId = startedPausedSession(service);

        Map<String, Object> patch = new HashMap<>();
        patch.put("modelName", "m-not-in-list");
        service.resume(sessionId, null, patch);

        assertNull("未命中 ⇒ 不更新（仅记日志）", store.getState(sessionId).getPayload().get("modelName"));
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

        assertNull("Provider 缺席＝校验不过，不更新", store.getState(sessionId).getPayload().get("modelName"));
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
