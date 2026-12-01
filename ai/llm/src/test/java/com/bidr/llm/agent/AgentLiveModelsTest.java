package com.bidr.llm.agent;

import com.bidr.llm.agent.session.AgentSessionContext;
import com.bidr.llm.model.LiveModelFactory;
import com.bidr.llm.model.StreamingProgressChatModel;
import com.bidr.llm.provider.ModelConfigProvider;
import com.bidr.llm.provider.OverriddenModelConfigProvider;
import com.bidr.llm.provider.StubModelConfigProvider;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.function.Consumer;

/**
 * AgentLiveModels 单测：live 状态行/归档行的分流判据与工厂缺席回落。
 * 分流词汇表是发射端（StreamingProgressChatModel.push）的镜像契约——
 * 若发射文案前缀变更而这里不改，live 会静默漏进事件流（实时思考块失效），本测试即守卫针。
 * 棒3 追加：payload 框架键 modelName 的白名单裁决面——命中走 override 包装、
 * 未命中照旧回落并记事件流、空白/Provider 缺席零行为变化。
 *
 * @author Sharp
 * @since 2026/10/16
 */
public class AgentLiveModelsTest {

    private final LiveModelFactory factory = Mockito.mock(LiveModelFactory.class);
    private final AgentSessionContext ctx = Mockito.mock(AgentSessionContext.class);
    private final ChatModel fallback = new SentinelModel();

    /** 白名单桩：清单 [m-a, m-b]＋当前生效 m-default */
    private final StubModelConfigProvider whitelistProvider =
            new StubModelConfigProvider("m-default", Arrays.asList("m-a", "m-b"));

    /** 打桩工厂持有 Provider：白名单用例共用 */
    private void givenFactoryBackedBy(ModelConfigProvider provider) {
        Mockito.when(factory.getProvider()).thenReturn(provider);
    }

    private void stubOverrideBuild() {
        Mockito.when(factory.build(Mockito.eq("AGENT"), Mockito.any(ModelConfigProvider.class),
                Mockito.any(), Mockito.any(), Mockito.isNull())).thenReturn(fallback);
    }

    private void stubPlainBuild() {
        Mockito.when(factory.build(Mockito.eq("AGENT"), Mockito.any(),
                Mockito.any(), Mockito.isNull())).thenReturn(fallback);
    }

    /** 从 override 重载 build(...) 参数里捕出装配用的 Provider */
    private ModelConfigProvider capturedOverrideProvider() {
        ArgumentCaptor<ModelConfigProvider> captor = ArgumentCaptor.forClass(ModelConfigProvider.class);
        Mockito.verify(factory).build(Mockito.eq("AGENT"), captor.capture(),
                Mockito.any(), Mockito.any(), Mockito.isNull());
        return captor.getValue();
    }

    private Map<String, Object> payloadWithModel(String modelName) {
        Map<String, Object> payload = new HashMap<>();
        if (modelName != null) {
            payload.put("modelName", modelName);
        }
        payload.put("instruction", "生成今天的监理日志");
        return payload;
    }

    /**
     * 哨兵假模型（Mock 纪律：lc4j 接口 fake 不 mock——default 方法走默认实现会假绿）：
     * 只作身份透传断言的占位件，被真正调用即失败。
     */
    private static final class SentinelModel implements ChatModel {

        @Override
        public ChatResponse doChat(ChatRequest request) {
            throw new IllegalStateException("哨兵模型不应被真正调用");
        }
    }

    /** 从 build(...) 参数里捕出 forSession 传入的 live 回调，逐行喂给它验分流 */
    @SuppressWarnings("unchecked")
    private Consumer<String> capturedSink() {
        ArgumentCaptor<Consumer<String>> sink = ArgumentCaptor.forClass(Consumer.class);
        Mockito.verify(factory).build(Mockito.eq("AGENT"), sink.capture(),
                Mockito.any(), Mockito.isNull());
        return sink.getValue();
    }

    @Test
    public void liveStatusLinesGoToPushLive() {
        Mockito.when(factory.build(Mockito.anyString(), Mockito.any(),
                Mockito.any(), Mockito.isNull())).thenReturn(fallback);

        ChatModel model = AgentLiveModels.forSession(factory, ctx, () -> fallback);

        Assert.assertSame("返回值透传 build 产物", fallback, model);
        capturedSink().accept("思考中·已思 12 字\n部分思考");
        capturedSink().accept("应答中·已收 8 字\n部分应答");
        capturedSink().accept("等待 LLM 流式响应… 已等 3s");
        capturedSink().accept("流式通道不可用，降级同步模型…");
        Mockito.verify(ctx, Mockito.times(4)).pushLive(Mockito.anyString());
        Mockito.verify(ctx, Mockito.never()).log(Mockito.anyString());
    }

