package com.bidr.llm.agent;

import com.bidr.kernel.exception.ServiceException;
import com.bidr.llm.agent.file.AgentCapabilityHealthProvider;
import com.bidr.llm.agent.file.AgentFileCapabilityResolver;
import com.bidr.llm.agent.file.AgentFileParseService;
import com.bidr.llm.agent.file.AgentFileStore;
import com.bidr.llm.agent.file.FileRef;
import com.bidr.llm.agent.sandbox.AgentSandbox;
import com.bidr.llm.agent.session.AgentEvent;
import com.bidr.llm.agent.session.AgentSessionService;
import com.bidr.llm.agent.session.AgentSessionState;
import com.bidr.llm.agent.session.AgentSessionStreamHub;
import com.bidr.llm.flow.*;
import com.bidr.llm.flow.trace.FlowTrace;
import com.bidr.llm.flow.trace.FlowTraceRecorder;
import com.bidr.llm.provider.DbAwareModelConfigProvider;
import com.bidr.llm.provider.ModelConfigProvider;
import com.bidr.llm.skill.*;
import com.bidr.platform.config.anno.ApiTrace;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.Data;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.util.StringUtils;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Title: AgentSessionController
 * Description: agent 通用控制与调试端点（llm 基础框架，业务零绑定）——两类 agent 统一入口：
 * <ul>
 *     <li><b>自主规划型</b>：经 {@link AgentSessionService} 发起会话 / 暂停 / 补语恢复 / 停止 /
 *     状态与事件流轮询（前端 AgentChat 组件的数据源）；</li>
 *     <li><b>flow 编排型</b>：注册表 / 编排存取 / 重置 / 执行轨迹（自 ChatBiController 上提泛化，
 *     skill 工作台与轨迹查看不再绑定 chatbi）。</li>
 * </ul>
 * 访问人经 {@link OperatorResolver} SPI 注入（llm 不依赖 authorization），无实现回落 anonymous。
 * 装配条件：类路径有 spring-webmvc 且未配置 {@code llm.agent-api.enabled=false}。
 * 鉴权沿用平台 /web/api 拦截链，不加 @IgnoreAuth。
 * 入参/时序类拒绝一律抛 {@link ServiceException}（框架现成构造＝SYS_ERR_MSG，WARN 级）：走错误信封给前端
 * 人话文案，同时够不上告警邮件的级别门槛（缺省 ERROR）、也不进全局兜底口刷 ERROR 全文栈——
 * 客户端点错、双击、页签过期不是服务端故障；真装配故障仍按 IllegalState/IllegalArgument 保留告警。
 *
 * @author Sharp
 * @since 2026/8/20
 */
@Slf4j
@RestController
@RequestMapping("/web/api/agent")
@RequiredArgsConstructor
@ConditionalOnClass(name = "org.springframework.web.servlet.mvc.method.annotation.SseEmitter")
@ConditionalOnProperty(prefix = "llm.agent-api", name = "enabled", havingValue = "true", matchIfMissing = true)
public class AgentSessionController {

    /** 轨迹列表默认条数上限（新→旧截断） */
    private static final int DEFAULT_TRACE_LIMIT = 50;

    /** fileId 形态闸（与 read_attachment 的入参闸同口径：[A-Za-z0-9_-]{1,128}） */
    private static final java.util.regex.Pattern SAFE_FILE_ID =
            java.util.regex.Pattern.compile("[A-Za-z0-9_-]{1,128}");

    private final AgentSessionService agentSessionService;

    private final FlowManagerService flowManagerService;

    private final FlowTraceRecorder flowTraceRecorder;

    /** flow 型注册表（可为空：应用未注册任何链时 flow 端点仅剩报错路径） */
    private final List<FlowDefinitionProvider> flowProviders;

    private final ObjectProvider<OperatorResolver> operatorResolver;

    /** skill 评价底座（会话整体评价入库；存储不可用时静默降级） */
    private final SkillRatingService skillRatingService;

    /** SSE 推送通道（hub 缺席=装配未启用，stream 端点报"未启用"错误信封，前端回落轮询） */
    private final ObjectProvider<AgentSessionStreamHub> streamHubProvider;

    /** 评价动作业务钩子（按 skillCode 分发；无实现时端点按请求体自组装直落底座） */
    private final List<AgentRatingListener> ratingListeners;

    /** 附件能力位与存储端口（能力模块/文档模块缺席时降级为空，不影响既有端点） */
    private final AgentFileCapabilityResolver fileCapabilityResolver;

    /** 附件预解析（发起前素材校验：上传即解析、前端轮询进度；文档模块缺席时状态置 SKIPPED） */
    private final AgentFileParseService fileParseService;

    /** 能力位运行级健康快照端口（探活件实现；缺席＝health 字段不输出＝旧前端全亮兼容） */
    private final ObjectProvider<AgentCapabilityHealthProvider> healthProvider;

    /**
     * 模型配置提供者（框架级通用能力：前端输入条显示「当前用的模型」）。
     * 用 ObjectProvider 注入——llm 模块裁剪部署时缺席也不影响其他端点。
     */
    private final ObjectProvider<ModelConfigProvider> modelConfigProvider;

    /** 单文件大小上限（MB）：llm.agent.files.max-size-mb，缺省 20 */
    @Value("${llm.agent.files.max-size-mb:20}")
    private long maxFileSizeMb = 20;

    /** 单会话附件数量上限：llm.agent.files.max-per-session，缺省 10 */
    @Value("${llm.agent.files.max-per-session:10}")
    private int maxFilesPerSession = 10;

    /** extEquals 查询参数 JSON 解析 */
    private final ObjectMapper objectMapper = new ObjectMapper();

    /** 评价快照保留天数缺省（业务有 {@link AgentRatingListener} 承接时以其 retentionDays 为准） */
    private static final int RATING_RETENTION_DAYS = 30;

    /**
     * 上传自动写入沙箱的守护线程池（2 线程＋有界队列 8）：fire-and-forget，上传响应不等待
     * 沙箱写入（沙箱半死/慢时最坏分钟级，不能把 best-effort 拖成用户可见上传失败）；
     * 队列满时记 warn 丢弃本次写入（对象存储仍是正源，模型可用工具补拉）。
     * <p>
     * 容量按<b>任务数</b>限界（R2-I1）：每个排队任务捕获一份上传字节，单文件上限
     * {@code llm.agent.files.max-size-mb} 缺省 20MB；峰值＝2 个在跑＋8 个排队 ≈200MB
     * （按缺省 20MB 估算；调大单文件上限需同步评估队列容量），落在本服务 1GB 堆
     * （{@code -Xmx1024m}）内的可控区间（原 256 容量最坏 ≈5.1GB，排队几十个即可能 OOM）。
     * 池为 static daemon、线程随 JVM 生命周期结束，故不注册 shutdown 钩子；全部任务 best-effort，
     * 进程退出时直接丢弃安全。拒绝处理器带 sessionId/文件名，被丢弃的写入可归因。
     */
    private static final ExecutorService SANDBOX_WRITE_EXECUTOR = new ThreadPoolExecutor(
            2, 2, 0L, TimeUnit.MILLISECONDS,
            new ArrayBlockingQueue<>(8),
            runnable -> {
                Thread thread = new Thread(runnable, "agent-sandbox-upload-write");
                thread.setDaemon(true);
                return thread;
            },
            (runnable, executor) -> {
                if (runnable instanceof SandboxWriteTask) {
                    SandboxWriteTask task = (SandboxWriteTask) runnable;
                    log.warn("附件自动写入沙箱任务队列已满（上限 8），本次跳过（不影响上传结果）: "
                                    + "sessionId={}, name={}",
                            task.sessionId, task.ref == null ? null : task.ref.name());
                } else {
                    log.warn("附件自动写入沙箱任务队列已满（上限 8），本次跳过（不影响上传结果）");
                }
            });

