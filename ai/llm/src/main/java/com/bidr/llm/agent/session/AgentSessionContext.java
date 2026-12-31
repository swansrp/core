package com.bidr.llm.agent.session;

import com.bidr.kernel.utils.BeanUtil;
import com.bidr.llm.agent.AgentLoopListener;
import com.bidr.llm.agent.AgentToolSurfaceSink;
import com.bidr.llm.agent.ToolSurfaceFacts;
import com.bidr.llm.agent.file.AgentArtifact;
import com.bidr.llm.agent.file.AgentFileStore;
import com.bidr.llm.agent.file.AttachmentContextAssembler;
import com.bidr.llm.agent.file.FileRef;
import com.bidr.llm.usage.ModelCallContext;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Title: AgentSessionContext
 * Description: 会话上下文——业务执行体（AutonomousAgentDefinition#start）与 llm 会话层的桥：
 * 事件上报（思考过程/工具轨迹/结论）、控制原语（停止/暂停阻塞）、结论摘要。
 * {@link #loopListener()} 产出的组合钩子直连 {@link com.bidr.llm.agent.ToolAgentRunner}：
 * log 转发事件流、shouldStop 接停止键与线程中断、awaitResumeIfPaused 阻塞等待恢复并
 * 返回恢复指导语（引擎注入下一轮上下文）
 *
 * @author Sharp
 * @since 2026/8/20
 */
@Slf4j
public class AgentSessionContext {

    /** 暂停检查点轮询间隔（毫秒）：阻塞等待恢复时的醒查周期 */
    private static final long PAUSE_POLL_MILLIS = 1000;

    /** awaitAnswer 哨兵返回：等待期间收到停止请求（工具侧报错文回传，引擎下轮头 shouldStop 收口） */
    public static final String AWAIT_STOPPED = "\u0000STOPPED";

    /** awaitAnswer 哨兵返回：超时未作答（工具侧引导 LLM 按合理默认继续） */
    public static final String AWAIT_EXPIRED = "\u0000EXPIRED";

    /** 作答控制键 JSON 解析（与 AgentSessionService#answer 组装口径一致） */
    private static final ObjectMapper ANSWER_OM = new ObjectMapper();

    /** live 快照持久节流间隔（毫秒）：300ms 级 live 帧不逐帧落 Redis，突发结束后由
     *  {@link #flushLiveIfDirty()} 在 run 线程下一写点补进快照，轮询兜底客户端不丢尾 */
    private static final long LIVE_PERSIST_INTERVAL_MILLIS = 1000;

    private final AgentSessionState state;
    private final AgentSessionStore store;
    private final Map<String, Object> payload;
    /** SSE 推送通道（M18 棒2；可空＝测试/未装配兼容，空时行为与改前一致） */
    private final AgentSessionStreamHub streamHub;
    private final AtomicReference<String> summary = new AtomicReference<>();
    /** live 节流期间有未持久帧（下一写点 flush） */
    private volatile boolean liveDirty = false;
    /** 上次 live 快照持久时刻（节流基准） */
    private volatile long lastLivePersistAt = 0L;
    /** 计划待办板（状态机下沉框架层）：真源是 state.plan 同一 list 引用，
     *  变更回调挂快照持久化＋状态帧；公开四方法保留为约定名桥接（见接入指南 §2.4） */
    private final PlanBoard planBoard;
    /** 已投递（已进入模型上下文）的附件 fileId 集合：{@link #pendingUserText()} 与
     *  {@link #markAttachmentsDelivered(Collection)} 共用一份去重账，同一附件只注入一次。
     *  写侧约定 run 线程（首轮注入与逐轮注入都发生在 run 线程）；并发集合兜扩展调用 */
    private final Set<String> deliveredAttachmentIds = ConcurrentHashMap.newKeySet();
    /** 附件事件增量扫描位点：seq 大于此值的事件尚未看过——逻辑上每轮只看新增段。
     *  <p>注意：位点只解决"重复注入"与"从哪之后找"；{@code AgentSessionStore#events(sessionId, since)}
     *  的存储实现仍可能全量反序列化后再过滤（Redis 现状），故 {@link #pendingUserText()} 开头
     *  先做廉价短路，无新增可能时连存储读都不发生 */
    private final AtomicLong attachmentScanSeq = new AtomicLong(0L);

    /** 终态续跑说明（一次性，首轮注入后即清）；普通会话恒 null＝零行为变化 */
    private final AtomicReference<String> continuationNote = new AtomicReference<>();

    /**
     * 会话对话主干（棒1「session 线程语义」）：本 session 历史事件经 {@code SessionThreadReducer}
     * 归约出的对话主干（用户句＋模型答复＋askUser 问答对），由会话层在 run 起跑前挂上，
     * {@code AbstractToolLoopAgent#start} 透传给 {@code ToolAgentRunner} 垫在 System 之后、
     * 本轮 User 之前。threadContext()=false 的定义会话层不读不归约 ⇒ 恒为空列表＝现行为不变
     */
    private volatile List<dev.langchain4j.data.message.ChatMessage> threadTrunk = Collections.emptyList();

    /** 会话对话主干（可空，null 归一为空列表；只读视图由 runner 拷贝使用） */
    public List<dev.langchain4j.data.message.ChatMessage> getThreadTrunk() {
        return threadTrunk;
    }

    public void setThreadTrunk(List<dev.langchain4j.data.message.ChatMessage> threadTrunk) {
        this.threadTrunk = threadTrunk == null ? Collections.emptyList() : threadTrunk;
    }

    public AgentSessionContext(AgentSessionState state, AgentSessionStore store, Map<String, Object> payload) {
        this(state, store, payload, null);
    }

    public AgentSessionContext(AgentSessionState state, AgentSessionStore store, Map<String, Object> payload,
                               AgentSessionStreamHub streamHub) {
        this.state = state;
        this.store = store;
        this.payload = payload;
        this.streamHub = streamHub;
        this.planBoard = new PlanBoard(state.getPlan(), this::persistAndPublishStatus);
    }

    /** 计划待办板（工具注册用：new AgentPlanTools(ctx.planBoard(), …)） */
    public PlanBoard planBoard() {
        return planBoard;
    }

    public String getSessionId() {
        return state.getSessionId();
    }

    public AgentSessionState getState() {
        return state;
    }

    /**
     * 本会话的用量计量身份（M14 棒5）：只装框架知道的三栏——会话标识、agent 键、发起人。
     * 空间/业务归属不在这里（框架不认空间语义），业务侧要按空间拆账自己经 sessionId 关联
     */
    public ModelCallContext usageIdentity() {
        return new ModelCallContext(state.getSessionId(), state.getAgentKey(), state.getOperator());
    }

    /** 启动参数（Controller 透传的业务结构，只读视图） */
    public Map<String, Object> getPayload() {
        return payload;
    }

    /**
     * 会话级模型覆盖只读口（sticky 模型切换，组① P-1 修复）：读模型覆盖控制键
     * （{@code store.readModelOverride}），run 装配期由 {@code AgentLiveModels#forSession}
     * 调用一次——取值优先级最高的一档（控制键 ＞ 启动 payload 框架键 ＞ 无覆盖）。
     * 读失败按无覆盖处理返回 null（装配是增强面，不阻断起跑）
     */
    public String readModelOverride() {
        try {
            return store.readModelOverride(state.getSessionId());
        } catch (Exception e) {
            log.warn("会话模型覆盖键读取失败（按无覆盖处理）, sessionId={}, error={}",
                    state.getSessionId(), e.getMessage());
            return null;
        }
    }

    /**
     * 会话宿主上下文快照（start 的请求线程经 {@link SessionContextContributor} 采集，随快照持久化）：
     * run 线程上的工具据此取本会话的项目/工号等归属信息。
     * <p>
     * 旧快照（字段上线前写入）、无贡献者、贡献者异常或返回空时统一返回<b>空 map（非 null）</b>——
     * 调用方不必判空，缺席时按无归属处理即可。
     */
    public Map<String, Object> getSessionContext() {
        Map<String, Object> context = state.getContext();
        return context == null ? Collections.emptyMap() : context;
    }

    /**
     * 取某格式最近产物的下载地址（通用查询，业务侧按需消费，如落库自动带 Word 地址）。
     * <p>不另设旁路缓存：产物以 {@link AgentEvent#ARTIFACT} 事件流为唯一正源
     * （generate_artifact / sandbox_fetch 生成时已 emit），此处按 seq 升序扫描取同格式最后一条的 url。
     * 无匹配返回 null。format 大小写不敏感。
     */
    public String latestArtifactUrl(String format) {
        if (format == null || format.trim().isEmpty()) {
            return null;
        }
        String want = format.trim().toLowerCase();
        String latest = null;
        for (AgentEvent ev : store.events(getSessionId(), 0)) {
            if (!AgentEvent.ARTIFACT.equals(ev.getType()) || !(ev.getPayload() instanceof Map)) {
                continue;
            }
            Map<?, ?> payload = (Map<?, ?>) ev.getPayload();
            Object fmt = payload.get("format");
            Object url = payload.get("url");
            if (fmt != null && want.equals(String.valueOf(fmt).toLowerCase())
                    && url != null && !String.valueOf(url).trim().isEmpty()) {
                latest = String.valueOf(url);
            }
        }
        return latest;
    }

    /**
     * 取某格式最近产物<b>引用</b>（通用查询，业务侧按需消费）：与 {@link #latestArtifactUrl}
     * 同源（{@code ARTIFACT} 事件流，seq 升序取同格式最后一条），但返回 file_id/name 等
     * 持久标识而不是预签名 url——业务可把 file_id 存库，用时再由
     * {@code AgentFileStore#get + presignedUrl} 现签（签名地址有有效期，不得当永久地址存）。
     * 无匹配返回 null。format 大小写不敏感。
     */
    public AgentArtifact latestArtifact(String format) {
        if (format == null || format.trim().isEmpty()) {
            return null;
        }
        String want = format.trim().toLowerCase();
        AgentArtifact latest = null;
        for (AgentEvent ev : store.events(getSessionId(), 0)) {
            if (!AgentEvent.ARTIFACT.equals(ev.getType()) || !(ev.getPayload() instanceof Map)) {
                continue;
            }
            Map<?, ?> payload = (Map<?, ?>) ev.getPayload();
            Object fmt = payload.get("format");
            Object fileId = payload.get("file_id");
            if (fmt == null || fileId == null || !want.equals(String.valueOf(fmt).toLowerCase())) {
                continue;
            }
            Object size = payload.get("size");
            latest = new AgentArtifact(String.valueOf(fileId),
                    payload.get("name") == null ? "" : String.valueOf(payload.get("name")),
                    size instanceof Number ? ((Number) size).longValue() : 0L,
                    payload.get("mime") == null ? null : String.valueOf(payload.get("mime")),
                    String.valueOf(fmt),
                    payload.get("url") == null ? null : String.valueOf(payload.get("url")));
        }
        return latest;
    }

    /** 结论摘要（FINISHED 时前端展示；多次调用以最后一次为准） */
    public void setSummary(String text) {
        summary.set(text);
    }

    public String takeSummary() {
        return summary.get();
    }

    // ---- 事件上报 ----

    /** 追加过程事件（见 AgentEvent 类型常量），返回事件 seq；落库成功（seq&gt;0）时
     *  向 SSE 通道发布事件帧（SSE 客户端免轮询；轮询链路不受影响） */
    public long emit(String type, Object eventPayload) {
        flushLiveIfDirty();
        long seq = store.appendEvent(state.getSessionId(), type, eventPayload);
        if (seq > 0 && streamHub != null) {
            streamHub.publishEvent(state.getSessionId(), seq, type, eventPayload, System.currentTimeMillis());
        }
        return seq;
    }

    /** 过程日志便捷上报（LOG 事件） */
    public void log(String line) {
        emit(AgentEvent.LOG, line);
    }

    // ---- 会话附件（上传落事件流，读取口供业务拼 prompt） ----

    /**
     * 登记一份已落存储的会话附件：追加 {@link AgentEvent#FILE_ATTACHED} 事件（payload 只含
     * file_id/name/size/mime，key 不入事件），前端按事件流渲染文件卡。
     * 运行线程内业务自行追加附件走本方法；HTTP 上传端点经会话服务同口径落事件。
     *
     * @return 事件 seq
     */
    public long attachFile(FileRef file) {
        if (file == null) {
            throw new IllegalArgumentException("附件引用不能为空");
        }
        return emit(AgentEvent.FILE_ATTACHED, AgentEvent.fileAttachedPayload(file));
    }

    /**
     * 附件事件按序回放为净存活清单（#161/#162 方案 A 的上下文侧唯一回放口）：FILE_ATTACHED
     * 登记、FILE_REMOVED 撤回，按 fileId 去重、后到事件优先——同 fileId 先撤回后登记＝在场，
     * 先登记后撤回＝不在场。{@link #attachedFiles()}（首轮注入）与 {@link #pendingUserText()}
     * （逐轮增量）共用本回放，撤回件不再进入任何一轮模型上下文（HTTP 端点侧同口径回放见
     * {@code AgentSessionController}）。
     *
     * @param since 起始位点（与 {@code store.events(sessionId, since)} 同口径，只看 seq 大于该值的事件）
     * @return 净存活附件（按登记顺序）＋扫描到的最大 seq（增量位点推进用）
     */
    private LiveAttachments replayLiveAttachments(long since) {
        Map<String, FileRef> alive = new LinkedHashMap<>();
        long scannedTo = since;
        for (AgentEvent event : store.events(state.getSessionId(), since)) {
            if (event.getSeq() > scannedTo) {
                scannedTo = event.getSeq();
            }
            if (!(event.getPayload() instanceof Map)) {
                continue;
            }
            FileRef file = FileRef.fromEventPayload((Map<?, ?>) event.getPayload());
            if (file == null || file.fileId() == null) {
                continue;
            }
            if (AgentEvent.FILE_ATTACHED.equals(event.getType())) {
                alive.put(file.fileId(), file);
            } else if (AgentEvent.FILE_REMOVED.equals(event.getType())) {
                alive.remove(file.fileId());
            }
        }
        return new LiveAttachments(new ArrayList<>(alive.values()), scannedTo);
    }

    /** 净存活附件回放结果：在场清单＋事件段最大 seq（增量位点用） */
    private record LiveAttachments(List<FileRef> files, long scannedTo) {
    }

    /**
     * 本会话已上传附件清单（只读口，业务在 userPrompt/systemPrompt 拼入文件名与大小用）：
     * 以事件流为正源按净存活回放（{@link #replayLiveAttachments}）——HTTP 上传（请求线程）与
     * 运行期追加（run 线程）都可见，撤回件不在场，无需额外状态。
     * 返回的引用 key 为 null（事件协议不携带存储键）；需要读内容时经
     * {@code AgentFileStore#get(sessionId, fileId)} 换回完整引用再 {@code read/presignedUrl}。
     */
    public List<FileRef> attachedFiles() {
        LiveAttachments replay = replayLiveAttachments(0);
        // 首轮清单扫描同时建立增量位点（后续逐轮注入从这里往后找）；业务中途再调用本口不移动位点，
        // 避免把"已上传但尚未注入"的附件跳过
        if (attachmentScanSeq.get() <= 0) {
            attachmentScanSeq.set(replay.scannedTo());
        }
        return replay.files();
    }

    /**
     * 本轮新增附件说明（引擎每轮循环头调用，见 {@code AgentLoopListener#pendingUserText()}）：
     * 取事件流增量段里净存活的附件（{@link #replayLiveAttachments}——FILE_ATTACHED 登记、
     * FILE_REMOVED 撤回，尚未投递的部分），用
     * {@link AttachmentContextAssembler} 生成与首轮同口径的说明文本（白名单文本原文/
     * 其余给 file_id 指令由 {@code read_attachment} 读取），
     * 并记账防重复——首轮已拼进提示词的附件由
     * {@link #markAttachmentsDelivered(Collection)} 标记，这里只返回真正的新增件。
     * <p>
     * 返回 null 表示本轮无新增（无附件/存储端口缺席/新增件全部定位失败），引擎不追加任何消息。
     * <p>扫描逻辑按 seq 增量：只取上次位点之后的事件；<b>存储实现可能全量读取</b>
     * （Redis 现状＝反序列化整条事件流再过滤），故入口先做廉价短路（m-r2-4）：
     * 总开关关、首轮位点未建立（{@code attachmentScanSeq<=0}）、或附件存储端口缺席时，
     * 连 {@code store.events} 都不调用，直接返回 null。
     * <p>读失败只记 warn 并返回 null——附件注入是增强面，不阻断工具循环。
     */
    public String pendingUserText() {
        String note = continuationNote.getAndSet(null);
        String attachments = pendingAttachmentText();
        if (note == null || note.isEmpty()) {
            return attachments;
        }
        return attachments == null || attachments.isEmpty() ? note : note + "\n\n" + attachments;
    }

    /**
     * 终态续跑的「续跑说明」（一次性）：由 {@code AgentSessionService#resumeTerminal} 在起 run
     * 线程前挂上，引擎首轮循环头作为一条用户消息注入；消费一次即清（后续轮次不再重复）。
     */
    public void setContinuationNote(String note) {
        continuationNote.set(note == null || note.trim().isEmpty() ? null : note.trim());
    }

    private String pendingAttachmentText() {
        // I-r2-1 整体回退：开关关＝逐轮附件上下文也不注入（与首轮附件前置说明同口径）
        if (!AttachmentContextAssembler.resolveFileToolsEnabled()) {
            return null;
        }
        long since = attachmentScanSeq.get();
        if (since <= 0) {
            // m-r2-4 廉价短路：首轮附件清单扫描（attachmentContext→attachedFiles）已建立位点；
            // 位点<=0 说明本会话从未出现任何事件（正常会话 RUN_START 在 start 前落库，seq>=1）
            // 或从未走过首轮注入，无增量可找，不读事件流
            return null;
        }
        AgentFileStore earlyStore;
        try {
            earlyStore = BeanUtil.getBean(AgentFileStore.class);
        } catch (Exception e) {
            log.debug("附件存储端口解析不可用，逐轮注入跳过: sessionId={}, error={}",
                    state.getSessionId(), e.getMessage());
            return null;
        }
        if (earlyStore == null) {
            // 宿主未装配附件能力：无读取通道，与首轮注入同口径直接放弃（且不读事件流）
            return null;
        }
        List<FileRef> pending = new ArrayList<>();
        long scannedTo = since;
        try {
            // 增量段同样按净存活回放：登记后、下一轮注入前被撤回的附件不再进入本轮上下文
            LiveAttachments replay = replayLiveAttachments(since);
            scannedTo = replay.scannedTo();
            for (FileRef file : replay.files()) {
                if (file.fileId() == null || deliveredAttachmentIds.contains(file.fileId())) {
                    continue;
                }
                pending.add(file);
            }
            attachmentScanSeq.set(scannedTo);
        } catch (Exception e) {
            log.warn("运行期附件事件读取失败（本轮不追加附件上下文）, sessionId={}, error={}",
                    state.getSessionId(), e.getMessage());
            return null;
        }
        if (pending.isEmpty()) {
            return null;
        }
        String text = AttachmentContextAssembler.assemble(earlyStore, state.getSessionId(), pending,
                AttachmentContextAssembler.resolveInlineTextMaxBytes(),
                AttachmentContextAssembler.resolveInlineTotalMaxBytes());
        // 无论生成是否全部成功都记投递：坏附件每轮重试只会刷同样的 warn，不产生新信息。
        // 首批投递后事件已跳过，后续轮次不会重复进入本分支
        markAttachmentsDelivered(pending);
        return text.isEmpty() ? null : text;
    }

    /**
     * 标记附件已投递（进入模型上下文）：首轮前置注入（{@code AbstractToolLoopAgent#attachmentContext}）
     * 与运行期逐轮增量注入（{@link #pendingUserText()}）共用本口，同一 fileId 只注入一次。
     */
    public void markAttachmentsDelivered(Collection<FileRef> files) {
        if (files == null) {
            return;
        }
        for (FileRef file : files) {
            if (file != null && file.fileId() != null) {
                deliveredAttachmentIds.add(file.fileId());
            }
        }
    }

    /** LLM 流式实时内容上报（替换式：覆盖 state.live，与问数链 live 同口径）；
     *  适合高频推送：不进追加式事件流不膨胀存储——SSE 通道逐帧投递（300ms 级），
     *  快照持久按 1s 节流（节流期间置 dirty 由 {@link #flushLiveIfDirty()} 兜底），
     *  轮询拿到的永远是最新一帧；传 null 即清空（终态收口用，不走节流直接持久） */
    public void pushLive(String text) {
        state.setLive(text);
        if (streamHub != null) {
            streamHub.publishLive(state.getSessionId(), text);
        }
        if (text == null) {
            liveDirty = false;
            persistStages();
            return;
        }
        long now = System.currentTimeMillis();
        if (now - lastLivePersistAt >= LIVE_PERSIST_INTERVAL_MILLIS) {
            lastLivePersistAt = now;
            liveDirty = false;
            persistStages();
        } else {
            // 不落 Redis：突发帧由下一写点（emit/askQuestion/阶段等）flush 进快照
            liveDirty = true;
        }
    }

    // ---- 阶段上报（AgentStages 数据源：状态快照全量渲染 + stage 事件实时跳动） ----

    /**
     * 声明阶段清单（start 内尽早调用）：全部置 pending 落状态快照并逐段发 stage 事件；
     * 重复调用覆盖旧清单（以最后一次为准）
     */
    public void defineStages(AgentStage... stages) {
        state.setStages(new ArrayList<>(Arrays.asList(stages)));
        persistAndPublishStatus();
        for (AgentStage stage : state.getStages()) {
            emit(AgentEvent.STAGE, stage);
        }
    }

    /**
     * 阶段开始（running 打戳）；未声明的 key 忽略并记日志。
     * <p>对<b>已在 running</b> 的段重复调用＝只刷文案、不重置计时基线（等价 {@link #stageDetail}），
     * 长阶段用 stageStart 刷进度也不会把 elapsed 打回零；从终态重新起跑才重新打戳
     */
    public void stageStart(String key, String detail) {
        updateStage(key, AgentStage.RUNNING, detail, true);
    }

    /**
     * 阶段进行中详情刷新（不重置 startedAt 计时）：长阶段内部有推进节奏时刷新 detail 文案
     * （如「第 3/12 项 判分中…」），阶段条的 elapsed/预计剩余仍以 {@link #stageStart} 时刻为基线连续累计。
     * 仅对 running 段生效：pending 段（尚未 stageStart）与非 running 终态段一律忽略，
     * 避免把「还没开始」或「已完成」刷成进行中；未命中声明清单记日志
     */
    public void stageDetail(String key, String detail) {
        AgentStage target = findStage(key);
        if (target == null) {
            log.warn("阶段上报未命中声明清单, sessionId={}, key={}", state.getSessionId(), key);
            return;
        }
        if (!AgentStage.RUNNING.equals(target.getStatus())) {
            return;
        }
        target.setDetail(detail);
        persistAndPublishStatus();
        emit(AgentEvent.STAGE, target);
    }

    /** 阶段完成（detail 可携成果摘要，如「实体 12 / 维度 8」） */
    public void stageDone(String key, String detail) {
        updateStage(key, AgentStage.OK, detail, false);
    }

    /** 阶段失败（detail 携原因） */
    public void stageFail(String key, String detail) {
        updateStage(key, AgentStage.ERROR, detail, false);
    }

    /** 阶段跳过（如条件不满足直通） */
    public void stageSkip(String key) {
        updateStage(key, AgentStage.SKIPPED, null, false);
    }

    private void updateStage(String key, String status, String detail, boolean touchStart) {
        AgentStage target = findStage(key);
        if (target == null) {
            log.warn("阶段上报未命中声明清单, sessionId={}, key={}", state.getSessionId(), key);
            return;
        }
        // 同一 running 段重复 stageStart ＝ 进度刷新（消费方既有写法），保留原计时基线：
        // 重置会把阶段条的 elapsed/预计剩余反复归零；终态段重新起跑（重试/续跑）才重新打戳
        boolean wasRunning = AgentStage.RUNNING.equals(target.getStatus());
        target.setStatus(status);
        target.setDetail(detail);
        if (touchStart && !wasRunning) {
            target.setStartedAt(System.currentTimeMillis());
        }
        target.setEndedAt(AgentStage.RUNNING.equals(status) ? null : System.currentTimeMillis());
        persistAndPublishStatus();
        emit(AgentEvent.STAGE, target);
    }

    /** 按 key 取声明清单里的阶段（未声明返回 null） */
    private AgentStage findStage(String key) {
        for (AgentStage stage : state.getStages()) {
            if (stage.getKey() != null && stage.getKey().equals(key)) {
                return stage;
            }
        }
        return null;
    }

    /** 阶段快照落 store（写失败仅记日志，不阻断业务执行）；
     *  落快照同时刷新心跳：本方法由 run 线程调用（pushLive/阶段/计划等高频写入），
     *  或 run 线程阻塞于 LLM 闩期间与之时间互斥的 okhttp 流回调线程（live 帧经
     *  pushLive 落快照的路径）——两者时间上互斥，单写者实质保持；
     *  活动即存活信号——否则内存快照会把 Redis 心跳回滚为启动时刻，
     *  会话满 180s 后被查询侧误判执行实例失联 */
    private void persistStages() {
        try {
            // 🔴 暂停态对齐（Redis 整快照回写形态必需）：本 run 线程持有的 state 是私有副本，status
            // 恒为启动值 RUNNING；HTTP 侧 pause 经 transition 写进快照的 PAUSED 会被本线程下一次
            // 阶段/live/计划写点的整快照回写顶掉——若会话内有周期性持久写点的长阶段（如批量判分的
            // 部门段），暂停态永不显示。故每次落快照都按暂停控制键<b>重新投影</b> RUNNING⇄PAUSED：
            // 暂停事实不烙进私有副本，恢复后无需等线程走到 awaitResumeIfPaused（流式撰写报告这类长阶段
            // 根本不过该点），首个写点即自动回 RUNNING。终态不参与投影，防整快照回写把终态顶回运行态
            String copyStatus = state.getStatus();
            if (AgentSessionState.RUNNING.equals(copyStatus) || AgentSessionState.PAUSED.equals(copyStatus)) {
                state.setStatus(isPaused() ? AgentSessionState.PAUSED : AgentSessionState.RUNNING);
            }
            state.setHeartbeat(System.currentTimeMillis());
            store.saveState(state);
        } catch (Exception e) {
            log.warn("阶段快照写入失败（忽略）, sessionId={}, error={}", state.getSessionId(), e.getMessage());
        }
    }

    /** 语义变更点专用：落快照后向 SSE 通道发 status 帧（全量快照，SSE 客户端免轮询；
     *  hub 缺席时等价 persistStages）。全量持久本身已携带最新 live——顺手吞掉 pending
     *  的 live 脏标（否则后续 emit 的 flush 会把同一份快照冗余再写一遍） */
    private void persistAndPublishStatus() {
        liveDirty = false;
        lastLivePersistAt = System.currentTimeMillis();
        persistStages();
        if (streamHub != null) {
            streamHub.publishStatus(state);
        }
    }

    /** live 节流尾巴兜底：有未持久帧时立即落快照——保证突发结束后最终帧在 run 线程
     *  下一写点（emit/askQuestion/阶段/问题上报等）进快照，轮询兜底客户端不丢尾 */
    private void flushLiveIfDirty() {
        if (liveDirty) {
            liveDirty = false;
            lastLivePersistAt = System.currentTimeMillis();
            persistStages();
        }
    }

    // ---- 计划待办上报（前端清单勾选数据源：状态快照全量渲染，submit_plan/done_plan_item 工具桥） ----

    /**
     * 提交计划待办清单（会话开局阶段调用）：全部置 pending 落状态快照；
     * 重复调用覆盖旧清单（以最后一次为准），id 自 1 重排（PlanBoard 委托）
     */
    public void submitPlan(List<String> items) {
        planBoard.submit(items);
    }
    
    /** 待办挑勾（id 自 1；未命中返回 false 不变更） */
    public boolean donePlanItem(int id, String note) {
        return planBoard.done(id, note);
    }
    
    /** 待办标记执行中（开始做该条目前调用；同一时刻至多一条执行中，
     *  新开自动回退旧执行中为 pending；未命中返回 false 不变更） */
    public boolean startPlanItem(int id) {
        return planBoard.start(id);
    }
    
    /** 计划快照文本（工具回显供 LLM 掌握编号与进度）：每行「id. [x]/[>]/[ ] 文本」 */
    public String planText() {
        return planBoard.planText();
    }

    /** 计划进度单行摘要（start/done 挑勾回显用，避免每轮回显全量清单刷上下文）：
     *  如「计划进度：3/9 完成，执行中 #4」；待办编号 LLM 自己刚提交过，无需回灌全文 */
    public String planBrief() {
        return planBoard.planBrief();
    }

    // ---- 用户决策提问（ask_user 工具桥：问题落状态快照前端渲染卡片，作答经控制键消费） ----

    /**
     * 提交一个等待用户决策的问题：追加 state.questions 落快照并发 QUESTION 事件，
     * id 会话内自 1 递增（作答控制键按 id 匹配防串答）；前端随 status 轮询渲染问题卡片
     */
    public AgentQuestion askQuestion(String question, List<String> options) {
        List<AgentQuestion> list = state.getQuestions();
        if (list == null) {
            list = new ArrayList<>();
            state.setQuestions(list);
        }
        int id = list.isEmpty() ? 1 : list.get(list.size() - 1).getId() + 1;
        AgentQuestion item = new AgentQuestion(id, question, options);
        list.add(item);
        persistAndPublishStatus();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", item.getId());
        payload.put("question", item.getQuestion());
        payload.put("options", item.getOptions());
        emit(AgentEvent.QUESTION, payload);
        return item;
    }

    /**
     * 阻塞等待问题作答（工具线程内调用，1s 醒查）：每次醒查先看停止请求，再消费作答控制键
     * （questionId 匹配才生效，前序超时残留丢弃）；命中后置位 answered/skipped 落快照并
     * 发 ANSWERED 事件。返回用户答案文本；跳过返回 null（状态见 q.getStatus()）；
     * 停止返回 {@link #AWAIT_STOPPED}，超时置 expired 后返回 {@link #AWAIT_EXPIRED}
     */
    public String awaitAnswer(AgentQuestion q, long timeoutMillis) {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (true) {
            if (isStopRequested()) {
                return AWAIT_STOPPED;
            }
            String raw = store.consumeAnswer(state.getSessionId());
            if (raw != null) {
                String matched = applyAnswerIfMatched(q, raw);
                if (matched != MATCH_MISS) {
                    return matched;
                }
                // 不匹配的作答（前序超时问题残留）已消费丢弃，继续等待当前问题
            }
            if (System.currentTimeMillis() >= deadline) {
                q.setStatus(AgentQuestion.EXPIRED);
                q.setAnsweredAt(System.currentTimeMillis());
                persistAndPublishStatus();
                emit(AgentEvent.LOG, "提问 #" + q.getId() + " 等待超时未作答，按合理默认继续");
                return AWAIT_EXPIRED;
            }
            try {
                Thread.sleep(PAUSE_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return AWAIT_STOPPED;
            }
        }
    }

    /** 作答不匹配哨兵（与合法返回 null=跳过 区分） */
    private static final String MATCH_MISS = "\u0000MISS";

    /** 解析作答 JSON 并按 questionId 匹配落位：不匹配返回 MATCH_MISS；
     *  命中返回答案文本（跳过返回 null），状态置位并落快照发事件 */
    private String applyAnswerIfMatched(AgentQuestion q, String raw) {
        int questionId;
        String answer;
        boolean skipped;
        try {
            JsonNode node = ANSWER_OM.readTree(raw);
            questionId = node.path("questionId").asInt(-1);
            answer = node.path("answer").asText("").trim();
            skipped = node.path("skipped").asBoolean(false);
        } catch (Exception e) {
            log.warn("作答 JSON 解析失败丢弃, sessionId={}, error={}", state.getSessionId(), e.getMessage());
            return MATCH_MISS;
        }
        if (questionId != q.getId()) {
            return MATCH_MISS;
        }
        if (skipped || answer.isEmpty()) {
            q.setStatus(AgentQuestion.SKIPPED);
            q.setAnsweredAt(System.currentTimeMillis());
            persistAndPublishStatus();
            emit(AgentEvent.ANSWERED, "用户跳过了该问题，交由 AI 自行决策");
            return null;
        }
        q.setStatus(AgentQuestion.ANSWERED);
        q.setAnswer(answer);
        q.setAnsweredAt(System.currentTimeMillis());
        persistAndPublishStatus();
        emit(AgentEvent.ANSWERED, answer);
        return answer;
    }

    // ---- 待确认口径登记（自决口径收口闭环：登记落状态快照，终态后确认页逐条裁决） ----

    /**
     * 登记一条未经用户确认的自决口径：追加 state.confirmations 落快照并发 CONFIRMATION 事件，
     * id 会话内自 1 递增；同疑点（question 同文）重复登记去重不重发，防 LLM 重复提交刷条目
     */
    public AgentConfirmation addConfirmation(String question, String adopted, String evidence, String impact) {
        List<AgentConfirmation> list = state.getConfirmations();
        if (list == null) {
            list = new ArrayList<>();
            state.setConfirmations(list);
        }
        if (question != null) {
            for (AgentConfirmation c : list) {
                if (question.trim().equals(c.getQuestion())) {
                    return c;
                }
            }
        }
        int id = list.isEmpty() ? 1 : list.get(list.size() - 1).getId() + 1;
        AgentConfirmation item = new AgentConfirmation(id, question, adopted, evidence, impact);
        list.add(item);
        persistAndPublishStatus();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", item.getId());
        payload.put("question", item.getQuestion());
        payload.put("adopted", item.getAdopted());
        emit(AgentEvent.CONFIRMATION, payload);
        return item;
    }

    // ---- 控制原语 ----

    /** 停止请求（store 停止键或线程中断任一命中即视为停止） */
    public boolean isStopRequested() {
        return store.isStopRequested(state.getSessionId()) || Thread.currentThread().isInterrupted();
    }

    /** 暂停态检查（不阻塞） */
    public boolean isPaused() {
        return store.isPaused(state.getSessionId());
    }

    /**
     * 暂停阻塞（引擎每轮循环头调用）：暂停期间每秒醒查，恢复或停止时返回。
     * 暂停/恢复的时刻各补一条事件（前端状态条）；<b>不发 status 帧</b>——暂停/恢复的
     * 状态帧由 HTTP 侧 pause/resume 的 transition 落快照后发布（正确 PAUSED/RUNNING 状态），
     * 此处 ctx.state 的 status 仍是过期值（RUNNING），再发会把前端回跳到 RUNNING 最长
     * 一个暂停周期；返回恢复指导语（无则 null）
     */
    public String awaitResumeIfPaused() {
        if (!isPaused() || isStopRequested()) {
            return null;
        }
        emit(AgentEvent.PAUSED, "会话已暂停，等待恢复指令");
        while (isPaused() && !isStopRequested()) {
            try {
                Thread.sleep(PAUSE_POLL_MILLIS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        if (isStopRequested()) {
            return null;
        }
        // 恢复醒查：私有副本状态回落 RUNNING——暂停期间 persistStages 的对齐已把副本置为 PAUSED，
        // 不回落则恢复后首次阶段/live 写点又把快照顶回 PAUSED（与上方对齐同一根因的恢复侧）
        state.setStatus(AgentSessionState.RUNNING);
        String guidance = store.consumeResumeGuidance(state.getSessionId());
        emit(AgentEvent.RESUMED, guidance == null ? "会话已恢复" : "会话已恢复（附带用户补充指导）");
        if (guidance != null && !guidance.trim().isEmpty()) {
            emit(AgentEvent.GUIDANCE, guidance);
        }
        return guidance;
    }

    /**
     * 工具循环组合钩子：log→事件流、shouldStop→停止键+线程中断、
     * awaitResumeIfPaused→暂停阻塞（指导语由引擎注入下一轮上下文）
     */
    public AgentLoopListener loopListener() {
        return new AgentLoopListener() {
            @Override
            public void log(String line) {
                emit(AgentEvent.LOG, line);
            }

            @Override
            public boolean shouldStop() {
                return isStopRequested();
            }

            @Override
            public String awaitResumeIfPaused() {
                return AgentSessionContext.this.awaitResumeIfPaused();
            }

            /** 运行期新增附件（start 之后才上传）→ 下一轮头作为用户消息追加进上下文 */
            @Override
            public String pendingUserText() {
                return AgentSessionContext.this.pendingUserText();
            }

            /** 运行期插话（interject 端点排队）→ 下一轮头取走（一次性消费）注入模型上下文（U81） */
            @Override
            public String pendingInterjection() {
                return store.consumeInterjection(state.getSessionId());
            }

            /** 结构化工具事件：payload 键位与 relay §5.7 帧对齐，两路共用一个前端视图模型 */
            @Override
            public void onToolCall(String toolCallId, String toolName, String argumentsJson) {
                Map<String, Object> payload = new java.util.LinkedHashMap<>();
                payload.put("tool_call_id", toolCallId == null ? "" : toolCallId);
                payload.put("tool_name", toolName);
                payload.put("arguments", argumentsJson);
                emit(AgentEvent.TOOL_CALL, payload);
            }

            @Override
            public void onToolResult(String toolCallId, String toolName, String resultText) {
                Map<String, Object> payload = new java.util.LinkedHashMap<>();
                payload.put("tool_call_id", toolCallId == null ? "" : toolCallId);
                payload.put("tool_name", toolName);
                payload.put("output", resultText);
                emit(AgentEvent.TOOL_RESULT, payload);
            }

            /** 工具轮中间正文 ⇒ LLM_OUTPUT 事件（前端在工具组之间显示「边做边讲」一行） */
            @Override
            public void onAssistantText(String text) {
                if (text != null && !text.trim().isEmpty()) {
                    emit(AgentEvent.LLM_OUTPUT, text.trim());
                }
            }

            /** 工具面定形 ⇒ 转交台账（M14 棒2 装配单）；台账缺席时静默跳过 */
            @Override
            public void onToolsResolved(List<String> toolNames, String promptText) {
                reportToolSurface(toolNames, promptText);
            }

            /** 会话链事件流持工具结果全文（I4）⇒ 回捞的**优先**通道，可跨 run/跨实例取回
             *  （A10 起 run 内缓冲为兜底通道，本位只扩可捞范围，不再是卸载前置） */
            @Override
            public boolean supportsToolResultRecall() {
                return true;
            }

            /** 按 tool_call_id 只读回捞 TOOL_RESULT 事件全文（I13：只 events() 读，绝不 appendEvent）；
             *  同 id 多条取最后一条（cachedTools 重调各带新全文）；payload 非 Map 的历史 String 事件
             *  静默跳过；无命中返回 null 由工具侧回指令式错误文本 */
            @Override
            public String recallToolResult(String toolCallId) {
                if (toolCallId == null || toolCallId.trim().isEmpty()) {
                    return null;
                }
                String id = toolCallId.trim();
                String found = null;
                for (AgentEvent ev : store.events(state.getSessionId(), 0)) {
                    if (!AgentEvent.TOOL_RESULT.equals(ev.getType()) || !(ev.getPayload() instanceof Map)) {
                        continue;
                    }
                    Map<?, ?> map = (Map<?, ?>) ev.getPayload();
                    if (id.equals(map.get("tool_call_id"))) {
                        Object out = map.get("output");
                        found = out == null ? null : String.valueOf(out);
                    }
                }
                return found;
            }
        };
    }

    /**
     * 工具面定形落台账（M14 棒2）：sink 由能力台账模块实现，框架不装它时 {@code getBean} 返回 null
     * ⇒ 静默跳过，会话行为与改前逐字节一致。取 bean 与回调整体兜异常——台账是复盘链路，
     * 写不进去只记 warn，绝不把工具循环带崩（同 {@code AgentContextBudget} 的取参口径）。
     */
    private void reportToolSurface(List<String> toolNames, String promptText) {
        try {
            AgentToolSurfaceSink sink = BeanUtil.getBean(AgentToolSurfaceSink.class);
            if (sink == null) {
                return;
            }
            ToolSurfaceFacts facts = new ToolSurfaceFacts();
            facts.setSessionId(state.getSessionId());
            facts.setAgentKey(state.getAgentKey());
            facts.setSkillCode(state.getSkillCode());
            facts.setDisplayName(state.getDisplayName());
            facts.setOperator(state.getOperator());
            facts.setToolNames(toolNames == null ? Collections.emptyList() : new ArrayList<>(toolNames));
            facts.setPromptText(promptText);
            facts.setPayload(payload);
            sink.onToolsResolved(facts);
        } catch (Exception e) {
            log.warn("工具面定形落台账失败（不影响会话）, session={}, error={}", state.getSessionId(), e.getMessage());
        }
    }
}
