package com.bidr.llm.agent;

import com.bidr.llm.agent.session.AgentEvent;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

/**
 * Title: SessionThreadReducerTest
 * Description: 会话事件流 → 对话主干归约规则钉桩（棒1）：run_start 指令/guidance 用户句、
 * question-answered 成对（assistant 问+用户答）、无 answered 悬空跳过、finish summary、
 * error/stopped 防悬空状态句、全忽略类型、空事件列表、跨 run 边界。
 * plain JUnit4，与模块既有测试风格一致
 *
 * @author Sharp
 * @since 2026/12/01
 */
public class SessionThreadReducerTest {

    // ---------------- 事件夹具 ----------------

    private static AgentEvent event(long seq, String type, Object payload) {
        AgentEvent e = new AgentEvent();
        e.setSeq(seq);
        e.setType(type);
        e.setPayload(payload);
        e.setTime(1000L + seq);
        return e;
    }

    private static AgentEvent runStart(long seq, String instruction) {
        Map<String, Object> inner = new LinkedHashMap<>();
        if (instruction != null) {
            inner.put("instruction", instruction);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("agentKey", "knowledge-qa");
        payload.put("payload", inner);
        return event(seq, AgentEvent.RUN_START, payload);
    }

    private static AgentEvent question(long seq, int id, String text) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("id", id);
        payload.put("question", text);
        payload.put("options", Collections.singletonList("方案A"));
        return event(seq, AgentEvent.QUESTION, payload);
    }

    private static List<String> texts(List<ChatMessage> trunk) {
        List<String> out = new ArrayList<>();
        for (ChatMessage m : trunk) {
            if (m instanceof UserMessage) {
                out.add("U:" + ((UserMessage) m).singleText());
            } else if (m instanceof AiMessage) {
                out.add("A:" + ((AiMessage) m).text());
            } else {
                out.add("?: " + m);
            }
        }
        return out;
    }

    // ---------------- 归约规则逐条 ----------------

    @Test
    public void 空事件列表返回空主干() {
        assertTrue(SessionThreadReducer.reduce(null).isEmpty());
        assertTrue(SessionThreadReducer.reduce(new ArrayList<AgentEvent>()).isEmpty());
    }

    @Test
    public void runStart指令记用户句空白跳过() {
        List<ChatMessage> trunk = SessionThreadReducer.reduce(
                Collections.singletonList(runStart(1, "  查一下三号楼的沉降观测  ")));
        assertEquals(1, trunk.size());
        assertEquals("U:查一下三号楼的沉降观测", texts(trunk).get(0));

        // 空白指令（如素材上传型会话）不入主干
        List<ChatMessage> blank = SessionThreadReducer.reduce(
                Collections.singletonList(runStart(1, "   ")));
        assertTrue(blank.isEmpty());

        // 无 instruction 键同不入
        List<ChatMessage> noKey = SessionThreadReducer.reduce(
                Collections.singletonList(runStart(1, null)));
        assertTrue(noKey.isEmpty());
    }

    @Test
    public void guidance记用户句() {
        List<AgentEvent> events = new ArrayList<>();
        events.add(runStart(1, "盘点本月进度"));
        events.add(event(2, AgentEvent.GUIDANCE, "重点看滞后项"));
        events.add(event(3, AgentEvent.FINISH, "已完成盘点"));
        List<String> t = texts(SessionThreadReducer.reduce(events));
        assertEquals(3, t.size());
        assertEquals("U:重点看滞后项", t.get(1));
    }

    @Test
    public void questionAnswered成对问答() {
        List<AgentEvent> events = new ArrayList<>();
        events.add(runStart(1, "整理台账"));
        events.add(question(2, 1, "按自然月还是季度口径？"));
        events.add(event(3, AgentEvent.ANSWERED, "按季度"));
        events.add(event(4, AgentEvent.FINISH, "台账已按季度整理"));
        List<String> t = texts(SessionThreadReducer.reduce(events));
        // U(整理台账) A(按自然月还是季度口径？) U(按季度) A(台账已按季度整理)
        assertEquals(4, t.size());
        assertEquals("A:按自然月还是季度口径？", t.get(1));
        assertEquals("U:按季度", t.get(2));
        assertEquals("A:台账已按季度整理", t.get(3));
    }

