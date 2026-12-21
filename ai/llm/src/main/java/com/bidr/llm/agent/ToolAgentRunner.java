package com.bidr.llm.agent;

import com.bidr.kernel.utils.BeanUtil;
import com.bidr.llm.usage.ModelCallContext;
import com.bidr.llm.usage.ModelCallContexts;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.P;
import dev.langchain4j.agent.tool.Tool;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.agent.tool.ToolSpecifications;
import dev.langchain4j.data.message.*;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.TokenUsage;
import lombok.extern.slf4j.Slf4j;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Parameter;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * Title: ToolAgentRunner
 * Description: 通用自管 LLM 工具循环引擎（langchain4j function calling）：
 * 1) 自管轮次循环，突破 AiServices 0.33 内置「连续 10 轮工具调用」硬上限（上限见 AgentLoopOptions）；
 * 2) 上下文滑动窗口防多轮探索后膨胀（切点对齐非工具结果消息，避免拆散调用↔结果配对）；
 * 3) 触顶后追加收口指令强制产出结论而非报错；
 * 4) 模型委托/端点不支持工具或探索超限时回落直连一次产出；
 * 5) listener 停止信号或线程中断时收口返回 STOPPED（调用方走停止收口，不解析产出）。
 * 工具对象随会话传入（任务作用域生命周期，注册即传入），引擎不做全局注册表。
 * 仅依赖 langchain4j 与 slf4j，不含业务耦合
 *
 * @author Sharp
 * @since 2026/8/20
 */
@Slf4j
public class ToolAgentRunner {

    /** 工具参数 JSON 解析器（自实现：0.33 的 ToolExecutionRequestUtil 为包私有不可复用） */
    private static final ObjectMapper ARG_OM = new ObjectMapper();

    /**
     * 运行一个工具循环会话
     *
     * @param model        业务模型（引擎内部包日志代理，每轮请求/响应推 listener）
     * @param systemPrompt 系统提示（仅框架级通用纪律；空白表示无 system 槽，业务内容应拼入 userPrompt）
     * @param userPrompt   用户提示（业务角色/硬约束 + 任务目标 + 上下文）
     * @param toolObjects  工具对象清单（@Tool 注解方法，任务作用域实例）
     * @param options      轮次/窗口参数（null 走默认 30/60）
     * @param listener     业务钩子（null 视为 NONE：无日志、永不停止）
     * @return 会话结果（见 AgentLoopResult）
     */
    public AgentLoopResult run(ChatModel model, String systemPrompt, String userPrompt,
                               List<Object> toolObjects, AgentLoopOptions options, AgentLoopListener listener) {
        // 反射面重载＝既有调用点一律走这里：功能式清单为空，specs 采集与执行路由与改造前一字不差
        return run(model, systemPrompt, userPrompt, toolObjects,
                Collections.<FunctionalTool>emptyList(), options, listener);
    }

    /**
     * 运行一个工具循环会话（带函数式工具声明，M14 之后档三前置实证）
     *
     * @param functionalTools 声明式工具清单（名字＋说明＋参数 schema＋处理器）；null／空＝纯反射面，行为与上面重载一致。
     *                        与反射面合并成<b>同一份</b> specs 后才进收窄，所以勾选、装配单、准入名单对两条通道同源；
     *                        🔴 与反射面同名的声明整份失效（代码优先），冲突显形为一条 warn
     */
    public AgentLoopResult run(ChatModel model, String systemPrompt, String userPrompt,
                               List<Object> toolObjects, List<FunctionalTool> functionalTools,
                               AgentLoopOptions options, AgentLoopListener listener) {
        // 既有调用点一律走这里：无会话主干（空列表）＝与棒1 引入前的行为逐字节一致
        return run(model, systemPrompt, userPrompt, toolObjects, functionalTools, options, listener,
                Collections.<ChatMessage>emptyList());
    }