    /** 上传自动写入沙箱任务：携带 sessionId/文件名，被拒绝时供拒绝处理器归因（R2-I1） */
    private static final class SandboxWriteTask implements Runnable {

        private final AgentSessionController owner;

        private final String sessionId;

        private final FileRef ref;

        private final byte[] bytes;

        private SandboxWriteTask(AgentSessionController owner, String sessionId, FileRef ref, byte[] bytes) {
            this.owner = owner;
            this.sessionId = sessionId;
            this.ref = ref;
            this.bytes = bytes;
        }

        @Override
        public void run() {
            owner.doWriteUploadToSandbox(sessionId, ref, bytes);
        }
    }

    // ==================== agent 注册表与会话控制 ====================

    /**
     * 两类 agent 注册表清单：flow 型来自 {@link FlowDefinitionProvider}，
     * autonomous 型来自 {@link AutonomousAgentDefinition}（key 唯一性由各自注册机制保证）
     */
    @GetMapping("/agents")
    public List<AgentSummary> listAgents() {
        // 能力位是装配级事实（端口/工具在场与否），同一次请求内各 agent 共用一份
        List<String> capabilities = fileCapabilityResolver.current();
        // 运行级健康快照（探活件上报，声明级 capabilities 的运行级补充）：capabilities 空＝
        // 能力整体未启用，health 同步退化为空 map；探活端口缺席（旧宿主）＝null ⇒ 不 set
        // ⇒ JSON 不出该字段（旧前端全亮兼容）
        Map<String, String> health = capabilities.isEmpty() ? Collections.emptyMap()
                : Optional.ofNullable(healthProvider.getIfUnique())
                        .map(AgentCapabilityHealthProvider::snapshot).orElse(null);
        List<AgentSummary> result = new ArrayList<>();
        for (FlowDefinitionProvider provider : flowProviders) {
            AgentSummary summary = new AgentSummary();
            summary.setKey(provider.flowKey());
            summary.setDisplayName(provider.displayName());
            summary.setType("flow");
            summary.setSkillCode(provider.skillCode());
            summary.setCapabilities(capabilities);
            if (health != null) {
                summary.setHealth(health);
            }
            result.add(summary);
        }
        for (AutonomousAgentDefinition definition : agentSessionService.registeredAgents()) {
            AgentSummary summary = new AgentSummary();
            summary.setKey(definition.agentKey());
            summary.setDisplayName(definition.displayName());
            summary.setType("autonomous");
            summary.setSkillCode(definition.skillCode());
            summary.setCapabilities(capabilities);
            if (health != null) {
                summary.setHealth(health);
            }
            result.add(summary);
        }
        return result;
    }

    /**
     * 发起自主 agent 会话：立即返回状态快照（sessionId 供控制与轮询），业务执行体在 run 线程内进行。
     * 断开策略由发起方定义（同一 agent 不同页面场景需求不同）：传则覆盖、不传回落定义层默认。
     * <p>{@code startPaused=true}＝只建会话不起 run 线程（状态快照 PAUSED），供发起方先上传
     * 素材附件再 {@code /session/{id}/resume} 起跑：首轮提示词由 resume 时组装，附件天然入首轮。
     */
    @PostMapping("/session/start")
    public AgentSessionState start(@RequestBody SessionStartReq req) {
        if (req == null || !StringUtils.hasText(req.getAgentKey())) {
            throw new ServiceException("agentKey 不能为空");
        }
        DetachPolicy detachPolicy = null;
        if (StringUtils.hasText(req.getDetachPolicy())) {
            try {
                detachPolicy = DetachPolicy.valueOf(req.getDetachPolicy().trim());
            } catch (IllegalArgumentException e) {
                throw new ServiceException("detachPolicy 取值非法：" + req.getDetachPolicy());
            }
        }
        return agentSessionService.start(req.getAgentKey().trim(), req.getPayload(), operator(),
                detachPolicy, Boolean.TRUE.equals(req.getStartPaused()));
    }

    /**
     * 暂停会话（body 可带说明，事件流即时可见）；run 线程在下一检查点阻塞
     */
    @PostMapping("/session/{sessionId}/pause")
    public void pause(@PathVariable("sessionId") String sessionId,
                      @RequestBody(required = false) ControlReq req) {
        agentSessionService.pause(sessionId, req == null ? null : req.getNote());
    }

    /**
     * 恢复会话（body 可带补充指导语，注入下一轮上下文；「建后未起跑」会话可带 payload 补丁
     * 覆盖首轮业务参数——素材会话先建后补指令的场景，见 {@link ControlReq#getPayload()}）
     */
    @PostMapping("/session/{sessionId}/resume")
    public void resume(@PathVariable("sessionId") String sessionId,
                       @RequestBody(required = false) ControlReq req) {
        agentSessionService.resume(sessionId, req == null ? null : req.getGuidance(),
                req == null ? null : req.getPayload());
    }

    /**
     * 运行期插话（排队/插话功能，2026-11-18）：文本写入控制键，run 线程下一轮循环头作为
     * 一条用户消息（【用户插话】前缀）注入；GUIDANCE 事件即时发布，前端对话流立刻可见。
     * 仅 RUNNING 可插；多次插话排队（
 追加），同一轮一起注入。
     */
    @PostMapping("/session/{sessionId}/interject")
    public void interject(@PathVariable("sessionId") String sessionId,
                          @RequestBody(required = false) ControlReq req) {
        agentSessionService.interject(sessionId, req == null ? null : req.getText());
    }

    /**
     * 作答 LLM 提问（ask_user 阻塞等待中）：answer 与 skipped 至少其一；
     * 作答写入控制键由工具线程消费，问题状态随 status 轮询刷新
     */
    @PostMapping("/session/{sessionId}/answer")
    public void answer(@PathVariable("sessionId") String sessionId, @RequestBody AnswerReq req) {
        if (req == null || req.getQuestionId() == null) {
            throw new ServiceException("questionId 不能为空");
        }
        boolean skipped = Boolean.TRUE.equals(req.getSkipped());
        String answer = req.getAnswer() == null ? "" : req.getAnswer().trim();
        if (!skipped && answer.isEmpty()) {
            throw new ServiceException("作答内容与跳过至少其一");
        }
        agentSessionService.answer(sessionId, req.getQuestionId(), answer, skipped);
    }

    /**
     * 收口待确认口径（确认页裁决）：revised=false 一键确认认可自决口径；
     * revised=true 改口径（note 为新口径说明，业务侧据条目 impact 重算产出）。
     * 终态后仍可操作；业务写回（如草稿盖章/重生成）由前端另调业务端点完成，本端点只管状态收口
     */
    @PostMapping("/session/{sessionId}/confirmation/{confirmationId}/resolve")
    public com.bidr.llm.agent.session.AgentConfirmation resolveConfirmation(
            @PathVariable("sessionId") String sessionId,
            @PathVariable("confirmationId") int confirmationId,
            @RequestBody(required = false) ConfirmationResolveReq req) {
        boolean revised = req != null && Boolean.TRUE.equals(req.getRevised());
        return agentSessionService.resolveConfirmation(sessionId, confirmationId, revised,
                req == null ? null : req.getNote());
    }

