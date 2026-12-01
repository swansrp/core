package com.bidr.llm.provider;

import java.util.List;

/**
 * Title: OverriddenModelConfigProvider
 * Description: 页面级模型切换装饰器（2026-12 棒3）——把本次请求选定的模型名盖在 delegate 之上，
 * 其余配置（端点/密钥/超时/候选清单）全部透传 delegate。装配点取模型覆盖值的提交通道：
 * 会话模型覆盖控制键 {@code {prefix}{id}:model-override}（主通道，P-1 起）＋会话 payload 框架键
 * {@code modelName}（兼容面），命中候选白名单时用本装饰器包装框架 Provider 走
 * {@code LiveModelFactory} 的 override 重载，实现「同一进程、按会话选模型」：
 * <ul>
 *     <li>{@link #getModelName}：恒返回 override 模型名——流式主路径
 *     （RawSseStreamingChatModel 逐次 provider 现取）据此发请求；</li>
 *     <li>{@link #getConfigSignatureWithoutKey}：delegate 签名后追加 override 段——
 *     模型名本就在签名组成内（DbAware＝purpose|baseUrl|model|timeout；RawSse HTTP client
 *     sig＝base|model|timeout|idle|key；同步腿 RefreshableChatModel 以 configSignature 组
 *     cacheKey），装饰器不假设 delegate 签名格式，追加段保证「不同 override 必不同签、
 *     同 override 稳定同签」，client 缓存与热重建天然感知切换；</li>
 *     <li>其余方法全委托（含 {@link #listModelNames}——白名单不随本次选择变化）。</li>
 * </ul>
 * 有意不按 purposeType 区分：本装饰器只服务单次 build 装配点（当前仅 AGENT 用途），
 * 生死都在装配现场，不做跨用途语义。
 * <p>
 * 已知理论碰撞登记（2026-12 组①审查 P-6，备案不修）：delegate 签名自身含
 * {@code |model-override=} 标记（配置出含此字样的模型名，或装饰器套装饰器）时，
 * 可构造出不同 (delegate, override) 对同签；后果仅是 RefreshableChatModel/RawSse
 * client 缓存错配复用（构造读 provider 方法直取，不发请求解析签名），现实触发需配置级巧合。
 * 追加段方案对任意业务自实现 Provider 的鲁棒性取舍维持现状。
 *
 * @author Sharp
 * @since 2026/12/1
 */
public class OverriddenModelConfigProvider implements ModelConfigProvider {

    private final ModelConfigProvider delegate;
    private final String modelName;

    public OverriddenModelConfigProvider(ModelConfigProvider delegate, String modelName) {
        this.delegate = delegate;
        this.modelName = modelName;
    }

    @Override
    public String getBaseUrl(String purposeType) {
        return delegate.getBaseUrl(purposeType);
    }

    @Override
    public String getApiKey(String purposeType, Long userId) {
        return delegate.getApiKey(purposeType, userId);
    }

    /** override 面：恒返回本次选定的模型名（不问用途，见类注） */
    @Override
    public String getModelName(String purposeType) {
        return modelName;
    }

    @Override
    public long getTimeoutSeconds(String purposeType) {
        return delegate.getTimeoutSeconds(purposeType);
    }

    /** delegate 签名＋{@code |model-override=<选定模型>}：见类注「签名感知」 */
    @Override
    public String getConfigSignatureWithoutKey(String purposeType) {
        return delegate.getConfigSignatureWithoutKey(purposeType) + "|model-override=" + modelName;
    }

    /** 透传 delegate：候选清单是配置面，不随本次选择变化 */
    @Override
    public List<String> listModelNames(String purposeType) {
        return delegate.listModelNames(purposeType);
    }
}
