package com.bidr.llm.agent.conversation;

/**
 * Title: AgentConversationRetentionProvider
 * Description: 对话保留天数 SPI（同 {@link com.bidr.llm.flow.FlowTraceRetentionProvider} 口径）——
 * 业务方按自己的系统参数注入（如 chatbi 的保存天数参数），无实现回落默认 10 天。
 *
 * <p>🔴 多实现按「认领制」路由（2026-11-27，台账 InkHub #79 教训）：同一运行时可能多个实现并存
 * （inkhub 业务全局窗口实现与 insight 问数实现就撞过）——存储服务按 @Order 次序取第一个
 * {@link #appliesTo} 认领该 agentCode 且给出合法天数的实现；实现请按自己的对话域收窄认领，
 * 通用实现缺省 {@code true} 即可（单实现部署零感知）。</p>
 *
 * @author Sharp
 * @since 2026/8/22
 */
public interface AgentConversationRetentionProvider {

    /**
     * 对话保留天数（天，&le;0 视为非法由存储服务回落默认值）
     */
    int retentionDays();

    /**
     * 是否认领该 agentCode 的对话（按统一注册中心 agentCode 归组的值，可能为 null）。
     * 缺省全部认领；有专属参数域的实现（如问数族）按前缀/等值收窄，认领外的让位别的实现。
     */
    default boolean appliesTo(String agentCode) {
        return true;
    }
}
