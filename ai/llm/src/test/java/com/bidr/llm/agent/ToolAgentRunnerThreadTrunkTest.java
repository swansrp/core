package com.bidr.llm.agent;

import com.bidr.llm.agent.ScriptedModel.Step;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/**
 * Title: ToolAgentRunnerThreadTrunkTest
 * Description: 会话对话主干注入钉桩（棒1）：垫入位置（System 之后、本轮 User 之前，时序保持）、
 * 无 system 时主干直接前置、主干参与 token 预算（最旧主干轮先出，System＋本轮 User＋近段保留，
 * 被驱逐主干 assistant 句入 digest 归档）、memoryWindow 不作用于主干、多轮驱逐后 trunkSize 收缩
 * 仍能正确定位本轮 User、旧重载（无主干参数）行为逐字节不变。plain JUnit4 + ScriptedModel
 *
 * @author Sharp
 * @since 2026/12/01
 */
public class ToolAgentRunnerThreadTrunkTest {

    /** 主干夹具：两轮历史对话（问一/答一/问二/答二，各 4 个 CJK 字，est=8/条） */
    private static List<ChatMessage> trunk() {
        return Arrays.<ChatMessage>asList(
                UserMessage.from("历史问一"),
                AiMessage.from("历史答一"),
                UserMessage.from("历史问二"),
                AiMessage.from("历史答二"));
    }

    private static String textOf(ChatMessage m) {
        if (m instanceof SystemMessage) {
            return ((SystemMessage) m).text();
        }
        if (m instanceof UserMessage) {
            return ((UserMessage) m).singleText();
        }
        if (m instanceof AiMessage) {
            return ((AiMessage) m).text();
        }
        return String.valueOf(m);
    }

    private static List<String> signatures(List<ChatMessage> messages) {
        List<String> out = new ArrayList<>();
        for (ChatMessage m : messages) {
            if (m instanceof UserMessage && ((UserMessage) m).singleText().startsWith("【探索记录摘要")) {
                out.add("DIGEST");
            } else {
                out.add((m instanceof UserMessage ? "U:" : m instanceof AiMessage ? "A:" : "S:")
                        + textOf(m));
            }
        }
        return out;
    }

    private static String digestOf(List<ChatMessage> messages) {
        for (ChatMessage m : messages) {
            if (m instanceof UserMessage && ((UserMessage) m).singleText().startsWith("【探索记录摘要")) {
                return ((UserMessage) m).singleText();
            }
        }
        return null;
    }

    // ---------------- 垫入位置 ----------------

    @Test
    public void 主干垫在System之后本轮User之前且时序保持() {
        ScriptedModel model = new ScriptedModel(Step.done("结论"));
        new ToolAgentRunner().run(model, "系统", "本轮任务",
                Arrays.<Object>asList(new ToolAgentRunnerOffloadTest.EchoTool()), null, null, null,
                trunk());
        assertEquals(1, model.views.size());
        List<String> sig = signatures(model.views.get(0).messages);
        assertEquals(Arrays.asList(
                "S:系统",
                "U:历史问一", "A:历史答一", "U:历史问二", "A:历史答二",
                "U:本轮任务"), sig);
    }

    @Test
    public void 无system时主干直接前置() {
        ScriptedModel model = new ScriptedModel(Step.done("结论"));
        new ToolAgentRunner().run(model, null, "本轮任务",
                Arrays.<Object>asList(new ToolAgentRunnerOffloadTest.EchoTool()), null, null, null,
                trunk());
        List<String> sig = signatures(model.views.get(0).messages);
        assertEquals(Arrays.asList(
                "U:历史问一", "A:历史答一", "U:历史问二", "A:历史答二",
                "U:本轮任务"), sig);
    }

    @Test
    public void 空主干与旧重载逐条一致() {
        Step[] script = {Step.done("结论")};
        ScriptedModel oldWay = new ScriptedModel(script);
        new ToolAgentRunner().run(oldWay, "系统", "本轮任务",
                Arrays.<Object>asList(new ToolAgentRunnerOffloadTest.EchoTool()), null, null, null);
        ScriptedModel newWayEmpty = new ScriptedModel(script);
        new ToolAgentRunner().run(newWayEmpty, "系统", "本轮任务",
                Arrays.<Object>asList(new ToolAgentRunnerOffloadTest.EchoTool()), null, null, null,
                null);
        assertEquals(signatures(oldWay.views.get(0).messages), signatures(newWayEmpty.views.get(0).messages));
        assertEquals(Arrays.asList("S:系统", "U:本轮任务"), signatures(oldWay.views.get(0).messages));
    }