    /**
     * 停止会话（幂等）：停止键跨实例生效 + 本实例线程中断加速收口
     */
    @PostMapping("/session/{sessionId}/stop")
    public void stop(@PathVariable("sessionId") String sessionId) {
        agentSessionService.stop(sessionId);
    }

    /**
     * 活跃会话列表（本人发起的非终态会话，新→旧；agentKey 可选过滤）：
     * 刷新/重连场景数据源——功能型任务（KEEP_RUNNING 策略）断开后台继续，
     * 页面重载后经本端点找回 sessionId 重连 AgentChat 继续跟进；
     * 业务维度（如资产生成的业务 agentCode）经快照 subject 前端自行筛
     */
    @GetMapping("/sessions/active")
    public List<AgentSessionState> activeSessions(@RequestParam(name = "agentKey", required = false) String agentKey) {
        return agentSessionService.activeSessions(operator(),
                StringUtils.hasText(agentKey) ? agentKey.trim() : null);
    }

    /**
     * 当前生效模型名（框架级通用能力；前端输入条展示「这次跑的是哪个模型」）。
     * <p>
     * 按 {@link DbAwareModelConfigProvider#PURPOSE_AGENT} 用途取**实际生效**值
     * （sys_config 参数 → llm.* yaml → 候选清单第一项逐级回落后的结果，不做二次猜测）。
     * 提供者缺席或读值异常一律回空串：展示项不阻断页面。
     * </p>
     * <p>
     * 候选清单（2026-12 页面级模型切换）：{@code listModelNames(AGENT)} 非空时才附加
     * {@code "models"} 键（未配不带该键——前端兼容读 {@code .model} 不变），前端据此渲染
     * 切换下拉；会话侧经模型覆盖控制键（主）／payload·resume 框架键 {@code modelName}（兼容面）提交，白名单校验在装配点。
     * </p>
     */
    @ApiTrace(log = false)
    @GetMapping("/model")
    public Map<String, Object> modelName() {
        String model = "";
        List<String> models = null;
        ModelConfigProvider provider = modelConfigProvider.getIfAvailable();
        if (provider != null) {
            try {
                model = provider.getModelName(DbAwareModelConfigProvider.PURPOSE_AGENT);
            } catch (Exception e) {
                model = "";
            }
            try {
                models = provider.listModelNames(DbAwareModelConfigProvider.PURPOSE_AGENT);
            } catch (Exception e) {
                models = null;
            }
        }
        Map<String, Object> result = new java.util.LinkedHashMap<>();
        result.put("model", model == null ? "" : model);
        if (models != null && !models.isEmpty()) {
            result.put("models", models);
        }
        return result;
    }

    /**
     * 会话状态快照（含失联判定：非终态心跳超时改写 STOPPED）。
     * 只读派生字段 {@code effectiveModel}＝会话当前生效模型（override 控制键 ＞ payload.modelName
     * ＞ 默认模型，与 run 装配同序；#168 供前端权威显示，含 PAUSED 仅控制键切换场景）
     */
    @ApiTrace(log = false)
    @GetMapping("/session/{sessionId}/status")
    public AgentSessionState status(@PathVariable("sessionId") String sessionId) {
        return agentSessionService.status(sessionId);
    }

    /**
     * 事件流增量读取（seq 大于 sinceSeq，前端 2s 轮询数据源）
     */
    @ApiTrace(log = false)
    @GetMapping("/session/{sessionId}/events")
    public List<AgentEvent> events(@PathVariable("sessionId") String sessionId,
                                   @RequestParam(name = "sinceSeq", defaultValue = "0") long sinceSeq) {
        return agentSessionService.events(sessionId, sinceSeq);
    }

    /**
     * 上传会话附件（P0a 附件协议）：multipart 字段名 {@code file}，落存储端口后追加
     * {@link AgentEvent#FILE_ATTACHED} 事件（前端 chips 与模型上下文的事件正源）。
     * 归属校验＝当前操作人与会话发起人一致（{@link OperatorResolver}）；<b>未登录/操作人解析不出
     * 一律 fail-closed 拒绝</b>（I-1）；终态会话同样放行（2026-11-19 用户终裁「没有结束的概念」：
     * 附件上下文以事件流为正源，终态期间登记的附件由下一次续跑 run 读到）；大小/数量上限读配置
     * {@code llm.agent.files.max-size-mb}（缺省 20）/ {@code llm.agent.files.max-per-session}（缺省 10）。
     * 事件写入失败（{@code attachFile} 返回 seq&lt;=0）不回 200——事件流是模型可见性的唯一正源（I-2）。
     * 响应为 {@link AgentFileView}（m-r2-7：不回传存储 key）；存储写失败（含元数据侧车失败）同样
     * 由端点转人话错误，不会出现"上传 200 但模型读不到"。
     * 能力未装配（无 {@link AgentFileStore} Bean）时明确拒绝——前端按 {@code /agents} 能力位不渲染入口。
     * <p>
     * 上传即写入（best-effort，异步）：事件落库后提交守护线程池，若会话沙箱<b>已存在</b>，把原件
     * 原始字节写到 {@code input/<原文件名>}（同名<b>覆盖为最新字节</b>；{@link AgentSandbox#putIfAlive}
     * 不创建沙箱）。<b>上传响应不等待沙箱写入</b>；任何失败（含 Bean 解析/任务提交被拒）只 warn，
     * 不改变上传成功语义（对象存储仍是正源，模型可用 {@code sandbox_put_attachment} 补拉）。
     * <p>
     * <b>暂存上传（{@code attach=false}，2026-11-17）</b>：只落存储不追加 file_attached 事件——
     * 供「发起前素材」先上传＋预解析（{@link AgentFileParseService}），解析通过后由
     * {@link #attachFile(String, String)} 在起跑前登记，模型上下文因此只含用户确认过的附件；
     * 删除暂存件走 {@link #deleteStagedFile(String, String)}。数量上限只约束已登记附件，
     * 暂存件在登记时再核（避免文件夹批量上传被半路截断）。
     */
    @PostMapping("/session/{sessionId}/files")
    public AgentFileView uploadFile(@PathVariable("sessionId") String sessionId,
                                    @RequestPart("file") MultipartFile file,
                                    @RequestParam(name = "attach", defaultValue = "true") boolean attach) {
        requireSessionOwner(sessionId);
        AgentFileStore fileStore = fileCapabilityResolver.fileStore();
        if (fileStore == null) {
            throw new ServiceException("附件能力未启用（对象存储或能力模块未装配）");
        }
        if (file == null || file.isEmpty()) {
            throw new ServiceException("上传文件不能为空");
        }
        if (file.getSize() > maxFileSizeMb * 1024L * 1024L) {
            throw new ServiceException("文件超过上限 " + maxFileSizeMb + "MB：" + file.getOriginalFilename());
        }
        if (attach && attachmentCount(sessionId) >= maxFilesPerSession) {
            throw new ServiceException("单会话附件数量已达上限 " + maxFilesPerSession + " 个");
        }
        byte[] bytes;
        try {
            bytes = file.getBytes();
        } catch (IOException e) {
            throw new ServiceException("读取上传文件失败：" + e.getMessage());
        }
        FileRef ref;
        try {
            ref = fileStore.put(sessionId, safeFilename(file.getOriginalFilename()),
                    file.getContentType(), bytes);
        } catch (ServiceException e) {
            throw e;
        } catch (Exception e) {
            // m-r2-2：存储实现（含元数据侧车）失败必须显式失败，不能 200 后让模型读不到
            log.warn("附件存储写入失败: sessionId={}, name={}, error={}",
                    sessionId, safeFilename(file.getOriginalFilename()), e.getMessage());
            throw new ServiceException("附件保存失败，请重试");
        }
        if (attach) {
            long seq = agentSessionService.attachFile(sessionId, ref);
            if (seq <= 0) {
                // I-2：事件流是模型附件可见性的唯一正源；写入失败不能静默返回 200
                throw new ServiceException("附件已存储但事件写入失败，请重试");
            }
        }
        // 沙箱已存在时上传即写入（best-effort 异步）：对象存储仍是正源，失败只 warn，绝不拖慢/改变上传结果
        writeUploadToSandbox(sessionId, ref, bytes);
        return AgentFileView.of(ref);
    }

