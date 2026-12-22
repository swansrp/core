package com.bidr.llm.usage;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Title: ModelCallContext
 * Description: 一次模型调用"替谁跑的"身份快照（M14 棒5）：会话标识 + agent 键 + 发起人。
 *
 * <p>字段全为 final：本对象会被发起线程交给落库线程读，可变就会读到改一半的值。
 * 三栏都允许为 null——直连小请求（拟标题、范围解析）没有会话身份，计量表按"有则填"留空，
 * 不拿空串冒充、也不按 anonymous 编一个。</p>
 *
 * <p>计费载体（2026-12-23，BILLING-PLAN §4.0）：新增 {@code billingUser}（模型请求体
 * {@code user} 字段，LiteLLM 落 end_user）与 {@code requestHeaders}（出站 HTTP 附加头，
 * 如 x-litellm-tags / x-litellm-spend-logs-metadata）。框架不解释这两个值的语义，
 * 只负责在 Raw 三腿请求时原样带回——header 名/值由业务侧（{@link ModelCallContextEnricher}）
 * 构造，避免共享框架持有业务协议常量。原 3 参构造保持向后兼容。</p>
 *
 * @author Sharp
 * @since 2026-10-13
 */
public final class ModelCallContext {

    private final String sessionId;
    private final String agentKey;
    private final String askedBy;
    private final String billingUser;
    private final Map<String, String> requestHeaders;

    public ModelCallContext(String sessionId, String agentKey, String askedBy) {
        this(sessionId, agentKey, askedBy, null, null);
    }

    public ModelCallContext(String sessionId, String agentKey, String askedBy,
                            String billingUser, Map<String, String> requestHeaders) {
        this.sessionId = sessionId;
        this.agentKey = agentKey;
        this.askedBy = askedBy;
        this.billingUser = billingUser;
        this.requestHeaders = (requestHeaders == null || requestHeaders.isEmpty())
                ? null : Collections.unmodifiableMap(new LinkedHashMap<>(requestHeaders));
    }

    public String getSessionId() {
        return sessionId;
    }

    public String getAgentKey() {
        return agentKey;
    }

    public String getAskedBy() {
        return askedBy;
    }

    /** 计费对象（模型请求体 user 字段）；null＝不带 */
    public String getBillingUser() {
        return billingUser;
    }

    /** 出站 HTTP 附加头（不可变；null/空＝不附加）；框架侧过滤保留头后附加 */
    public Map<String, String> getRequestHeaders() {
        return requestHeaders;
    }

    /**
     * 保留原三栏身份，附加/替换计费载体（in-flight 快照不可变，返回新对象）。
     * billingUser 与 requestHeaders 均空时返回 this（零变化）。
     */
    public ModelCallContext withBilling(String billingUser, Map<String, String> requestHeaders) {
        boolean noBilling = billingUser == null && (requestHeaders == null || requestHeaders.isEmpty());
        if (noBilling) {
            return this;
        }
        return new ModelCallContext(sessionId, agentKey, askedBy, billingUser, requestHeaders);
    }

    /** 三栏全空的上下文等价于"没有上下文"：调用方按此省掉一次 set，别让空对象盖掉真实值 */
    public boolean isEmpty() {
        return sessionId == null && agentKey == null && askedBy == null
                && billingUser == null && (requestHeaders == null || requestHeaders.isEmpty());
    }
}

