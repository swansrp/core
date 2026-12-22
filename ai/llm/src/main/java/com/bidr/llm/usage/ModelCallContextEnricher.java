package com.bidr.llm.usage;

/**
 * 模型调用上下文富化器 SPI（业务侧实现，可选 Bean）。
 *
 * <p>框架在 agent 会话起跑（{@code AbstractToolLoopAgent.start}）把身份锚点
 * {@link ModelCallContext}（session/agent/askedBy）写入线程前，若容器中存在本接口 Bean，
 * 则先经其补充计费载体（billingUser / 出站请求头）再落线程——Raw 同步/视觉/流式三腿
 * 调用时读取该上下文，把 body.user 与附加头原样带给网关。</p>
 *
 * <p>为什么是 SPI 而不是框架内置：header 名/值（如 x-litellm-tags、billing_user 命名规则）
 * 属于业务协议，框架不持有任何业务常量；业务实现本口即可，缺席时框架行为与旧版逐字节一致。</p>
 *
 * @author Sharp
 * @since 2026-12-23
 */
public interface ModelCallContextEnricher {

    /**
     * 富化身份快照（可为 null；实现必须容错并返回非破坏性的新对象，异常由框架兜底按原样继续）。
     *
     * @param identity 框架给出的原始身份（session/agent/askedBy，可能为 null）
     * @return 补充了 billingUser / requestHeaders 的新上下文；无补充能力可原样返回入参
     */
    ModelCallContext enrich(ModelCallContext identity);
}