    /**
     * 运行一个工具循环会话（带会话对话主干，棒1「session 线程语义」）：
     * {@code threadTrunk} 为同 session 历史对话归约出的主干消息（见 {@link SessionThreadReducer}），
     * 在 System 消息之后、本轮新 User 消息之前按对话顺序垫入——每个 run 都带着会话主干，追问才连续。
     * 主干参与 token 预算切点（超预算最旧主干轮先出，保留 System＋本轮 User＋近段主干）；
     * 条数窗口（memoryWindow）不作用于主干。null/空主干＝与无主干重载行为一致
     *
     * @param threadTrunk 会话对话主干（UserMessage/AiMessage 混排，时序即对话顺序；null 视为空）
     */
    public AgentLoopResult run(ChatModel model, String systemPrompt, String userPrompt,
                               List<Object> toolObjects, List<FunctionalTool> functionalTools,
                               AgentLoopOptions options, AgentLoopListener listener,
                               List<ChatMessage> threadTrunk) {
        AgentLoopListener sink = listener == null ? AgentLoopListener.NONE : listener;
        AgentLoopOptions opt = options == null ? new AgentLoopOptions() : options;
        List<ChatMessage> trunk = threadTrunk == null ? Collections.<ChatMessage>emptyList() : threadTrunk;
        // 停止检查透传至 LLM 等待层：等待期间轮询停止键，跨实例停止键也能快速收口（不只靠线程中断）
        ChatModel logged = new LoggingModel(model, sink::log, sink::shouldStop);
        // ---- L1 上下文预算治理：阈值三级取值（option 正值 > sys_config > 默认全关，I9 关闭态零行为变化）----
        int offloadChars = AgentContextBudget.offloadChars(opt.getToolResultOffloadChars());
        int tokenBudget = AgentContextBudget.tokenBudget(opt.getContextTokenBudget());
        int previewChars = AgentContextBudget.previewChars();
        // I14：全部计数收敛在 run() 局部 RunStats 实例，runner 自身不新增任何字段（Spring 单例共享）
        RunStats stats = new RunStats(sink);
        stats.recallAvailable = sink.supportsToolResultRecall();
        // A10：回捞通道由框架两级自带（run 内缓冲 + 会话事件流），不再依赖链路能力位 ⇒
        // I5 语义升级：卸载恒有取回路径，`recallAvailable` 只决定「能否跨 run 回捞」，不再是卸载前置条件
        boolean offloadOn = offloadChars > 0;
        // A9/I15 回捞可用性唯一同源判据：卸载开启（指针句柄）或 token 预算开启（digest 行内句柄）任一为真；
        // 回捞工具注册与 digest 写句柄共此一刀，防"有句柄没工具/有工具没句柄"半开态。
        // I9：offloadChars=0 && tokenBudget=0（默认态）→ false：specs 不增工具、digest 不写句柄，关闭态逐字符不变
        boolean recallUsable = offloadOn || tokenBudget > 0;
        stats.recallUsable = recallUsable;
        Set<String> neverOffload = new HashSet<>(
                opt.getPinnedTools() == null ? Collections.emptySet() : opt.getPinnedTools());
        neverOffload.add("askUser");
        neverOffload.add(AgentToolRecall.TOOL_NAME);
        List<Object> effectiveTools = new ArrayList<>(toolObjects);
        if (recallUsable) {
            // 回捞工具仅在 recallUsable 时注册（A9 扩面：入场卸载指针与 digest 行内句柄两条回捞路径同源；
            // 默认零副作用，I9：关闭态 specs 与改造前逐条一致）；
            // 不登记 roundExemptTools——回捞实打实占轮次，轮次上限是回捞爆炸的最终兜底
            stats.recallTool = new AgentToolRecall(sink, AgentContextBudget.recallMaxPerRun(),
                    AgentContextBudget.recallMaxChars(), stats.lossy);
            effectiveTools.add(stats.recallTool);
        }
        // specs 采集与全部 executeTool 调用点一律走 effectiveTools（否则回捞工具反射找不到 holder）
        List<ToolSpecification> specs = new ArrayList<>();
        for (Object tools : effectiveTools) {
            specs.addAll(ToolSpecifications.toolSpecificationsFrom(tools));
        }
        // 函数式声明并到同一份 specs 清单（在收窄之前），于是"发给模型的 schema／装配单／准入名单"
        // 三处对两条通道仍是同一份数据；同名冲突在这里裁决＝代码优先，声明件整份不进面。
        Map<String, FunctionalTool> functionalByName = mergeFunctionalDeclarations(functionalTools, specs);
        // M14 棒6：工具面收窄（平台勾选）——落点在采集之后、上报之前，于是下面三件事是同一份数据：
        // 发给模型的 schema、装配单记录的工具名清单、执行期的准入名单。
        // "装配单里不存在那只工具"与"会话手里真的没有"因此不是两判据；模型幻觉出一个已收窄的名字也执行不到。
        // 未装过滤器 Bean＝清单原样；没装台账的工程与改造前逐字符一致。
        specs = restrictToolSurface(specs);
        Set<String> admittedToolNames = new HashSet<>(toolNamesOf(specs));
        // M14 棒2：工具面定形上报（装配单正源）。清单取自 specs 本身⇒与发给模型的那份逐字一致，
        // 含上面条件追加的回捞工具；同批带出 system 槽原文＝"当时那份提示词"的唯一真源
        // （它是本方法的入参，拼装过程不再可复现，不落这一笔就永久只能知道段名）；
        // 台账缺席时 listener 默认空实现，异常一律不外溢进循环
        notifyToolSurfaceResolved(specs, systemPrompt, sink);
        int fixedOverheadTokens = ContextTokenEstimator.estimateSpecs(specs);
        List<ChatMessage> messages = new ArrayList<>();
        // system 槽可空：无框架级纪律可发时不加 SystemMessage（业务内容由调用方拼入 user 提示）
        if (systemPrompt != null && !systemPrompt.trim().isEmpty()) {
            messages.add(SystemMessage.from(systemPrompt));
        }
        // 会话对话主干（棒1）：System 之后、本轮新 User 之前按对话顺序垫入（同 session 历史问答，
        // 见 SessionThreadReducer）；trunkSize 随驱逐收缩，trimToolMemory 据此定位本轮 User 消息
        int trunkSize = 0;
        if (!trunk.isEmpty()) {
            messages.addAll(trunk);
            trunkSize = trunk.size();
        }
        messages.add(UserMessage.from(userPrompt));
        Map<String, String> toolCache = new HashMap<>();
        try {
            long startMs = System.currentTimeMillis();
            boolean budgetHit = false;
            // 预算豁免工具累计耗时（ask_user 等交互等待类）：从预算检查中扣除，等待用户归来不立即触发收口
            long exemptMs = 0L;
            // 轮次上限本地化（roundLimit 可变）：续期闸（askBeforeCloseout）经用户确认后抬升它，
            // opt.getMaxRounds() 保持初始上限原值（续期询问文案与日志引用初始值）
            int roundLimit = opt.getMaxRounds();
            int extensionsUsed = 0;
            int round = 1;
            while (true) {
                // 轮次触顶续期闸（默认开，2026-11-14 用户拍板：轮数控制不该拦完工作，硬停止前先问人）：
                // 引擎合成一次 askUser 问「是否追加轮数继续」——用户选继续则抬升 roundLimit 继续跑；
                // 跳过/超时/拒绝一律回落收口路径（closeoutKeepTools 保证产出不丢）。
                // 仅作用于轮次触顶：budgetHit 的 break 在下方体内直接出去，不走本闸（续轮救不了
                // 时间预算）；askUser 未注册（准入名单没有）时闸自动跳过。判读按引擎自拟的选项
                // 原文精确匹配（工具回填「用户选择：<选项原文>」，跳过/超时的固定文案不含该串）
                if (round > roundLimit) {
                    if (opt.isAskBeforeCloseout() && extensionsUsed < opt.getMaxRoundExtensions()
                            && admittedToolNames.contains("askUser")) {
                        // 面向用户的措辞不暴露内部轮次预算数字（用户只关心「要不要继续」，不关心跑了几轮）；
                        // 续期授予的轮数仍按 opt.getRoundExtension() 内部抬升 roundLimit。
                        // continueOption 须与超时/跳过固定文案可区分（那两者含「并继续，」但不含「继续完成任务」），
                        // 下方按 contains(continueOption) 精确判读用户是否同意续期。
                        String continueOption = "继续完成任务";
                        String closeOption = "结束任务（按编排纪律完成收尾）";
                        ToolExecutionRequest askReq = ToolExecutionRequest.builder()
                                .id("round-extend-ask-" + (extensionsUsed + 1)).name("askUser")
                                .arguments("{\"question\":\"任务尚未完成，已执行较多步骤。是否继续完成剩余工作？\","
                                        + "\"optionsJson\":\"[\\\"" + continueOption + "\\\",\\\""
                                        + closeOption + "\\\"]\"}").build();
                        sink.log("轮次预算用尽（" + opt.getMaxRounds() + " 轮），向用户发起续期询问");
                        sink.onToolCall(askReq.id(), askReq.name(), askReq.arguments());
                        String askResult = executeTool(askReq, effectiveTools, admittedToolNames, functionalByName);
                        sink.onToolResult(askReq.id(), askReq.name(), askResult);
                        if (askResult != null && askResult.contains(continueOption)) {
                            extensionsUsed++;
                            roundLimit += Math.max(1, opt.getRoundExtension());
                            sink.log("用户同意续期（第 " + extensionsUsed + " 次），轮次上限 "
                                    + opt.getMaxRounds() + " → " + roundLimit);
                            messages.add(UserMessage.from("【预算续期】用户同意继续完成任务（第 "
                                    + extensionsUsed + " 次续期）。请继续完成未竟工作，不必向用户提及轮次/预算等内部机制。"));
                            // 落到本轮正体（round 未动：已是旧上限+1 ≤ 抬升后的 roundLimit）
                        } else {
                            sink.log("用户未同意续期，转入收口路径");
                            break;
                        }
                    } else {
                        break;   // 闸缺席（未开/无 askUser/续期额度尽）：原触顶语义直接收口
                    }
                }
                // 总时间预算检查：超预算不再发起新一轮，直接走收口路径（杜绝长跑无结论）
                if (opt.getBudgetSeconds() > 0
                        && System.currentTimeMillis() - startMs - exemptMs >= opt.getBudgetSeconds() * 1000L) {
                    budgetHit = true;
                    break;
                }
                if (sink.shouldStop() || Thread.currentThread().isInterrupted()) {
                    sink.log("工具循环第 " + round + " 轮前收到停止信号，会话收口");
                    log.info("工具循环第 {} 轮前收到停止信号，收口返回 STOPPED", round);
                    return AgentLoopResult.stopped(round - 1);
                }
                // 暂停检查点：阻塞至恢复或停止；恢复后再查一次停止（暂停等待期间收到停止请求则立即收口）
                String resumeGuidance = sink.awaitResumeIfPaused();
                if (sink.shouldStop() || Thread.currentThread().isInterrupted()) {
                    sink.log("暂停等待期间收到停止信号，会话收口");
                    return AgentLoopResult.stopped(round - 1);
                }
                if (resumeGuidance != null && !resumeGuidance.trim().isEmpty()) {
                    sink.log("恢复指导语已注入：" + resumeGuidance);
                    messages.add(UserMessage.from("【用户补充指导】" + resumeGuidance.trim()));
                }
                // 运行期附件增量：会话 start 之后才上传的附件在本轮头变成一条用户消息追加进上下文
                // （start 时已拼进首轮提示词的附件由会话侧记投递，这里只返回新增件；默认 null＝零行为变化）
                String pendingUserText = pendingUserText(sink);
                if (pendingUserText != null && !pendingUserText.trim().isEmpty()) {
                    messages.add(UserMessage.from(pendingUserText));
                    sink.log("附件上下文追加（第 " + round + " 轮）：新增附件说明 " + pendingUserText.length()
                            + " 字符已作为用户消息注入本轮上下文");
                }
                // 运行期插话（U81，2026-11-19 真机缺口：入队/GUIDANCE 上屏早已通，缺的就是模型上下文注入）：
                // 轮头一次性取走排队插话（多次按 \n 排队），带【用户插话】前缀注入本轮上下文——
                // 模型下一轮即看到；无插话 null＝零行为变化。GUIDANCE 事件入队时已上屏，这里不再发事件
                String interjection = sink.pendingInterjection();
                if (interjection != null && !interjection.trim().isEmpty()) {
                    messages.add(UserMessage.from("【用户插话】" + interjection.trim()));
                    sink.log("插话注入（第 " + round + " 轮）：用户运行期插话已进入本轮上下文");
                }
                trunkSize = trimToolMemory(messages, opt, fixedOverheadTokens, tokenBudget, stats, trunkSize);
                logContextMeter(sink, stats, messages, fixedOverheadTokens, tokenBudget, offloadOn);
                ChatResponse resp = logged.chat(ChatRequest.builder()
                        .messages(messages).toolSpecifications(specs).build());
                AiMessage ai = resp.aiMessage();
                messages.add(ai);
                if (!ai.hasToolExecutionRequests()) {
                    log.info("工具循环第 {} 轮给出结论，会话结束", round);
                    return AgentLoopResult.toolLoop(ai.text(), round);
                }
                // 工具轮「边做边讲」：本轮既有正文又有工具调用时，把正文交监听器落 llm_output，
                // 前端在工具组之间显示一行讲解（纯结论轮的正文走上面 return，不进此口，避免重复）
                if (ai.text() != null && !ai.text().trim().isEmpty()) {
                    sink.onAssistantText(ai.text());
                }
                // 逐个执行工具并回填结果：异常（参数解析失败/工具内部报错/工具未找到）一律转错误文本
                // 回给 LLM 自纠，绝不让单次工具失败击穿整个会话；调用/返回各推一条过程日志（会话事件流
                // 思考组可见）：参数/结果推全文供前端展开回看（后端转储口径由 sink 侧摘要，存储侧兜底截断）
                // ceremonyOnly 跟踪：本轮是否全部为轮次豁免工具（纯状态仪式，不消耗轮次配额）
                boolean ceremonyOnly = true;
                String breakerAdvice = null;
                for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
                    if (!opt.getRoundExemptTools().contains(req.name())) {
                        ceremonyOnly = false;
                    }
                    String cacheKey = req.name() + "\u0000" + (req.arguments() == null ? "{}" : req.arguments());
                    String cached = opt.getCachedTools().contains(req.name()) ? toolCache.get(cacheKey) : null;
                    if (cached != null) {
                                            sink.log("工具 " + req.name() + " 同参缓存命中，直接返回：" + fullText(cached));
                        sink.onToolCall(req.id(), req.name(), req.arguments());
                        sink.onToolResult(req.id(), req.name(), cached);
                        // 缓存存原文全文（执行结果真源）；命中路径照样施加卸载并配本次新 id 的指针
                        // （呈现形态分层，事件流全文齐全 → 新句柄可回捞，死循环论证见计划岔路 3）
                        appendToolResultMessage(messages, req, cached, neverOffload,
                                offloadChars, previewChars, true, stats);
                        continue;
                    }
                    sink.log("调用工具 " + req.name() + "(" + fullText(req.arguments()) + ")");
                    sink.onToolCall(req.id(), req.name(), req.arguments());
                    long toolStart = System.currentTimeMillis();
                    String toolResult = executeTool(req, effectiveTools, admittedToolNames, functionalByName);
                    if (opt.getBudgetExemptTools().contains(req.name())) {
                        long waited = System.currentTimeMillis() - toolStart;
                        exemptMs += waited;
                        sink.log("工具 " + req.name() + " 等待耗时 " + (waited / 1000) + "s，不计入会话时间预算");
                    }
                    if (opt.getCachedTools().contains(req.name()) && !toolResult.startsWith("【工具调用失败】")) {
                        toolCache.put(cacheKey, toolResult);
                    }
                    // I4：事件流先收全文（熔断器同样吃原文，防把指针当新失败模式计数）；入场再做卸载
                    sink.log("工具 " + req.name() + " 返回：" + fullText(toolResult));
                    sink.onToolResult(req.id(), req.name(), toolResult);
                    appendToolResultMessage(messages, req, toolResult, neverOffload,
                            offloadChars, previewChars, true, stats);
                    // 失败分类熔断：失败文本按规则集计数，同类累计达阈值时取回拉直方向的指令
                    // （本轮工具循环结束后注入一条用户消息，一次性语义）
                    if (opt.getFailureBreaker() != null && breakerAdvice == null) {
                        breakerAdvice = opt.getFailureBreaker().onToolResult(toolResult);
                    }
                }
                if (breakerAdvice != null) {
                    messages.add(UserMessage.from(breakerAdvice));
                    sink.log("失败模式熔断触发，已注入拉直指令：" + breakerAdvice);
                }
                // 轮次豁免：整轮只调纯仪式工具（如计划待办标记）时不消耗轮次配额（round-- 与
                // 迭代器 round++ 抵消，本轮免费）；时间预算不受豁免影响仍兜底，防无限仪式循环长跑
                if (ceremonyOnly) {
                    round--;
                    sink.log("本轮全部为轮次豁免工具（状态仪式），不消耗轮次配额");
                }
                // 业务终止短路：终结信号（如 finish 工具）已在本轮工具中确认时立即收口，
                // 不再发起下一轮（避免拿着全部上下文再跑一轮只为听一句告别）
                if (sink.shouldTerminate()) {
                    String terminal = sink.terminalText();
                    sink.log("业务终止信号已确认（第 " + round + " 轮），会话短路收口");
                    log.info("工具循环第 {} 轮收到业务终止信号，短路收口", round);
                    return AgentLoopResult.toolLoop(terminal == null ? "" : terminal, round);
                }
                // 自管轮次推进（原 for-increment；ceremonyOnly 的 round-- 在上方保持「本轮免费」语义）
                round++;
            }
            // 触顶/超预算收口：默认除 askUser 外不再携带工具定义，追加收口指令强制产出结论。
            // askUser 例外通道：链路注册了 askUser 时保留其规格并留例外口子——避免“已判真歧义
            // Must ask 但收口禁工具”被迫瞎猜（模型坚持问则执行一次拿到口径，随后无工具直出）。
            // closeoutKeepTools 扩面（2026-11-14 真机实锤驱动）：收尾动作本身就是工具的链路
            // （监理日志 save_supervision_log→finish）在旧口径下触顶即产出必丢库——收口轮保留
            // 登记集并把收口指令改口径为「先完成收尾工具再输出最终结论」；未登记链路工具面、
            // 指令文本与流程保持与旧实现逐字符/逐步一致（零行为变化）
            Set<String> keepNames = opt.getCloseoutKeepTools() == null
                    ? Collections.<String>emptySet() : opt.getCloseoutKeepTools();
            boolean keepClosing = !keepNames.isEmpty();
            List<ToolSpecification> closingSpecs = new ArrayList<>();
            Set<String> closingAllowed = new HashSet<>(keepNames);
            closingAllowed.add("askUser");
            for (ToolSpecification s : specs) {
                if (closingAllowed.contains(s.name())) {
                    closingSpecs.add(s);
                }
            }
            sink.log(budgetHit
                    ? (keepClosing
                            ? "会话总耗时达预算（" + opt.getBudgetSeconds() + "s），收口指令已发出，"
                                    + "先用收口保留工具完成收尾再输出最终结果"
                            : "会话总耗时达预算（" + opt.getBudgetSeconds() + "s），收口指令已发出，要求直接输出最终结果")
                    : (keepClosing
                            ? "工具探索达上限（" + opt.getMaxRounds() + " 轮），收口指令已发出，"
                                    + "先用收口保留工具完成收尾再输出最终结果"
                            : "工具探索达上限（" + opt.getMaxRounds() + " 轮），收口指令已发出，要求直接输出最终结果"));
            if (keepClosing) {
                StringBuilder keepList = new StringBuilder();
                for (ToolSpecification s : closingSpecs) {
                    if (keepList.length() > 0) {
                        keepList.append('、');
                    }
                    keepList.append(s.name());
                }
                messages.add(UserMessage.from("探索预算已用完，禁止再调用探索类工具。收口保留工具（" + keepList
                        + "）仍可使用：产出尚未落库/收尾的，先完成收尾动作（先存后收），再输出最终结论；"
                        + "仍存在影响结论口径且无法自决的真歧义时，可调用 askUser 向用户确认。"
                        + "请基于已有信息尽快输出最终结论。"));
            } else {
                messages.add(UserMessage.from("探索预算已用完，禁止再调用任何工具。唯一例外：仍存在影响结论口径"
                        + "且无法自决的真歧义时，可调用 askUser 向用户确认后立即输出最终结论。"
                        + "请基于已有信息立即输出最终结论。"));
            }
            trunkSize = trimToolMemory(messages, opt, fixedOverheadTokens, tokenBudget, stats, trunkSize);
            logContextMeter(sink, stats, messages, fixedOverheadTokens, tokenBudget, offloadOn);
            int closingLimit = Math.max(1, opt.getCloseoutMaxRounds());
            int closingRounds = 0;
            boolean executed = false;   // last 当前响应的工具请求是否已执行回填（防双执行/漏执行的真源标记）
            ChatResponse last = closingChat(logged, messages, closingSpecs);
            while (true) {
                if (!last.aiMessage().hasToolExecutionRequests() || executed) {
                    break;
                }
                if (closingRounds >= closingLimit) {
                    break;   // 上限尽：这批未执行请求交下方溢出块（执行完强制直出）
                }
                closingRounds++;
                executed = true;
                messages.add(last.aiMessage());
                executeClosingBatch(last.aiMessage(), messages, sink, effectiveTools,
                        admittedToolNames, functionalByName, neverOffload, offloadChars, previewChars, stats);
                if (sink.shouldTerminate()) {
                    // 业务终止短路：finish 类终结信号在收口轮确认即以终文本收口（不空烧告别轮）
                    String terminal = sink.terminalText();
                    sink.log("收口轮确认业务终止信号（第 " + closingRounds + " 批收口工具），短路收口");
                    log.info("工具循环收口段第 {} 批收到业务终止信号，短路收口", closingRounds);
                    return AgentLoopResult.toolLoop(terminal == null ? "" : terminal, opt.getMaxRounds());
                }
                if (closingRounds < closingLimit) {
                    // 保留链仍带收口工具面（save→finish 可连）；未登记链旧口径＝执行一次后无工具直出
                    last = keepClosing
                            ? closingChat(logged, messages, closingSpecs)
                            : logged.chat(ChatRequest.builder().messages(messages).build());
                } else {
                    last = logged.chat(ChatRequest.builder().messages(messages).build());
                }
                executed = false;
            }
            if (!executed && last.aiMessage().hasToolExecutionRequests()) {
                // 收口轮内模型坚持交工具调用（旧收口例外同形态）：执行这最后一批防丢终结信号，随后无工具直出
                executed = true;
                messages.add(last.aiMessage());
                executeClosingBatch(last.aiMessage(), messages, sink, effectiveTools,
                        admittedToolNames, functionalByName, neverOffload, offloadChars, previewChars, stats);
                if (sink.shouldTerminate()) {
                    String terminal = sink.terminalText();
                    sink.log("收口末批确认业务终止信号，短路收口");
                    return AgentLoopResult.toolLoop(terminal == null ? "" : terminal, opt.getMaxRounds());
                }
                logContextMeter(sink, stats, messages, fixedOverheadTokens, tokenBudget, offloadOn);
                last = logged.chat(ChatRequest.builder().messages(messages).build());
            }
            log.info("工具循环收口完成（上限 {} 轮 / 预算 {}s，超预算={}，收口工具批={}）",
                    opt.getMaxRounds(), opt.getBudgetSeconds(), budgetHit, closingRounds);
            String closingText = last.aiMessage().text();
            return AgentLoopResult.toolLoop(closingText == null ? "" : closingText, opt.getMaxRounds());
        } catch (UnsupportedOperationException e) {
            log.warn("模型委托不支持工具调用，回落直连生成: {}", e.getMessage());
            sink.log("模型不支持工具调用，回落直连生成");
            return AgentLoopResult.directFallback(logged.chat(userPrompt));
        } catch (RuntimeException e) {
            if (isInterrupted(e) || Thread.currentThread().isInterrupted()) {
                log.info("工具循环被线程中断（停止请求），收口返回 STOPPED");
                return AgentLoopResult.stopped(0);
            }
            if (isToolUnsupported(e)) {
                log.warn("模型端点不支持 function calling（{}），回落直连生成", e.getMessage());
                sink.log("模型端点不支持 function calling，回落直连生成");
                return AgentLoopResult.directFallback(logged.chat(userPrompt));
            }
            if (isToolLoopExceeded(e)) {
                log.warn("工具探索轮次超限（{}），回落直连生成", e.getMessage());
                sink.log("工具探索轮次超限，回落直连生成（基于已有上下文直接产出）");
                return AgentLoopResult.directFallback(logged.chat(userPrompt));
            }
            throw e;
        }
    }

    /** 日志包装工厂：非循环链路（如逐表小请求直连）复用同口径的逐轮日志与可中断等待；
     *  stopCheck 传 null 时仅响应线程中断（无停止键轮询） */
    public static ChatModel loggingModel(ChatModel delegate, Consumer<String> logSink) {
        return new LoggingModel(delegate, logSink, null);
    }

    /** 日志包装工厂（带停止键轮询）：等待 LLM 期间周期性检查停止信号，命中即弃子线程收口 */
    public static ChatModel loggingModel(ChatModel delegate, Consumer<String> logSink,
                                         BooleanSupplier stopCheck) {
        return new LoggingModel(delegate, logSink, stopCheck);
    }

    /** 工具参数/结果全文（事件流原文：前端「展开」可见全部内容；仅设宽裕上限防异常巨型返回击穿存储，
     *  常规防膨胀由下游承担——后端日志/进度记录经 sink 侧摘要，会话事件流由存储层兜底截断） */
    private static String fullText(String s) {
        if (s == null) {
            return "";
        }
        return s.length() <= FULL_TEXT_MAX ? s : s.substring(0, FULL_TEXT_MAX) + "…（内容过长已截断，共 " + s.length() + " 字）";
    }

    /** 事件流单条全文上限（宽裕值：正常工具返回远小于此；仅防 DB 探索类工具异常巨型输出） */
    private static final int FULL_TEXT_MAX = 50000;

    /** 工具参数/结果文本截断（摘要口径：后端日志/进度记录/收口摘要等防膨胀场景） */
    private static String brief(String s) {
        return brief(s, 300);
    }

    private static String brief(String s, int max) {
        if (s == null) {
            return "";
        }
        String one = s.replaceAll("\\s+", " ").trim();
        return one.length() > max ? one.substring(0, max) + "..." : one;
    }

    /** 收口段发起一次 generate：收口保留工具面非空时带上（模型可持续收尾 save→finish），
     *  空则纯文本直出——与旧收口「closingSpecs 空＝不带 specs」形态逐字符一致 */
    private ChatResponse closingChat(ChatModel model, List<ChatMessage> messages,
                                     List<ToolSpecification> closingSpecs) {
        ChatRequest.Builder builder = ChatRequest.builder().messages(messages);
        if (!closingSpecs.isEmpty()) {
            builder.toolSpecifications(closingSpecs);
        }
        return model.chat(builder.build());
    }

    /** 收口段执行一批工具请求并回填消息（I10：结果一律原文追加不卸载——收口段省 token 已无意义，
     *  丢信息代价最大；allowOffload=false 双保险，口径同旧收口例外通道） */
    private void executeClosingBatch(AiMessage ai, List<ChatMessage> messages, AgentLoopListener sink,
                                     List<Object> effectiveTools, Set<String> admittedToolNames,
                                     Map<String, FunctionalTool> functionalByName, Set<String> neverOffload,
                                     int offloadChars, int previewChars, RunStats stats) {
        for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
            sink.log("收口工具执行：" + req.name() + "(" + fullText(req.arguments()) + ")");
            sink.onToolCall(req.id(), req.name(), req.arguments());
            String closingResult = executeTool(req, effectiveTools, admittedToolNames, functionalByName);
            sink.log("收口工具 " + req.name() + " 返回：" + fullText(closingResult));
            sink.onToolResult(req.id(), req.name(), closingResult);
            appendToolResultMessage(messages, req, closingResult, neverOffload,
                    offloadChars, previewChars, false, stats);
        }
    }

    /** 执行单次工具调用：自反射调用 @Tool 方法，所有异常（参数 JSON 解析失败、工具不存在、
     *  工具内部抛出）一律转错误文本回给 LLM 自纠——不用 0.33 DefaultToolExecutor（其参数解析在
     *  try 外会击穿循环，且工具异常文案仅 t.toString()，NPE 等无 message 时模型无从自纠）
     *
     *  <p>M14 棒6：准入名单是收窄后的那份（{@code admittedToolNames}），与发给模型的 schema 同源。
     *  名字在反射面上找得到但不在准入名单＝平台本次把它勾掉了——这一条必须挡在执行期，
     *  否则"schema 里没有"只约束得住老实模型，约束不住幻觉出来的工具名。</p> */
    private static String executeTool(ToolExecutionRequest req, List<Object> toolObjects,
                                      Set<String> admittedToolNames, Map<String, FunctionalTool> functionalByName) {
        if (admittedToolNames != null && !admittedToolNames.contains(req.name())) {
            return "【工具调用失败】工具 '" + req.name() + "' 本次会话未启用（工具面已按平台勾选收窄），"
                    + "请改用可用工具清单里的名字";
        }
        // 函数式与反射两条通道的分流点：名字来自声明件即走 handler，否则原样进反射腿。
        // 顺序在准入之后——被勾掉的声明件同样执行不到，两条通道共用同一把闸。
        FunctionalTool declared = functionalByName == null ? null : functionalByName.get(req.name());
        if (declared != null) {
            return invokeFunctionalTool(req, declared);
        }
        Method method = toolMethodOf(toolObjects, req.name());
        if (method == null) {
            return "【工具调用失败】未找到工具 '" + req.name() + "'，请核对可用工具名后重试";
        }
        Object[] args;
        try {
            args = parseToolArgs(method, req.arguments());
        } catch (Exception e) {
            return "【工具调用失败】工具 '" + req.name() + "' 参数解析失败：" + e.getMessage()
                    + "。请修正参数（合法 JSON 且类型匹配）后重试";
        }
        try {
            Object result = method.invoke(method.getDeclaringClass().cast(holderOf(toolObjects, method)), args);
            return result == null ? "（工具无返回值）" : String.valueOf(result);
        } catch (InvocationTargetException e) {
            return toolErrorText(req.name(), e.getCause() != null ? e.getCause() : e);
        } catch (Exception e) {
            return toolErrorText(req.name(), e);
        }
    }

    /**
     * 函数式声明并入 specs 清单，并返回"名字 → 声明件"索引供执行期分流。
     *
     * <p>三条裁决顺序都收在这一个方法里：① 空名/null 声明跳过（数据面写坏一次，不该让整场会话手里没工具）；
     * ② 🔴 反射面已有同名＝<b>代码优先</b>，整份声明不进面并 warn——"一条配置顶掉已上线行为"是最难查的一类事故；
     * ③ 声明面内部同名只认第一份。被跳过的那份在执行期同样路由不到（索引里没有它），
     * 所以"模型看到的面"与"会话手里能调到的手"仍是一件事，不存在半开态。</p>
     */
    private static Map<String, FunctionalTool> mergeFunctionalDeclarations(List<FunctionalTool> functionalTools,
                                                                           List<ToolSpecification> specs) {
        Map<String, FunctionalTool> byName = new LinkedHashMap<>();
        if (functionalTools == null || functionalTools.isEmpty()) {
            return byName;
        }
        Set<String> reflectionNames = new HashSet<>(toolNamesOf(specs));
        for (FunctionalTool tool : functionalTools) {
            if (tool == null || tool.name() == null || tool.name().trim().isEmpty()) {
                log.warn("函数式工具声明无效（缺名字），本份忽略");
                continue;
            }
            if (reflectionNames.contains(tool.name())) {
                log.warn("函数式工具声明被忽略：反射面已有同名工具 {}（代码优先，配置不得顶掉已上线行为）",
                        tool.name());
                continue;
            }
            if (byName.containsKey(tool.name())) {
                log.warn("函数式工具声明重复：同名 {} 只认第一份", tool.name());
                continue;
            }
            byName.put(tool.name(), tool);
            specs.add(tool.spec());
        }
        return byName;
    }

    /** 函数式执行：参数 JSON 解析成扁平 Map 后交给 handler；两类失败（参数解析、handler 抛错）的文案
     *  与反射腿一字不差——模型看到的自纠提示不该因为工具来自哪条通道而不同 */
    private static String invokeFunctionalTool(ToolExecutionRequest req, FunctionalTool tool) {
        Map<String, Object> args;
        try {
            args = parseToolArgsToMap(req.arguments());
        } catch (Exception e) {
            return "【工具调用失败】工具 '" + req.name() + "' 参数解析失败：" + e.getMessage()
                    + "。请修正参数（合法 JSON 且类型匹配）后重试";
        }
        try {
            String result = tool.invoke(args);
            return result == null ? "（工具无返回值）" : result;
        } catch (Exception e) {
            return toolErrorText(req.name(), e);
        }
    }

    /** 工具参数 JSON → 扁平 Map（值＝JSON 原值，由 handler 自行按声明的 schema 取值转型）；
     *  非对象形态按"参数解析失败"处理，与反射腿同一出口 */
    private static Map<String, Object> parseToolArgsToMap(String argumentsJson) throws Exception {
        String json = argumentsJson == null || argumentsJson.trim().isEmpty() ? "{}" : argumentsJson;
        com.fasterxml.jackson.databind.JsonNode node = ARG_OM.readTree(json);
        if (!node.isObject()) {
            throw new IllegalArgumentException("参数不是 JSON 对象（实为 " + node.getNodeType() + "）");
        }
        return ARG_OM.convertValue(node, Map.class);
    }

    /** 工具面定形清单（按发给模型的 specs 原序去重；null 名跳过——理论不发生，防御性收口） */
    static List<String> toolNamesOf(List<ToolSpecification> specs) {
        List<String> names = new ArrayList<>();
        if (specs == null) {
            return names;
        }
        for (ToolSpecification spec : specs) {
            String name = spec == null ? null : spec.name();
            if (name != null && !name.trim().isEmpty() && !names.contains(name)) {
                names.add(name);
            }
        }
        return names;
    }

    /**
     * 工具面收窄（M14 棒6）：把平台勾选应用到已采集的工具清单上。
     *
     * <p>四条不变式，都在这一处收口：</p>
     * <ol>
     *   <li><b>没装过滤器＝零行为</b>：{@code BeanUtil} 取不到 Bean（含取 Bean 本身抛错）直接原样返回，
     *       不查上下文、不写日志，与改造前逐字符一致；</li>
     *   <li><b>只能减</b>：过滤器返回的名字必须是入参名字集的子集，出现未入参的名字＝越权加工具，
     *       整次过滤作废并退回原清单——勾选界面不该有"发明工具"这条路；</li>
     *   <li><b>空清单是合法结果</b>：返回空表＝"这一档一个都不勾"，照用；只有 {@code null} 表示不过滤，
     *       两者不得混用（三态语义由实现方保，框架这里不翻译）；</li>
     *   <li><b>故障退回未过滤</b>：过滤器抛异常＝额外收紧失败，结构性上限仍在代码的类型上，
     *       所以这里 fail open；让会话因为台账读不到而手里没工具，是拿运维腿去砍业务腿。</li>
     * </ol>
     */
    static List<ToolSpecification> restrictToolSurface(List<ToolSpecification> specs) {
        AgentToolSurfaceFilter filter;
        try {
            filter = BeanUtil.getBean(AgentToolSurfaceFilter.class);
        } catch (Exception e) {
            // 未装台账的工程走到这里就是终点：不 warn（那是每条会话一次的噪声），行为与改前一致
            return specs;
        }
        if (filter == null || specs == null || specs.isEmpty()) {
            return specs;
        }
        String agentKey = null;
        try {
            ModelCallContext ctx = ModelCallContexts.current();
            agentKey = ctx == null ? null : ctx.getAgentKey();
        } catch (Exception e) {
            log.warn("工具面收窄取会话身份失败（按不过滤处理）: error={}", e.getMessage());
            return specs;
        }
        List<ToolSpecification> restricted;
        try {
            restricted = filter.restrict(agentKey, specs);
        } catch (Exception e) {
            log.warn("工具面收窄执行失败（本次会话退回完整工具面）: agent={} error={}", agentKey, e.getMessage());
            return specs;
        }
        if (restricted == null) {
            return specs;
        }
        Set<String> admitted = new HashSet<>(toolNamesOf(specs));
        List<String> invented = new ArrayList<>();
        for (String name : toolNamesOf(restricted)) {
            if (!admitted.contains(name)) {
                invented.add(name);
            }
        }
        if (!invented.isEmpty()) {
            log.warn("工具面收窄被拒绝：过滤器返回了本次没有的工具名（勾选只能减）: agent={} 多出={}",
                    agentKey, invented);
            return specs;
        }
        if (admitted.contains(AgentToolRecall.TOOL_NAME) && !toolNamesOf(restricted).contains(AgentToolRecall.TOOL_NAME)) {
            // 回捞工具被勾掉＝上下文预算的取回路径没了（A9/I15 的半开态），如实 warn 让配置的人知道
            log.warn("工具面收窄移除了回捞工具 {}：本会话的超长工具结果将无法取回", AgentToolRecall.TOOL_NAME);
        }
        log.info("工具面收窄生效：agent={} 完整 {} 只 → 收窄后 {} 只", agentKey, admitted.size(),
                toolNamesOf(restricted).size());
        return new ArrayList<>(restricted);
    }

    /** 运行期附件上下文取数：listener 默认 null（无附件路径零行为），实现方抛错也吞在这里——
     *  附件注入是增强面，绝不因为一次存储读失败击穿整个工具循环 */
    private static String pendingUserText(AgentLoopListener sink) {
        try {
            return sink.pendingUserText();
        } catch (Exception e) {
            log.warn("运行期附件上下文读取失败（本轮跳过附件追加）: error={}", e.getMessage());
            return null;
        }
    }

    /** 工具面定形上报：listener 默认空实现（无台账即零行为），实现方抛错也吞在这里——
     *  台账是复盘链路，绝不改写会话结局也不中断循环 */
    private static void notifyToolSurfaceResolved(List<ToolSpecification> specs, String systemPrompt,
                                                  AgentLoopListener sink) {
        try {
            sink.onToolsResolved(toolNamesOf(specs), systemPrompt);
        } catch (Exception e) {
            log.warn("工具面定形上报失败（不影响会话）: error={}", e.getMessage());
        }
    }

    /**
     * 解析工具参数 JSON：按<b>发给模型的参数名</b>逐个取值并转目标类型。
     * <p>参数名口径必须与 schema 同源：langchain4j 生成 schema 时优先取 {@code @P(name=...)}，
     * 未声明才回落 Java 参数名；执行期若只认 Java 参数名，任何 snake_case 声明（如
     * {@code read_attachment} 的 file_id/max_chars）都会被解析成 null，基本类型参数随后在
     * {@code Method.invoke} 抛 {@code IllegalArgumentException}。故这里同口径优先 {@code @P.name}。
     * <p>空/缺省参数传 null，由工具方法自行处理。
     */
    private static Object[] parseToolArgs(Method method, String argumentsJson) throws Exception {
        Parameter[] params = method.getParameters();
        if (params.length == 0) {
            return new Object[0];
        }
        String json = argumentsJson == null || argumentsJson.trim().isEmpty() ? "{}" : argumentsJson;
        com.fasterxml.jackson.databind.JsonNode node = ARG_OM.readTree(json);
        Object[] args = new Object[params.length];
        for (int i = 0; i < params.length; i++) {
            P p = params[i].getAnnotation(P.class);
            String key = p != null && p.name() != null && !p.name().trim().isEmpty()
                    ? p.name().trim() : params[i].getName();
            com.fasterxml.jackson.databind.JsonNode v = node.path(key);
            args[i] = v.isMissingNode() || v.isNull() ? null : ARG_OM.convertValue(v, params[i].getType());
        }
        return args;
    }

    /** 工具异常转模型可读错误文本：无 message 的异常（如 NPE）补首个堆栈帧位置。
     *  ServiceException＝业务规则拒绝（权限不足/状态不允许/参数取值等确定性判定，业务码语义见调用方
     *  错误文案）——不能套「调整参数后重试」的通用引导：权限/状态类重试无效，改让模型按错误语义处理。 */
    private static String toolErrorText(String toolName, Throwable t) {
        String msg = t.getMessage();
        if (msg == null || msg.trim().isEmpty()) {
            StackTraceElement[] st = t.getStackTrace();
            msg = st != null && st.length > 0 ? "发生在 " + st[0] : "无详细错误信息";
        }
        String tail;
        if (t instanceof com.bidr.kernel.exception.ServiceException) {
            tail = "。该错误为业务规则拒绝：请按错误信息处理——若为参数取值问题可修正后重试一次；"
                    + "若为权限不足或状态不允许，换参数重试无效，请直接告知用户，不要重复相同调用";
        } else {
            tail = "。请根据错误信息调整参数后重试一次；仍失败则改用其他途径，不要重复相同的错误调用";
        }
        return "【工具调用失败】" + toolName + " 执行异常：" + t.getClass().getSimpleName() + "：" + msg + tail;
    }

    /** 按工具名定位 @Tool 方法（找不到返回 null，由执行层回错误文本给 LLM 自纠） */
    private static Method toolMethodOf(List<Object> toolObjects, String name) {
        for (Object obj : toolObjects) {
            for (Method m : obj.getClass().getMethods()) {
                Tool tool = m.getAnnotation(Tool.class);
                if (tool == null) {
                    continue;
                }
                String toolName = tool.name().isEmpty() ? m.getName() : tool.name();
                if (name.equals(toolName)) {
                    return m;
                }
            }
        }
        return null;
    }

    /** 定位持有指定 @Tool 方法的工具对象实例（反射 invoke 需实例） */
    private static Object holderOf(List<Object> toolObjects, Method method) {
        for (Object obj : toolObjects) {
            if (obj.getClass() == method.getDeclaringClass()) {
                return obj;
            }
        }
        return toolObjects.get(0);
    }

    /** 工具循环上下文滑动窗口（trunk-aware，棒1）：保留 system+会话主干+本轮 user（+摘要归档），
     *  其后中段只留最近 window 条；切点对齐到非工具结果消息，避免拆散「AI 工具调用↔结果」配对
     *  导致协议报错；钉住工具（如 askUser）的消息对被驱逐前提取到头部永久保留（用户已确认口径
     *  不可遗忘）；被驱逐的非钉住消息确定性压缩为摘要归档（零 LLM 成本）插入头部，模型裁窗后
     *  仍知探索过什么。
     *  <p>主干维度（棒1，组① P-2/P-5 收口）：主干=System 之后、本轮 User 之前的对话段。
     *  条数窗口<b>不作用于主干</b>（主干无工具消息，window 只管工具记忆）；token 预算<b>作用于主干</b>
     *  ——无论 body 段（本轮 User 之后）装不装得下，主干都按新→旧反向累加让位（P-2：body 自身
     *  超预算时主干同样参与驱逐，不再无界逸出预算），超预算最旧主干轮先出（保留 System＋本轮
     *  User＋近段主干），被驱逐主干轮的 assistant 句照常入 digest 归档（「· 轮结论：」行）。
     *  主干切点对齐轮首（P-5）：保留段整轮起整轮弃（回退对齐 UserMessage，不以孤立 AiMessage 开头），
     *  且至少保最近一轮（UserMessage 起头的轮，预算再紧也整轮保留）。
     *  主干为空（trunkSize=0）时各段边界与改造前逐值相同 ⇒ 行为逐字节一致（I9）。
     *  <p>token 维度预算（L1 治理，I11 双约束取更严）：条数切点算法一行不改（I9 关闭态逐条等价），
     *  tokenBudget&gt;0 时另算反向累加切点，两者取更严（max：保留段须同时满足两上限）后仍统一走
     *  同一段切点回退（I1）；
     *  驱逐出口唯一——无论哪个维度触发都走同一条 digest 路径（I12），不新增摘要格式、不新增 LLM 调用。
     *  <p>private（非公共 API，仅供 run() 内部调用）：token 切点与关闭态等价性经 run() 黑盒测试覆盖
     *  （签名含私有嵌套类型 RunStats，同包测试无法直打）。
     *  引用不变式：I1/I2/I3/I9/I11/I12/I15（A9：recallUsable 时 digest 行内写句柄+指令行，同源见 run()）
     *
     * @param trunkSize 当前在窗的主干消息条数（System 之后、本轮 User 之前；随驱逐收缩，
     *                  由 run() 持有并回传更新——主干含 UserMessage，不能靠扫描定位本轮 User）
     * @return 驱逐后的主干剩余条数（调用方回写 trunkSize）
     */
    private int trimToolMemory(List<ChatMessage> messages, AgentLoopOptions opt, int fixedOverheadTokens,
                               int tokenBudget, RunStats stats, int trunkSize) {
        // ---- 段定位：[0,sysEnd)=System | [sysEnd,userPos)=主干 | [userPos,userEnd)=本轮 User
        //      | [userEnd,headEnd)=旧摘要（0/1 条） | [headEnd,size)=工具记忆 ----
        boolean hasSystem = !messages.isEmpty() && messages.get(0) instanceof SystemMessage;
        int sysEnd = hasSystem ? 1 : 0;
        int userPos = Math.min(sysEnd + trunkSize, messages.size());
        int userEnd = Math.min(userPos + 1, messages.size());
        int headEnd = userEnd;
        String oldDigest = "";
        if (messages.size() > headEnd && messages.get(headEnd) instanceof UserMessage) {
            String t = ((UserMessage) messages.get(headEnd)).singleText();
            if (t != null && t.startsWith(DIGEST_PREFIX)) {
                String body = t.substring(DIGEST_PREFIX.length());
                // A9 幂等回收：旧摘要若含回捞指令行（DIGEST_PREFIX 之后第一行）先剥再续写，
                // 防多轮驱逐重拼时指令行重复；关闭态旧摘要本无指令行，剥离为空操作（I9 不受扰）
                if (body.startsWith(DIGEST_RECALL_GUIDANCE)) {
                    body = body.substring(DIGEST_RECALL_GUIDANCE.length());
                }
                oldDigest = body;
                headEnd = headEnd + 1;
            }
        }
        int window = opt.getMemoryWindow();
        // 步骤 A：条数切点——既有算法原样（-1=未触发）；主干在 [0,headEnd) 头段内，条数窗口不作用
        // （I-T1 memoryWindow 不作用于主干）；条数未超时不能直接 return，还须判 token 分支（I11）
        int fromCount = messages.size() <= headEnd + window ? -1 : messages.size() - window;
        // 步骤 B：token 切点——body 段从尾部反向累加估算（含 specs 固定开销 + 固定头段），
        // 超预算即止（I8 宁高不低）；主干维度（棒1，组① P-2 收口）：body 装得下与 body 自身
        // 超预算两条路径都执行主干新→旧反向累加——预算基数同源（fixed＋System＋本轮 User＋旧摘要槽），
        // body 装得下的既有路径行为逐字节不变（I9 红线，budget-0 一致性测试守卫）
        int fromToken = -1;
        int trunkFrom = -1;
        if (tokenBudget > 0) {
            long acc = (long) fixedOverheadTokens
                    + ContextTokenEstimator.estimateMessages(messages.subList(0, sysEnd))
                    + ContextTokenEstimator.estimateMessages(messages.subList(userPos, headEnd));
            if (messages.size() > headEnd) {
                int i = messages.size() - 1;
                while (i >= headEnd) {
                    int est = ContextTokenEstimator.estimateMessage(messages.get(i));
                    if (acc + est > tokenBudget) {
                        break;
                    }
                    acc += est;
                    i--;
                }
                fromToken = i + 1;
                // 步骤 D 兜底：尾部最近一组自身就超预算时回退保留最近一组——不裁空、不抛
                if (fromToken > messages.size() - 1) {
                    fromToken = messages.size() - 1;
                }
            }
            // 主干累加（P-2 收口）：条数触发仍不作用（memoryWindow 只管工具记忆，I-T1 既有口径）；
            // body 装得下（既有路径）与 body 自身超预算（旧实现主干完全逸出预算的病窗——内联附件
            // 大提示词/巨型工具结果持续在场时主干永不收缩）都执行，主干新→旧让位
            if (userPos > sysEnd && fromCount < 0) {
                // 主干让位下限（P-2）：至少保最近一轮——最近 UserMessage 起头的轮整轮保留
                int lastRoundStart = userPos - 1;
                while (lastRoundStart > sysEnd
                        && !(messages.get(lastRoundStart) instanceof UserMessage)) {
                    lastRoundStart--;
                }
                if (!(messages.get(lastRoundStart) instanceof UserMessage)) {
                    // 退化形态（P-12：主干无任何 UserMessage，如空 instruction 轮的纯答复堆叠，
                    // 扫描落点不是轮首）⇒「至少保最近一轮」落空，兜底至少保最近一条，主干维度不失效。
                    // 🔮 落点恰为 sysEnd 且是 UserMessage（主干仅剩最后一轮）＝合法轮首，不走兜底
                    lastRoundStart = userPos - 1;
                }
                int j = userPos - 1;
                while (j >= sysEnd) {
                    int est = ContextTokenEstimator.estimateMessage(messages.get(j));
                    if (acc + est > tokenBudget) {
                        break;
                    }
                    acc += est;
                    j--;
                }
                trunkFrom = j + 1;
                if (trunkFrom > lastRoundStart) {
                    // 切进最近一轮（含一条都装不下的整段驱逐形态）→ 回退轮首整轮保留（P-2 下限）
                    trunkFrom = lastRoundStart;
                } else {
                    // 轮首对齐（P-5）：切点落在轮中（保留段将以孤立 AiMessage 开头＝无问之答）时
                    // 回退到最近 UserMessage——保整轮弃整轮；回退＝多保，预算软超交步骤 D 观测
                    while (trunkFrom > sysEnd
                            && !(messages.get(trunkFrom) instanceof UserMessage)) {
                        trunkFrom--;
                    }
                }
                if (trunkFrom <= sysEnd) {
                    // 全部主干仍装得下 → 主干维度未触发
                    trunkFrom = -1;
                }
            }
            // 全保留仍在预算内 → 本维度无需驱逐（fromToken==headEnd 语义归一为未触发）
            if (fromToken <= headEnd) {
                fromToken = -1;
            }
        }
        if (fromCount < 0 && fromToken < 0 && trunkFrom < 0) {
            return trunkSize;
        }
        // 双约束取更严（保留段须同时满足条数与预算两个上限 → 取更靠后/驱逐更多的切点，I11）；
        // 单维度触发时取触发者（主干切点独立于 body 切点，两段可同时驱逐）
        int from = fromCount < 0 ? fromToken : (fromToken < 0 ? fromCount : Math.max(fromCount, fromToken));
        // 切点回退避拆对（唯一防线，token 新切点同样必须再走这一段，I1）
        while (from > headEnd && messages.get(from) instanceof ToolExecutionResultMessage) {
            from--;
        }
        boolean evictBody = from > headEnd;
        boolean evictTrunk = trunkFrom > sysEnd;
        if (!evictBody && !evictTrunk) {
            return trunkSize;
        }
        // 步骤 C：驱逐单一出口（I12）——钉住搬移 + digest 归档 + 重组，条数/token/主干触发共用
        boolean tokenTriggered = (fromToken >= 0 && (fromCount < 0 || fromToken >= fromCount))
                || evictTrunk;
        // 待驱逐清单：主干最旧段在前、body 段在后（digest 时序即对话/探索时序）
        List<ChatMessage> evicted = new ArrayList<>();
        if (evictTrunk) {
            evicted.addAll(messages.subList(sysEnd, trunkFrom));
        }
        if (evictBody) {
            evicted.addAll(messages.subList(headEnd, from));
        }
        List<ChatMessage> pinned = pinnedBefore(evicted, opt.getPinnedTools());
        // 主干本轮让位的轮数（UserMessage 计数，P-2 软超归因取数口）——必须在重组前数，
        // 重组后 messages 的 [sysEnd, trunkFrom) 已不是原主干段
        int trunkRoundsEvicted = 0;
        if (evictTrunk) {
            for (int i = sysEnd; i < trunkFrom; i++) {
                if (messages.get(i) instanceof UserMessage) {
                    trunkRoundsEvicted++;
                }
            }
        }
        // A10/I16：驱逐即归档——凡即将对模型不可见的工具结果原文一律进 run 缓冲，与摘要行内句柄（I15）
        // 同一批 id，杜绝"给了句柄却无处取数"的半开态；钉住对搬回窗内仍可见，不入本表
        archiveEvicted(evicted, pinned, stats);
        String digestNew = digestOf(evicted, pinned, stats.recallUsable);
        // 重组：[0,headEnd)（System+主干余量+本轮 User+旧摘要残留槽）+ 新摘要 + 钉住对 + body 保留段。
        // ⚠️ 旧摘要<b>消息体</b>保留在头部（I9 逐字节等价：HEAD 既有形态＝第二次起裁窗残留首个旧摘要槽、
        // 新摘要追加其后，生效摘要取末位）；其文本仍并入 oldDigest+digestNew 随新槽重发
        List<ChatMessage> head = new ArrayList<>(messages.subList(0, sysEnd));
        head.addAll(messages.subList(evictTrunk ? trunkFrom : sysEnd, headEnd));
        List<ChatMessage> tail = new ArrayList<>(messages.subList(evictBody ? from : headEnd, messages.size()));
        int evictedCount = evicted.size();
        messages.clear();
        messages.addAll(head);
        String digest = trimDigest(oldDigest + digestNew);
        if (!digest.isEmpty()) {
            // A9：回捞指令行落在 DIGEST_PREFIX 之后、正文之前，仅 recallUsable 时存在（I15 同源）；
            // 不占 DIGEST_MAX_LEN 容量（该行是指令非归档内容）
            messages.add(UserMessage.from(DIGEST_PREFIX
                    + (stats.recallUsable ? DIGEST_RECALL_GUIDANCE : "") + digest));
        }
        messages.addAll(pinned);
        messages.addAll(tail);
        stats.totalEvicted += evictedCount - pinned.size();
        if (tokenTriggered) {
            stats.sink.log("token 预算触发驱逐：保留尾部 " + tail.size() + " 条（钉住对 " + pinned.size()
                    + " 条搬移头部保留），驱逐入摘要 " + (evictedCount - pinned.size()) + " 条"
                    + (evictTrunk ? "（含最旧主干 " + (trunkFrom - sysEnd) + " 条）" : ""));
        }
        // 步骤 D：软超只观测不迭代——钉住对不可驱逐致保留段仍超预算时告警一次即止（防不可终止）；
        // 归因补主干维度（P-2）：主干已让位 X 轮仍裁不尽时注明，排障不再只看钉住对
        if (tokenBudget > 0) {
            int estNow = ContextTokenEstimator.estimateMessages(messages) + fixedOverheadTokens;
            if (estNow > tokenBudget) {
                log.warn("上下文 token 预算软超: 估算 {} > 预算 {}（钉住对不可驱逐所致{}）",
                        estNow, tokenBudget,
                        trunkRoundsEvicted > 0 ? "；主干已让位 " + trunkRoundsEvicted + " 轮" : "");
            }
        }
        // 主干驱逐后回传剩余条数：主干占 [sysEnd, userPos)，保留段 [trunkFrom, userPos)
        return evictTrunk ? Math.max(0, userPos - trunkFrom) : trunkSize;
    }

    /** 工具结果入场统一收敛点（三处 add 全走此处）：卸载判定在 messages.add 之前（I2 只替换文本
     *  不改位置/类型/id）；allowOffload=false 供收口路径保原文（I10）；neverOffload 命中保原文（I6）；
     *  卸载即把原文归档进 run 作用域回捞缓冲（A10/I16），有会话事件流时另有一份跨 run 副本。
     *  private（非公共 API，仅供 run() 内部调用），卸载行为经 run() 黑盒测试覆盖。
     *  引用不变式：I2/I5/I6/I7/I10/I16 */
    private void appendToolResultMessage(List<ChatMessage> messages, ToolExecutionRequest req, String resultText,
                                         Set<String> neverOffload, int offloadChars,
                                         int previewChars, boolean allowOffload, RunStats stats) {
        String text = resultText;
        if (allowOffload && ToolResultOffloader.shouldOffload(req.name(), resultText, offloadChars, neverOffload)) {
            String pointer = ToolResultOffloader.pointerOf(req.id(), req.name(), resultText.length(),
                    ContextTokenEstimator.estimateText(resultText), resultText, previewChars);
            if (pointer != null) {
                text = pointer;
                stats.offloadedThisRound++;
                stats.totalOffloaded++;
                stats.lossy.archive(req.id(), resultText);
                stats.sink.log("工具结果入场卸载：" + req.name() + " tool_call_id=" + req.id()
                        + " 原 " + resultText.length() + " 字 → 指针 " + pointer.length()
                        + " 字（原文已入回捞缓冲" + (stats.recallAvailable ? "+会话事件流" : "")
                        + "，可按句柄回捞）");
            }
        }
        messages.add(ToolExecutionResultMessage.from(req, text));
    }

    /** 计量日志（验收数字来源，I8 校准回路）：每次 logged.generate 之前一条，与 LoggingModel
     *  的端点真实 token 透出配对（估算 vs 实测）。仅治理开启态输出（I9：关闭态事件流零新增）；
     *  每轮输出一行并清零本轮卸载计数（累计计数不清） */
    private void logContextMeter(AgentLoopListener sink, RunStats stats, List<ChatMessage> messages,
                                 int fixedOverheadTokens, int tokenBudget, boolean offloadOn) {
        if (tokenBudget <= 0 && !offloadOn) {
            return;
        }
        sink.log("上下文计量：条数=" + messages.size()
                + " 字符=" + ContextTokenEstimator.countChars(messages)
                + " 估算token=" + (ContextTokenEstimator.estimateMessages(messages) + fixedOverheadTokens)
                + "（含工具定义 " + fixedOverheadTokens + "）"
                + " 本轮卸载=" + stats.offloadedThisRound
                + " 累计卸载=" + stats.totalOffloaded
                + " 累计回捞=" + (stats.recallTool == null ? 0 : stats.recallTool.used())
                + " 累计驱逐=" + stats.totalEvicted);
        stats.offloadedThisRound = 0;
    }

    /** run() 作用域统计容器（I14：runner 无实例字段，本对象只作为 run 内局部变量存在）：
     *  卸载/回捞/驱逐计数 + 框架自带的 run 作用域回捞缓冲（A10/I16：对模型不可见的原文在此取回） */
    private static final class RunStats {
        final AgentLoopListener sink;
        /** listener 是否提供跨 run 的会话事件流通道（A10 起只影响「可回捞范围」表述，不再是卸载前置条件） */
        boolean recallAvailable;
        /** A9/I15：回捞唯一同源判据（run() 头部一次性计算，回捞工具注册与 digest 写句柄共用） */
        boolean recallUsable;
        AgentToolRecall recallTool;
        /** A10：本 run 内被卸载/被驱逐的原文（句柄即 recallToolResult 取数键，I16 生命周期=本 run） */
        final RunScopedRecallBuffer lossy = new RunScopedRecallBuffer();
        int offloadedThisRound;
        int totalOffloaded;
        int totalEvicted;

        RunStats(AgentLoopListener sink) {
            this.sink = sink;
        }
    }

    /** 被驱逐区段确定性压缩：工具调用一行（名+参数摘要→结果摘要）、结论文本一行；
     *  钉住对完整保留不入摘要。withHandles=true（recallUsable，A9/I15）时命中工具结果的行尾
     *  追加「（句柄=tool_call_id）」——原文恒可取回（A10/I16 的 run 缓冲；会话链另有事件流副本，I4），
     *  句柄即 recallToolResult 取数键，
     *  被驱逐结果与入场卸载指针（I7）同等可回捞；false（关闭态）不写，digest 逐字符不变（I9） */
    private static String digestOf(List<ChatMessage> evicted, List<ChatMessage> pinned,
                                   boolean withHandles) {
        Set<ChatMessage> kept = Collections.newSetFromMap(new IdentityHashMap<>());
        kept.addAll(pinned);
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < evicted.size(); i++) {
            ChatMessage m = evicted.get(i);
            if (kept.contains(m) || !(m instanceof AiMessage)) {
                continue;
            }
            AiMessage ai = (AiMessage) m;
            if (ai.hasToolExecutionRequests()) {
                int j = i + 1;
                for (ToolExecutionRequest r : ai.toolExecutionRequests()) {
                    sb.append("· ").append(r.name()).append("(").append(brief(r.arguments(), 60)).append(")");
                    if (j < evicted.size() && evicted.get(j) instanceof ToolExecutionResultMessage
                            && !kept.contains(evicted.get(j))) {
                        sb.append(" → ").append(brief(((ToolExecutionResultMessage) evicted.get(j)).text(), 100));
                        if (withHandles) {
                            sb.append("（句柄=").append(r.id()).append("）");
                        }
                        j++;
                    }
                    sb.append("\n");
                }
            } else if (ai.text() != null && !ai.text().trim().isEmpty()) {
                sb.append("· 轮结论：").append(brief(ai.text(), 100)).append("\n");
            }
        }
        return sb.toString();
    }

    /** 驱逐区段内「对模型不可见的工具结果」原文归档进 run 缓冲（A10/I16）：与 digestOf 同一套
     *  区间与钉住跳过判据，故归档集恒为摘要行内句柄集（I15 不半开）；指针文本本身再归档无意义，跳过 */
    private static void archiveEvicted(List<ChatMessage> evicted, List<ChatMessage> pinned, RunStats stats) {
        Set<ChatMessage> kept = Collections.newSetFromMap(new IdentityHashMap<>());
        kept.addAll(pinned);
        for (int i = 0; i < evicted.size(); i++) {
            ChatMessage m = evicted.get(i);
            if (kept.contains(m) || !(m instanceof ToolExecutionResultMessage)) {
                continue;
            }
            ToolExecutionResultMessage tr = (ToolExecutionResultMessage) m;
            if (!ToolResultOffloader.isPointer(tr.text())) {
                stats.lossy.archive(tr.id(), tr.text());
            }
        }
    }

    /** 摘要长度封顶：超出保留最近部分（越新的探索越有参考价值） */
    private static String trimDigest(String d) {
        return d.length() <= DIGEST_MAX_LEN ? d : "…" + d.substring(d.length() - DIGEST_MAX_LEN);
    }

    /** 探索摘要归档前缀（头部识别标记；⚠️ 关闭态也走此头部识别，trimToolMemory 靠
     *  startsWith(DIGEST_PREFIX) 定位旧摘要——本常量一字不可改，A9 指令行只能落在其后） */
    private static final String DIGEST_PREFIX = "【探索记录摘要（窗口裁切压缩归档）】\n";
    /** A9 回捞指令行（仅 recallUsable 时拼在 DIGEST_PREFIX 之后、摘要正文之前；重拼时幂等剥离，
     *  见 trimToolMemory 旧摘要回收；不占 DIGEST_MAX_LEN 封顶容量） */
    private static final String DIGEST_RECALL_GUIDANCE =
            "被裁内容如需原文：凭行内「句柄=」调 recallToolResult，一次一个，受次数上限约束。\n";
    /** 摘要归档长度上限（字符） */
    private static final int DIGEST_MAX_LEN = 3000;

    /** 提取即将被驱逐区段内的钉住消息对：命中钉住工具名的 AI 调用消息及其紧随的全部结果
     *  （同消息多工具调用时整对保留，避免部分结果缺失触发端点协议报错；
     *  已钉在头部的历史对按引用去重，不重复追加） */
    private static List<ChatMessage> pinnedBefore(List<ChatMessage> evicted, Set<String> pinnedTools) {
        List<ChatMessage> pinned = new ArrayList<>();
        if (pinnedTools == null || pinnedTools.isEmpty()) {
            return pinned;
        }
        Set<ChatMessage> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (int i = 0; i < evicted.size(); i++) {
            ChatMessage m = evicted.get(i);
            if (!(m instanceof AiMessage) || seen.contains(m)) {
                continue;
            }
            AiMessage ai = (AiMessage) m;
            if (!ai.hasToolExecutionRequests()) {
                continue;
            }
            boolean hit = false;
            for (ToolExecutionRequest r : ai.toolExecutionRequests()) {
                if (pinnedTools.contains(r.name())) {
                    hit = true;
                    break;
                }
            }
            if (!hit) {
                continue;
            }
            pinned.add(ai);
            seen.add(ai);
            for (int j = i + 1; j < evicted.size() && evicted.get(j) instanceof ToolExecutionResultMessage; j++) {
                pinned.add(evicted.get(j));
                seen.add(evicted.get(j));
            }
        }
        return pinned;
    }

    /** 中断识别：cause 链含中断类异常即视为停止请求（HTTP 阻塞调用被打断通常表现为 InterruptedIOException；
     *  Redis 等同步等待被打断表现为 InterruptedException 被容器包装外溢）——会话层收口归类同口径复用 */
    public static boolean isInterrupted(Throwable e) {
        Throwable t = e;
        while (t != null && t.getCause() != t) {
            if (t instanceof InterruptedException || t instanceof java.io.InterruptedIOException
                    || t instanceof java.nio.channels.ClosedByInterruptException) {
                return true;
            }
            t = t.getCause();
        }
        return false;
    }

    /** 模型端点不支持 function calling 的异常识别（OpenAI 兼容端点对 tools 参数报 4xx 的常见文案） */
    private static boolean isToolUnsupported(RuntimeException e) {
        String msg = (e.getMessage() == null ? "" : e.getMessage()).toLowerCase();
        Throwable cause = e.getCause();
        if (cause != null && cause.getMessage() != null) {
            msg += " " + cause.getMessage().toLowerCase();
        }
        return msg.contains("tool") && (msg.contains("not support") || msg.contains("unsupported")
                || msg.contains("unknown parameter") || msg.contains("unrecognized") || msg.contains("invalid"));
    }

    /** langchain4j 0.33 AiServices 工具循环硬上限识别（写死 10 轮不可配）：连续工具调用超限的异常文案 */
    private static boolean isToolLoopExceeded(RuntimeException e) {
        String msg = e.getMessage() == null ? "" : e.getMessage();
        return msg.contains("sequential tool executions");
    }

    /**
     * 日志代理模型（0.33 无 chatModelListener，用包装类替代）：每轮请求/响应/失败推一条过程日志，
     * 让业务侧进度窗实时看见 LLM 在干活；直连回落链路同样经过包装（String 重载走 default 实现最终路由到此处）。
     * 同步调用经可中断包装（interruptibly）：子线程跑实际 HTTP 调用，调用线程分片等待——
     * 线程中断立即打断（OkHttp 阻塞读不响应 interrupt，不包装则须等当轮 LLM 返回才收口），
     * 停止键（跨实例场景线程中断不可达）由等待轮询感知，同样快速收口；
     * 代价是被弃子线程的 HTTP 调用自然跑完（结果丢弃）
     */
    private static class LoggingModel implements ChatModel {
        private final ChatModel delegate;
        private final Consumer<String> logSink;
        private final BooleanSupplier stopCheck;
        private final java.util.concurrent.atomic.AtomicInteger round = new java.util.concurrent.atomic.AtomicInteger();

        /** 停止键等待轮询周期（毫秒）：停止响应延迟上限，远小于单轮 LLM 耗时 */
        private static final long STOP_POLL_MILLIS = 500;

        /** LLM 同步调用执行池（守护线程，峰值并发=同时进行的生成任务数，全局锁下很小） */
        private static final java.util.concurrent.ExecutorService LLM_CALLS = java.util.concurrent.Executors.newCachedThreadPool(r -> {
            Thread t = new Thread(r, "llm-call-interruptible");
            t.setDaemon(true);
            return t;
        });

        LoggingModel(ChatModel delegate, Consumer<String> logSink, BooleanSupplier stopCheck) {
            this.delegate = delegate;
            this.logSink = logSink;
            this.stopCheck = stopCheck;
        }

        /**
         * 装饰器收敛为 doChat 单方法（1.23：0.33 的 3 个 generate 重载不再存在；接口方法全为
         * default，显式 @Override 防漏写静默失效）。String 直连重载走 default 最终路由至此
         */
        @Override
        public ChatResponse doChat(ChatRequest request) {
            return logRound(request.messages(), () -> delegate.chat(request));
        }

        private ChatResponse logRound(List<ChatMessage> messages, Supplier<ChatResponse> call) {
            // 进度窗只显示一个带圈轮次码（①②…），不暴露 LLM/上下文条数等内部细节（2026-11-17 用户口径）
            report(circled(round.incrementAndGet()));
            try {
                ChatResponse resp = interruptibly(call, stopCheck);
                TokenUsage usage = resp.tokenUsage();
                String tokens = usage == null ? ""
                        : "（tokens：输入 " + usage.inputTokenCount() + " / 输出 " + usage.outputTokenCount() + "）";
                AiMessage ai = resp.aiMessage();
                if (ai != null && ai.hasToolExecutionRequests()) {
                    // 工具调用轮：把 LLM 决定调的工具与参数摘要透出（工具返回另有工具侧上报）
                    report("LLM 响应已收到，决定调用工具" + tokens);
                    for (ToolExecutionRequest req : ai.toolExecutionRequests()) {
                        report("└ 工具调用：" + req.name() + briefArgs(req.arguments()));
                    }
                } else {
                    // 结论轮：截取 LLM 实际输出的分析/结论正文
                    report("LLM 响应已收到，生成结论" + tokens);
                    String text = ai == null ? null : ai.text();
                    if (text != null && !text.trim().isEmpty()) {
                        report("└ LLM 输出：" + brief(text, 180));
                    }
                }
                return resp;
            } catch (RuntimeException e) {
                report("LLM 请求失败：" + e.getMessage());
                throw e;
            }
        }

        private void report(String line) {
            if (logSink != null) {
                logSink.accept(line);
            }
        }

        /** 轮次 → 带圈数字：①…⑳（1-20）/㉑…㉟（21-35）/㊱…㊿（36-50）；>50 无标准圈码回落 (n) */
        private static String circled(int n) {
            if (n >= 1 && n <= 20) {
                return String.valueOf((char) (0x2460 + n - 1));
            }
            if (n >= 21 && n <= 35) {
                return String.valueOf((char) (0x3251 + n - 21));
            }
            if (n >= 36 && n <= 50) {
                return String.valueOf((char) (0x32B1 + n - 36));
            }
            return "(" + n + ")";
        }

        /** 可中断执行：子线程跑实际 HTTP 调用，调用线程分片 Future.get 等待——
         *  ① 线程中断立即抛（同实例 stop 的 interrupt 路径）；
         *  ② 每片间隙查停止键（跨实例/会话键路径，中断不可达时也能收口）；
         *  被停止时恢复中断标记并抛 RuntimeException（上层 isInterrupted 收口为 STOPPED），
         *  子线程的调用不强行取消（OkHttp 无法即时切断），跑完自然回收、结果丢弃 */
        private static ChatResponse interruptibly(Supplier<ChatResponse> call, BooleanSupplier stopCheck) {
            // 会话身份显式带进子线程（M14 棒5）：实际 HTTP 调用与用量收口都发生在池线程，
            // 那一层读不到发起线程的上下文——不传，计量行就永远没有会话归属
            // （同装配单把身份当参数交出去的口径，不指望 ThreadLocal 跨线程）
            ModelCallContext identity = ModelCallContexts.current();
            java.util.concurrent.Future<ChatResponse> future = LLM_CALLS.submit(() -> {
                ModelCallContexts.set(identity);
                try {
                    return call.get();
                } finally {
                    ModelCallContexts.clear();
                }
            });
            try {
                while (true) {
                    try {
                        return future.get(STOP_POLL_MILLIS, java.util.concurrent.TimeUnit.MILLISECONDS);
                    } catch (java.util.concurrent.TimeoutException te) {
                        if (stopCheck != null && stopCheck.getAsBoolean()) {
                            Thread.currentThread().interrupt();
                            throw new RuntimeException("LLM 调用被停止请求中断", te);
                        }
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("LLM 调用被停止请求中断", e);
            } catch (java.util.concurrent.ExecutionException e) {
                Throwable cause = e.getCause();
                if (cause instanceof RuntimeException) {
                    throw (RuntimeException) cause;
                }
                if (cause instanceof Error) {
                    throw (Error) cause;
                }
                throw new RuntimeException(cause == null ? e : cause);
            }
        }

        /** 日志截断：压空白只留头部，避免进度记录膨胀 */
        private String brief(String s, int max) {
            String t = s == null ? "" : s.replaceAll("\\s+", " ").trim();
            return t.length() <= max ? t : t.substring(0, max) + "…";
        }

        /** 工具入参摘要：空参省略，非空参数截取前 80 字符 */
        private String briefArgs(String args) {
            if (args == null || args.trim().isEmpty() || "{}".equals(args.trim())) {
                return "";
            }
            return "（参数：" + brief(args, 80) + "）";
        }
    }
}