    // ---------------- token 预算：最旧主干轮先出 ----------------

    /**
     * 开 token 预算时引擎按 A9 自动注册回捞工具（recallUsable=offloadOn||budget&gt;0），
     * specs 固定开销进入每轮预算基数——测试预算必须与 runner 同源补算这份固定值
     * （同版本代码 spec 文本确定 ⇒ 估算确定；用公开的 estimateSpecs 对同一批工具对象重算）
     */
    private static int fixedTokens(boolean withEchoTool) {
        List<dev.langchain4j.agent.tool.ToolSpecification> specs = new ArrayList<>();
        if (withEchoTool) {
            specs.addAll(dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationsFrom(
                    new ToolAgentRunnerOffloadTest.EchoTool()));
        }
        specs.addAll(dev.langchain4j.agent.tool.ToolSpecifications.toolSpecificationsFrom(
                new AgentToolRecall(AgentLoopListener.NONE, 3, 500, new RunScopedRecallBuffer())));
        return ContextTokenEstimator.estimateSpecs(specs);
    }

    @Test
    public void token超预算最旧主干轮先出且近段保留() {
        // 纯算术（无 echo 工具，F=回捞工具 specs 固定开销）：acc 起点=F+头(SYS6+User8)=F+14，
        // 反向累加：答二(8)→F+22、问二(8)→F+30 恰装下，答一(8)→F+38>F+34 断 → 驱逐最旧的问一+答一
        int f = fixedTokens(false);
        ScriptedModel model = new ScriptedModel(Step.done("结论"));
        AgentLoopOptions opt = new AgentLoopOptions();
        opt.setContextTokenBudget(f + 34);
        new ToolAgentRunner().run(model, "系统", "本轮任务",
                new ArrayList<Object>(), null, opt, null, trunk());
        List<String> sig = signatures(model.views.get(0).messages);
        assertEquals("最旧主干轮先出，System＋本轮 User＋近段主干保留",
                Arrays.asList("S:系统", "U:历史问二", "A:历史答二", "U:本轮任务", "DIGEST"), sig);
        String digest = digestOf(model.views.get(0).messages);
        assertNotNull("被驱逐主干 assistant 句应入 digest 归档", digest);
        assertTrue(digest.contains("轮结论：历史答一"));
    }

    @Test
    public void 全部装得下时主干不驱逐() {
        // 预算 = F + 头(6+8) + 全主干 32 恰好装下（est 恰等预算不触发驱逐）
        ScriptedModel model = new ScriptedModel(Step.done("结论"));
        AgentLoopOptions opt = new AgentLoopOptions();
        opt.setContextTokenBudget(fixedTokens(false) + 46);
        new ToolAgentRunner().run(model, "系统", "本轮任务",
                new ArrayList<Object>(), null, opt, null, trunk());
        List<String> sig = signatures(model.views.get(0).messages);
        assertEquals(Arrays.asList(
                "S:系统",
                "U:历史问一", "A:历史答一", "U:历史问二", "A:历史答二",
                "U:本轮任务"), sig);
        assertNull("预算内不得产生摘要", digestOf(model.views.get(0).messages));
    }

    @Test
    public void memoryWindow不作用于主干() {
        // window=2：三轮工具调用后 body 堆到 6+ 条必然触发条数驱逐；主干 4 条全程不动
        ScriptedModel model = new ScriptedModel(
                Step.tool("call-1", "echo", "{\"text\":\"a\"}"),
                Step.tool("call-2", "echo", "{\"text\":\"b\"}"),
                Step.tool("call-3", "echo", "{\"text\":\"c\"}"),
                Step.done("结论"));
        AgentLoopOptions opt = new AgentLoopOptions(10, 2);
        new ToolAgentRunner().run(model, "系统", "本轮任务",
                Arrays.<Object>asList(new ToolAgentRunnerOffloadTest.EchoTool()), null, opt, null,
                trunk());
        ScriptedModel.RoundView last = model.views.get(model.views.size() - 1);
        String sig = String.join("\n", signatures(last.messages));
        assertTrue("条数驱逐不得吃主干（window 只管工具记忆）", sig.contains("U:历史问一"));
        assertTrue(sig.contains("A:历史答二"));
        assertNotNull("条数驱逐应有工具记忆摘要", digestOf(last.messages));
        // 多轮 trim（每轮循环头一次）后段定位依然正确：本轮 User 每轮都在（第 2 轮起其后带工具记忆）
        for (ScriptedModel.RoundView v : model.views) {
            List<String> s = signatures(v.messages);
            assertTrue("本轮 User 每轮必在", s.contains("U:本轮任务"));
            assertEquals("本轮 User 之前必是主干末条（段定位不漂移）",
                    "A:历史答二", s.get(s.indexOf("U:本轮任务") - 1));
        }
    }

