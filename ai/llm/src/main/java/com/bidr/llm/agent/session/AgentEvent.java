package com.bidr.llm.agent.session;

import com.bidr.llm.agent.file.AgentArtifact;
import com.bidr.llm.agent.file.FileRef;
import lombok.Data;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Title: AgentEvent
 * Description: 自主 agent 会话过程事件——会话内 seq 单调递增，前端按 sinceSeq 增量轮询渲染：
 * 思考类事件（round_start/tool_call/tool_result/llm_output/log）折叠为「思考过程」组，
 * 结论与状态事件（finish/error/stopped/paused/resumed/guidance）平铺展示。
 * payload 为任意 JSON 结构（String 或 Map/List），由事件类型约定
 *
 * @author Sharp
 * @since 2026/8/20
 */
@Data
public class AgentEvent implements Serializable {

    /** 会话开始（payload：agentKey + 启动参数摘要） */
    public static final String RUN_START = "run_start";

    /** 工具循环新一轮开始（payload：轮次号） */
    public static final String ROUND_START = "round_start";

    /** LLM 决定调用工具（payload：工具名 + 参数摘要） */
    public static final String TOOL_CALL = "tool_call";

    /** 工具执行返回（payload：工具名 + 结果摘要） */
    public static final String TOOL_RESULT = "tool_result";

    /** LLM 输出文本片段/结论（payload：文本） */
    public static final String LLM_OUTPUT = "llm_output";

    /** 过程日志（payload：一行日志文本） */
    public static final String LOG = "log";

    /** 阶段推进（payload：AgentStage 快照——key/title/status/detail，AgentStages 实时跳动数据源） */
    public static final String STAGE = "stage";

    /** 会话被暂停（payload：暂停说明，可为空） */
    public static final String PAUSED = "paused";

    /** 会话已恢复（payload：恢复操作说明） */
    public static final String RESUMED = "resumed";

    /** 恢复时用户补充的指导语（payload：指导语文本，引擎注入下一轮上下文） */
    public static final String GUIDANCE = "guidance";

    /** LLM 向用户提问等待决策（payload：AgentQuestion 摘要——id/question/options，问题卡片数据以状态快照为准） */
    public static final String QUESTION = "question";

    /** 用户对 LLM 提问作答（payload：答案文本；跳过/超时由工具侧另行上报） */
    public static final String ANSWERED = "answered";

    /**
     * 会话附件已上传/追加（payload：file_id/name/size/mime，snake_case 与 TOOL_CALL 同口径；
     * key 不入事件——前端 chips 渲染只需前四项，读取内容走存储端口按 file_id 换回完整引用）
     */
    public static final String FILE_ATTACHED = "file_attached";

    /**
     * 会话附件已撤回（#161/#162 方案 A，2026-12-31；payload 至少 file_id，snake_case 与
     * FILE_ATTACHED 同口径）。回放口径＝FILE_ATTACHED 登记、FILE_REMOVED 撤回，按 seq 顺序
     * 回放的净存活 fileId 集合是名额与模型上下文的唯一正源；不认识的旧消费方（Reducer/前端
     * 未知事件分支）默认忽略本事件，append-only 流零破坏。
     */
    public static final String FILE_REMOVED = "file_removed";

    /**
     * 会话产物已生成可下载（P2a；payload：{@link AgentArtifact} 事件视图——file_id/name/size/
     * mime/format/url，snake_case 与 FILE_ATTACHED 同口径）。url 是生成时点的预签名读址
     * （有效期 1 小时）：下载卡片直接用它做 href，过期后由模型重新 generate_artifact 出新件；
     * key 不入事件（存储键由实现按 file_id+format 确定性重构，无需侧车）
     */
    public static final String ARTIFACT = "artifact";

    /** 登记待确认口径（payload：AgentConfirmation 摘要——id/question/adopted，确认页数据以状态快照为准） */
    public static final String CONFIRMATION = "confirmation";

    /** 会话正常收口（payload：结论摘要） */
    public static final String FINISH = "finish";

    /** 会话异常终止（payload：原因） */
    public static final String ERROR = "error";

    /** 会话被停止（payload：已完成情况说明） */
    public static final String STOPPED = "stopped";

    /**
     * 会话内序号（store 分配，1 起单调递增；前端 events(sinceSeq) 据此增量拉取）
     */
    private long seq;

    /**
     * 事件类型（TYPE_* 常量）
     */
    private String type;

    /**
     * 事件载荷（String/Map/List，JSON 序列化随事件流存储）
     */
    private Object payload;

    /**
     * 事件时间（System.currentTimeMillis()）
     */
    private long time;

    /**
     * 附件事件 payload 的唯一组装口（运行线程 attachFile 与 HTTP 上传端点共用，键口径不漂移）：
     * file_id/name/size/mime；key 是存储实现私有字段，不进事件流
     */
    public static Map<String, Object> fileAttachedPayload(FileRef ref) {
        return fileAttachedPayload(ref, null);
    }

    /**
     * 同上，并携带<b>预解析</b>结论：{@code parse_chars}（预解析正文 Markdown 字符数）。
     * <p>
     * 只在「发起前素材」链路出现：附件登记时后端已按 {@code read_attachment} 同一条腿解析过，
     * 沙箱里也放了 {@code parsed/<名>.md}——模型读的是解析正文，不会再调 {@code read_attachment}。
     * 前端据此把文件卡从「已上传」点亮为「已解析可读」；键缺席＝未经预解析（运行期直传）。
     */
    public static Map<String, Object> fileAttachedPayload(FileRef ref, Integer parseChars) {
        Map<String, Object> payload = ref.toEventPayload();
        if (parseChars != null && parseChars > 0) {
            payload.put("parse_chars", parseChars);
        }
        return payload;
    }

    /**
     * 撤回事件（{@link #FILE_REMOVED}）payload 的唯一组装口（与 {@code fileAttachedPayload}
     * 同为键口径不漂移的约定）：存储引用在场＝file_id/name/size/mime 同四键（前端文件卡可按
     * name 兜底展示撤回对象）；引用缺席（存储已清理/能力未装配）＝只带 file_id 的最小 payload。
     */
    public static Map<String, Object> fileRemovedPayload(String fileId, FileRef ref) {
        Map<String, Object> payload = ref == null ? new LinkedHashMap<>() : ref.toEventPayload();
        payload.put("file_id", fileId);
        return payload;
    }
}