    /**
     * 登记暂存附件（{@code attach=false} 上传的素材在起跑前逐件登记）：追加
     * {@link AgentEvent#FILE_ATTACHED}，此后该附件进入模型上下文/文件卡；已登记幂等返回。
     * <p>
     * 数量上限在此核（暂存阶段不核）：超限回人话，调用方（前端）应把该件标失败并让用户处理。
     * 终态会话同样放行（2026-11-19 用户终裁「没有结束的概念」：登记进事件流，由下一次续跑 run 消费）。
     */
    @PostMapping("/session/{sessionId}/files/{fileId}/attach")
    public AgentFileView attachFile(@PathVariable("sessionId") String sessionId,
                                    @PathVariable("fileId") String fileId) {
        requireSessionOwner(sessionId);
        FileRef ref = requireStoredFile(sessionId, fileId);
        if (isAttached(sessionId, fileId)) {
            return AgentFileView.of(ref);
        }
        if (attachmentCount(sessionId) >= maxFilesPerSession) {
            throw new ServiceException("单会话附件数量已达上限 " + maxFilesPerSession + " 个");
        }
        long seq = agentSessionService.attachFile(sessionId, ref, parsedCharsOf(sessionId, fileId));
        if (seq <= 0) {
            throw new ServiceException("附件已存储但登记失败，请重试");
        }
        log.info("暂存附件已登记: sessionId={}, fileId={}, name={}", sessionId, fileId, ref.name());
        return AgentFileView.of(ref);
    }

    /**
     * 删除/撤回会话附件（复用原「删除暂存件」端点，前端零新增 API）：<b>暂存（未登记）件</b>
     * 原行为不变——清对象存储＋解析状态；<b>已登记（file_attached 在场）件</b>改为<b>撤回</b>
     * （#161/#162 方案 A，2026-12-31，推翻原「不做撤回」口径）：追加
     * {@link AgentEvent#FILE_REMOVED} 事件，回放后名额释放（口径②「整个生命周期累计存活 10 个」）、
     * 下一次 run 的模型上下文不再注入该件（口径①：已进入历史轮次的附件同样允许撤回——每 run
     * 上下文按事件流重建，剔除简单一致）。撤回件与暂存件同口径物理删存储对象（事件流回放不依赖
     * 存储对象在场，删除失败只 warn 不影响撤回语义）。幂等：附件不存在/重复撤回（回放已不在场）
     * 均直接成功；撤回事件写失败（seq&lt;=0）不回 200——事件流是名额与上下文的唯一正源（I-2 同源）。
     */
    @PostMapping("/session/{sessionId}/files/{fileId}/delete")
    public void deleteStagedFile(@PathVariable("sessionId") String sessionId,
                                 @PathVariable("fileId") String fileId) {
        requireSessionOwner(sessionId);
        AgentFileStore fileStore = fileCapabilityResolver.fileStore();
        if (isAttached(sessionId, fileId)) {
            FileRef ref = fileStore == null ? null : fileStore.get(sessionId, fileId);
            long seq = agentSessionService.detachFile(sessionId, fileId, ref);
            if (seq <= 0) {
                throw new ServiceException("撤回事件写入失败，请重试");
            }
            log.info("已登记附件已撤回: sessionId={}, fileId={}", sessionId, fileId);
        }
        if (fileStore == null) {
            return;
        }
        FileRef ref = fileStore.get(sessionId, fileId);
        if (ref == null) {
            return;
        }
        fileParseService.forget(sessionId, fileId);
        try {
            fileStore.delete(ref);
        } catch (Exception e) {
            // 存储实现可能不支持删除（端口默认 no-op/实现抛错）：不影响前端移除/撤回
            log.warn("附件存储删除失败（不影响前端移除/撤回）: sessionId={}, fileId={}, error={}",
                    sessionId, fileId, e.getMessage());
        }
    }

    /** 产物读址有效期（秒）：与 BlobStore.DEFAULT_EXPIRE_SECONDS 同值（llm 不依赖 store-blob，本地对齐常量） */
    private static final long ARTIFACT_URL_TTL_SECONDS = 3600L;

    /** 产物读址续签响应：新鲜预签名地址＋有效期秒数 */
    public record ArtifactUrlView(String url, long ttlSeconds) {
    }

    /**
     * 会话产物读址续签（2026-11-20 真机反馈）：artifact 事件携带的预签名 URL 只有生成时刻约 1h
     * 有效，历史回放/隔天点击必过期——前端点击产物卡先调本口取新鲜地址再跳转，失败回落事件旧址。
     * 产物与附件同一命名空间（putArtifact 缺省复用 put），fileId 用 {@link AgentFileStore#get(String, String)}
     * 可解；权限口径与 files 端点一致（登录＋会话属主）。
     */
    @GetMapping("/session/{sessionId}/artifact/{fileId}/url")
    public ArtifactUrlView artifactUrl(@PathVariable("sessionId") String sessionId,
                                       @PathVariable("fileId") String fileId) {
        requireSessionOwner(sessionId);
        AgentFileStore fileStore = fileCapabilityResolver.fileStore();
        if (fileStore == null) {
            throw new ServiceException("附件能力未启用（对象存储或能力模块未装配）");
        }
        FileRef ref = fileStore.get(sessionId, fileId);
        if (ref == null || ref.key() == null || ref.key().isBlank()) {
            throw new ServiceException("产物不存在或存储引用缺失（fileId=" + fileId + "）");
        }
        return new ArtifactUrlView(fileStore.presignedUrl(ref, ARTIFACT_URL_TTL_SECONDS), ARTIFACT_URL_TTL_SECONDS);
    }

    /**
     * 发起前素材<b>预解析</b>（批量受理，幂等）：上传成功后前端立即调用，把解析结果提前暴露；
     * 解析线程池/状态见 {@link AgentFileParseService}。终态会话同样放行（登记进事件流，由下一次续跑 run 消费）。
     */
    @PostMapping("/session/{sessionId}/files/parse")
    public List<AgentFileParseService.ParseView> startParse(
            @PathVariable("sessionId") String sessionId,
            @RequestBody(required = false) FileIdsReq req) {
        requireSessionOwner(sessionId);
        List<String> fileIds = requireFileIds(req);
        List<AgentFileParseService.ParseView> result = new ArrayList<>();
        for (String fileId : fileIds) {
            result.add(fileParseService.start(sessionId, fileId));
        }
        return result;
    }