    @Test
    public void archiveAndProcessLinesGoToEventLog() {
        Mockito.when(factory.build(Mockito.anyString(), Mockito.any(),
                Mockito.any(), Mockito.isNull())).thenReturn(fallback);

        AgentLiveModels.forSession(factory, ctx, () -> fallback);

        Consumer<String> sink = capturedSink();
        sink.accept("【LLM 思考归档】45 字\n全部思考");
        sink.accept("②");
        Mockito.verify(ctx, Mockito.times(2)).log(Mockito.anyString());
        Mockito.verify(ctx, Mockito.never()).pushLive(Mockito.anyString());
    }

    @Test
    public void nullFactoryFallsBackWithoutTouchingSession() {
        ChatModel model = AgentLiveModels.forSession(null, ctx, () -> fallback);

        Assert.assertSame("工厂缺席＝原同步模型", fallback, model);
        Mockito.verify(ctx, Mockito.never()).pushLive(Mockito.anyString());
        Mockito.verify(ctx, Mockito.never()).log(Mockito.anyString());
    }

    @Test
    public void liveLinePredicateIsTheRoutingVocabulary() {
        Assert.assertFalse(StreamingProgressChatModel.isLiveStatusLine(null));
        Assert.assertFalse("归档行走事件流，不是 live 状态行",
                StreamingProgressChatModel.isLiveStatusLine("【LLM 思考归档】5 字"));
        Assert.assertFalse(StreamingProgressChatModel.isLiveStatusLine("①"));
        Assert.assertTrue(StreamingProgressChatModel.isLiveStatusLine("思考中·已思 1 字"));
        Assert.assertTrue(StreamingProgressChatModel.isLiveStatusLine("应答中·已收 0 字…"));
        Assert.assertTrue(StreamingProgressChatModel.isLiveStatusLine("等待 LLM 流式响应…"));
        Assert.assertTrue(StreamingProgressChatModel.isLiveStatusLine("流式通道不可用，降级同步模型…"));
    }

    // ---------------------------------------------- 棒3：payload 框架键 modelName 白名单

    @Test
    public void whitelistedModelNameBuildsWithOverriddenProvider() {
        givenFactoryBackedBy(whitelistProvider);
        stubOverrideBuild();
        Mockito.when(ctx.getPayload()).thenReturn(payloadWithModel(" m-b "));

        ChatModel model = AgentLiveModels.forSession(factory, ctx, () -> fallback);

        Assert.assertSame("命中白名单＝返回 override 装配产物", fallback, model);
        ModelConfigProvider used = capturedOverrideProvider();
        Assert.assertTrue("必须经 OverriddenModelConfigProvider 包装",
                used instanceof OverriddenModelConfigProvider);
        Assert.assertEquals("包装后的生效模型＝请求值（trim 后）", "m-b", used.getModelName("AGENT"));
        Assert.assertEquals("候选清单仍透传底层 Provider（白名单是配置面）",
                whitelistProvider.listModelNames("AGENT"), used.listModelNames("AGENT"));
        Mockito.verify(ctx, Mockito.never()).log(Mockito.anyString());
    }

    @Test
    public void requestedModelEqualsCurrentDefaultAlsoCountsAsHit() {
        givenFactoryBackedBy(whitelistProvider);
        stubOverrideBuild();
        Mockito.when(ctx.getPayload()).thenReturn(payloadWithModel("m-default"));

        AgentLiveModels.forSession(factory, ctx, () -> fallback);

        Assert.assertEquals("白名单 ∪ 当前生效模型：与现值同名也是合法选择（走 override 装配）",
                "m-default", capturedOverrideProvider().getModelName("AGENT"));
    }

    @Test
    public void unknownModelNameFallsBackAndLogsToEventStream() {
        givenFactoryBackedBy(whitelistProvider);
        stubPlainBuild();
        Mockito.when(ctx.getPayload()).thenReturn(payloadWithModel("m-not-in-list"));

        ChatModel model = AgentLiveModels.forSession(factory, ctx, () -> fallback);

        Assert.assertSame("未命中＝照旧装配（回落生效默认模型）", fallback, model);
        Mockito.verify(factory).build(Mockito.eq("AGENT"), Mockito.any(),
                Mockito.any(), Mockito.isNull());
        Mockito.verify(factory, Mockito.never()).build(Mockito.anyString(),
                Mockito.any(ModelConfigProvider.class), Mockito.any(), Mockito.any(), Mockito.isNull());
        ArgumentCaptor<String> logged = ArgumentCaptor.forClass(String.class);
        Mockito.verify(ctx).log(logged.capture());
        Assert.assertTrue("回落说明进事件流（forSession 在 run 线程内，合法记录点）: " + logged.getValue(),
                logged.getValue().contains("m-not-in-list")
                        && logged.getValue().contains("不在候选清单")
                        && logged.getValue().contains("m-default"));
    }