    @Test
    public void 无answered的question悬空不入主干() {
        List<AgentEvent> events = new ArrayList<>();
        events.add(runStart(1, "整理台账"));
        events.add(question(2, 1, "按什么口径？"));
        // 超时：只有 LOG 无 ANSWERED
        events.add(event(3, AgentEvent.LOG, "提问 #1 等待超时未作答，按合理默认继续"));
        events.add(event(4, AgentEvent.FINISH, "已按默认口径完成"));
        List<String> t = texts(SessionThreadReducer.reduce(events));
        assertEquals("悬空问题不得入主干", 2, t.size());
        assertEquals("U:整理台账", t.get(0));
        assertEquals("A:已按默认口径完成", t.get(1));
    }

    @Test
    public void 跳过作答的问答对不入主干() {
        List<AgentEvent> events = new ArrayList<>();
        events.add(runStart(1, "整理台账"));
        events.add(question(2, 1, "按什么口径？"));
        events.add(event(3, AgentEvent.ANSWERED, SessionThreadReducer.SKIPPED_ANSWER_TEXT));
        events.add(event(4, AgentEvent.FINISH, "已自决口径完成"));
        List<String> t = texts(SessionThreadReducer.reduce(events));
        assertEquals("跳过（哨兵文案）＝问答对整体不入主干", 2, t.size());
    }

    @Test
    public void finishSummary记assistant句() {
        List<ChatMessage> trunk = SessionThreadReducer.reduce(
                Collections.singletonList(event(1, AgentEvent.FINISH, "今天的监理日志已生成")));
        assertEquals(1, trunk.size());
        assertEquals("A:今天的监理日志已生成", texts(trunk).get(0));
    }

    @Test
    public void error在本run有用户句时补状态句防悬空() {
        List<AgentEvent> events = new ArrayList<>();
        events.add(runStart(1, "生成周报"));
        events.add(event(2, AgentEvent.ERROR, "数据库连接超时"));
        List<String> t = texts(SessionThreadReducer.reduce(events));
        assertEquals(2, t.size());
        assertEquals("U:生成周报", t.get(0));
        assertEquals("A:" + SessionThreadReducer.ERROR_NOTE, t.get(1));
    }

    @Test
    public void stopped在本run有用户句时补状态句防悬空() {
        List<AgentEvent> events = new ArrayList<>();
        events.add(runStart(1, "生成周报"));
        events.add(event(2, AgentEvent.GUIDANCE, "格式再紧凑点"));
        events.add(event(3, AgentEvent.STOPPED, "会话已停止：用户停止"));
        List<String> t = texts(SessionThreadReducer.reduce(events));
        assertEquals(3, t.size());
        assertEquals("A:" + SessionThreadReducer.STOPPED_NOTE, t.get(2));
    }

    @Test
    public void errorStopped在本run无用户句时跳过() {
        // 素材上传型会话：无 instruction 的 run_start 后直接失败——主干不硬造状态句
        List<AgentEvent> events = new ArrayList<>();
        events.add(runStart(1, "  "));
        events.add(event(2, AgentEvent.LOG, "上传素材"));
        events.add(event(3, AgentEvent.ERROR, "素材缺失"));
        assertTrue(SessionThreadReducer.reduce(events).isEmpty());
    }

    @Test
    public void 全忽略类型不产生主干() {
        List<AgentEvent> events = new ArrayList<>();
        long seq = 1;
        events.add(event(seq++, AgentEvent.ROUND_START, 1));
        events.add(event(seq++, AgentEvent.TOOL_CALL, new LinkedHashMap<String, Object>()));
        events.add(event(seq++, AgentEvent.TOOL_RESULT, new LinkedHashMap<String, Object>()));
        events.add(event(seq++, AgentEvent.LLM_OUTPUT, "边做边讲的正文"));
        events.add(event(seq++, AgentEvent.LOG, "一行日志"));
        events.add(event(seq++, AgentEvent.STAGE, new LinkedHashMap<String, Object>()));
        events.add(event(seq++, AgentEvent.PAUSED, "已暂停"));
        events.add(event(seq++, AgentEvent.RESUMED, "已恢复"));
        events.add(event(seq++, AgentEvent.FILE_ATTACHED, new LinkedHashMap<String, Object>()));
        events.add(event(seq++, AgentEvent.ARTIFACT, new LinkedHashMap<String, Object>()));
        events.add(event(seq++, AgentEvent.CONFIRMATION, new LinkedHashMap<String, Object>()));
        assertTrue("过程轨迹事件不是对话内容", SessionThreadReducer.reduce(events).isEmpty());
    }