    /**
     * 预解析状态（批量轮询）：未知条目（进程重启/记录淘汰）按失败回，前端提示重试。
     */
    @GetMapping("/session/{sessionId}/files/parse")
    public List<AgentFileParseService.ParseView> parseStatus(
            @PathVariable("sessionId") String sessionId,
            @RequestParam(name = "fileIds") List<String> fileIds) {
        requireSessionOwner(sessionId);
        if (fileIds == null || fileIds.isEmpty()) {
            throw new ServiceException("fileIds 不能为空");
        }
        if (fileIds.size() > AgentFileParseService.MAX_BATCH) {
            throw new ServiceException("单次最多查询 " + AgentFileParseService.MAX_BATCH + " 个附件");
        }
        List<AgentFileParseService.ParseView> result = new ArrayList<>();
        for (String fileId : fileIds) {
            AgentFileParseService.ParseView view = fileParseService.status(sessionId, requireFileId(fileId));
            result.add(view == null ? AgentFileParseService.ParseView.missing(fileId) : view);
        }
        return result;
    }

    /**
     * 本会话附件清单（文件卡回显/刷新恢复的数据源）：以事件流为正源按净存活回放
     * （{@link #liveAttachmentRefs}——FILE_ATTACHED 登记、FILE_REMOVED 撤回）返回在场的附件，
     * 登记顺序输出；存储端口在场时经 {@link AgentFileStore#get(String, String)} 补全元数据，
     * 响应统一收窄为 {@link AgentFileView}（m-r2-7：不回传存储 key；事件重建的引用本身 key 为 null）。
     */
    @GetMapping("/session/{sessionId}/files")
    public List<AgentFileView> listFiles(@PathVariable("sessionId") String sessionId) {
        requireSessionOwner(sessionId);
        AgentFileStore fileStore = fileCapabilityResolver.fileStore();
        List<AgentFileView> result = new ArrayList<>();
        for (FileRef rebuilt : liveAttachmentRefs(sessionId).values()) {
            FileRef stored = fileStore == null ? null : fileStore.get(sessionId, rebuilt.fileId());
            result.add(AgentFileView.of(stored == null ? rebuilt : stored));
        }
        return result;
    }

    /**
     * 会话 SSE 推送通道（M18 棒2）：live/event/status/done 四类帧实时下发，免 2s 轮询——
     * 建连即回放 status 全量帧＋events(sinceSeq) 增量帧（重连不丢事件，SSE id=seq），
     * 之后由 run 线程经 hub 逐帧推送，终态发 done 后关流。会话不存在走平台错误信封
     * （非 2xx，前端据此回落轮询）；hub 未装配同口径报错。
     */
    @ApiTrace(log = false)
    @GetMapping(value = "/session/{sessionId}/stream", produces = "text/event-stream")
    public SseEmitter stream(@PathVariable("sessionId") String sessionId,
                             @RequestParam(name = "sinceSeq", defaultValue = "0") long sinceSeq) {
        AgentSessionStreamHub hub = streamHubProvider.getIfAvailable();
        if (hub == null) {
            throw new ServiceException("SSE 通道未启用");
        }
        // 会话校验复用 status（requireState/失联判定/在场信号刷新一站完成，直连不走轮询链路）
        AgentSessionState state = agentSessionService.status(sessionId);
        return hub.open(state, sinceSeq,
                since -> agentSessionService.events(sessionId, since), () -> {
                });
    }

    /**
     * 会话整体评价（AgentChat 结论区点赞/点踩；空=取消）：经 skill 评价底座入库，
     * ratingId=sessionId 同会话重复评价覆盖，ext 携 agentKey 与会话 subject 业务标识供运营统计筛选。
     * 读取回显走 {@code GET /rating/detail}（ratingId 即 sessionId）
     * <p>2026-12-02 每轮评价：请求携 {@code runIndex} 时 ratingId 改 {@code sessionId:runIndex}（按轮覆盖），
     * 不携＝会话级原口径（旧客户端零变化）。</p>
     */
    @PostMapping("/session/{sessionId}/rate")
    public void rate(@PathVariable("sessionId") String sessionId, @RequestBody SessionRateReq req) {
        AgentSessionState state = agentSessionService.status(sessionId);
        String rating = req == null || req.getRating() == null ? "" : req.getRating().trim();
        Integer runIndex = req == null ? null : req.getRunIndex();
        String ratingId = runIndex == null || runIndex <= 0
                ? state.getSessionId() : state.getSessionId() + ":" + runIndex;
        if (rating.isEmpty()) {
            skillRatingService.remove(state.getSkillCode(), ratingId);
            return;
        }
        SkillRatingRecord record = new SkillRatingRecord();
        record.setRatingId(ratingId);
        // 关联到 MySQL 对话记录（会话已落对话时用真实 conversationId，老会话/未落对话回落 sessionId）
        record.setConversationId(StringUtils.hasText(state.getConversationId())
                ? state.getConversationId() : sessionId);
        record.setMessageId(ratingId);
        record.setOperator(operator());
        record.setQuestion(state.getDisplayName());
        record.setAnswer(state.getSummary());
        record.setRating(rating);
        record.setMessageTime(state.getEndedAt() == null ? state.getStartedAt() : state.getEndedAt());
        record.setRatingTime(System.currentTimeMillis());
        if (StringUtils.hasText(req.getFeedback())) {
            record.getExt().put("feedback", req.getFeedback());
        }
        record.getExt().put("agentKey", state.getAgentKey());
        // 会话作用对象（定义经 sessionSubject 提供的业务标识，框架不解释其语义）随评价落 ext，
        // 运营统计按 extEquals 精确筛（如 InkHub 用 subject=空间 id 出"某空间的评价流水"）
        if (StringUtils.hasText(state.getSubject())) {
            record.getExt().put("subject", state.getSubject());
        }
        skillRatingService.save(state.getSkillCode(), record, retentionDays(state.getSkillCode()));
    }

    // ==================== 通用评价（skill 底座，flow/autonomous 两型统一） ====================

    /**
     * 回答评价（like/dislike，空=取消）：经 {@link AgentRatingListener} 钩子后落 skill 底座。
     * 业务侧（如 chatbi 对话正文双写）实现钩子按 skillCode 接管记录组装；无钩子时按请求体自组装，
     * operator 取 {@link OperatorResolver}。ratingId 业务自定（建议 conversationId:messageId）
     */
    @PostMapping("/rating/save")
    public void saveRating(@RequestBody RatingSaveReq req) {
        if (req == null || !StringUtils.hasText(req.getSkillCode())) {
            throw new ServiceException("skillCode 不能为空");
        }
        if (!StringUtils.hasText(req.getRatingId())) {
            throw new ServiceException("ratingId 不能为空");
        }
        String skillCode = req.getSkillCode().trim();
        String ratingId = req.getRatingId().trim();
        String rating = req.getRating() == null ? "" : req.getRating().trim();
        String operator = operator();
        AgentRatingListener listener = findRatingListener(skillCode);
        if (rating.isEmpty()) {
            if (listener != null) {
                listener.beforeRemove(skillCode, ratingId, operator);
            }
            skillRatingService.remove(skillCode, ratingId);
            return;
        }
        if (!"like".equals(rating) && !"dislike".equals(rating)) {
            throw new ServiceException("评价取值非法：" + rating);
        }
        SkillRatingRecord record = listener == null ? null : listener.beforeRate(skillCode, ratingId, rating, operator);
        if (record == null) {
            record = new SkillRatingRecord();
            record.setRatingId(ratingId);
            record.setConversationId(req.getConversationId());
            record.setMessageId(req.getMessageId());
            record.setOperator(operator);
            record.setQuestion(req.getQuestion());
            record.setAnswer(req.getAnswer());
            record.setRating(rating);
            record.setMessageTime(req.getMessageTime());
            if (req.getExt() != null) {
                record.getExt().putAll(req.getExt());
            }
        }
        if (record.getRatingTime() == null) {
            record.setRatingTime(System.currentTimeMillis());
        }
        skillRatingService.save(skillCode, record, retentionDays(skillCode));
    }

