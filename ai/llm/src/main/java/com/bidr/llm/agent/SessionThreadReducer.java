package com.bidr.llm.agent;

import com.bidr.llm.agent.session.AgentEvent;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedList;
import java.util.List;
import java.util.Map;

/**
 * Title: SessionThreadReducer
 * Description: 会话事件流 → 对话主干归约器（棒1「session 线程语义」）：把一个 session 的全部事件
 * （按 seq 升序）归约为对话主干轮次列表（langchain4j 消息），供 {@link ToolAgentRunner} 在
 * System 之后、本轮新 User 之前垫入——每个 run 都带着同 session 的历史对话，追问才连续。
 * <p>归约规则（只消费六类事件，其余全部忽略）：
 * <ul>
 *     <li>{@link AgentEvent#RUN_START run_start}：payload={agentKey, payload:{...}}，内层 payload 的
 *         {@code instruction} 非空白 ⇒ 记一条用户句；空白跳过。同时开启一个新 run 的记账窗口
 *         （error/stopped 的「补状态句」判据按 run 内是否记过用户句）；</li>
 *     <li>{@link AgentEvent#GUIDANCE guidance}：文本非空白 ⇒ 用户句（恢复指导语/运行期插话同源）；</li>
 *     <li>{@link AgentEvent#QUESTION question}/{@link AgentEvent#ANSWERED answered}：成对归约——
 *         question 文本记 assistant 句（模型问）、answered 文本记用户句（用户答）。
 *         answered 事件 payload 只带答案文本不带问题 id，故按「最近一个未答 question」FIFO 配对
 *         （askUser 阻塞语义下同时至多一个待答问题）。无 answered 的悬空 question（超时收场）
 *         与跳过（answered 文本为固定跳过哨兵）不入主干——未决问答垫进主干只会误导后续轮；</li>
 *     <li>{@link AgentEvent#FINISH finish}：summary 文本非空白 ⇒ assistant 句（模型最终答复）；</li>
 *     <li>{@link AgentEvent#ERROR error}/{@link AgentEvent#STOPPED stopped}：本 run 内已记过用户句
 *         ⇒ 补一条简短 assistant 状态句（「（本轮出错收口）」/「（本轮已停止）」）防主干悬空
 *         （用户句后无任何模型回应，下一轮模型会误读语境）；否则跳过；</li>
 *     <li>其余事件类型（round_start/tool_call/tool_result/llm_output/log/stage/paused/resumed/
 *         file_attached/artifact/confirmation）全部忽略——过程轨迹不是对话内容。</li>
 * </ul>
 * 输出形态 = {@code List<ChatMessage>}（UserMessage/AiMessage——本引擎 assistant 侧消息类型，
 * 与 {@link ContextTokenEstimator}、digest 归档同一话语体系），runner 可直接垫入。
 * 纯函数无状态：输入事件列表不做任何写操作，归约异常由调用方兜底（主干是增强面，不阻断起跑）
 *
 * @author Sharp
 * @since 2026/12/01
 */
public final class SessionThreadReducer {

    /** 跳过作答的固定哨兵文案（与 {@code AgentSessionContext#applyAnswerIfMatched} 逐字一致）：
     *  命中即视为「无有效作答」，问答对整体不入主干 */
    static final String SKIPPED_ANSWER_TEXT = "用户跳过了该问题，交由 AI 自行决策";

    /** 本 run 出错后的防悬空状态句 */
    static final String ERROR_NOTE = "（本轮出错收口）";

    /** 本 run 被停止后的防悬空状态句 */
    static final String STOPPED_NOTE = "（本轮已停止）";

    private SessionThreadReducer() {
    }

