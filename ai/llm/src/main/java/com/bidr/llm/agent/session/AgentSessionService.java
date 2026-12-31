package com.bidr.llm.agent.session;

import com.bidr.kernel.exception.ServiceException;
import com.bidr.llm.agent.AbstractToolLoopAgent;
import com.bidr.llm.agent.AgentLiveModels;
import com.bidr.llm.agent.AutonomousAgentDefinition;
import com.bidr.llm.agent.DetachPolicy;
import com.bidr.llm.agent.SessionThreadReducer;
import com.bidr.llm.agent.ToolAgentRunner;
import com.bidr.llm.agent.conversation.AgentConversationService;
import com.bidr.llm.agent.file.FileRef;
import com.bidr.llm.agent.sandbox.AgentSandbox;
import com.bidr.llm.provider.ModelConfigProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.util.StringUtils;

import java.util.*;
import java.util.concurrent.*;

/**
 * Title: AgentSessionService
 * Description: 自主 agent 会话生命周期——注册表（AutonomousAgentDefinition 封闭集）+ start/pause/resume/stop/status/events：
 * <ul>
 *     <li>start：独立 run 线程执行业务定义（会话线程即停止中断的属主句柄），daemon 心跳任务
 *         每 20s 刷新（RUNNING/PAUSED 期间）；</li>
 *     <li>stop：停止键（跨实例轮询生效）+ 本实例线程 interrupt（加速收口）双通道；</li>
 *     <li>status：查询侧失联判定——非终态且心跳超 {@link #ORPHAN_HEARTBEAT_MILLIS} 改写 STOPPED
 *         （执行实例宕机后的兜底收口）；同时刷新前端活跃时间（轮询即存活信号）；</li>
 *     <li>断开即停（省 token）：STOP_ON_DETACH 策略的会话，前端活跃信号消失超
 *         {@link #DETACH_STOP_MILLIS} 由心跳任务自动停止；KEEP_RUNNING 后台继续可重连；</li>
 *     <li>pause/resume：改 store 控制键并同步状态与事件（前端状态条即时可见）；
 *         run 线程在下一个检查点（工具循环轮头）感知阻塞/继续。</li>
 * </ul>
 * 会话并发量小（管理端操作），run 线程与心跳任务均轻量自管
 *
 * @author Sharp
 * @since 2026/8/20
 */
@Slf4j
@Service
public class AgentSessionService {

    /** 心跳周期（秒） */
    private static final long HEARTBEAT_SECONDS = 20;

    /** 失联判定阈值（毫秒）：非终态会话心跳超时即视为执行实例宕机 */
    private static final long ORPHAN_HEARTBEAT_MILLIS = 180_000;

    /** 前端断开判定阈值（毫秒）：活跃信号（status 轮询）消失超此时长，STOP_ON_DETACH 会话自动停止；
     *  需大于轮询周期与重连耗时留足余量，避免短暂网络抖动误停 */
    private static final long DETACH_STOP_MILLIS = 60_000;

    /** 建后未起跑的兜底超时（毫秒）：startPaused 会话等素材上传，超时仍未 resume 即自动收口
     *  （防页面关闭后留下永不执行的暂停会话；正常上传秒级完成，10 分钟足够大文件慢网） */
    private static final long DEFERRED_START_TIMEOUT_MILLIS = 10 * 60_000L;

    private final AgentSessionStore store;
    private final Map<String, AutonomousAgentDefinition> definitions = new LinkedHashMap<>();
    private final Map<String, Thread> runThreads = new ConcurrentHashMap<>();

    /** 自动停止原因（断开即停等）：心跳任务写入，run 线程收口时消费替换默认中断文案 */
    private final Map<String, String> autoStopReasons = new ConcurrentHashMap<>();

    /** 建后未起跑会话（{@code startPaused=true}）：run 线程延迟到 resume 才创建，
     *  期间附件上传事件先落事件流 ⇒ 首轮提示词天然含附件（无"上传晚于首轮"竞态） */
    private final Map<String, DeferredStart> deferredStarts = new ConcurrentHashMap<>();

    /** 建后未起跑会话的心跳守卫：refreshHeartbeat（断开即停＋存活轻键）＋超时收口，resume/stop 时取消 */
    private final Map<String, ScheduledFuture<?>> deferredGuards = new ConcurrentHashMap<>();

    /** 延迟起跑快照（definition/state/payload 在 resume 时补起 run 线程所需） */
    private record DeferredStart(AutonomousAgentDefinition definition, AgentSessionState state,
                                 Map<String, Object> payload) {
    }

    /** 通用历史对话存储（会话收口自动落单轮对话；可为空=不落盘） */
    private final ObjectProvider<AgentConversationService> conversationProvider;

    /** SSE 推送通道（M18 棒2；可为空=未装配，行为与改前一致） */
    private final AgentSessionStreamHub streamHub;

    /** Agent 会话沙箱端口（Cube 清扫对齐棒3；可为空=沙箱能力未启用，终态钩子静默跳过） */
    private final AgentSandbox sandbox;

    /** 会话宿主上下文贡献者（可选装配；provider 为 null/bean 缺席/多 bean 均按「无贡献」处理，
     *  行为与改前一致）。只在 start 的请求线程消费——ThreadLocal 归属信息只在那一刻可见 */
    private final ObjectProvider<SessionContextContributor> sessionContextContributorProvider;

    /** 模型配置提供者（可选装配，2026-12 页面级模型切换）：resume 普通恢复放行框架键 modelName 的
     *  候选白名单校验用；bean 缺席＝校验不过（仅记 info，不阻断恢复，行为与未配清单一致） */
    private final ObjectProvider<ModelConfigProvider> modelConfigProviderProvider;

