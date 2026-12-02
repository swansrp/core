package com.bidr.llm.agent.conversation;

import com.bidr.platform.redis.service.RedisService;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * Title: AgentConversationRetentionRoutingTest
 * Description: 保留天数「认领制」路由契约测试（2026-11-27，台账 InkHub #79）。钉六件事：
 * ① @Order 次序在前且认领该 agentCode 的实现赢；② 认领外让位 catch-all；
 * ③ 认领者天数非法/读参抛错让位下一认领者；④ 无人认领与无实现回落默认 30 天；
 * ⑤ save 落盘 TTL 确按路由值（Redis set 的 seconds 实证）；⑥ null agentCode 走 catch-all 不炸。
 * 全程 mock，不连 Redis。背景＝getIfAvailable 双实现歧义曾把对话保存整个打死。
 *
 * @author Sharp
 * @since 2026-11-27
 */
public class AgentConversationRetentionRoutingTest {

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
    private static AgentConversationService service(RedisService redis, AgentConversationRetentionProvider... providers) {
        ObjectProvider<RedisService> redisProvider = Mockito.mock(ObjectProvider.class);
        Mockito.when(redisProvider.getIfAvailable()).thenReturn(redis);
        ObjectProvider<AgentConversationRetentionProvider> retention = Mockito.mock(ObjectProvider.class);
        // 🔴 thenAnswer 每次给新流：thenReturn(Stream.of(...)) 是同一实例，第二次 orderedStream()
        // 消耗已闭的流 ⇒ IllegalStateException 被 save 吞掉＝验证端「zero interactions」假象
        Mockito.when(retention.orderedStream()).thenAnswer(inv -> Stream.of(providers));
        return new AgentConversationService(redisProvider, retention, Mockito.mock(ObjectProvider.class));
    }

    /** 抓 save 落盘 TTL（redis.set 的 seconds 参数） */
    private static int capturedTtlSeconds(RedisService redis) {
        ArgumentCaptor<Integer> ttl = ArgumentCaptor.forClass(Integer.class);
        Mockito.verify(redis, Mockito.atLeastOnce()).set(Mockito.anyString(), ttl.capture(), Mockito.any());
        return ttl.getValue();
    }

    @Test
    public void 认领者按次序赢下专属对话域() {
        RedisService redis = Mockito.mock(RedisService.class);
        // 问数实现在前（@Order(0) 形态），InkHub catch-all 在后（LOWEST_PRECEDENCE 形态）
        AgentConversationService service = service(redis,
                new FakeRetention(CLAIM_CHATBI, 365, false),
                new FakeRetention(code -> true, 15, false));

        service.appendUser("flow:ask", null, "u1", "问数提问", null);
        Assert.assertEquals("问数对话按问数参数存", 365 * 24 * 3600, capturedTtlSeconds(redis));

        Mockito.reset(redis);
        service.appendUser("supervision-log", null, "u1", "写作提问", null);
        Assert.assertEquals("非问数对话让位 catch-all（InkHub 全局窗口）", 15 * 24 * 3600, capturedTtlSeconds(redis));
    }

    @Test
    public void 认领者天数非法让位下一认领者() {
        RedisService redis = Mockito.mock(RedisService.class);
        AgentConversationService service = service(redis,
                new FakeRetention(CLAIM_CHATBI, 0, false),
                new FakeRetention(code -> true, 15, false));

        service.appendUser("flow:ask", null, "u1", "问数提问", null);
        Assert.assertEquals("认领者给 0 天＝非法，让位 catch-all", 15 * 24 * 3600, capturedTtlSeconds(redis));
    }

    @Test
    public void 认领者读参抛错让位且不外溢() {
        RedisService redis = Mockito.mock(RedisService.class);
        AgentConversationService service = service(redis,
                new FakeRetention(CLAIM_CHATBI, 365, true),
                new FakeRetention(code -> true, 15, false));

        service.appendUser("flow:ask", null, "u1", "问数提问", null);
        Assert.assertEquals("认领者读参炸了让位 catch-all，保存不受影响", 15 * 24 * 3600, capturedTtlSeconds(redis));
    }

    @Test
    public void 无人认领回落默认三十天() {
        RedisService redis = Mockito.mock(RedisService.class);
        AgentConversationService service = service(redis,
                new FakeRetention(code -> false, 365, false),
                new FakeRetention(code -> false, 15, false));

        service.appendUser("anything", null, "u1", "提问", null);
        Assert.assertEquals("无人认领＝框架默认 30 天", 30 * 24 * 3600, capturedTtlSeconds(redis));
    }

    @Test
    public void 无任何实现回落默认三十天() {
        RedisService redis = Mockito.mock(RedisService.class);
        AgentConversationService service = service(redis);

        service.appendUser("flow:ask", null, "u1", "提问", null);
        Assert.assertEquals("SPI 缺席＝框架默认 30 天", 30 * 24 * 3600, capturedTtlSeconds(redis));
    }

    @Test
    public void nullAgentCode走CatchAll不炸() {
        RedisService redis = Mockito.mock(RedisService.class);
        AgentConversationService service = service(redis,
                new FakeRetention(CLAIM_CHATBI, 365, false),
                new FakeRetention(code -> true, 15, false));

        service.appendUser(null, null, "u1", "无归属提问", null);
        Assert.assertEquals("null agentCode 认领判等安全，走 catch-all", 15 * 24 * 3600, capturedTtlSeconds(redis));
    }
}