    /**
     * 单条评价读取（{@code /rating/save} 与 {@code /session/{id}/rate} 两个写口的对称读口）：
     * 前端恢复渲染时回显"已点赞/已点踩"点亮态的数据源。ratingId 口径同写口（会话评价=sessionId，
     * 通用评价=conversationId:messageId）；未评价或快照已超保留期返回空响应体
     */
    @GetMapping("/rating/detail")
    public SkillRatingRecord ratingDetail(String skillCode, String ratingId) {
        requireText(skillCode, "skill 标识");
        requireText(ratingId, "评价标识");
        return skillRatingService.get(skillCode.trim(), ratingId.trim());
    }

    /**
     * 评价运营统计（跨访问人聚合；汇总随筛选联动）：类型/评价人/时间段/关键词为通用维度，
     * 业务维度走 extEquals（JSON 对象串，如 {@code {"tableId":"xxx"}}，对记录 ext 精确匹配）
     */
    @GetMapping("/rating/stat")
    public SkillRatingStatRes ratingStat(String skillCode, String rating, String operator,
                                         Long startTime, Long endTime, String keyword, String extEquals) {
        requireText(skillCode, "skill 标识");
        SkillRatingFilter filter = new SkillRatingFilter();
        filter.setRating(StringUtils.hasText(rating) ? rating.trim() : null);
        filter.setOperator(StringUtils.hasText(operator) ? operator.trim() : null);
        filter.setStartTime(startTime);
        filter.setEndTime(endTime);
        filter.setKeyword(StringUtils.hasText(keyword) ? keyword.trim() : null);
        if (StringUtils.hasText(extEquals)) {
            try {
                filter.getExtEquals().putAll(objectMapper.readValue(
                        extEquals.trim(), new TypeReference<Map<String, String>>() {
                        }));
            } catch (Exception e) {
                throw new ServiceException("extEquals 非法 JSON：" + extEquals);
            }
        }
        return skillRatingService.list(skillCode.trim(), filter);
    }

    /**
     * 按 skillCode 找评价钩子（首个 supports 命中）
     */
    private AgentRatingListener findRatingListener(String skillCode) {
        for (AgentRatingListener listener : ratingListeners) {
            if (listener.supports(skillCode)) {
                return listener;
            }
        }
        return null;
    }

    /**
     * 评价快照保留天数：业务钩子优先（可与自己的对话保留期共用系统参数），无钩子回落缺省值。
     * 会话评价链只取钩子的保留策略、不取 {@code beforeRate} 的组装接管——会话快照口径字段
     * （displayName/summary/subject）只有会话侧拿得到，业务钩子拿到组装会丢这些维度
     */
    private int retentionDays(String skillCode) {
        AgentRatingListener listener = findRatingListener(skillCode);
        return listener == null ? RATING_RETENTION_DAYS : listener.retentionDays(skillCode);
    }

    // ==================== flow 编排管理（自 ChatBiController 上提泛化） ====================

    /**
     * skill 注册表（skill 下链清单 + 画布可用结点类型元数据，工作台启动数据源）
     */
    @GetMapping("/flow/registry")
    public FlowRegistryRes getFlowRegistry(String skillCode) {
        requireText(skillCode, "skill 标识");
        return flowManagerService.registry(skillCode.trim());
    }

    /**
     * 获取流程编排详情（库中无自定义时返回内置默认链）
     */
    @GetMapping("/flow/detail")
    public FlowDetailRes getFlowDetail(String flowKey) {
        requireText(flowKey, "流程标识");
        return flowManagerService.getFlow(flowKey.trim());
    }

    /**
     * 保存流程编排（结构校验后落库，提示词即改即生效）
     */
    @PostMapping("/flow/save")
    public void saveFlow(@Validated @RequestBody FlowSaveReq req) {
        flowManagerService.saveFlow(req);
    }

    /**
     * 重置流程编排为内置默认链
     */
    @PostMapping("/flow/reset")
    public void resetFlow(String flowKey) {
        requireText(flowKey, "流程标识");
        flowManagerService.resetFlow(flowKey.trim());
    }

    /**
     * 流程执行轨迹列表（Redis 按访问人保留，天数见系统参数）：
     * flowKey 过滤单链；skillCode 过滤该 skill 下全部链；都空返回本人全部（新→旧，截断 limit 条）
     */
    @ApiTrace(log = false)
    @GetMapping("/flow/traces")
    public List<FlowTrace.TraceRecord> listFlowTraces(String skillCode, String flowKey,
                                                      @RequestParam(name = "limit", defaultValue = "0") int limit) {
        List<FlowTrace.TraceRecord> traces = flowTraceRecorder.listTraces(
                StringUtils.hasText(flowKey) ? flowKey.trim() : null, operator());
        if (!StringUtils.hasText(skillCode) || traces.isEmpty()) {
            return cap(traces, limit);
        }
        String skill = skillCode.trim();
        Map<String, String> flowKeyToSkill = new HashMap<>();
        for (FlowDefinitionProvider provider : flowProviders) {
            flowKeyToSkill.put(provider.flowKey(), provider.skillCode());
        }
        List<FlowTrace.TraceRecord> filtered = new ArrayList<>();
        for (FlowTrace.TraceRecord record : traces) {
            if (skill.equals(flowKeyToSkill.get(record.getFlowKey()))) {
                filtered.add(record);
            }
        }
        return cap(filtered, limit);
    }

    /**
     * 流程执行轨迹详情（含 llm 提示词/回答、extract 输入/结果全文）
     */
    @GetMapping("/flow/trace/{traceId}")
    public FlowTrace.TraceRecord getFlowTrace(@PathVariable("traceId") String traceId) {
        requireText(traceId, "轨迹标识");
        FlowTrace.TraceRecord record = flowTraceRecorder.getTrace(traceId.trim());
        if (record == null) {
            throw new ServiceException("轨迹不存在或已过期: " + traceId);
        }
        return record;
    }

    // ==================== 私有工具 ====================

    /**
     * 当前访问人（OperatorResolver SPI，业务注入；无实现回落 null → 存储侧 anonymous）
     */
    private String operator() {
        OperatorResolver resolver = operatorResolver.getIfAvailable();
        if (resolver == null) {
            return null;
        }
        try {
            return resolver.currentOperator();
        } catch (Exception e) {
            log.warn("访问人解析失败，回落 anonymous, error={}", e.getMessage());
            return null;
        }
    }