    @Test
    public void blankOrMissingModelNameKeepsLegacyPath() {
        givenFactoryBackedBy(whitelistProvider);
        stubPlainBuild();

        Mockito.when(ctx.getPayload()).thenReturn(payloadWithModel("   "));
        Assert.assertSame(AgentLiveModels.forSession(factory, ctx, () -> fallback), fallback);
        Mockito.when(ctx.getPayload()).thenReturn(payloadWithModel(null));
        Assert.assertSame(AgentLiveModels.forSession(factory, ctx, () -> fallback), fallback);
        Mockito.when(ctx.getPayload()).thenReturn(null);
        Assert.assertSame(AgentLiveModels.forSession(factory, ctx, () -> fallback), fallback);

        Mockito.verify(factory, Mockito.times(3)).build(Mockito.eq("AGENT"), Mockito.any(),
                Mockito.any(), Mockito.isNull());
        Mockito.verify(factory, Mockito.never()).build(Mockito.anyString(),
                Mockito.any(ModelConfigProvider.class), Mockito.any(), Mockito.any(), Mockito.isNull());
        Mockito.verify(ctx, Mockito.never()).log(Mockito.anyString());
    }

    /** 框架 Provider 缺席（清单无从谈起）：带 modelName 也照旧装配，不抛不记日志 */
    @Test
    public void providerMissingInsideFactoryKeepsLegacyPathEvenWithModelName() {
        givenFactoryBackedBy(null);
        stubPlainBuild();
        Mockito.when(ctx.getPayload()).thenReturn(payloadWithModel("m-b"));

        ChatModel model = AgentLiveModels.forSession(factory, ctx, () -> fallback);

        Assert.assertSame("Provider 缺席＝白名单无从校验，照旧走原装配（回落调用方模型）", fallback, model);
        Mockito.verify(factory).build(Mockito.eq("AGENT"), Mockito.any(),
                Mockito.any(), Mockito.isNull());
        Mockito.verify(ctx, Mockito.never()).log(Mockito.anyString());
    }

    /** Provider 读取抛错（业务自实现 provider 故障）：白名单裁决按未命中回落，不阻断起跑 */
    @Test
    public void providerThrowingOnWhitelistReadFallsBack() {
        ModelConfigProvider boom = new StubModelConfigProvider("m-default", Arrays.asList("m-a")) {
            @Override
            public java.util.List<String> listModelNames(String purposeType) {
                throw new IllegalStateException("simulated: 白名单读取失败");
            }
        };
        givenFactoryBackedBy(boom);
        stubPlainBuild();
        Mockito.when(ctx.getPayload()).thenReturn(payloadWithModel("m-a"));

        ChatModel model = AgentLiveModels.forSession(factory, ctx, () -> fallback);

        Assert.assertSame("白名单读取异常＝按未命中回落，不阻断", fallback, model);
        Mockito.verify(ctx).log(Mockito.contains("不在候选清单"));
    }

    // ---------------- 组① P-1 修复：模型覆盖控制键优先级（控制键 > payload 框架键）

    /** 控制键在位时压过 payload 框架键（sticky 主通道：resume 写键，payload 键只剩兼容面） */
    @Test
    public void 控制键覆盖压过payload框架键() {
        givenFactoryBackedBy(whitelistProvider);
        stubOverrideBuild();
        Mockito.when(ctx.readModelOverride()).thenReturn("m-b");
        Mockito.when(ctx.getPayload()).thenReturn(payloadWithModel("m-a"));

        ChatModel model = AgentLiveModels.forSession(factory, ctx, () -> fallback);

        Assert.assertSame(fallback, model);
        Assert.assertEquals("取值优先级：控制键最高，payload 键在位也不改变选择", "m-b",
                capturedOverrideProvider().getModelName("AGENT"));
        Mockito.verify(ctx, Mockito.never()).log(Mockito.anyString());
    }

    /** 控制键旧值被候选清单摘除＝按未命中回落默认并记事件流（不回落到 payload 键——取值是单值非逐档尝试） */
    @Test
    public void 控制键值非法回落默认并记事件流() {
        givenFactoryBackedBy(whitelistProvider);
        stubPlainBuild();
        Mockito.when(ctx.readModelOverride()).thenReturn("m-not-in-list");
        Mockito.when(ctx.getPayload()).thenReturn(payloadWithModel("m-a"));

        ChatModel model = AgentLiveModels.forSession(factory, ctx, () -> fallback);

        Assert.assertSame("控制键值未命中白名单＝回落生效默认模型", fallback, model);
        Mockito.verify(factory).build(Mockito.eq("AGENT"), Mockito.any(),
                Mockito.any(), Mockito.isNull());
        Mockito.verify(factory, Mockito.never()).build(Mockito.anyString(),
                Mockito.any(ModelConfigProvider.class), Mockito.any(), Mockito.any(), Mockito.isNull());
        ArgumentCaptor<String> logged = ArgumentCaptor.forClass(String.class);
        Mockito.verify(ctx).log(logged.capture());
        Assert.assertTrue("回落说明进事件流（含被摘除的控制键值与默认模型）: " + logged.getValue(),
                logged.getValue().contains("m-not-in-list")
                        && logged.getValue().contains("不在候选清单")
                        && logged.getValue().contains("m-default"));
    }
}
