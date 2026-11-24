package com.bidr.agent.console.manifest;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableName;
import com.baomidou.mybatisplus.core.conditions.Wrapper;
import com.bidr.agent.console.AgentManifestController;
import com.bidr.agent.console.dao.entity.AgentManifest;
import com.bidr.agent.console.dao.repository.AgentManifestService;
import com.bidr.agent.console.dto.AgentManifestView;
import com.bidr.authorization.bind.annotation.UserRef;
import com.bidr.kernel.config.response.BindRepoHandler;
import com.bidr.kernel.config.response.BindRepoResolver;
import com.bidr.kernel.exception.NoticeException;
import com.bidr.kernel.mybatis.repository.BaseSqlRepo;
import com.bidr.kernel.utils.BeanUtil;
import com.bidr.llm.agent.OperatorResolver;
import com.bidr.llm.agent.conversation.AgentConversationService;
import com.bidr.llm.agent.session.AgentEvent;
import com.bidr.llm.agent.session.AgentSessionService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.context.WebApplicationContext;

import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Title: AgentManifestSessionEventsTest
 * Description: 装配单读口的「会话进程」腿（include=events）——纯后台型 agent 不落历史对话行
 * （业务代码零声明），内容是 core/llm 对每个会话无条件写入的事件流。本测试钉四条：
 * ① 有权人按 include=events 现读到事件流；② 保留期外/读取失败一律空列表（页面给"已过期"，
 * 不许把"没读到"变异常）；③ 事件服务未装配同样空列表，不炸诊断页；
 * ④ 事件流与其它原文一样受发起人本人/管理员闸保护，且闸在读流之前。
 *
 * @author Sharp
 * @since 2026-11-24
 */
class AgentManifestSessionEventsTest {

    private static final String SESSION = "s-events";
    private static final String OWNER = "000001";

    /**
     * {@code RespConvert} 的 BindRepoHandler 是进程内双检锁缓存，故与
     * {@code AgentConsoleUserNameBindTest} 同形种一份桩（同一 JVM 谁先跑都得到等价 handler），
     * 让 customBindConvert 的姓名翻译腿有可解析目标。
     */
    @BeforeAll
    @SuppressWarnings("rawtypes")
    static void stubBindContext() {
        BaseSqlRepo acUserRepo = Mockito.mock(BaseSqlRepo.class);
        Mockito.when(acUserRepo.getEntityClass()).thenReturn(StubAcUser.class);
        Mockito.when(acUserRepo.select(Mockito.any(Wrapper.class)))
                .thenReturn(Arrays.asList(acUser(OWNER, "系统管理员"), acUser("000002", "张三")));

        BindRepoResolver userRefResolver = entityClass -> UserRef.class.equals(entityClass)
                ? Optional.of(new BindRepoResolver.BindTarget(acUserRepo, StubAcUser.class))
                : Optional.empty();

        WebApplicationContext ctx = Mockito.mock(WebApplicationContext.class);
        Mockito.when(ctx.getBeanNamesForType(BindRepoHandler.class)).thenReturn(new String[]{"bindRepoHandler"});
        Mockito.when(ctx.getBean("bindRepoHandler")).thenReturn(new BindRepoHandler());
        Mockito.when(ctx.getBeanNamesForType(BaseSqlRepo.class)).thenReturn(new String[]{"acUserRepo"});
        Mockito.when(ctx.getBean("acUserRepo")).thenReturn(acUserRepo);
        Mockito.when(ctx.getBeanNamesForType(BindRepoResolver.class)).thenReturn(new String[]{"userRefBindResolver"});
        Mockito.when(ctx.getBean("userRefBindResolver")).thenReturn(userRefResolver);
        BeanUtil.setContext(ctx);
    }

    @AfterAll
    static void clearContext() {
        BeanUtil.setContext(null);
    }