    /**
     * 归约会话事件流为对话主干（防悬空状态句口径见类注释）。
     *
     * @param events 本 session 全部事件（按 seq 升序；乱序入参防御性重排，不改变原列表）
     * @return 主干消息列表（UserMessage/AiMessage 混排，时序与事件 seq 一致；无对话内容时为空列表）
     */
    public static List<ChatMessage> reduce(List<AgentEvent> events) {
        List<ChatMessage> trunk = new ArrayList<>();
        if (events == null || events.isEmpty()) {
            return trunk;
        }
        List<AgentEvent> ordered = new ArrayList<>(events);
        ordered.sort(Comparator.comparingLong(AgentEvent::getSeq));
        boolean runHasUserSentence = false;
        LinkedList<String> pendingQuestions = new LinkedList<>();
        long lastSeq = Long.MIN_VALUE;
        for (AgentEvent event : ordered) {
            if (event == null || event.getType() == null) {
                continue;
            }
            // 同 seq 去重（组① P-7 防御）：单写者契约下不发生，但假想的双写事故会双计入主干
            // （同句重复垫上下文）——排序后同 seq 只取首条，后者跳过
            if (event.getSeq() == lastSeq) {
                continue;
            }
            lastSeq = event.getSeq();
            String type = event.getType();
            switch (type) {
                case AgentEvent.RUN_START: {
                    // 新 run 记账窗口：防悬空判据（run 内是否记过用户句）按 run 边界复位
                    runHasUserSentence = false;
                    pendingQuestions.clear();
                    String instruction = runStartInstruction(event.getPayload());
                    if (instruction != null) {
                        trunk.add(UserMessage.from(instruction));
                        runHasUserSentence = true;
                    }
                    break;
                }
                case AgentEvent.GUIDANCE: {
                    String text = textPayload(event.getPayload());
                    if (text != null) {
                        trunk.add(UserMessage.from(text));
                        runHasUserSentence = true;
                    }
                    break;
                }
                case AgentEvent.QUESTION: {
                    String question = questionPayload(event.getPayload());
                    if (question != null) {
                        pendingQuestions.add(question);
                    }
                    break;
                }
                case AgentEvent.ANSWERED: {
                    String answer = textPayload(event.getPayload());
                    String question = pendingQuestions.pollFirst();
                    if (answer == null || question == null || SKIPPED_ANSWER_TEXT.equals(answer)) {
                        // 无作答文本/无配对问题/跳过：问答对整体不入主干（悬空清理）
                        break;
                    }
                    trunk.add(AiMessage.from(question));
                    trunk.add(UserMessage.from(answer));
                    runHasUserSentence = true;
                    break;
                }
                case AgentEvent.FINISH: {
                    String summary = textPayload(event.getPayload());
                    if (summary != null) {
                        trunk.add(AiMessage.from(summary));
                    }
                    break;
                }
                case AgentEvent.ERROR: {
                    if (runHasUserSentence) {
                        trunk.add(AiMessage.from(ERROR_NOTE));
                        runHasUserSentence = false;
                    }
                    break;
                }
                case AgentEvent.STOPPED: {
                    if (runHasUserSentence) {
                        trunk.add(AiMessage.from(STOPPED_NOTE));
                        runHasUserSentence = false;
                    }
                    break;
                }
                default:
                    // 过程轨迹事件（思考组/状态组）不是对话内容，全部忽略
                    break;
            }
        }
        return trunk;
    }

    /**
     * run_start 事件的用户句提取：payload={agentKey, payload:{...}}，取内层 payload 的
     * {@code instruction}（业务启动参数约定的指令键）。非空白返回 trim 后文本；空白/缺键/
     * payload 形态不符返回 null（该 run 首句可能是运行期注入，主干不硬造）
     */
    private static String runStartInstruction(Object payload) {
        if (!(payload instanceof Map)) {
            return null;
        }
        Object inner = ((Map<?, ?>) payload).get("payload");
        if (!(inner instanceof Map)) {
            return null;
        }
        Object instruction = ((Map<?, ?>) inner).get("instruction");
        return textPayload(instruction);
    }

    /** question 事件的问题文本提取（payload：AgentQuestion 摘要 Map——id/question/options） */
    private static String questionPayload(Object payload) {
        if (!(payload instanceof Map)) {
            return null;
        }
        return textPayload(((Map<?, ?>) payload).get("question"));
    }

    /** 文本类事件 payload 提取：仅认 String（事件协议口径）；空白视为无内容返回 null */
    private static String textPayload(Object payload) {
        if (!(payload instanceof String)) {
            return null;
        }
        String text = ((String) payload).trim();
        return text.isEmpty() ? null : text;
    }
}
