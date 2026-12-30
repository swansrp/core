package com.bidr.llm.agent.session;

import com.bidr.llm.agent.AutonomousAgentDefinition;
import com.bidr.llm.flow.StaticObjectProvider;
import com.bidr.llm.provider.StubModelConfigProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Before;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Title: AgentSessionEffectiveModelTest
 * Description: status 只读暴露 {@code effectiveModel}（#168）单测：
 * 取值优先级与 run 装配同序——模型覆盖控制键 ＞ payload 框架键 {@code modelName} ＞ 当前生效默认模型，
 * 并过同一把白名单尺（未命中回落默认，不回落到次档 payload 键）。
 * 全部用例用 {@code startPaused=true} 建会话：钉住「无需起 run，status 就能返回 effective model」；
 * 其中 override-only 用例对应 PAUSED 切换只写独立 {@code model-override} 键、不写
 * {@code state.payload.modelName} 的边界（#166 拍板④·#168）。
 *
 * @author Sharp
 * @since 2026/12/30
 */
public class AgentSessionEffectiveModelTest {

    private static final String AGENT_KEY = "probe";

    private final InMemoryAgentSessionStore store = new InMemoryAgentSessionStore();

    /** 探针执行体：status 用例全程不应起 run（被调用即失败） */
    private final NoRunDefinition definition = new NoRunDefinition();

    private AgentSessionService service;

    @Before
    public void setUp() {
        service = serviceWithProvider(new StubModelConfigProvider("m-default",
                Arrays.asList("m-a", "m-b")));
    }

    /** 框架 Provider 在位（清单 [m-a, m-b]、当前默认 m-default）的七参构造服务 */
    private AgentSessionService serviceWithProvider(StubModelConfigProvider provider) {
        return new AgentSessionService(store, Collections.singletonList(definition),
                new StaticObjectProvider<>(null), new StaticObjectProvider<>(null),
                new StaticObjectProvider<>(null), new StaticObjectProvider<>(null),
                new StaticObjectProvider<>(provider));
    }

    private static Map<String, Object> payload(String modelName) {
        Map<String, Object> payload = new HashMap<>();
        payload.put("instruction", "生成今天的监理日志");
        if (modelName != null) {
            payload.put("modelName", modelName);
        }
        return payload;
    }

    /** 建后未起跑会话（PAUSED，无 run 线程）：status 即可解析生效模型 */
    private String startPaused(AgentSessionService target, Map<String, Object> payload) {
        AgentSessionState state = target.start(AGENT_KEY, payload, "alice", null, true);
        assertEquals("建后未起跑：快照应为 PAUSED", AgentSessionState.PAUSED, state.getStatus());
        assertEquals("startPaused 不应起 run 线程", 0, definition.startCalls.get());
        return state.getSessionId();
    }

    @Test
    public void payloadModelNameExposedByStatusWithoutRun() throws Exception {
        String sessionId = startPaused(service, payload("m-a"));

        AgentSessionState status = service.status(sessionId);

        assertEquals("payload.modelName 生效（无需起 run）", "m-a", status.getEffectiveModel());
        assertEquals("status 只读：payload 快照原样", "m-a", status.getPayload().get("modelName"));
        assertNull("只读查询不得回写存储对象（InMemory 按引用直存）",
                store.getState(sessionId).getEffectiveModel());
        assertEquals("status 用例全程未起 run", 0, definition.startCalls.get());
        String json = new ObjectMapper().writeValueAsString(status);
        assertTrue("status JSON 输出 effectiveModel 字段", json.contains("\"effectiveModel\":\"m-a\""));
        assertTrue("既有 status 字段保持", json.contains("\"status\":\"PAUSED\""));
    }

    @Test
    public void overrideControlKeyTakesPrecedenceOverPayloadModelName() {
        String sessionId = startPaused(service, payload("m-a"));
        // 模拟 PAUSED 切换：只写独立 model-override 控制键，不改 state.payload.modelName
        store.saveModelOverride(sessionId, "m-b");
        assertEquals("前提：payload.modelName 保持原值",
                "m-a", store.getState(sessionId).getPayload().get("modelName"));

        AgentSessionState status = service.status(sessionId);

        assertEquals("override 控制键优先于 payload.modelName", "m-b", status.getEffectiveModel());
        assertEquals("payload.modelName 不被查询改写",
                "m-a", status.getPayload().get("modelName"));
    }

    @Test
    public void pausedOverrideOnlyWithoutPayloadModelNameReturnsEffectiveModel() {
        String sessionId = startPaused(service, payload(null));
        assertFalse("前提：payload 无 modelName 键",
                store.getState(sessionId).getPayload().containsKey("modelName"));
        store.saveModelOverride(sessionId, "m-b");

        AgentSessionState status = service.status(sessionId);

        assertEquals("PAUSED 状态保持", AgentSessionState.PAUSED, status.getStatus());
        assertEquals("PAUSED 仅控制键有值也返回生效模型", "m-b", status.getEffectiveModel());
        assertFalse("只读查询不回落写 payload（写入语义零改动）",
                status.getPayload().containsKey("modelName"));
    }

    @Test
    public void defaultModelWhenNeitherOverrideNorPayloadModelName() {
        String sessionId = startPaused(service, payload(null));

        AgentSessionState status = service.status(sessionId);

        assertEquals("都无时回落当前生效默认模型", "m-default", status.getEffectiveModel());
    }

    @Test
    public void unknownOverrideFallsBackToDefaultNotPayload() {
        String sessionId = startPaused(service, payload("m-a"));
        store.saveModelOverride(sessionId, "m-not-in-list");

        AgentSessionState status = service.status(sessionId);

        assertEquals("白名单未命中回落默认（与 run 装配单值取值一致，不回落到 payload）",
                "m-default", status.getEffectiveModel());
    }

    @Test
    public void providerAbsentReturnsEmptyString() {
        AgentSessionService noProvider = new AgentSessionService(store, Collections.singletonList(definition),
                new StaticObjectProvider<>(null), new StaticObjectProvider<>(null),
                new StaticObjectProvider<>(null));
        String sessionId = startPaused(noProvider, payload("m-a"));

        AgentSessionState status = noProvider.status(sessionId);

        assertEquals("Provider 缺席不猜测：返回空串（与 /model 口径一致）", "", status.getEffectiveModel());
    }

    /** 不执行的探针定义：被起 run 即失败（status 用例不应触发执行体） */
    private static class NoRunDefinition implements AutonomousAgentDefinition {

        private final AtomicInteger startCalls = new AtomicInteger();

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
        public void start(AgentSessionContext ctx, Map<String, Object> payload) {
            startCalls.incrementAndGet();
            throw new IllegalStateException("status 查询不应起 run");
        }
    }
}