    private final AgentManifestService repo = Mockito.mock(AgentManifestService.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<AgentConversationService> conversationProvider = Mockito.mock(ObjectProvider.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<AgentSessionService> sessionProvider = Mockito.mock(ObjectProvider.class);

    @SuppressWarnings("unchecked")
    private final ObjectProvider<OperatorResolver> operatorProvider = Mockito.mock(ObjectProvider.class);

    private final AgentManifestController controller =
            new AgentManifestController(repo, conversationProvider, sessionProvider, operatorProvider);

    @Test
    @DisplayName("发起人展开：include=events 现读事件流（含 run_start/tool_call/finish 原样回给页面）")
    void ownerReadsSessionEvents() {
        Mockito.when(repo.findBySession(SESSION)).thenReturn(row(SESSION, OWNER));
        Mockito.when(operatorProvider.getIfAvailable()).thenReturn((OperatorResolver) () -> OWNER);
        AgentSessionService service = Mockito.mock(AgentSessionService.class);
        Mockito.when(sessionProvider.getIfAvailable()).thenReturn(service);
        Mockito.when(service.events(SESSION, 0)).thenReturn(List.of(
                event(1, AgentEvent.RUN_START),
                event(2, AgentEvent.TOOL_CALL),
                event(3, AgentEvent.FINISH)));

        AgentManifestView view = controller.bySession(SESSION, "events");

        assertEquals(3, view.getSessionEvents().size());
        assertEquals(AgentEvent.RUN_START, view.getSessionEvents().get(0).getType());
    }

    @Test
    @DisplayName("保留期外：事件流抛'会话不存在或已过期'＝空列表，不把诊断读口变成异常")
    void expiredSessionYieldsEmptyList() {
        Mockito.when(repo.findBySession(SESSION)).thenReturn(row(SESSION, OWNER));
        Mockito.when(operatorProvider.getIfAvailable()).thenReturn((OperatorResolver) () -> OWNER);
        AgentSessionService service = Mockito.mock(AgentSessionService.class);
        Mockito.when(sessionProvider.getIfAvailable()).thenReturn(service);
        Mockito.when(service.events(SESSION, 0)).thenThrow(new IllegalStateException("会话不存在或已过期: " + SESSION));

        AgentManifestView view = controller.bySession(SESSION, "events");

        assertNotNull(view.getSessionEvents());
        assertTrue(view.getSessionEvents().isEmpty());
    }

    @Test
    @DisplayName("事件服务未装配：空列表，不炸诊断页")
    void absentSessionServiceYieldsEmptyList() {
        Mockito.when(repo.findBySession(SESSION)).thenReturn(row(SESSION, OWNER));
        Mockito.when(operatorProvider.getIfAvailable()).thenReturn((OperatorResolver) () -> OWNER);
        Mockito.when(sessionProvider.getIfAvailable()).thenReturn(null);

        AgentManifestView view = controller.bySession(SESSION, "events");

        assertNotNull(view.getSessionEvents());
        assertTrue(view.getSessionEvents().isEmpty());
    }

    @Test
    @DisplayName("闸门先于读流：非发起人且非管理员拒绝，事件服务零调用")
    void eventsIncludeIsGatedBeforeRead() {
        Mockito.when(repo.findBySession(SESSION)).thenReturn(row(SESSION, OWNER));
        Mockito.when(operatorProvider.getIfAvailable()).thenReturn((OperatorResolver) () -> "999999");

        assertThrows(NoticeException.class, () -> controller.bySession(SESSION, "events"));
        Mockito.verifyNoInteractions(sessionProvider);
    }

    @Test
    @DisplayName("不带 include 的单条读腿不碰事件服务（重载荷仍默认不下发）")
    void noIncludeDoesNotTouchSessionService() {
        Mockito.when(repo.findBySession(SESSION)).thenReturn(row(SESSION, OWNER));

        AgentManifestView view = controller.bySession(SESSION, null);

        assertNull(view.getSessionEvents());
        Mockito.verifyNoInteractions(sessionProvider);
    }

    // ---------------- 脚手架 ----------------

    private static AgentEvent event(long seq, String type) {
        AgentEvent event = new AgentEvent();
        event.setSeq(seq);
        event.setType(type);
        event.setPayload("ev-" + seq);
        event.setTime(1_700_000_000_000L + seq);
        return event;
    }

    private static AgentManifest row(String sessionId, String askedBy) {
        AgentManifest row = new AgentManifest();
        row.setSessionId(sessionId);
        row.setAgentKey("witnessing-record-core");
        row.setDisplayName("旁站记录助手（框架AI）");
        row.setAskedBy(askedBy);
        row.setToolCount(1);
        row.setToolNames("[\"finish\"]");
        return row;
    }

    private static StubAcUser acUser(String customerNumber, String name) {
        StubAcUser user = new StubAcUser();
        user.setCustomerNumber(customerNumber);
        user.setName(name);
        user.setValid("1");
        return user;
    }

    /** ac_user 只读桩实体（同 AgentConsoleUserNameBindTest：列映射同形，repo mock 不落库） */
    @TableName(value = "ac_user")
    @lombok.Data
    public static class StubAcUser {

        @TableField(value = "customer_number")
        private String customerNumber;

        @TableField(value = "`name`")
        private String name;

        private String valid;
    }
}