package com.bidr.llm.agent.conversation;

import com.bidr.llm.agent.conversation.dao.entity.AgentConversationEntity;
import com.bidr.llm.agent.conversation.dao.repository.AgentConversationFolderRepository;
import com.bidr.llm.agent.conversation.dao.repository.AgentConversationRepository;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Date;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * 保留天数「认领制」路由契约测试（2026-11-27 台账 InkHub #79；MySQL 迁移后口径不变）：
 * 保留期现在通过最后修改时间 update_time 做筛选（不再靠 Redis TTL），钉六件事：
 * ① @Order 次序在前且认领该 agentCode 的实现赢；② 认领外让位 catch-all；
 * ③ 认领者天数非法/读参抛错让位下一认领者；④ 无人认领与无实现回落默认 30 天；
 * ⑤ 保留期路由按最后修改时间生效（过期返回 null、窗口内可见）；⑥ null agentCode 走 catch-all 不炸。
 * 全程 mock，不连库。
 */
public class AgentConversationRetentionRoutingTest {

    private static final long DAY_MS = 24L * 3600 * 1000;

    /** 可编程假实现：认领谓词＋固定天数（days&lt;=0 或 throwOnRead 模拟非法/读参失败） */
    private static final class FakeRetention implements AgentConversationRetentionProvider {

        private final Predicate<String> claim;
        private final int days;
        private final boolean throwOnRead;

        FakeRetention(Predicate<String> claim, int days, boolean throwOnRead) {
            this.claim = claim;
            this.days = days;
            this.throwOnRead = throwOnRead;
        }

        @Override
        public int retentionDays() {
            if (throwOnRead) {
                throw new IllegalStateException("参数服务炸了");
            }
            return days;
        }

        @Override
        public boolean appliesTo(String agentCode) {
            return claim.test(agentCode);
        }
    }

    private static final Predicate<String> CLAIM_CHATBI =
            code -> "flow:ask".equals(code) || (code != null && code.startsWith("smartquery:"));

    @SuppressWarnings("unchecked")
    private static ObjectProvider<AgentConversationRetentionProvider> providers(
            AgentConversationRetentionProvider... providers) {
        ObjectProvider<AgentConversationRetentionProvider> retention = Mockito.mock(ObjectProvider.class);
        // 🔴 thenAnswer 每次给新流：thenReturn(Stream.of(...)) 是同一实例，第二次 orderedStream()
        // 消耗已闭的流 ⇒ IllegalStateException
        Mockito.when(retention.orderedStream()).thenAnswer(inv -> Stream.of(providers));
        return retention;
    }

    @SuppressWarnings("unchecked")
    private static AgentConversationService service(AgentConversationRepository repo,
                                                    AgentConversationRetentionProvider... providers) {
        return new AgentConversationService(repo,
                Mockito.mock(AgentConversationFolderRepository.class),
                providers(providers),
                Mockito.mock(ObjectProvider.class));
    }

    private static void stubVisible(AgentConversationRepository repo, String id, String agentCode, long ageDays) {
        AgentConversationEntity entity = new AgentConversationEntity();
        entity.setConversationId(id);
        entity.setAgentCode(agentCode);
        entity.setOperator("u1");
        entity.setTitle("标题");
        entity.setStatus(AgentConversation.STATUS_ACTIVE);
        entity.setPinned("0");
        entity.setValid("1");
        entity.setUpdateAt(new Date(System.currentTimeMillis() - (long) (ageDays * DAY_MS)));
        Mockito.when(repo.findByConversationId(id)).thenReturn(entity);
    }

    @Test
    public void 认领者按次序赢下专属对话域() {
        AgentConversationRepository repo = Mockito.mock(AgentConversationRepository.class);
        AgentConversationService service = service(repo,
                new FakeRetention(CLAIM_CHATBI, 365, false),
                new FakeRetention(code -> true, 15, false));

        stubVisible(repo, "c1", "flow:ask", 100);
        Assert.assertNotNull("问数对话按问数参数 365 天仍在窗口内", service.getConversation("c1"));

        stubVisible(repo, "c2", "supervision-log", 20);
        Assert.assertNull("非问数对话让位 catch-all 15 天，20 天前应已过期", service.getConversation("c2"));

        stubVisible(repo, "c3", "supervision-log", 14);
        Assert.assertNotNull("catch-all 15 天窗口内可见", service.getConversation("c3"));
    }

    @Test
    public void 认领者天数非法让位下一认领者() {
        AgentConversationRepository repo = Mockito.mock(AgentConversationRepository.class);
        AgentConversationService service = service(repo,
                new FakeRetention(CLAIM_CHATBI, 0, false),
                new FakeRetention(code -> true, 15, false));

        stubVisible(repo, "c1", "flow:ask", 20);
        Assert.assertNull("认领者给 0 天＝非法，让位 catch-all(15 天)", service.getConversation("c1"));

        stubVisible(repo, "c2", "flow:ask", 14);
        Assert.assertNotNull("让位后 15 天窗口内可见", service.getConversation("c2"));
    }

    @Test
    public void 认领者读参抛错让位且不外溢() {
        AgentConversationRepository repo = Mockito.mock(AgentConversationRepository.class);
        AgentConversationService service = service(repo,
                new FakeRetention(CLAIM_CHATBI, 365, true),
                new FakeRetention(code -> true, 15, false));

        stubVisible(repo, "c1", "flow:ask", 20);
        Assert.assertNull("认领者读参炸了让位 catch-all(15 天)", service.getConversation("c1"));

        stubVisible(repo, "c2", "flow:ask", 14);
        Assert.assertNotNull("让位 catch-all 后读取不受影响", service.getConversation("c2"));
    }

    @Test
    public void 无人认领回落默认三十天() {
        AgentConversationRepository repo = Mockito.mock(AgentConversationRepository.class);
        AgentConversationService service = service(repo,
                new FakeRetention(code -> false, 365, false),
                new FakeRetention(code -> false, 15, false));

        stubVisible(repo, "c1", "anything", 29);
        Assert.assertNotNull("无人认领＝框架默认 30 天，29 天前仍可见", service.getConversation("c1"));

        stubVisible(repo, "c2", "anything", 31);
        Assert.assertNull("无人认领＝框架默认 30 天，31 天前应过期", service.getConversation("c2"));
    }

    @Test
    public void 无任何实现回落默认三十天() {
        AgentConversationRepository repo = Mockito.mock(AgentConversationRepository.class);
        AgentConversationService service = service(repo);

        stubVisible(repo, "c1", "flow:ask", 29);
        Assert.assertNotNull("SPI 缺席＝框架默认 30 天", service.getConversation("c1"));

        stubVisible(repo, "c2", "flow:ask", 31);
        Assert.assertNull("SPI 缺席 31 天前应过期", service.getConversation("c2"));
    }

    @Test
    public void nullAgentCode走CatchAll不炸() {
        AgentConversationRepository repo = Mockito.mock(AgentConversationRepository.class);
        AgentConversationService service = service(repo,
                new FakeRetention(CLAIM_CHATBI, 365, false),
                new FakeRetention(code -> true, 15, false));

        stubVisible(repo, "c1", null, 20);
        Assert.assertNull("null agentCode 认领判等安全，走 catch-all(15 天)", service.getConversation("c1"));

        stubVisible(repo, "c2", null, 14);
        Assert.assertNotNull("null agentCode 走 catch-all 窗口内可见", service.getConversation("c2"));
    }
}
