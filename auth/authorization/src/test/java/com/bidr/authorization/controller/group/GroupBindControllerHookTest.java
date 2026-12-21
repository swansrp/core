package com.bidr.authorization.controller.group;

import com.bidr.authorization.authz.GroupBindWriteHook;
import com.bidr.authorization.dao.repository.AcGroupBindService;
import com.bidr.kernel.exception.NoticeException;
import org.junit.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.Assert.fail;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 用户组通用绑定写腿扩展缝离线单测（纯 JUnit4＋Mockito）——
 * <ul>
 *     <li>无实现（ObjectProvider 空流）＝零行为变化：两写腿照常委托 Service；</li>
 *     <li>有实现：replace 与 bind/info 两写腿各触发对应钩子、参数逐字透传；</li>
 *     <li>任一钩子抛 RuntimeException ⇒ 非零码拒绝、零落库；多实现逐个触发。</li>
 * </ul>
 * 形态注记：Resp.notice 本质是抛 NoticeException 返回成功提示（控制器 javadoc 明写），
 * 直调写腿的用例须预期该形态。S-1 背景：写腿此前仅登录闸，bindType 命名空间归业务系统
 * ——框架开缝、业务填肉（框架不持业务语义；钩子只拦通用 HTTP 通道，不拦
 * AcGroupBindService 共享原语）。
 *
 * @author Sharp
 * @since 2026-12-21
 */
public class GroupBindControllerHookTest {

    private final AcGroupBindService bindService = Mockito.mock(AcGroupBindService.class);

    @SuppressWarnings("unchecked")
    private GroupBindController controller(GroupBindWriteHook... hooks) {
        ObjectProvider<GroupBindWriteHook> provider = Mockito.mock(ObjectProvider.class);
        // 每次取流都给新 Stream（Stream 一次性；控制器两条腿会各取一次）
        Mockito.when(provider.stream()).thenAnswer(inv -> Arrays.stream(hooks));
        return new GroupBindController(bindService, provider);
    }

    /** 直调写腿的成功路径＝Resp.notice 抛 NoticeException 返回提示（框架封套通道惯例） */
    private static void expectSuccessNotice(Runnable call, String message) {
        try {
            call.run();
            fail("Resp.notice 应以 NoticeException 形态返回成功提示: " + message);
        } catch (NoticeException expected) {
            if (!message.equals(expected.getMessage())) {
                fail("成功提示不符: " + expected.getMessage());
            }
        }
    }

    /** 无实现＝零行为变化：两写腿照常委托（缺省 no-op 缝不改变现行为） */
    @Test
    public void noHooksPassthrough() {
        GroupBindController controller = controller();
        List<Object> values = Collections.singletonList("a");

        expectSuccessNotice(() -> controller.replace(1L, "demo_type", values), "替换成功");
        expectSuccessNotice(() -> controller.updateBindInfo(1L, "a", "demo_type", null), "修改信息成功");

        verify(bindService).replace(1L, "demo_type", values);
        verify(bindService).upsertBindInfo(1L, "a", "demo_type", null);
    }

    /** 两写腿触发钩子：replace 与 bind/info 各一次、参数逐字透传 */
    @Test
    public void hooksFiredOnBothWriteLegs() {
        GroupBindWriteHook hook = Mockito.mock(GroupBindWriteHook.class);
        GroupBindController controller = controller(hook);
        List<Object> values = Arrays.asList("a", "b");

        expectSuccessNotice(() -> controller.replace(7L, "inkhub_space_role", values), "替换成功");
        // data 形态＝真实 HTTP 链路的 Jackson 反序列化产物（Map）：JsonUtil.toJson(Map) 为
        // pretty-print JSON——对 extraJson 做「可解析＋语义断言」而非字节比对
        java.util.Map<String, Object> data = new java.util.HashMap<>();
        data.put("role", "admin");
        expectSuccessNotice(() -> controller.updateBindInfo(7L, "a", "inkhub_space_role", data), "修改信息成功");

        verify(hook).beforeReplace(7L, "inkhub_space_role", values);
        org.mockito.ArgumentCaptor<String> extraJson =
                org.mockito.ArgumentCaptor.forClass(String.class);
        verify(hook).beforeUpdateInfo(org.mockito.ArgumentMatchers.eq(7L),
                org.mockito.ArgumentMatchers.eq("a"),
                org.mockito.ArgumentMatchers.eq("inkhub_space_role"),
                extraJson.capture());
        try {
            java.util.Map<String, Object> parsed = com.bidr.kernel.utils.JsonUtil.readJson(
                    extraJson.getValue(), java.util.Map.class, String.class, Object.class);
            org.junit.Assert.assertEquals("admin", parsed.get("role"));
        } catch (Exception e) {
            fail("钩子收到的 extraJson 须为可解析 JSON: " + extraJson.getValue());
        }
        verify(bindService).replace(7L, "inkhub_space_role", values);
        verify(bindService).upsertBindInfo(7L, "a", "inkhub_space_role", extraJson.getValue());
    }

    /** 任一钩子拒绝 ⇒ 整腿拒绝、零落库；多实现逐个触发（前一个放行不代表整腿放行） */
    @Test
    public void hookRejectionBlocksWrite() {
        GroupBindWriteHook pass = Mockito.mock(GroupBindWriteHook.class);
        GroupBindWriteHook deny = Mockito.mock(GroupBindWriteHook.class);
        Mockito.doThrow(new IllegalStateException("inkhub_ 命名空间拒绝"))
                .when(deny).beforeReplace(any(), anyString(), any());
        GroupBindController controller = controller(pass, deny);

        try {
            controller.replace(1L, "inkhub_space_role", null);
            fail("钩子拒绝必须向上抛，replace 腿不得落库");
        } catch (IllegalStateException expected) {
            // 非零码拒绝路径
        }
        verify(bindService, never()).replace(any(), anyString(), any());

        // deny 未对 beforeUpdateInfo 打桩（default no-op）⇒ 该腿照常通过（按腿独立判定）
        expectSuccessNotice(() -> controller.updateBindInfo(1L, "a", "demo_type", null), "修改信息成功");
        verify(bindService).upsertBindInfo(1L, "a", "demo_type", null);
    }
}
