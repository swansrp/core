package com.bidr.authorization.authz;

import java.util.List;

/**
 * 用户组通用绑定写腿的扩展缝（SPI，与 {@link AuthzChecker} 同族）。
 *
 * <p><b>为什么要有它</b>：{@code GroupBindController} 是框架级通用写通道
 * （bindType 命名空间由各业务系统占用，框架不持任何业务语义——不能在框架侧写死
 * 「谁能写哪个 bindType」），此前写腿仅登录闸。本接口让各宿主系统以 Spring bean
 * 形式声明自己命名空间的写策略：框架侧缺省 no-op（零行为变化），实现类抛任意
 * RuntimeException 即非零码拒绝、零落库。</p>
 *
 * <p><b>挂点纪律</b>：钩子只拦「通用绑定 HTTP 通道」（/web/group/bind/replace、
 * /web/group/bind/bind/info），不拦 {@code AcGroupBindService} 本身——它是共享原语，
 * 各业务的正当内部调用（如 InkHub 的 setGroupRole）不应被通道策略误伤。</p>
 *
 * <p>多实现并存：控制器经 {@code ObjectProvider.stream()} 逐个触发，任一抛出即整腿拒绝。</p>
 *
 * @author sharp
 * @since 2026-12-21
 */
public interface GroupBindWriteHook {

    /**
     * 替换绑定腿（POST /web/group/bind/replace）前置钩子：按 (groupId, bindType) 全量替换。
     *
     * @param entityId     用户组 id（groupId）
     * @param bindType     绑定类型（业务命名空间键）
     * @param attachValues 新的绑定目标值列表（可空）
     */
    default void beforeReplace(Object entityId, String bindType, List<Object> attachValues) {
    }

    /**
     * 修改绑定信息腿（POST /web/group/bind/bind/info）前置钩子：upsert extraData。
     *
     * @param entityId  用户组 id（groupId）
     * @param attachId  绑定目标值
     * @param bindType  绑定类型（业务命名空间键）
     * @param extraJson 将写入 extra_data 的 JSON（可空＝清空）
     */
    default void beforeUpdateInfo(Object entityId, Object attachId, String bindType, String extraJson) {
    }
}
