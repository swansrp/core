package com.bidr.llm.model;

import com.bidr.llm.config.LlmDefaultAutoConfiguration;
import com.bidr.llm.provider.ModelConfigProvider;
import dev.langchain4j.model.chat.ChatModel;

import java.net.Proxy;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Title: LiveModelFactory
 * Description: 流式进度模型装配工厂（llm 框架 Bean，经 {@link LlmDefaultAutoConfiguration} 装配）——
 * 「自建 SSE 流式客户端 + 同步回落」双通道模型的统一装配点，由原先散落在问数维护 / 资产生成
 * 两处业务服务的同构 buildLiveModel 归一而来（机制与配置一起进框架，业务侧只注入 live 回调）：
 * <ul>
 *     <li>Provider 存在：装配 {@link StreamingProgressChatModel}——流式帧经 live 回调推送；
 *     网关不支持 stream/stream+tools 时首应答 token 前失败自动降级同步回落而非整链报错，
 *     同步路径失败抛网关真实 HTTP 错误（两端都不静默）；</li>
 *     <li>Provider 缺失：懒加载调用方回落模型（无流式进度）。回落经 Supplier 保懒求值——
 *     回落侧可能带「未配置模型即抛」语义，不能在 Provider 存在时被提前触发。</li>
 * </ul>
 * 代理/重试次数等装配口径随 Bean 构造固化（llm.proxy.* / llm.chat.max-attempts 同源），
 * 用途（独立超时/密钥口径）由每次 build 传入；AGENT 为当前唯一在用用途。
 * 思考强度旋钮：build 可携 thinkingBudget（思考 token 上限）——null/非正=最强（不携带参数），
 * 框架只暴露旋钮不内置语义，业务侧按 Agent 配置传值（机制进框架、语义留业务）。
 * live 帧率旋钮（M18 棒2）：liveIntervalMillis 随构造注入（agent 会话 SSE 链路 300ms 级，
 * 缺省 1000ms＝逐秒轮询口径），build 内 clamp [200,500]——太快要打爆推送通道、
 * 太慢失去 SSE 实时意义，区间外一律收敛进区间。
 *
 * @author Sharp
 * @since 2026/8/23
 */
public class LiveModelFactory {

    /** live 帧率缺省（ms）：逐秒推送的历史口径（轮询链路） */
    private static final long DEFAULT_LIVE_INTERVAL_MS = 1000;

    /** live 帧率下限（ms）：再快对推送通道与前端渲染都是纯浪费 */
    private static final long LIVE_INTERVAL_MIN_MS = 200;

    /** live 帧率上限（ms）：再慢与 2s 轮询无差别，SSE 链路失去意义 */
    private static final long LIVE_INTERVAL_MAX_MS = 500;

    private final ModelConfigProvider provider;
    private final boolean proxyEnable;
    private final String proxyHost;
    private final int proxyPort;
    private final int syncMaxAttempts;
    /** live 推流节流间隔（ms），build 时 clamp 进 [200,500] 后透传 */
    private final long liveIntervalMillis;

    public LiveModelFactory(ModelConfigProvider provider, boolean proxyEnable, String proxyHost,
            int proxyPort, int syncMaxAttempts) {
        this(provider, proxyEnable, proxyHost, proxyPort, syncMaxAttempts, DEFAULT_LIVE_INTERVAL_MS);
    }

    public LiveModelFactory(ModelConfigProvider provider, boolean proxyEnable, String proxyHost,
            int proxyPort, int syncMaxAttempts, long liveIntervalMillis) {
        this.provider = provider;
        this.proxyEnable = proxyEnable;
        this.proxyHost = proxyHost;
        this.proxyPort = proxyPort;
        this.syncMaxAttempts = syncMaxAttempts;
        this.liveIntervalMillis = liveIntervalMillis;
    }

    /**
     * 装配流式进度模型（思考强度最强：不携带 thinking_budget）
     *
     * @param purposeType        模型用途（如 DbAwareModelConfigProvider.PURPOSE_AGENT，独立超时口径）
     * @param live               流式帧回调（替换式全文/token 增量，语义由调用方定义）
     * @param noProviderFallback Provider 缺失时的同步模型回落（懒求值）
     */
    public ChatModel build(String purposeType, Consumer<String> live,
            Supplier<ChatModel> noProviderFallback) {
        return build(purposeType, live, noProviderFallback, null);
    }

    /**
     * 装配流式进度模型（携思考强度旋钮）
     *
     * @param thinkingBudget 思考 token 上限：null/非正=最强（模型默认全功率思考）；
     *                       正值写入请求体 thinking_budget 截断思考长尾。同步回落路径
     *                       （RefreshableChatModel 走库原生客户端，不支持自定义参数）不生效，
     *                       仅流式主路径生效
     */
    public ChatModel build(String purposeType, Consumer<String> live,
            Supplier<ChatModel> noProviderFallback, Integer thinkingBudget) {
        return build(purposeType, this.provider, live, noProviderFallback, thinkingBudget);
    }

    /**
     * 装配流式进度模型（override 重载，2026-12 页面级模型切换）：调用方传入包装后的
     * {@link ModelConfigProvider}（如 {@code OverriddenModelConfigProvider}——模型名盖在
     * 框架 Provider 之上，签名随模型变化 ⇒ 流式 client 缓存与同步腿 cacheKey 天然感知），
     * 其余装配（代理/重试/live 帧率/同步回落）与原路径完全同口径。
     * {@code overrideProvider} 为 null 时回落框架 Provider——本重载即原 build 的真实实现
     * （原 4 参形态委托本重载传 {@code this.provider}，行为逐字节不变）。
     */
    public ChatModel build(String purposeType, ModelConfigProvider overrideProvider, Consumer<String> live,
            Supplier<ChatModel> noProviderFallback, Integer thinkingBudget) {
        ModelConfigProvider effective = overrideProvider != null ? overrideProvider : this.provider;
        if (effective == null) {
            return noProviderFallback.get();
        }
        Proxy proxy = LlmDefaultAutoConfiguration.buildProxy(proxyEnable, proxyHost, proxyPort);
        RawSseStreamingChatModel streaming = new RawSseStreamingChatModel(effective, purposeType, proxy,
                thinkingBudget);
        ChatModel syncFallback = new RefreshableChatModel(
                effective, purposeType, syncMaxAttempts, proxy, () -> null);
        long interval = Math.max(LIVE_INTERVAL_MIN_MS, Math.min(LIVE_INTERVAL_MAX_MS, liveIntervalMillis));
        return new StreamingProgressChatModel(streaming, live,
                effective.getTimeoutSeconds(purposeType), syncFallback, true, interval);
    }

    /** 框架装配的 Provider（可为 null＝未装配）：会话装配点据此做候选白名单校验与 override 包装 */
    public ModelConfigProvider getProvider() {
        return provider;
    }
}