    @Test
    public void 主干驱逐后多轮trim段定位不漂移() {
        // 预算与 runner 同源补算固定开销（echo specs + A9 自动注册的回捞工具 specs）。
        // P-5 轮首对齐后驱逐粒度是整轮：r1（无 body）：答二F+22、问二F+30 装下、答一F+38>F+34 断
        // → 切点在问二（轮首，恰对齐）→ 整轮驱逐 [问一,答一]；r2（body AI8+RES6 装得下，
        // 但残余预算已不容任何主干消息）：至少保最近一轮 → 问二/答二整轮保留不再收缩——
        // trunkSize 跨轮收缩回写后段定位必须不漂移
        ScriptedModel model = new ScriptedModel(
                Step.tool("call-1", "echo", "{\"text\":\"a\"}"),
                Step.done("引用历史结论"));
        AgentLoopOptions opt = new AgentLoopOptions(10, 60);
        opt.setContextTokenBudget(fixedTokens(true) + 34);
        new ToolAgentRunner().run(model, "系统", "本轮任务",
                Arrays.<Object>asList(new ToolAgentRunnerOffloadTest.EchoTool()), null, opt, null,
                trunk());
        assertEquals(2, model.views.size());
        // 第一轮：最旧一轮（问一＋答一）整轮驱逐，近段一轮完整保留
        List<String> first = signatures(model.views.get(0).messages);
        assertEquals("第一轮保留段=System+近段整轮+本轮 User+digest（不以孤立 AiMessage 开头）",
                Arrays.asList("S:系统", "U:历史问二", "A:历史答二", "U:本轮任务", "DIGEST"), first);
        assertTrue("被驱逐整轮的 assistant 句入 digest 归档",
                digestOf(model.views.get(0).messages).contains("轮结论：历史答一"));
        // 第二轮：至少保最近一轮（残余预算已不足，不再收缩）；本轮 User 仍在（哨兵已校验配对）
        List<String> second = signatures(model.views.get(1).messages);
        assertTrue("第二轮近段主干仍在", second.containsAll(Arrays.asList("U:历史问二", "A:历史答二")));
        assertTrue("第二轮本轮 User 仍在", second.contains("U:本轮任务"));
        assertEquals("主干定位在 User 前一条", "A:历史答二",
                second.get(second.indexOf("U:本轮任务") - 1));
        assertTrue("答一跨轮保持归档", digestOf(model.views.get(1).messages).contains("轮结论：历史答一"));
    }

    /**
     * P-5（组①）：自然切点落在 U/A 之间（保留段将以孤立 AiMessage 开头＝无问之答）时，
     * 回退对齐到最近 UserMessage——保整轮弃整轮。三轮主干＋预算 F+40：新→旧累加 答三F+22、
     * 问三F+30、答二F+38 装下、问二F+46 断 → 自然切点保留段以「答二」开头；对齐后回退到问二，
     * 整轮弃 [问一,答一]
     */
    @Test
    public void 切点落在轮中时对齐到轮首保整轮弃整轮() {
        List<ChatMessage> threeRounds = Arrays.<ChatMessage>asList(
                UserMessage.from("历史问一"), AiMessage.from("历史答一"),
                UserMessage.from("历史问二"), AiMessage.from("历史答二"),
                UserMessage.from("历史问三"), AiMessage.from("历史答三"));
        int f = fixedTokens(false);
        ScriptedModel model = new ScriptedModel(Step.done("结论"));
        AgentLoopOptions opt = new AgentLoopOptions();
        opt.setContextTokenBudget(f + 40);
        new ToolAgentRunner().run(model, "系统", "本轮任务",
                new ArrayList<Object>(), null, opt, null, threeRounds);
        List<String> sig = signatures(model.views.get(0).messages);
        assertEquals("保留段以轮首开头（不对齐时将是孤立的 A:历史答二 开头）",
                Arrays.asList("S:系统", "U:历史问二", "A:历史答二", "U:历史问三", "A:历史答三",
                        "U:本轮任务", "DIGEST"), sig);
        assertTrue("被对齐整轮弃出的最旧轮入 digest",
                digestOf(model.views.get(0).messages).contains("轮结论：历史答一"));
    }

