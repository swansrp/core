package com.bidr.llm.agent;

import com.bidr.llm.agent.session.AgentSessionContext;
import com.bidr.llm.model.LiveModelFactory;
import com.bidr.llm.model.StreamingProgressChatModel;
import com.bidr.llm.provider.DbAwareModelConfigProvider;
import com.bidr.llm.provider.ModelConfigProvider;
import com.bidr.llm.provider.OverriddenModelConfigProvider;
import dev.langchain4j.model.chat.ChatModel;
import lombok.extern.slf4j.Slf4j;
import org.springframework.util.StringUtils;

import java.util.LinkedHashSet;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Title: AgentLiveModels
 * Description: Agent 会话的流式进度模型装配点——把各业务 agent 同构的 buildLiveModel
 * 归一进框架（原先在 DocWriterAgent/LogReportAgent 各抄一份）：思考/应答状态行、
 * 等待心跳与流式降级提示走 {@link AgentSessionContext#pushLive}（前端实时思考块逐秒刷新），
 * 其余过程行（轮末思考归档等）走 {@link AgentSessionContext#log}（事件流留痕）。
 * 行分流判据＝{@link StreamingProgressChatModel#isLiveStatusLine}（与发射端同源）；
 * 工厂或框架 Provider 缺席时回落调用方同步模型，行为与未接线一致。
 * <p>
 * 页面级模型切换（2026-12）：会话请求的模型名命中候选白名单
 * （{@code provider.listModelNames(AGENT)} ∪ 当前生效模型）时，
 * 经 {@link OverriddenModelConfigProvider} 包装走工厂 override 重载——本次会话用选定模型；
 * 未命中（清单未配/非法值/框架 Provider 缺席）照旧装配并在事件流记一行回落说明
 * （forSession 在 run 线程内执行，{@code ctx.log} 是事件流合法记录点）。业务 payload 键
 * 不受影响：{@code modelName} 是框架自有键，业务定义 {@code model(state,ctx,payload)} 钩子零改动。
 * </p>
 * <p>
 * 请求值来源优先级（组① P-1 修复后）：会话<b>模型覆盖控制键</b>（{@code ctx.readModelOverride()}，
 * resume/deferred 切换经 {@code store.saveModelOverride} 落键，与状态快照解耦、不被 run 线程
 * 陈旧快照整份回写吞掉）＞ 启动 payload 框架键 {@code modelName}（兼容面：历史快照与
 * resumeTerminal 全量合并通路）＞ 无覆盖。两档取值都过同一把白名单尺——控制键上的旧值被
 * 候选清单摘除后同样按未命中回落并记事件流。
 * </p>
 *
 * @author Sharp
 * @since 2026/10/16
 */
@Slf4j
public final class AgentLiveModels {

    /** 框架自有 payload 键：本次会话请求使用的模型名（空白＝未选，忽略；业务键名空间不受影响） */
    public static final String PAYLOAD_KEY_MODEL_NAME = "modelName";

    private AgentLiveModels() {
    }

    /**
     * @param factory            LiveModelFactory（ObjectProvider.getIfAvailable() 直传，允许 null）
     * @param ctx                agent 会话上下文（live 替换通道与事件流都在其上）
     * @param noProviderFallback 工厂/Provider 缺席时的同步模型回落（懒求值，通常是原 chatModel——
     *                           回落侧可能带「未配置模型即抛」语义，不能在已接线时被提前触发）
     */
    public static ChatModel forSession(LiveModelFactory factory, AgentSessionContext ctx,
            Supplier<ChatModel> noProviderFallback) {
        if (factory == null) {
            return noProviderFallback.get();
        }
        // 请求值取值优先级（P-1）：模型覆盖控制键 > 启动 payload 框架键 > 无覆盖；
        // 取到的单一值再过同一把白名单尺（控制键旧值被清单摘除＝未命中回落，见下）
        String requested = ctx.readModelOverride();
        if (requested == null) {
            requested = requestedModelName(ctx.getPayload());
        }
        ModelConfigProvider provider = factory.getProvider();
        if (provider != null && requested != null) {
            String allowed = resolveWhitelisted(provider, requested);
            if (allowed != null) {
                return factory.build(DbAwareModelConfigProvider.PURPOSE_AGENT,
                        new OverriddenModelConfigProvider(provider, allowed),
                        liveSink(ctx), noProviderFallback, null);
            }
            ctx.log("请求的模型 " + requested + " 不在候选清单，已回落生效默认模型 "
                    + currentModelName(provider));
        }
        return factory.build(DbAwareModelConfigProvider.PURPOSE_AGENT, liveSink(ctx),
                noProviderFallback, null);
    }

    /** live 分流回调（思考/应答状态行走 pushLive，归档行走事件流）——两条装配路径共用一份 */
    private static java.util.function.Consumer<String> liveSink(AgentSessionContext ctx) {
        return line -> {
            if (StreamingProgressChatModel.isLiveStatusLine(line)) {
                ctx.pushLive(line);
            } else {
                ctx.log(line);
            }
        };
    }

    /**
     * 会话当前生效模型（只读查询口径，status 端点用）：与 {@link #forSession} 的取值优先级一致——
     * 模型覆盖控制键 ＞ 启动 payload 框架键 {@code modelName} ＞ 当前生效默认模型。
     * 唯一请求值再过同一把白名单尺（未命中回落默认，不回落到次档 payload 键——与装配单值取值一致）。
     * Provider 缺席（框架未接线/模块裁剪）时返回空串，与 {@code /web/api/agent/model} 口径一致，不做猜测。
     *
     * @param provider 模型配置提供者（可为 null）
     * @param override 模型覆盖控制键值（可为 null/空白）
     * @param payload  会话启动 payload 快照（可为 null）
     * @return 生效模型名；无法解析时返回空串
     */
    public static String effectiveModelName(ModelConfigProvider provider, String override,
                                           Map<String, Object> payload) {
        if (provider == null) {
            return "";
        }
        String requested = StringUtils.hasText(override) ? override.trim() : requestedModelName(payload);
        if (requested != null) {
            String allowed = resolveWhitelisted(provider, requested);
            if (allowed != null) {
                return allowed;
            }
        }
        return currentModelName(provider);
    }

    /** payload 里的框架键取值：String 且非空白才有效（去空白返回；其余类型/缺席＝未选返回 null） */
    public static String requestedModelName(Map<String, Object> payload) {
        if (payload == null) {
            return null;
        }
        Object raw = payload.get(PAYLOAD_KEY_MODEL_NAME);
        if (!(raw instanceof String) || !StringUtils.hasText((String) raw)) {
            return null;
        }
        return ((String) raw).trim();
    }

    /**
     * 候选白名单裁决（forSession 装配与 resume 普通恢复共用同一把尺）：
     * {@code requested} ∈ {@code listModelNames(AGENT) ∪ getModelName(AGENT)} 才放行。
     * Provider 缺席、清单未配导致当前生效模型为空、provider 读取抛错——一律不放行
     * （框架增强不阻断主链路，调用方按未命中回落/仅记日志）。
     *
     * @return 放行时返回 trim 后的模型名；不放行返回 null
     */
    public static String resolveWhitelisted(ModelConfigProvider provider, String requested) {
        if (provider == null || !StringUtils.hasText(requested)) {
            return null;
        }
        try {
            LinkedHashSet<String> whitelist = new LinkedHashSet<>();
            for (String candidate : provider.listModelNames(DbAwareModelConfigProvider.PURPOSE_AGENT)) {
                if (StringUtils.hasText(candidate)) {
                    whitelist.add(candidate.trim());
                }
            }
            String current = currentModelName(provider);
            if (StringUtils.hasText(current)) {
                whitelist.add(current);
            }
            return whitelist.contains(requested) ? requested : null;
        } catch (Exception e) {
            log.warn("候选模型白名单读取失败，按未命中处理: requested={}, error={}", requested, e.getMessage());
            return null;
        }
    }

    /** 当前生效模型名（读失败回空串——只用于日志与白名单并入，不再二次猜测） */
    private static String currentModelName(ModelConfigProvider provider) {
        try {
            String model = provider.getModelName(DbAwareModelConfigProvider.PURPOSE_AGENT);
            return model == null ? "" : model.trim();
        } catch (Exception e) {
            return "";
        }
    }
}