    private final ScheduledExecutorService heartbeatExecutor =
            Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "agent-session-heartbeat");
                thread.setDaemon(true);
                return thread;
            });

    public AgentSessionService(AgentSessionStore store, List<AutonomousAgentDefinition> definitionList,
                               ObjectProvider<AgentConversationService> conversationProvider) {
        this(store, definitionList, conversationProvider, null, null, null);
    }

    /**
     * 五参构造器（M18 棒2 既有形态）：保留给直接 new 的测试与旧装配点——
     * 无宿主上下文贡献者，行为与改前一致，委托给六参构造器时 contributor 传 null
     */
    public AgentSessionService(AgentSessionStore store, List<AutonomousAgentDefinition> definitionList,
                               ObjectProvider<AgentConversationService> conversationProvider,
                               ObjectProvider<AgentSessionStreamHub> streamHubProvider,
                               ObjectProvider<AgentSandbox> sandboxProvider) {
        this(store, definitionList, conversationProvider, streamHubProvider, sandboxProvider, null);
    }

    /**
     * 六参构造器（M18 棒2 既有形态）：保留给直接 new 的测试与旧装配点——
     * 模型配置提供者缺席（resume 放行的框架键 modelName 白名单按不过处理，仅记日志）
     */
    public AgentSessionService(AgentSessionStore store, List<AutonomousAgentDefinition> definitionList,
                               ObjectProvider<AgentConversationService> conversationProvider,
                               ObjectProvider<AgentSessionStreamHub> streamHubProvider,
                               ObjectProvider<AgentSandbox> sandboxProvider,
                               ObjectProvider<SessionContextContributor> sessionContextContributorProvider) {
        this(store, definitionList, conversationProvider, streamHubProvider, sandboxProvider,
                sessionContextContributorProvider, null);
    }

    @Autowired
    public AgentSessionService(AgentSessionStore store, List<AutonomousAgentDefinition> definitionList,
                               ObjectProvider<AgentConversationService> conversationProvider,
                               ObjectProvider<AgentSessionStreamHub> streamHubProvider,
                               ObjectProvider<AgentSandbox> sandboxProvider,
                               ObjectProvider<SessionContextContributor> sessionContextContributorProvider,
                               ObjectProvider<ModelConfigProvider> modelConfigProviderProvider) {
        this.store = store;
        this.conversationProvider = conversationProvider;
        this.streamHub = streamHubProvider == null ? null : streamHubProvider.getIfAvailable();
        this.sandbox = sandboxProvider == null ? null : sandboxProvider.getIfAvailable();
        this.sessionContextContributorProvider = sessionContextContributorProvider;
        this.modelConfigProviderProvider = modelConfigProviderProvider;
        for (AutonomousAgentDefinition definition : definitionList) {
            AutonomousAgentDefinition existed = definitions.put(definition.agentKey(), definition);
            if (existed != null) {
                throw new IllegalStateException("agentKey 重复注册: " + definition.agentKey()
                        + "（" + existed.getClass().getName() + " 与 " + definition.getClass().getName() + "）");
            }
        }
    }

    /**
     * 采集会话宿主上下文（<b>必须在 start 的请求线程调用</b>）：SpaceContext/AccountContext 等
     * 归属信息是 ThreadLocal，run 线程另起后读不到，故在会话快照落库前抓一份。
     * <p>
     * 容错口径＝「宿主上下文是增强信息，任何环节出问题都不阻断起会话」：
     * 贡献者缺席（含未装配、provider 为 null）、容器内多个实现（无唯一贡献者）、
     * {@link SessionContextContributor#contribute()} 抛异常，一律 warn 后返回空 map。
     */
    private Map<String, Object> resolveSessionContext() {
        if (sessionContextContributorProvider == null) {
            return Collections.emptyMap();
        }
        SessionContextContributor contributor;
        try {
            // getIfUnique：零个 bean 返回 null；多个 bean 抛 NoUniqueBeanDefinitionException——
            // 在此吞掉，避免「多实现」把起会话甚至应用启动判失败
            contributor = sessionContextContributorProvider.getIfUnique();
        } catch (Exception e) {
            log.warn("会话上下文贡献者不唯一或解析失败（按无上下文处理）: {}", e.getMessage());
            return Collections.emptyMap();
        }
        if (contributor == null) {
            return Collections.emptyMap();
        }
        try {
            Map<String, Object> contributed = contributor.contribute();
            if (contributed == null || contributed.isEmpty()) {
                return Collections.emptyMap();
            }
            // 拷一份独立快照：贡献者可能复用可变 map，落库前与运行期解耦
            return new LinkedHashMap<>(contributed);
        } catch (Exception e) {
            log.warn("会话上下文采集失败（不阻断起会话）: {}", e.getMessage());
            return Collections.emptyMap();
        }
    }

    /** 已注册 agent 清单（注册表端点数据源；保持注册序） */
    public List<AutonomousAgentDefinition> registeredAgents() {
        return new ArrayList<>(definitions.values());
    }

    /**
     * 发起会话：立即返回状态快照（sessionId 供控制与轮询端点），业务执行体在 run 线程内进行。
     * 同一 agent 重复发起不拦截（由业务自定义互斥，如资产生成经 Redis 锁）
     */
    public AgentSessionState start(String agentKey, Map<String, Object> payload, String operator) {
        return start(agentKey, payload, operator, null);
    }

    /**
     * 发起会话（带断开策略覆盖）：同一 agent 在不同页面场景需求不同（如测试页需重连、
     * 用户对话断开即停），故策略由发起方定义、定义层只声明默认：
     * requested 非空用之，否则回落 {@code definition.detachPolicy()}，解析结果落快照供心跳执行
     */
    public AgentSessionState start(String agentKey, Map<String, Object> payload, String operator,
                                   DetachPolicy requested) {
        return start(agentKey, payload, operator, requested, false);
    }

    /**
     * 发起会话（可「建后未起跑」）：{@code startPaused=true} 时只建会话快照、<b>不启动 run 线程</b>，
     * 返回 {@link AgentSessionState#PAUSED} 快照——发起方先把素材附件上传到该会话
     * （{@code file_attached} 事件先落事件流），再调 {@link #resume} 起跑：
     * 首轮提示词由 run 线程在 resume 时才组装，附件天然进入首轮上下文（业务提示词与
     * 运行期增量两条通道都不需要赌"上传抢在首轮前"）。
     * <p>
     * 等待期由心跳守卫兜底：每 {@link #HEARTBEAT_SECONDS} 秒刷存活轻键（防失联误判）
     * 并按断开策略/超时自动收口；stop 直接终态收口，不会留下永不执行的暂停会话。
     * <p>
     * 🔴 首轮业务参数仍走 {@code payload}（如用户指令），resume 的 guidance 不参与首轮组装
     * （deferred 分支忽略并记 info）——避免指令被当作「用户补充指导」二次注入。
     */
    public AgentSessionState start(String agentKey, Map<String, Object> payload, String operator,
                                   DetachPolicy requested, boolean startPaused) {
        AutonomousAgentDefinition definition = definitions.get(agentKey);
        if (definition == null) {
            throw new IllegalArgumentException("未注册的 agent: " + agentKey);
        }
        Map<String, Object> safePayload = payload == null ? Collections.emptyMap() : payload;
        AgentSessionState state = new AgentSessionState();
        state.setSessionId(UUID.randomUUID().toString().replace("-", ""));
        state.setAgentKey(agentKey);
        state.setSkillCode(definition.skillCode());
        state.setDisplayName(definition.displayName());
        state.setOperator(operator == null || operator.trim().isEmpty() ? "anonymous" : operator.trim());
        state.setStatus(startPaused ? AgentSessionState.PAUSED : AgentSessionState.RUNNING);
        state.setStartedAt(System.currentTimeMillis());
        state.setHeartbeat(System.currentTimeMillis());
        state.setDetachPolicy((requested != null ? requested : definition.detachPolicy()).name());
        store.touchView(state.getSessionId());
        try {
            state.setSubject(definition.sessionSubject(safePayload));
        } catch (Exception e) {
            log.warn("会话作用对象解析失败（不阻断启动）, agent={}, error={}", agentKey, e.getMessage());
        }
        // 首轮参数快照（终态续跑据此重建 run；业务无需为「继续」另存参数）
        state.setPayload(new HashMap<>(safePayload));
        // 宿主上下文快照：项目/工号等只存在于请求线程 ThreadLocal 的信息，run 线程读不到 ⇒
        // 必须在此刻（仍在请求线程）采集并随快照落库
        state.setContext(resolveSessionContext());
        store.saveState(state);

        if (startPaused) {
            deferredStarts.put(state.getSessionId(), new DeferredStart(definition, state, safePayload));
            deferredGuards.put(state.getSessionId(), heartbeatExecutor.scheduleAtFixedRate(
                    () -> guardDeferredStart(state.getSessionId()),
                    HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS));
            // 「建后未起跑」是素材暂存的内部形态，不是用户暂停：不发 PAUSED 事件
            //（流里出现「已暂停：会话已创建…」对用户是噪音；状态快照仍为 PAUSED，
            //  前端轮询与上传/起跑链照常）；仅广播状态快照供订阅端同步
            if (streamHub != null) {
                streamHub.publishStatus(state);
            }
            return state;
        }
        launch(definition, state, safePayload);
        return state;
    }

    /** 起 run 线程（直起与「建后未起跑」resume 补起共用一处，避免两套线程装配漂移） */
    private void launch(AutonomousAgentDefinition definition, AgentSessionState state,
                        Map<String, Object> payload) {
        launch(definition, state, payload, null, null);
    }

    /**
     * 起 run 线程（可带续跑说明）：{@code continuationNote} 非空时交给上下文，引擎在首轮循环头
     * 作为一条用户消息注入（「上次被中断，从中断处继续」），与业务提示词组装解耦——
     * 业务定义不需要认识「续跑」概念。
     * <p>{@code turnQuestion}＝本轮真实用户输入（终态续跑＝guidance/续跑说明）：只用于事件流展示
     * 与历史对话落库，不改业务 payload 快照（各 agent 的 start 语义零改动）。</p>
     */
    private void launch(AutonomousAgentDefinition definition, AgentSessionState state,
                        Map<String, Object> payload, String continuationNote, String turnQuestion) {
        // 起跑即落用户提问（不等收口）：历史列表在会话进行中即可看到这条对话；
        // 终态只补写助手回复（appendSessionConversation）。
        persistConversationQuestion(definition, state, payload, turnQuestion);
        Thread thread = new Thread(() -> runSession(definition, state, payload, continuationNote, turnQuestion),
                "agent-session-" + state.getSessionId());
        runThreads.put(state.getSessionId(), thread);
        thread.start();
    }

    /** 暂停（幂等）：run 线程在下一检查点阻塞；状态与事件即时更新供前端展示 */
    public void pause(String sessionId, String note) {
        AgentSessionState state = requireState(sessionId);
        if (state.isTerminal()) {
            throw new ServiceException("会话已结束（" + state.getStatus() + "），无法暂停");
        }
        store.pause(sessionId, note);
        emitAndPublish(sessionId, AgentEvent.PAUSED,
                note == null || note.trim().isEmpty() ? "用户暂停了会话" : note);
        transition(sessionId, AgentSessionState.PAUSED, null);
    }

    /**
     * 运行期插话（2026-11-18 排队/插话功能）：文本写控制键，run 线程<b>下一轮循环头</b>取走
     * 作为一条用户消息（【用户插话】前缀）注入上下文；GUIDANCE 事件即时发布——前端在对话流里
     * 立刻看到这颗气泡（右蓝），不必等模型消化。仅 RUNNING 可插（PAUSED 走 resume 指导语，
     * 终态无意义）；多次插话 \nn 排队，同一轮一起注入。
     *
     * @param sessionId 会话 id
     * @param text      插话文本（非空）
     */
    public void interject(String sessionId, String text) {
        if (text == null || text.trim().isEmpty()) {
            throw new ServiceException("插话内容不能为空");
        }
        AgentSessionState state = requireState(sessionId);
        if (!AgentSessionState.RUNNING.equals(state.getStatus())) {
            throw new ServiceException("会话不在执行中，无法插话（暂停会话请用恢复并附带指导语）");
        }
        store.interject(sessionId, text.trim());
        emitAndPublish(sessionId, AgentEvent.GUIDANCE, text.trim());
        log.info("运行期插话已排队: sessionId={}, len={}", sessionId, text.trim().length());
    }

    /** 恢复（幂等）：清除暂停键；guidance 空时注入默认指导语（让 LLM 知晓恢复事实而非凭空续跑），
     *  非空时作为用户补充指导注入下一轮上下文。 */
    public void resume(String sessionId, String guidance) {
        resume(sessionId, guidance, null);
    }

    /** 恢复（可带首轮 payload 补丁）：清除暂停键；guidance 空时注入默认指导语（让 LLM 知晓恢复事实
     *  而非凭空续跑），非空时作为用户补充指导注入下一轮上下文。
     *  <p>「建后未起跑」会话（startPaused）：本调用＝真正起跑——不落 guidance（首轮指令随 start
     *  payload 组装，guidance 注入会二次叠加），起 run 线程后正常执行。
     *  <p>{@code payloadPatch}（2026-11-17）：业务键仅对「建后未起跑」会话生效——素材会话在用户挑素材时
     *  就已创建（先上传＋预解析），当时指令/底稿还没落定，起跑前用补丁把最终业务参数合并进
     *  start payload（键覆盖、null 值跳过），首轮提示词据此组装；普通暂停恢复忽略业务键（记 info），
     *  框架键 {@code modelName} 例外（普通恢复与 deferred 均放行，见 {@link #applyResumeModelOverride}）。
     *  合并后重算 subject，保证会话列表/历史里的业务维度与首轮参数一致。 */
    public void resume(String sessionId, String guidance, Map<String, Object> payloadPatch) {
        AgentSessionState state = requireState(sessionId);
        if (state.isTerminal()) {
            resumeTerminal(state, guidance, payloadPatch);
            return;
        }
        DeferredStart deferred = deferredStarts.remove(sessionId);
        if (deferred != null) {
            cancelDeferredGuard(sessionId);
            if (guidance != null && !guidance.trim().isEmpty()) {
                log.info("建后未起跑会话的首轮指令走 start payload，resume guidance 不入首轮（忽略）: sessionId={}",
                        sessionId);
            }
            Map<String, Object> firstPayload = mergePayload(deferred.payload(), payloadPatch);
            // 首轮参数快照（终态续跑据此重建 run）：首轮补丁合并后的 payload 必须回写快照，
            // 否则快照停留在 startPaused 建会话时的原始 payload（素材暂存链通常只有 scope、无 instruction），
            // 终态续跑重建出的 payload 会缺键（#160：知识问答第 2 轮起报「会话缺少任务说明」）
            deferred.state().setPayload(firstPayload);
            if (payloadPatch != null && !payloadPatch.isEmpty()) {
                try {
                    deferred.state().setSubject(deferred.definition().sessionSubject(firstPayload));
                } catch (Exception e) {
                    log.warn("会话作用对象重算失败（不阻断起跑）, sessionId={}, error={}",
                            sessionId, e.getMessage());
                }
                // 补丁携 modelName 时同样落模型覆盖控制键（P-1）：launch 前写键，首个 run 装配即生效
                applyResumeModelOverride(deferred.state(), payloadPatch);
            }
            // run 线程尚未创建：此快照是唯一写者，直接落 RUNNING 后起跑
            deferred.state().setStatus(AgentSessionState.RUNNING);
            // 全程计时从「真正起跑」打戳：暂存会话可能放置很久才发（挂素材/待料），
            // startedAt 若沿用建会话时刻，结论卡「全程」会把空闲算进去（2026-12-02 实证 34 分钟）
            deferred.state().setStartedAt(System.currentTimeMillis());
            deferred.state().setHeartbeat(System.currentTimeMillis());
            store.saveState(deferred.state());
            if (streamHub != null) {
                streamHub.publishStatus(deferred.state());
            }
            emitAndPublish(sessionId, AgentEvent.RESUMED, "素材已就绪，会话开始执行");
            launch(deferred.definition(), deferred.state(), firstPayload);
            return;
        }
        if (payloadPatch != null && !payloadPatch.isEmpty()) {
            applyResumeModelOverride(state, payloadPatch);
            log.info("首轮 payload 补丁的业务键只对建后未起跑会话生效，普通恢复忽略"
                    + "（框架键 modelName 例外，走模型覆盖控制键）: sessionId={}", sessionId);
        }
        if (guidance == null || guidance.trim().isEmpty()) {
            guidance = "用户未补充新指导，按暂停前的既有计划与进度继续";
        }
        store.resume(sessionId, guidance);
        emitAndPublish(sessionId, AgentEvent.RESUMED,
                guidance == null || guidance.trim().isEmpty() ? "会话已恢复" : "会话已恢复（附带用户补充指导）");
        transition(sessionId, AgentSessionState.RUNNING, null);
    }

    /**
     * 终态续跑（FINISHED/STOPPED/FAILED）：同一会话追加新 run——状态复位为 RUNNING、清掉上一轮的
     * 终态字段，用 {@code state.payload} 快照重建执行（业务零改动），并向首轮注入一条「续跑说明」
     * 用户消息（已完成部分不要重复、中间产物可复用），避免模型从零重做。
     * <p>FINISHED 一并放开（2026-11-19 用户终裁「没有结束的概念，输出完了用户也能接着用」）：
     * 继续加工在原会话就地续跑，产出按业务侧幂等键（如 session_id 覆盖落库）更新原记录；
     * 「另起一份」走业务显式新建入口，与会话续跑解耦。
     * 未注册/无 payload 快照（老会话）时明确报错，由调用方回落「重新发起」。
     */
    private void resumeTerminal(AgentSessionState state, String guidance,
                                Map<String, Object> payloadPatch) {
        String sessionId = state.getSessionId();
        String status = state.getStatus();
        if (runThreads.containsKey(sessionId)) {
            // 理论不可达（终态＝run 线程已收口）；双保险防同会话双 run 并发写事件流
            throw new ServiceException("会话正在收口中，请稍后重试");
        }
        AutonomousAgentDefinition definition = definitions.get(state.getAgentKey());
        if (definition == null) {
            throw new ServiceException("会话所属 agent 未注册，无法继续: " + state.getAgentKey());
        }
        if (state.getPayload() == null || state.getPayload().isEmpty()) {
            throw new ServiceException("该会话没有首轮参数快照（历史会话），请重新发起");
        }
        String previousError = state.getError();
        Map<String, Object> payload = mergePayload(state.getPayload(), payloadPatch);
        state.setPayload(payload);
        // P-9：终态续跑同样刷新模型覆盖控制键——patch 携 modelName 时白名单通过即把控制键刷到
        // 最新意图（否则既有 sticky 键会在装配期静默遮蔽本次切换；无 modelName 时早退零副作用）
        applyResumeModelOverride(state, payloadPatch);
        state.setStatus(AgentSessionState.RUNNING);
        state.setEndedAt(null);
        // 全程计时复位到本次续跑起跑：终态续跑是新的一次 run，若沿用初建时刻，
        // 上午失败→下午再发会被算成「全程 34 分钟」（2026-12-02 实证）
        state.setStartedAt(System.currentTimeMillis());
        state.setError(null);
        state.setSummary(null);
        state.setLive(null);
        state.setHeartbeat(System.currentTimeMillis());
        // 上一轮的阶段/计划/待答问题全部收口过，续跑重开新板（避免前端把旧阶段当本轮进行中）
        state.getStages().clear();
        state.getPlan().clear();
        state.getQuestions().clear();
        state.getConfirmations().clear();
        store.saveState(state);
        if (streamHub != null) {
            streamHub.publishStatus(state);
        }
        boolean finishedRun = AgentSessionState.FINISHED.equals(status);
        String resumedText = guidance == null || guidance.trim().isEmpty()
                ? (finishedRun ? "继续加工既有成果" : "继续完成剩余工作") : guidance;
        // 事件照发（审计与「续跑指令应入事件流」契约，见 AgentSessionStartPausedTest），
        // 但前端不再把它渲染成状态条（2026-12-02 用户口径「会话已恢复，继续执行 没必要显示」）——
        // 本轮真实输入已由 RUN_START 的用户气泡承载，这行只是状态标记、不含新信息，见 events.ts STATUS_TYPES
        emitAndPublish(sessionId, AgentEvent.RESUMED, resumedText);
        log.info("会话终态续跑: session={} 上轮状态={} 原因={}", sessionId, status,
                previousError == null ? "-" : previousError);
        launch(definition, state, payload, continuationNote(status, previousError, guidance), resumedText);
    }

    /**
     * 恢复链的框架键放行（2026-12 页面级模型切换；组① P-1 修复后为独立控制键路线）：
     * patch 携非空白 {@code modelName}（框架自有键，业务键名空间不受影响）且命中候选白名单
     * （{@link AgentLiveModels} 同一把尺：清单 ∪ 当前生效模型；Provider 缺席/清单未配＝不过）——
     * 白名单通过即写会话级模型覆盖控制键（{@code store.saveModelOverride}）＋log.info。
     * 🔴 不再 merge 进 {@code state.payload}、不再 saveState（HTTP 线程零 state 写）：旧路线会被
     * run 线程持有的陈旧快照整份回写静默吞掉（RUNNING 中切换必丢），控制键与状态快照解耦后
     * sticky 由 run 装配期读键保证（{@code AgentLiveModels#forSession} 取值优先级＝控制键＞payload 键）。
     * 未命中仅 log.info（HTTP 线程不写事件流，装配侧回落说明由 run 线程记）。其余补丁键维持
     * 「普通恢复忽略」；resumeTerminal 通路零改动（其 payload 合并里的 modelName 经装配期
     * payload 键兜底优先级自然生效）。
     * 供普通恢复与「建后未起跑」resume 两条链共用（deferred 起跑前写键，首个 run 即生效）。
     */
    private void applyResumeModelOverride(AgentSessionState state, Map<String, Object> payloadPatch) {
        String requested = AgentLiveModels.requestedModelName(payloadPatch);
        if (requested == null) {
            return;
        }
        String sessionId = state.getSessionId();
        ModelConfigProvider provider = modelConfigProviderProvider == null
                ? null : modelConfigProviderProvider.getIfAvailable();
        String allowed = AgentLiveModels.resolveWhitelisted(provider, requested);
        if (allowed == null) {
            log.info("恢复请求的模型 {} 不在候选清单（或清单未配/Provider 缺席），维持原模型: sessionId={}",
                    requested, sessionId);
            return;
        }
        store.saveModelOverride(sessionId, allowed);
        log.info("恢复请求切换模型 {} 已写入会话模型覆盖键（此后执行与续跑生效）: sessionId={}", allowed, sessionId);
    }

    /** 续跑说明（引擎首轮注入的用户消息）：只讲事实与要求，不暴露内部机制。
     *  FINISHED＝上一轮已完整收口（非中断），按「在既有成果上继续加工」措辞；STOPPED/FAILED 沿用中断口径。 */
    private static String continuationNote(String previousStatus, String previousError, String guidance) {
        StringBuilder note = new StringBuilder();
        if (AgentSessionState.FINISHED.equals(previousStatus)) {
            note.append("【续跑】本会话上一轮任务已完成。用户要在既有成果上继续：")
                    .append("已生成的成果不要重复生成，新补充的附件与要求优先采纳；");
        } else {
            note.append("【续跑】本会话上一次执行被中断");
            if (previousError != null && !previousError.trim().isEmpty()) {
                note.append("（原因：").append(previousError.trim()).append("）");
            }
            note.append("。请从中断处继续完成原任务：已完成的部分不要重复劳动，");
        }
        note.append("已有的中间产物/文件如仍在工作区可直接复用；完成后按原要求收口。");
        if (guidance != null && !guidance.trim().isEmpty()) {
            note.append("\n用户补充要求：").append(guidance.trim());
        }
        return note.toString();
    }

    /**
     * 首轮 payload 合并：补丁键覆盖、null 值跳过（前端未填的键不覆盖已有值）。
     * 补丁为空/无有效键时原样返回 base（不复制，避免无意义对象）。
     */
    static Map<String, Object> mergePayload(Map<String, Object> base, Map<String, Object> patch) {
        Map<String, Object> safeBase = base == null ? Collections.emptyMap() : base;
        if (patch == null || patch.isEmpty()) {
            return safeBase;
        }
        Map<String, Object> merged = new LinkedHashMap<>(safeBase);
        boolean changed = false;
        for (Map.Entry<String, Object> entry : patch.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            merged.put(entry.getKey(), entry.getValue());
            changed = true;
        }
        return changed ? merged : safeBase;
    }

    /** 作答 LLM 提问：校验问题存在且 waiting，作答写入控制键（工具线程阻塞醒查中消费）；
     *  问题状态由 run 线程消费后落快照（单写者不变），请求线程不碰 questions */
    public void answer(String sessionId, int questionId, String answer, boolean skipped) {
        AgentSessionState state = requireState(sessionId);
        if (state.isTerminal()) {
            throw new ServiceException("会话已结束（" + state.getStatus() + "），无法作答");
        }
        AgentQuestion question = null;
        if (state.getQuestions() != null) {
            for (AgentQuestion q : state.getQuestions()) {
                if (q.getId() == questionId) {
                    question = q;
                    break;
                }
            }
        }
        if (question == null) {
            throw new ServiceException("问题不存在: #" + questionId);
        }
        if (!AgentQuestion.WAITING.equals(question.getStatus())) {
            // B-04（2026-10-22）：迟到作答/跳过＝无效操作不是服务异常——ask_user 5 分钟超时后
            // 问题已 EXPIRED，用户此刻点「跳过」很正常；抛错会让前端全局红条。降为幂等 WARN
            // 直接返回（问题状态不变、不重复提交），前端问题卡按事件置灰兜住入口
            log.warn("问题 #{} 已处理（{}），迟到作答按幂等无效忽略: session={}",
                    questionId, question.getStatus(), sessionId);
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("questionId", questionId);
        payload.put("answer", answer == null ? "" : answer.trim());
        payload.put("skipped", skipped);
        try {
            store.submitAnswer(sessionId, new ObjectMapper().writeValueAsString(payload));
        } catch (Exception e) {
            throw new IllegalStateException("作答序列化失败: " + e.getMessage(), e);
        }
    }

    /** 收口待确认口径（终态后亦可操作：确认页裁决发生在会话结束后，run 线程已收口无并发写）：
     *  confirmed=用户认可自决口径，revised=改口径（note 必携新口径说明，业务侧据此重算产出）；
     *  重复收口幂等覆盖（用户可反悔改判），条目不存在报错 */
    public AgentConfirmation resolveConfirmation(String sessionId, int confirmationId, boolean revised, String note) {
        AgentSessionState state = requireState(sessionId);
        AgentConfirmation item = null;
        if (state.getConfirmations() != null) {
            for (AgentConfirmation c : state.getConfirmations()) {
                if (c.getId() == confirmationId) {
                    item = c;
                    break;
                }
            }
        }
        if (item == null) {
            throw new ServiceException("待确认条目不存在: #" + confirmationId);
        }
        String trimmed = note == null ? "" : note.trim();
        if (revised && trimmed.isEmpty()) {
            throw new ServiceException("改口径须给出新口径说明");
        }
        item.setStatus(revised ? AgentConfirmation.REVISED : AgentConfirmation.CONFIRMED);
        item.setResolvedAt(System.currentTimeMillis());
        item.setResolveNote(trimmed.isEmpty() ? null : trimmed);
        store.saveState(state);
        emitAndPublish(sessionId, AgentEvent.CONFIRMATION,
                "待确认口径 #" + confirmationId + (revised ? " 已改口径：" + trimmed : " 已经用户确认"));
        if (streamHub != null) {
            streamHub.publishStatus(state);
        }
        return item;
    }

    /** 停止（幂等）：停止键跨实例轮询生效 + 本实例线程中断加速收口；
     *  「建后未起跑」会话无 run 线程，由本侧直接终态收口（守卫任务一并取消） */
    public void stop(String sessionId) {
        AgentSessionState state = requireState(sessionId);
        DeferredStart deferred = deferredStarts.remove(sessionId);
        if (deferred != null) {
            cancelDeferredGuard(sessionId);
            try {
                store.clearControls(sessionId);
            } catch (Exception e) {
                log.warn("未起跑会话控制键清理失败（TTL 到期自动失效）, sessionId={}, error={}",
                        sessionId, e.getMessage());
            }
            finishDeferredStart(deferred.state(), "用户停止了会话");
            return;
        }
        store.requestStop(sessionId);
        Thread thread = runThreads.get(sessionId);
        if (thread != null) {
            thread.interrupt();
        }
        // 终态由 run 线程收口写入（含已完成情况说明）；此处仅提前清理，避免 stop 后短暂显示 RUNNING
        if (state.isTerminal()) {
            store.clearControls(sessionId);
        }
    }

    /** 会话状态（查询侧失联判定：非终态且心跳超时改写 STOPPED；轮询即前端存活信号，刷新活跃时间）。
     *  响应带只读派生字段 {@code effectiveModel}（与 run 装配同序：模型覆盖控制键 ＞ payload.modelName ＞
     *  默认模型，白名单未命中回落默认），不写状态快照，PAUSED 期间仅控制键有值也能返回生效模型。 */
    public AgentSessionState status(String sessionId) {
        AgentSessionState state = requireState(sessionId);
        if (!state.isTerminal()) {
            // 存活信号走独立轻键（不读改写整条快照，避免与 run 线程落快照丢更新互踩）
            store.touchView(sessionId);
        }
        // 失联判定取"快照 heartbeat 与独立存活键"较大者：心跳线程只写轻键，不再回写状态快照
        convergeOrphanLost(state, true);
        // 只读派生：会话实际生效模型（不落库、不改写入语义——run 装配/切换逻辑零改动）；
        // 另起快照副本返回，避免就地改写存储对象（InMemory 实现按引用直存，直接 set 会污染持久对象）
        AgentSessionState snapshot = new AgentSessionState();
        BeanUtils.copyProperties(state, snapshot);
        snapshot.setEffectiveModel(effectiveModel(snapshot));
        return snapshot;
    }

    /**
     * 会话当前生效模型（只读查询口径）：与 {@link AgentLiveModels#forSession} 装配同序——
     * 模型覆盖控制键 ＞ 启动 payload 框架键 {@code modelName} ＞ 当前生效默认模型
     * （请求值过同一把白名单尺，未命中回落默认）。
     * 覆盖键读失败按无覆盖处理（查询展示不阻断）；Provider 缺席由 AgentLiveModels 回空串。
     */
    private String effectiveModel(AgentSessionState state) {
        String override = null;
        try {
            override = store.readModelOverride(state.getSessionId());
        } catch (Exception e) {
            log.warn("会话模型覆盖键读取失败（有效模型按 payload/默认口径）, sessionId={}, error={}",
                    state.getSessionId(), e.getMessage());
        }
        ModelConfigProvider provider = modelConfigProviderProvider == null
                ? null : modelConfigProviderProvider.getIfAvailable();
        return AgentLiveModels.effectiveModelName(provider, override, state.getPayload());
    }

    /**
     * 失联收敛（查询侧一把尺，status 与 activeSessions 共用）：非终态且心跳/存活键双超阈值
     * ＝执行实例已宕（进程被杀/重启/部署中断），就地改写 STOPPED 并落终态。
     *
     * <p>为什么 {@code activeSessions} 也要收敛：僵尸 RUNNING 若原样返回，前端「在途找回」会重挂一个
     * 根本没有执行体的会话——先显示永久转圈、再被下一次 status 判成「执行实例失联」，还带着从建会话
     * 起算的虚高「全程」（2026-12-02 用户实证 2 小时 5 分的空壳结论卡，明确不要这种）。</p>
     *
     * @param closeSse 是否顺带收口该会话的 SSE 连接（status 路径要，列表路径不逐个关流）
     * @return 本次是否发生了失联改写
     */
    private boolean convergeOrphanLost(AgentSessionState state, boolean closeSse) {
        if (state == null || state.isTerminal()) {
            return false;
        }
        String sessionId = state.getSessionId();
        long aliveAt = Math.max(state.getHeartbeat(), store.runTime(sessionId));
        if (System.currentTimeMillis() - aliveAt <= ORPHAN_HEARTBEAT_MILLIS) {
            return false;
        }
        log.warn("agent 会话心跳超时判定失联, sessionId={}, agentKey={}", sessionId, state.getAgentKey());
        state.setStatus(AgentSessionState.STOPPED);
        state.setEndedAt(System.currentTimeMillis());
        state.setError("执行实例失联，可重新发起继续");
        // 失联同属终态：阶段/计划 running 段一并收口，避免查询侧看到永久转圈
        finalizeStages(state, AgentSessionState.STOPPED, state.getError());
        finalizePlan(state, AgentSessionState.STOPPED);
        store.saveState(state);
        emitAndPublish(sessionId, AgentEvent.STOPPED, state.getError());
        store.clearControls(sessionId);
        // HTTP 线程改写的终态同样收口 SSE 连接（done 帧后关流，前端回落轮询不会挂死）
        if (closeSse && streamHub != null) {
            streamHub.publishDone(state);
        }
        return true;
    }

    /** 事件流增量读取（seq 大于 sinceSeq） */
    public List<AgentEvent> events(String sessionId, long sinceSeq) {
        requireState(sessionId);
        return store.events(sessionId, sinceSeq);
    }

    /**
     * 登记会话附件事件（HTTP 上传链路）：附件字节已由 {@code AgentFileStore} 落存储，
     * 本方法只把关「会话存在」并追加 {@link AgentEvent#FILE_ATTACHED}（payload 键口径
     * 与运行线程 {@code AgentSessionContext#attachFile} 共用 {@link AgentEvent#fileAttachedPayload}）。
     * <p>
     * 写者说明：事件流惯例是 run 线程单写者；上传是用户低频动作、且"上传事实必须即时出现在
     * 事件流"是协议要求（前端 chips 与模型上下文都靠它），故此处由请求线程直接追加。
     * 归属校验（操作人＝发起人）在端点侧完成后再调本方法。
     *
     * @return 事件 seq；&lt;=0 表示落库失败（未扩容事件流）
     */
    public long attachFile(String sessionId, FileRef file) {
        return attachFile(sessionId, file, null);
    }

    /**
     * 同上，附带预解析正文长度（{@code parse_chars}）：发起前素材链路在登记时把「已解析」
     * 事实写进事件流，前端文件卡据此点亮（见 {@link AgentEvent#fileAttachedPayload(FileRef, Integer)}）。
     */
    public long attachFile(String sessionId, FileRef file, Integer parseChars) {
        requireState(sessionId);
        if (file == null) {
            throw new ServiceException("附件引用不能为空");
        }
        return emitAndPublish(sessionId, AgentEvent.FILE_ATTACHED, AgentEvent.fileAttachedPayload(file, parseChars));
    }

    /**
     * 撤回会话附件（#161/#162 方案 A）：追加 {@link AgentEvent#FILE_REMOVED}——回放口径
     * FILE_ATTACHED 登记、FILE_REMOVED 撤回，净存活集合决定名额（名额释放）与模型上下文
     * （下一次 run 起不再注入）。写者口径与 {@link #attachFile} 相同（请求线程直追加，
     * 用户低频动作）；终态会话同样放行（附件上下文以事件流为正源，「没有结束的概念」）。
     *
     * @return 事件 seq；&lt;=0 表示落库失败（撤回未生效，端点不得静默 200）
     */
    public long detachFile(String sessionId, String fileId, FileRef file) {
        requireState(sessionId);
        if (!StringUtils.hasText(fileId)) {
            throw new ServiceException("附件标识不能为空");
        }
        return emitAndPublish(sessionId, AgentEvent.FILE_REMOVED, AgentEvent.fileRemovedPayload(fileId, file));
    }

    /**
     * 活跃会话列表（非终态，新→旧）：刷新/重连场景的数据源——本人发起、
     * agentKey 可选过滤；业务维度（如资产生成的业务 agentCode）经快照 subject 前端自行筛。
     * 枚举全量会话键再过滤（会话量小，管理端操作）
     */
    public List<AgentSessionState> activeSessions(String operator, String agentKey) {
        String op = operator == null || operator.trim().isEmpty() ? "anonymous" : operator.trim();
        List<AgentSessionState> result = new ArrayList<>();
        for (String sessionId : store.listSessionIds()) {
            AgentSessionState state = store.getState(sessionId);
            if (state == null) {
                continue;
            }
            // 先失联收敛：执行实例已宕的会话就地终态化，随即被下面的 isTerminal 过滤掉——
            // 前端「在途找回」只会重挂真正在跑的会话，不再重挂空壳（见 convergeOrphanLost 注释）
            convergeOrphanLost(state, false);
            if (state.isTerminal()) {
                continue;
            }
            if (!op.equals(state.getOperator())) {
                continue;
            }
            if (StringUtils.hasText(agentKey) && !agentKey.equals(state.getAgentKey())) {
                continue;
            }
            result.add(state);
        }
        result.sort(Comparator.comparingLong(AgentSessionState::getStartedAt).reversed());
        return result;
    }

    // ---- run 线程体 ----

    private void runSession(AutonomousAgentDefinition definition, AgentSessionState state,
                            Map<String, Object> payload) {
        runSession(definition, state, payload, null, null);
    }

    private void runSession(AutonomousAgentDefinition definition, AgentSessionState state,
                            Map<String, Object> payload, String continuationNote, String turnQuestion) {
        String sessionId = state.getSessionId();
        AgentSessionContext ctx = new AgentSessionContext(state, store, payload, streamHub);
        ctx.setContinuationNote(continuationNote);
        // 会话线程语义（棒1）：对话型 agent（threadContext 默认 true）每 run 起跑前读本 session
        // 全部事件归约为对话主干挂上下文——必须在发本 run 的 RUN_START 之前读，归约到的才严格是
        // 历史轮（含本 run 事件会把它自己的指令重复垫进上下文）。读失败只降级不垫主干，不阻断起跑。
        // 任务型 agent（显式覆写 false）零改动：不读、不归约、不透传。
        // 读侧闸另要求模板基类（P-4，2026-12 组①）：AbstractToolLoopAgent 是主干的唯一透传方，
        // 直实现 AutonomousAgentDefinition 的 agent 永不消费 ctx.getThreadTrunk()——
        // 即便 threadContext() 保持缺省 true 也跳过读/归约（零开销，不逐仓补覆写）
        if (definition.threadContext() && definition instanceof AbstractToolLoopAgent) {
            try {
                ctx.setThreadTrunk(SessionThreadReducer.reduce(store.events(sessionId, 0)));
            } catch (Exception e) {
                log.warn("会话对话主干归约失败（本 run 不垫主干）, sessionId={}, error={}",
                        sessionId, e.getMessage());
            }
        }
        Map<String, Object> startPayload = new HashMap<>();
        startPayload.put("agentKey", state.getAgentKey());
        // 事件流/对话主干里的「本轮用户输入」：终态续跑替换成本轮真实输入（turnQuestion），
        // 否则会拿 payload 里的首问快照再垫一遍（2026-12-02 实证：同一问题在续跑轮重复出现）
        startPayload.put("payload", runStartPayload(payload, turnQuestion));
        emitAndPublish(sessionId, AgentEvent.RUN_START, startPayload);
        ScheduledFuture<?> heartbeat = heartbeatExecutor.scheduleAtFixedRate(
                () -> refreshHeartbeat(state, definition), HEARTBEAT_SECONDS, HEARTBEAT_SECONDS, TimeUnit.SECONDS);
        String finalStatus;
        String error = null;
        try {
            definition.start(ctx, payload);
            finalStatus = AgentSessionState.FINISHED;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            finalStatus = AgentSessionState.STOPPED;
            error = "会话被中断停止";
        } catch (Exception e) {
            if (ToolAgentRunner.isInterrupted(e)) {
                // 停止中断经 Redis/HTTP 等包装外溢（如 Redisson 同步等待抛 InterruptedException
                // 被 Spring 转成 DataAccessException）：与裸 InterruptedException 同口径收口 STOPPED
                finalStatus = AgentSessionState.STOPPED;
                error = "会话被中断停止";
            } else {
                log.warn("agent 会话执行异常, sessionId={}, agentKey={}", sessionId, state.getAgentKey(), e);
                finalStatus = AgentSessionState.FAILED;
                error = brief(e);
            }
        } finally {
            heartbeat.cancel(false);
            // 清理须干净线程：停止中断留下的标志位会让 Redisson 同步等待立即抛 InterruptedException，
            // finally 外溢将导致终态状态/事件永不写入（前端只能等 180s 心跳超时兜底）；
            // 先清标志位（中断事实已由 catch 归类），清理本身再兜底防外溢
            Thread.interrupted();
            try {
                store.clearControls(sessionId);
            } catch (Exception e) {
                log.warn("agent 会话控制键清理失败（TTL 到期自动失效）, sessionId={}, error={}", sessionId, e.getMessage());
            }
        }
        // P-3（2026-12 组①）：防重闸（resumeTerminal 查 runThreads 在场即拒）覆盖整个终态尾段——
        // runThreads.remove 从 finally 首段挪到下方 finally：终态快照落库对 HTTP 可见后、直到
        // 终态事件补发＋对话落库（含 conversationId 回写 saveState）全部写完才放行新 run，
        // 杜绝「旧线程尾段写与新 run 开局写竞态」（旧轮 STOPPED/GUIDANCE 事件误入新 run 记账窗、
        // 陈旧实例整份回写回滚并发确认/续跑写入）。try/finally 保证尾段任何异常也最终放行闸，
        // 不会留下「会话正在收口中」的永久拒答；status() 失联判定按 heartbeat/存活轻键，
        // 不按 runThreads 存在性，不受本挪动影响
        try {
            state.setStatus(finalStatus);
            state.setEndedAt(System.currentTimeMillis());
            // 自动停止原因（断开即停等）替换默认中断文案，前端与留痕都能看到真实原因；
            // FINISHED 竞态（停请下达但任务先跑完）不覆盖，照常完成
            String autoReason = autoStopReasons.remove(state.getSessionId());
            if (autoReason != null && !AgentSessionState.FINISHED.equals(finalStatus)) {
                error = autoReason;
            }
            state.setError(error);
            // 终态清空替换式 live（最后一帧流式文本不残留；思考全文留痕由业务侧轮末归档事件承载）
            state.setLive(null);
            state.setSummary(AgentSessionState.FINISHED.equals(finalStatus) ? ctx.takeSummary() : null);
            finalizeStages(state, finalStatus, error);
            finalizePlan(state, finalStatus);
            store.saveState(state);
            if (AgentSessionState.FINISHED.equals(finalStatus)) {
                emitAndPublish(sessionId, AgentEvent.FINISH,
                        state.getSummary() == null ? "会话完成" : state.getSummary());
            } else if (AgentSessionState.FAILED.equals(finalStatus)) {
                emitAndPublish(sessionId, AgentEvent.ERROR, error);
            } else {
                emitAndPublish(sessionId, AgentEvent.STOPPED,
                        "会话已停止" + (error == null ? "" : "：" + error));
                // 停止事实传达：补一条 GUIDANCE 事件，后续重开/回看时 LLM 与用户都能获知上一轮系用户主动停止，
                // 避免新一轮会话误以为任务仍在延续（协议无停止命令，中断即停，此为事实层补齐）
                emitAndPublish(sessionId, AgentEvent.GUIDANCE,
                        "上一轮会话已被用户主动停止；若重新发起，不要假定上一轮任务仍在进行，按新的完整指令执行");
            }
            // 终态收口帧：done 之后关该会话全部 SSE 连接（前端回落轮询/重连）
            if (streamHub != null) {
                streamHub.publishDone(state);
            }
            try {
                definition.onFinish(ctx, finalStatus, error);
            } catch (Exception e) {
                log.warn("agent 会话收口回调失败, agent={}, error={}", definition.agentKey(), e.getMessage());
            }
            appendSessionConversation(definition, state, payload, turnQuestion);
        } finally {
            runThreads.remove(sessionId);
        }
    }

    /**
     * RUN_START 事件里的运行参数：{@code turnQuestion} 非空（终态续跑）时浅拷贝并替换
     * {@code instruction} 为「本轮真实输入」，只影响事件流/对话主干/历史落库；业务 payload
     * 快照不动（各 agent 的 start 语义与续跑说明注入链零改动）。空白＝首轮/普通恢复，原样返回。
     */
    private static Map<String, Object> runStartPayload(Map<String, Object> payload, String turnQuestion) {
        if (turnQuestion == null || turnQuestion.trim().isEmpty()) {
            return payload;
        }
        Map<String, Object> copy = new HashMap<>(payload == null ? Collections.emptyMap() : payload);
        copy.put("instruction", turnQuestion.trim());
        return copy;
    }

    /**
     * 通用历史对话落盘（棒1 起=按 session 归一续写）：定义实现
     * {@link AutonomousAgentDefinition#conversationQuestion} 返回非空才写；
     * user=问题展示文本，assistant=结论摘要/失败原因/停止说明（含 sessionId 供回放定位），
     * agentCode=agentKey（与统一注册中心同构）。
     * <p>对话 id 归一（全局生效，非 per-agent）：state.conversationId 非空 ⇒ appendUser 传该 id
     * 复用既有对话（同一 session 多轮问答在历史里是一条连续记录）；对话已被删/过期（appendUser
     * 按既有 id 找不到对话）时其内部自动回退新建并返回新 id，此处把新 id 回写 state 并落快照，
     * 下次收口继续归一到新对话；首写（id 为空）⇒ 照旧新建并回写。insight 族业务自管 conversationId
     * 的调用不经本方法，不受影响。对话是辅助链路，异常只记日志不影响会话状态
     */
    /** 起跑期落用户提问（appendUser）并回写归一后的 conversationId；异常只记日志不阻断会话 */
    private void persistConversationQuestion(AutonomousAgentDefinition definition, AgentSessionState state,
                                             Map<String, Object> payload, String turnQuestion) {
        AgentConversationService conversationService = conversationProvider.getIfAvailable();
        if (conversationService == null) {
            return;
        }
        String question;
        try {
            question = definition.conversationQuestion(payload);
        } catch (Exception e) {
            log.warn("会话对话问题组装失败, agent={}, error={}", definition.agentKey(), e.getMessage());
            return;
        }
        if (question == null || question.trim().isEmpty()) {
            return;
        }
        // 终态续跑：定义给的问题仍是首问快照（payload 未变），本轮实际输入以 turnQuestion 为准，
        // 否则同一问题会在历史对话里重复追加（2026-12-02 实证 09:24/09:58 两条同文）
        if (turnQuestion != null && !turnQuestion.trim().isEmpty()) {
            question = turnQuestion;
        }
        try {
            String previousId = state.getConversationId();
            String conversationId = conversationService.appendUser(
                    definition.conversationAgentCode(payload), previousId, state.getOperator(), question.trim(), null);
            conversationService.linkSession(state.getSessionId(), conversationId);
            if (conversationId != null && !conversationId.equals(previousId)) {
                state.setConversationId(conversationId);
                store.saveState(state);
            }
        } catch (Exception e) {
            log.warn("agent 会话对话落盘失败, agent={}, error={}", definition.agentKey(), e.getMessage());
        }
    }

    private void appendSessionConversation(AutonomousAgentDefinition definition, AgentSessionState state,
                                           Map<String, Object> payload, String turnQuestion) {
        AgentConversationService conversationService = conversationProvider.getIfAvailable();
        if (conversationService == null) {
            return;
        }
        try {
            String content;
            String status;
            if (AgentSessionState.FINISHED.equals(state.getStatus())) {
                content = state.getSummary() == null ? "会话已完成" : state.getSummary();
                status = "done";
            } else if (AgentSessionState.FAILED.equals(state.getStatus())) {
                content = state.getError() == null ? "会话执行失败" : state.getError();
                status = "error";
            } else {
                content = "会话已被用户停止";
                status = "stopped";
            }
            Map<String, Object> ext = new HashMap<>();
            ext.put("sessionId", state.getSessionId());
            String conversationId = state.getConversationId();
            if (conversationId != null
                    && conversationService.appendAssistant(conversationId, content, status, ext) != null) {
                return;
            }
            // 对话在运行中被删/过期或首写未成功：重建并补写问答对（归一链不断档）
            persistConversationQuestion(definition, state, payload, turnQuestion);
            String rebuilt = state.getConversationId();
            if (rebuilt != null) {
                conversationService.appendAssistant(rebuilt, content, status, ext);
            }
        } catch (Exception e) {
            log.warn("agent 会话对话落盘失败, agent={}, error={}", definition.agentKey(), e.getMessage());
        }
    }

    /** 阶段终态收口：running 段按会话终态置位（FINISHED→ok 补齐 / FAILED→error / STOPPED→stopped），
     *  后续 pending 段一律 skipped（未执行到）——阶段条不再永久卡在转圈。
     *  <p>🔴 三路终态汇聚单点挂钩：run 主收口（{@link #runSession}）、查询侧失联（{@link #status}）、
     *  「建后未起跑」收口（{@link #finishDeferredStart}）全部经本方法落终态，沙箱销毁挂此处一处即全覆盖。
     *  钩子置于方法开头（早于 stages 空表早退，无阶段会话同样销毁）；销毁异常全吞不阻断收口
     *  （终态收口路径任何异常都可能污染会话落库），失败交由沙箱实现侧清扫循环兜底回收 */
    private void finalizeStages(AgentSessionState state, String finalStatus, String error) {
        destroySandboxQuietly(state.getSessionId());
        if (state.getStages().isEmpty()) {
            return;
        }
        String runningTo = AgentSessionState.FINISHED.equals(finalStatus) ? AgentStage.OK
                : (AgentSessionState.FAILED.equals(finalStatus) ? AgentStage.ERROR : AgentStage.STOPPED);
        for (AgentStage stage : state.getStages()) {
            if (AgentStage.RUNNING.equals(stage.getStatus())) {
                stage.setStatus(runningTo);
                stage.setDetail(AgentStage.ERROR.equals(runningTo) && error != null ? error : stage.getDetail());
                stage.setEndedAt(System.currentTimeMillis());
            } else if (AgentStage.PENDING.equals(stage.getStatus())) {
                stage.setStatus(AgentStage.SKIPPED);
                stage.setEndedAt(System.currentTimeMillis());
            }
        }
    }

    /** 计划待办终态收口：running 条目按会话终态置位（FINISHED→done 补挑勾 / 其余→stopped），
     *  pending 条目保持原样（如实反映未执行）——清单不再永久卡在转圈（与阶段收口同口径） */
    private void finalizePlan(AgentSessionState state, String finalStatus) {
        if (state.getPlan().isEmpty()) {
            return;
        }
        boolean toDone = AgentSessionState.FINISHED.equals(finalStatus);
        for (AgentPlanItem item : state.getPlan()) {
            if (AgentPlanItem.RUNNING.equals(item.getStatus())) {
                item.setStatus(toDone ? AgentPlanItem.DONE : AgentPlanItem.STOPPED);
                if (toDone && (item.getNote() == null || item.getNote().trim().isEmpty())) {
                    item.setNote("收口自动挑勾");
                }
            }
        }
    }

    /** 沙箱终态销毁（静默）：端口缺席（provider 为 null 或 bean 缺席 getIfAvailable() 为 null）
     *  静默跳过；destroy 抛错只记 WARN 不外溢——本方法经 finalizeStages 在 run 线程/HTTP 线程/
     *  守卫线程三种上下文被调，本类全程无持锁区，destroy 内部 HTTP 调用无锁竞争；
     *  销毁失败不重试，由沙箱实现侧清扫循环（Janitor）兜底回收 */
    private void destroySandboxQuietly(String sessionId) {
        if (sandbox == null) {
            return;
        }
        try {
            sandbox.destroy(sessionId);
        } catch (Exception e) {
            log.warn("agent 会话沙箱销毁失败（清扫循环兜底回收）, sessionId={}, error={}",
                    sessionId, e.getMessage());
        }
    }

    private void refreshHeartbeat(AgentSessionState state, AutonomousAgentDefinition definition) {
        try {
            // 同步刷新内存对象心跳：run 线程后续落快照（persistStages）携带新值，
            // 使快照 heartbeat 尽量跟上（查询侧失联判定还会并取独立存活键 runTime 兜底）
            state.setHeartbeat(System.currentTimeMillis());
            AgentSessionState latest = store.getState(state.getSessionId());
            if (latest == null || latest.isTerminal()) {
                return;
            }
            // 断开即停（省 token）：STOP_ON_DETACH 会话前端存活信号消失超阈值自动停止；
            // KEEP_RUNNING（功能型任务）不处置，后台继续供重连。策略读快照（发起时解析，
            // 发起方可覆盖定义默认）；停止键跨实例生效，属主实例中断加速收口；
            // 原因经 autoStopReasons 传回 run 线程收口文案
            if (policyOf(state, definition) == DetachPolicy.STOP_ON_DETACH) {
                long viewAt = store.viewTime(state.getSessionId());
                if (viewAt > 0 && System.currentTimeMillis() - viewAt > DETACH_STOP_MILLIS) {
                    log.info("agent 会话前端断开超阈值自动停止（省 token）, sessionId={}, agentKey={}",
                            state.getSessionId(), state.getAgentKey());
                    autoStopReasons.put(state.getSessionId(), "前端已断开，会话自动停止（节省资源，可重新发起）");
                    store.requestStop(state.getSessionId());
                    // 🔴 心跳线程不得 appendEvent：事件流是"整表读-改-写"，store 的约定是**单写者=run 线程**，
                    // 第二个线程追加会与之互相覆盖。停止事件由 run 线程收口统一补发
                    // （settle 的 STOPPED 分支，文案取上面的 autoStopReasons）。
                    // 注：实测发生过的"64 条→2 条、序号从 1 重启"并非此处引起，而是 store 把
                    // "读失败"当成"空表"回写截断历史——已在 RedisAgentSessionStore.appendEvent 修复。
                    Thread thread = runThreads.get(state.getSessionId());
                    if (thread != null) {
                        thread.interrupt();
                    }
                    return;
                }
            }
            // 🔴 存活信号只写独立轻键：状态键是整份快照的读-改-写，心跳线程若回写快照，
            // 会与 run 线程落快照互相丢更新（阶段/live 被回滚）——与 touchView 同一口径
            store.touchRun(state.getSessionId());
        } catch (Exception e) {
            log.warn("agent 会话心跳刷新失败, sessionId={}, error={}", state.getSessionId(), e.getMessage());
        }
    }

    // ---- 建后未起跑（startPaused）守卫 ----

    /**
     * 守卫心跳（每 20s）：刷新存活轻键并执行断开策略；超时未被 resume 则自动收口。
     * run 线程在场时期望每轮都跑它，见 {@link #refreshHeartbeat}——这里复用同一实现，
     * 保证「暂停等素材」与会话运行期的存活/断开语义一致。
     */
    private void guardDeferredStart(String sessionId) {
        DeferredStart deferred = deferredStarts.get(sessionId);
        if (deferred == null) {
            cancelDeferredGuard(sessionId);
            return;
        }
        refreshHeartbeat(deferred.state(), deferred.definition());
        boolean stopRequested;
        try {
            stopRequested = store.isStopRequested(sessionId);
        } catch (Exception e) {
            log.warn("未起跑会话停止键读取失败（按未停止处理）, sessionId={}, error={}",
                    sessionId, e.getMessage());
            stopRequested = false;
        }
        boolean timedOut = System.currentTimeMillis() - deferred.state().getStartedAt()
                > DEFERRED_START_TIMEOUT_MILLIS;
        if (!stopRequested && !timedOut) {
            return;
        }
        if (deferredStarts.remove(sessionId, deferred)) {
            cancelDeferredGuard(sessionId);
            try {
                store.clearControls(sessionId);
            } catch (Exception e) {
                log.warn("未起跑会话控制键清理失败（TTL 到期自动失效）, sessionId={}, error={}",
                        sessionId, e.getMessage());
            }
            finishDeferredStart(deferred.state(), timedOut
                    ? "创建后长时间未开始（素材上传未完成），已自动停止"
                    : "等待素材期间会话被停止");
        }
    }

    /** 取消守卫任务（resume/stop/超时收口任一路径都要取消，避免定时任务泄漏） */
    private void cancelDeferredGuard(String sessionId) {
        ScheduledFuture<?> guard = deferredGuards.remove(sessionId);
        if (guard != null) {
            guard.cancel(false);
        }
    }

    /** 「建后未起跑」会话的终态收口：无 run 线程，快照/阶段/计划/事件由本侧一次写齐 */
    private void finishDeferredStart(AgentSessionState state, String reason) {
        state.setStatus(AgentSessionState.STOPPED);
        state.setEndedAt(System.currentTimeMillis());
        state.setError(reason);
        state.setLive(null);
        finalizeStages(state, AgentSessionState.STOPPED, reason);
        finalizePlan(state, AgentSessionState.STOPPED);
        store.saveState(state);
        emitAndPublish(state.getSessionId(), AgentEvent.STOPPED, "会话已停止：" + reason);
        if (streamHub != null) {
            streamHub.publishDone(state);
        }
    }

    /** 会话生效的断开策略：快照字段优先（发起时解析落定）；缺失/非法回落定义默认（兼容旧快照） */
    private DetachPolicy policyOf(AgentSessionState state, AutonomousAgentDefinition definition) {
        String name = state.getDetachPolicy();
        if (name != null) {
            try {
                return DetachPolicy.valueOf(name.trim());
            } catch (IllegalArgumentException ignored) {
                // 非法取值按定义默认处置，不因脏数据中断心跳
            }
        }
        return definition.detachPolicy();
    }

    private void transition(String sessionId, String status, String error) {
        AgentSessionState state = requireState(sessionId);
        state.setStatus(status);
        state.setError(error);
        state.setHeartbeat(System.currentTimeMillis());
        store.saveState(state);
        // 状态迁移即状态帧（pause/resume 后 SSE 客户端免轮询即时可见；hub 缺席为 no-op）
        if (streamHub != null) {
            streamHub.publishStatus(state);
        }
    }

    /** 直写 appendEvent 的点位统一补发 SSE 事件帧（seq≤0 落库失败不发；
     *  与 AgentSessionContext#emit 同口径，双写点共用一个语义） */
    private long emitAndPublish(String sessionId, String type, Object eventPayload) {
        long seq = store.appendEvent(sessionId, type, eventPayload);
        if (seq > 0 && streamHub != null) {
            streamHub.publishEvent(sessionId, seq, type, eventPayload, System.currentTimeMillis());
        }
        return seq;
    }

    private AgentSessionState requireState(String sessionId) {
        AgentSessionState state = store.getState(sessionId);
        if (state == null) {
            // ServiceException(SYS_ERR_MSG, WARN 级)＝只出人话错误信封，不触发全局异常邮件告警、
            // 不刷 ERROR 全文栈——会话快照过期后前端的 status/events 轮询与评价动作是正常现象，不是服务端故障。
            // 本类其余"用户动作时序/入参"类拒绝同理（真故障仍留 IllegalState/IllegalArgument 进告警射程）
            throw new ServiceException("会话不存在或已过期: " + sessionId);
        }
        return state;
    }

    private static String brief(Exception e) {
        String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
        return message.length() > 300 ? message.substring(0, 300) + "…" : message;
    }
}