    /**
     * 附件端点归属校验：<b>未登录/操作人解析不出即 fail-closed</b>（I-1：不再把 null 归一成
     * anonymous 后与 anonymous 会话"相等"）；已登录则比较当前操作人＝会话发起人。
     * 会话不存在由 status 抛"会话不存在或已过期"，不等抛人话拒绝
     * （ServiceException＝WARN 档，不进告警邮件射程）。
     */
    private AgentSessionState requireSessionOwner(String sessionId) {
        String current = operator();
        if (!StringUtils.hasText(current)) {
            throw new ServiceException("未登录，无法操作会话附件");
        }
        AgentSessionState state = agentSessionService.status(sessionId);
        if (!current.trim().equals(state.getOperator())) {
            // 不向非属主回显发起人标识（m-7 顺手收口）
            throw new ServiceException("无权操作该会话的附件");
        }
        return state;
    }

    /**
     * 附件事件按序回放为净存活集合（#161/#162 方案 A 的唯一回放口）：FILE_ATTACHED 登记、
     * FILE_REMOVED 撤回，按 fileId 去重、后到事件优先——同 fileId 先撤回后登记＝在场，
     * 先登记后撤回＝不在场。{@link #attachmentCount}/{@link #isAttached}/{@link #listFiles}
     * 与撤回闸共用本回放，名额与清单口径不再各写一遍（会话模型上下文侧同口径回放见
     * {@code AgentSessionContext}）。
     */
    private Map<String, FileRef> liveAttachmentRefs(String sessionId) {
        Map<String, FileRef> alive = new LinkedHashMap<>();
        for (AgentEvent event : agentSessionService.events(sessionId, 0)) {
            if (!(event.getPayload() instanceof Map)) {
                continue;
            }
            FileRef rebuilt = FileRef.fromEventPayload((Map<?, ?>) event.getPayload());
            if (rebuilt == null || rebuilt.fileId() == null) {
                continue;
            }
            if (AgentEvent.FILE_ATTACHED.equals(event.getType())) {
                alive.put(rebuilt.fileId(), rebuilt);
            } else if (AgentEvent.FILE_REMOVED.equals(event.getType())) {
                alive.remove(rebuilt.fileId());
            }
        }
        return alive;
    }

    /** 净存活附件数（事件流回放；上传/登记前置校验数量上限用——撤回即释放名额） */
    private int attachmentCount(String sessionId) {
        return liveAttachmentRefs(sessionId).size();
    }

    /** 该附件是否在场（净存活回放；登记幂等与撤回闸共用） */
    private boolean isAttached(String sessionId, String fileId) {
        return liveAttachmentRefs(sessionId).containsKey(fileId);
    }

    /** 取存储侧完整引用（登记/删除暂存件共用）：能力未装配与附件不存在都回人话 */
    private FileRef requireStoredFile(String sessionId, String fileId) {
        AgentFileStore fileStore = fileCapabilityResolver.fileStore();
        if (fileStore == null) {
            throw new ServiceException("附件能力未启用（对象存储或能力模块未装配）");
        }
        FileRef ref = fileStore.get(sessionId, requireFileId(fileId));
        if (ref == null) {
            throw new ServiceException("附件不存在或已被清理");
        }
        return ref;
    }

    /**
     * 预解析正文长度（只认 {@code DONE}）：发起前素材链路在登记附件时把「已解析」事实随
     * {@code file_attached} 落事件流，前端文件卡据此点亮（文档类模型读的是沙箱
     * {@code parsed/<名>.md}，不会再调 {@code read_attachment}，只靠工具调用探针永远点不亮）。
     * <p>
     * 状态缺席（运行期直传 / 服务重启后内存态丢失 / SKIPPED）返回 null＝不声明已解析。
     */
    private Integer parsedCharsOf(String sessionId, String fileId) {
        AgentFileParseService.ParseView parsed = fileParseService.status(sessionId, fileId);
        return parsed != null && AgentFileParseService.STATUS_DONE.equals(parsed.status())
                ? parsed.chars() : null;
    }

    /** 批量入参骨架校验：非空、带上限、每个 fileId 过形态闸 */
    private static List<String> requireFileIds(FileIdsReq req) {
        if (req == null || req.getFileIds() == null || req.getFileIds().isEmpty()) {
            throw new ServiceException("fileIds 不能为空");
        }
        if (req.getFileIds().size() > AgentFileParseService.MAX_BATCH) {
            throw new ServiceException("单次最多处理 " + AgentFileParseService.MAX_BATCH + " 个附件");
        }
        List<String> result = new ArrayList<>(req.getFileIds().size());
        for (String fileId : req.getFileIds()) {
            result.add(requireFileId(fileId));
        }
        return result;
    }

    /** fileId 形态闸（与 read_attachment 同一契约）：防带路径分隔符/控制字符的伪 id 进存储键 */
    private static String requireFileId(String fileId) {
        if (fileId == null || !SAFE_FILE_ID.matcher(fileId).matches()) {
            throw new ServiceException("附件标识非法");
        }
        return fileId;
    }

    /**
     * 上传即写入沙箱（best-effort，F-4/F-5/I-2）：<b>异步</b>提交守护线程池，上传响应不等待
     * 沙箱写入（底座半死/慢时最坏分钟级，同步执行会把 best-effort 变成用户可见上传失败）。
     * 任务内仅当会话沙箱<b>已存在</b>时把原始字节写到 {@code input/<原文件名>}——同名<b>覆盖为
     * 最新字节</b>（沙箱＝当前素材工作副本）；沙箱尚未创建则不起容器
     * （{@link AgentSandbox#putIfAlive} 契约：不创建返回 false），留待模型调用
     * {@code sandbox_put_attachment} 时从对象存储补拉。
     * <p>
     * 任何异常（含 Bean 解析 R1-S5、文件名清洗、任务提交被拒）只记 warn，<b>绝不改变上传端点结果</b>
     * ——对象存储与 file_attached 事件已落，沙箱侧写入只是优化项。
     * <p>
     * <b>非原子</b>（R2-S1，登记不修）：同一会话并发上传同名文件时两个任务可能被两个 worker 并发执行，
     * 最终沙箱内容是「完成更晚者」而非「上传更晚者」——极端情况下旧字节可能后到并覆盖新字节；对象存储
     * 始终为正源，模型可用 {@code sandbox_put_attachment} 补拉最新版。
     */
    private void writeUploadToSandbox(String sessionId, FileRef ref, byte[] bytes) {
        try {
            SANDBOX_WRITE_EXECUTOR.execute(new SandboxWriteTask(this, sessionId, ref, bytes));
        } catch (Exception e) {
            log.warn("附件自动写入沙箱任务提交失败（不影响上传结果）: sessionId={}, error={}",
                    sessionId, e.getMessage());
        }
    }

