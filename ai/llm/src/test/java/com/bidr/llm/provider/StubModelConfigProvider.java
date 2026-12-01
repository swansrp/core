package com.bidr.llm.provider;

import java.util.Collections;
import java.util.List;

/**
 * Title: StubModelConfigProvider
 * Description: {@link ModelConfigProvider} 测试桩（棒3 页面级模型切换共用件）——
 * 接口全实现 fake 而非 Mockito mock：{@code listModelNames} 是 default 方法，
 * mock 未显式打桩时静默返回 null/空，白名单校验会假绿；全实现桩杜绝这类假绿。
 * 各 getter 返回构造注入的定值，签名与 DbAware 同组成（purpose|baseUrl|model|timeout）。
 *
 * @author Sharp
 * @since 2026/12/1
 */
public class StubModelConfigProvider implements ModelConfigProvider {

    private final String baseUrl;
    private final String apiKey;
    private final String modelName;
    private final long timeoutSeconds;
    private final List<String> modelNames;

    public StubModelConfigProvider(String modelName, List<String> modelNames) {
        this(modelName, modelNames, "http://stub-gateway/v1", "sk-stub-key", 120L);
    }

    public StubModelConfigProvider(String modelName, List<String> modelNames, String baseUrl,
                                   String apiKey, long timeoutSeconds) {
        this.modelName = modelName;
        this.modelNames = modelNames == null ? Collections.emptyList()
                : Collections.unmodifiableList(modelNames);
        this.baseUrl = baseUrl;
        this.apiKey = apiKey;
        this.timeoutSeconds = timeoutSeconds;
    }

    @Override
    public String getBaseUrl(String purposeType) {
        return baseUrl;
    }

    @Override
    public String getApiKey(String purposeType, Long userId) {
        return apiKey;
    }

    @Override
    public String getModelName(String purposeType) {
        return modelName;
    }

    @Override
    public long getTimeoutSeconds(String purposeType) {
        return timeoutSeconds;
    }

    @Override
    public String getConfigSignatureWithoutKey(String purposeType) {
        return purposeType + "|" + baseUrl + "|" + modelName + "|" + timeoutSeconds;
    }

    @Override
    public List<String> listModelNames(String purposeType) {
        return modelNames;
    }
}