    /**
     * P-2（组①）：body 段自身超预算（巨型工具结果持续在场）时主干同样参与驱逐——旧实现主干
     * 完全逸出预算（越跑越胖永不收缩）。三轮主干＋bigReport 大结果＋预算 F+38：
     * r1（无 body）按轮首对齐整轮弃 [问一,答一]；r2 body 超预算（大结果在窗）→ 主干仍让位，
     * 整轮弃 [问二,答二]、最近一轮 [问三,答三] 保住
     */
    @Test
    public void body超预算时主干仍参与让位() {
        int f = fixedTokens(true);
        ScriptedModel model = new ScriptedModel(
                Step.tool("call-1", "bigReport", "{\"topic\":\"A\"}"),
                Step.done("结论"));
        List<String> logs = new ArrayList<>();
        AgentLoopOptions opt = new AgentLoopOptions(10, 60);
        opt.setContextTokenBudget(f + 38);
        new ToolAgentRunner().run(model, "系统", "本轮任务",
                Arrays.<Object>asList(new ToolAgentRunnerOffloadTest.EchoTool(),
                        new ContextProbeTools(10000)), null, opt, lightOf(logs), trunk3());
        assertEquals(2, model.views.size());
        ScriptedModel.RoundView second = model.views.get(1);
        String sig = String.join("|", signatures(second.messages));
        assertTrue("P-2：body 超预算的 trim 主干不再逸出预算——第二轮最旧历史已让位: " + sig,
                !sig.contains("历史问二") && !sig.contains("历史答二"));
        assertTrue("至少保最近一轮（UserMessage 起头的轮整轮保留）",
                sig.contains("U:历史问三") && sig.contains("A:历史答三"));
        assertTrue("被让位主干轮入 digest（生效摘要=末位累计槽，首个旧摘要槽不含本轮内容）",
                lastDigestOf(second.messages).contains("轮结论：历史答二"));
        assertTrue("两轮 trim 均有 token 触发驱逐行（含最旧主干条数）",
                String.join("|", logs).contains("含最旧主干"));
    }

    /** 末位摘要消息=最新累计版（第二次起裁窗残留首个旧摘要槽，HEAD 既有形态，取末位即生效 digest） */
    private static String lastDigestOf(List<ChatMessage> messages) {
        String found = null;
        for (ChatMessage m : messages) {
            if (m instanceof UserMessage && ((UserMessage) m).singleText().startsWith("【探索记录摘要")) {
                found = ((UserMessage) m).singleText();
            }
        }
        return found;
    }

    /** 三轮主干夹具（问一/答一/问二/答二/问三/答三，各 4 个 CJK 字 est=8/条） */
    private static List<ChatMessage> trunk3() {
        return Arrays.<ChatMessage>asList(
                UserMessage.from("历史问一"), AiMessage.from("历史答一"),
                UserMessage.from("历史问二"), AiMessage.from("历史答二"),
                UserMessage.from("历史问三"), AiMessage.from("历史答三"));
    }

    /** 收日志的轻量 listener（ThreadTrunkTest 专用小夹具） */
    private static AgentLoopListener lightOf(final List<String> logs) {
        return new AgentLoopListener() {
            @Override
            public void log(String line) {
                logs.add(line);
            }

            @Override
            public boolean shouldStop() {
                return false;
            }
        };
    }

    @Test
    public void 主干在场时工具配对协议不破() {
        ScriptedModel model = new ScriptedModel(
                Step.tool("call-1", "echo", "{\"text\":\"x\"}"),
                Step.tool("call-2", "echo", "{\"text\":\"y\"}"),
                Step.done("结论"));
        AgentLoopOptions opt = new AgentLoopOptions(10, 2);
        new ToolAgentRunner().run(model, "系统", "本轮任务",
                Arrays.<Object>asList(new ToolAgentRunnerOffloadTest.EchoTool()), null, opt, null,
                trunk());
        // ScriptedModel.doChat 每轮自带 I1 配对自检：走到这里即证主干垫入/驱逐全程未拆对
        for (ScriptedModel.RoundView v : model.views) {
            ScriptedModel.assertPairing(v.messages);
        }
    }
}