    @Test
    public void 跨run边界与状态句判据() {
        // run1：指令+finish（有用户句也有答复）；run2：指令+error（补状态句）；run3：空白指令+stop（跳过）
        List<AgentEvent> events = new ArrayList<>();
        events.add(runStart(1, "第一问"));
        events.add(event(2, AgentEvent.FINISH, "第一答"));
        events.add(runStart(3, "第二问"));
        events.add(event(4, AgentEvent.STOPPED, "会话已停止"));
        events.add(runStart(5, "   "));
        events.add(event(6, AgentEvent.ERROR, "启动失败"));
        List<String> t = texts(SessionThreadReducer.reduce(events));
        assertEquals(4, t.size());
        assertEquals("U:第一问", t.get(0));
        assertEquals("A:第一答", t.get(1));
        assertEquals("U:第二问", t.get(2));
        assertEquals("A:" + SessionThreadReducer.STOPPED_NOTE, t.get(3));
    }

    @Test
    public void 乱序入参防御性按seq重排() {
        List<AgentEvent> events = new ArrayList<>();
        events.add(event(3, AgentEvent.ANSWERED, "按季度"));
        events.add(question(2, 1, "按什么口径？"));
        events.add(runStart(1, "整理台账"));
        List<String> t = texts(SessionThreadReducer.reduce(events));
        assertEquals(3, t.size());
        assertEquals("U:整理台账", t.get(0));
        assertEquals("A:按什么口径？", t.get(1));
        assertEquals("U:按季度", t.get(2));
    }

    /** 组① P-7 防御：同 seq 重复事件（假想双写事故）只取首条，不双计入主干 */
    @Test
    public void 重复seq只取首条不双计() {
        List<AgentEvent> events = new ArrayList<>();
        events.add(runStart(1, "整理台账"));
        events.add(event(2, AgentEvent.FINISH, "台账已生成"));
        events.add(event(2, AgentEvent.FINISH, "台账已生成"));   // 同 seq 双写
        events.add(runStart(3, "第二问"));
        events.add(event(3, AgentEvent.LOG, "同 seq 的过程事件"));

        List<String> t = texts(SessionThreadReducer.reduce(events));
        assertEquals("同 seq 只取首条：finish 不双计", 3, t.size());
        assertEquals("U:整理台账", t.get(0));
        assertEquals("A:台账已生成", t.get(1));
        assertEquals("U:第二问", t.get(2));
    }

    @Test
    public void 完整会话主干形态() {
        // 对话型会话完整生命周期：指令 → 反问 → 作答 → 追加指导 → 结论
        List<AgentEvent> events = new ArrayList<>();
        events.add(runStart(1, "把本月巡检问题汇总成表"));
        events.add(question(2, 1, "汇总范围是全部楼栋还是问题楼栋？"));
        events.add(event(3, AgentEvent.ANSWERED, "只汇总有问题处置记录的楼栋"));
        events.add(event(4, AgentEvent.GUIDANCE, "表格加一列处置时限"));
        events.add(event(5, AgentEvent.FINISH, "汇总表已生成，含处置时限列"));
        List<ChatMessage> trunk = SessionThreadReducer.reduce(events);
        assertEquals(5, trunk.size());
        assertTrue("用户句都是 UserMessage", trunk.get(0) instanceof UserMessage);
        assertTrue("模型句都是 AiMessage", trunk.get(1) instanceof AiMessage);
        assertTrue(trunk.get(2) instanceof UserMessage);
        assertTrue(trunk.get(3) instanceof UserMessage);
        assertTrue(trunk.get(4) instanceof AiMessage);
    }
}