    /**
     * 线程池任务体（非原子：同会话极端并发下旧字节可能后落，对象存储为正源；R2-S1）：
     * 所有异常必须在任务内收口（守护线程上的未捕获异常不会回传给上传请求）
     */
    private void doWriteUploadToSandbox(String sessionId, FileRef ref, byte[] bytes) {
        try {
            AgentSandbox sandbox = fileCapabilityResolver.sandbox();
            if (sandbox == null) {
                return;
            }
            String name = safeFilename(ref == null ? null : ref.name());
            String targetPath = "input/" + name;
            boolean written = sandbox.putIfAlive(sessionId, targetPath, bytes);
            if (written) {
                // putIfAlive 同名覆盖为最新字节：targetPath 即实际落点（无改名语义）
                log.info("附件已随上传写入/覆盖会话沙箱: sessionId={}, name={}, path={}",
                        sessionId, name, targetPath);
            } else {
                // R2-S2：false 含两种来源——①沙箱尚未创建（正常且常见：Cube 内存表 miss /
                // OpenHands 会话缺失）②路径被底座折算或实例状态竞态。debug 仅留痕、不区分；
                // 级别压在 debug，正常路径不会污染日志
                log.debug("附件未写入会话沙箱（端口返回 false）: sessionId={}, name={}, path={}",
                        sessionId, name, targetPath);
            }
        } catch (Exception e) {
            log.warn("附件上传后写入沙箱失败（不影响上传结果）: sessionId={}, name={}, error={}",
                    sessionId, ref == null ? null : ref.name(), e.getMessage());
        }
    }

    /** 上传文件名清洗：取路径末段（兼容旧客户端带全路径），空名回落 file */
    private static String safeFilename(String originalFilename) {
        String name = originalFilename == null ? "" : originalFilename.trim();
        if (name.isEmpty()) {
            return "file";
        }
        name = name.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        return slash >= 0 ? name.substring(slash + 1) : name;
    }

    private List<FlowTrace.TraceRecord> cap(List<FlowTrace.TraceRecord> traces, int limit) {
        if (limit <= 0) {
            limit = DEFAULT_TRACE_LIMIT;
        }
        return traces.size() <= limit ? traces : new ArrayList<>(traces.subList(0, limit));
    }

    private static void requireText(String text, String name) {
        if (!StringUtils.hasText(text)) {
            throw new ServiceException(name + "不能为空");
        }
    }

    // ==================== 请求/响应 VO ====================

    /**
     * 发起会话请求：agentKey + 业务自由参数
     */
    @Data
    public static class SessionStartReq {

        /** agent 注册标识（AutonomousAgentDefinition#agentKey） */
        private String agentKey;

        /** 业务参数（资产生成传选表清单、问数传问题等，由各 agent 定义自行解读） */
        private Map<String, Object> payload;

        /** 可选：断开策略覆盖（STOP_ON_DETACH 断开即停 / KEEP_RUNNING 后台继续可重连）；
         *  不传回落定义层默认——策略随页面场景定，由发起方定义 */
        private String detachPolicy;

        /** 可选：建后未起跑（缺省 false）——只建会话不启 run 线程，先传附件再 resume 起跑；
         *  见 {@link com.bidr.llm.agent.session.AgentSessionService#start} */
        private Boolean startPaused;
    }

    /**
     * 会话控制请求：pause 用 note（暂停说明）、resume 用 guidance（补充指导语）
     */
    @Data
    public static class ControlReq {

        /** 暂停说明（事件流展示） */
        private String note;

        /** 恢复指导语（注入下一轮上下文，「补 2 句继续」） */
        private String guidance;

        /** 运行期插话文本（排队/插话功能，注入下一轮上下文） */
        private String text;

        /**
         * 首轮 payload 补丁（仅「建后未起跑」会话生效，2026-11-17）：素材会话在上传前创建时
         * 用户指令/底稿还没落定，resume 时用本字段合并进 start payload 再组装首轮提示词
         * （键覆盖语义；普通暂停恢复忽略本字段）
         */
        private Map<String, Object> payload;
    }

    /**
     * 批量附件标识入参（暂存件登记/预解析端点用）
     */
    @Data
    public static class FileIdsReq {

        /** 会话内附件标识清单 */
        private List<String> fileIds;
    }

    /**
     * 作答 LLM 提问请求：answer 与 skipped 至少其一（skipped=true 时 answer 可空）
     */
    @Data
    public static class AnswerReq {

        /** 问题编号（status.questions 条目 id） */
        private Integer questionId;

        /** 作答文本（候选项选择或自由输入） */
        private String answer;

        /** 交由 AI 自行决策（跳过） */
        private Boolean skipped;
    }

    /**
     * 通用评价请求：rating 空=取消；无业务钩子接管时，下方字段供端点自组装记录
     */
    @Data
    public static class RatingSaveReq {

        /** skill 标识（必填，评价按 skill 隔离） */
        private String skillCode;

        /** 评价标识（必填，业务自定，如 conversationId:messageId / sessionId） */
        private String ratingId;

        /** 评价：like-点赞 / dislike-点踩 / 空-取消 */
        private String rating;

        /** 对话标识（自组装时透传） */
        private String conversationId;

        /** 被评价消息标识（自组装时透传） */
        private String messageId;

        /** 本轮用户提问摘要（自组装时透传） */
        private String question;

        /** 被评价的回答正文摘要（自组装时透传） */
        private String answer;

        /** 回答时间（毫秒时间戳，自组装时透传） */
        private Long messageTime;

        /** 业务维度扩展键值（自组装时透传，筛选走精确匹配） */
        private Map<String, String> ext;
    }

    /**
     * 会话评价请求：rating 空=取消；feedback 收集反馈文本（dislike 时弹层填）
     */
    @Data
    public static class SessionRateReq {

        /** 评价：like-点赞 / dislike-点踩 / 空=取消 */
        private String rating;

        /** 反馈文本（dislike 时收集原因，存 ext） */
        private String feedback;

        /** 轮次序号（1 起；非空＝按轮评价 ratingId=sessionId:runIndex，缺省＝会话级覆盖） */
        private Integer runIndex;
    }

    /**
     * 收口待确认口径请求：revised 空/false=一键确认；true=改口径（note 必填新口径说明）
     */
    @Data
    public static class ConfirmationResolveReq {

        /** 是否改口径（false=认可自决口径） */
        private Boolean revised;

        /** 新口径说明（revised=true 时必填，业务侧据此重算） */
        private String note;
    }

    /**
     * agent 注册表条目：key/名称/类型（flow|autonomous）/skillCode/能力位
     */
    @Data
    public static class AgentSummary {

        /** flow 型=flowKey；autonomous 型=agentKey */
        private String key;

        /** 显示名 */
        private String displayName;

        /** 类型：flow（编排型，调试+运行两阶段）| autonomous（自主规划型，仅运行） */
        private String type;

        /** 归属 skill（SkillWorkbench 编组） */
        private String skillCode;

        /**
         * 附件能力位（装配级声明，前端据此显隐控件）：{@code files.upload}（可上传）/
         * {@code files.read}（模型可读文件）；空列表＝附件能力整体不启用
         */
        private List<String> capabilities;

        /**
         * 能力位运行级健康快照（探活件上报，key=能力位名，value=up/down/unconfigured）：
         * 声明级 {@link #capabilities} 的运行级补充（探活失败只让前端徽标变灰，不改能力位与工具面）。
         * 探活端口缺席（旧宿主）时本字段<b>不输出</b>（前端全亮＝兼容）——🔴 {@code NON_NULL} 字段级
         * 钉死：宿主 Jackson 未配全局 non-null 时 null 也会序列化成 {@code "health":null}，
         * 前端 {@code health?.[cap]} 判定虽同样全亮，但字段缺席是跨宿主稳定的契约形态；
         * capabilities 空＝空 map 同步退化（{@code "health":{}} 照常输出）
         */
        @JsonInclude(JsonInclude.Include.NON_NULL)
        private Map<String, String> health;
    }
}
