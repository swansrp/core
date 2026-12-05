package com.bidr.authorization.constants.param;

import com.bidr.kernel.constant.param.MetaParam;
import com.bidr.kernel.constant.param.Param;
import lombok.AllArgsConstructor;
import lombok.Getter;

/**
 * Title: TokenGuardParam
 * Description: 异常熔断（token 防护）参数，存 sys_config，管理端系统参数页维护。
 * 首次启动由 SysConfigCacheService 按默认值自动补行，之后运行值以库为准。
 *
 * @author Sharp
 * @since 2026/12/05
 */
@Getter
@MetaParam("Token防护")
@AllArgsConstructor
public enum TokenGuardParam implements Param {

    TOKEN_GUARD_ENABLED("异常熔断开关", "0",
            "0＝关闭；1＝同一账号在窗口内服务端异常达到阈值后封禁并踢下线"),

    TOKEN_GUARD_MAX_EXCEPTIONS("异常熔断次数阈值", "5",
            "窗口内服务端异常（FATAL/ERROR）达到该次数即封禁"),

    TOKEN_GUARD_WINDOW_SECONDS("异常熔断窗口(秒)", "60",
            "滑动窗口：每次异常都把计数窗口续到该时长，异常停止后最后一次异常起该时长清零"),

    TOKEN_GUARD_BAN_SECONDS("异常熔断封禁(秒)", "3600",
            "封禁时长，到期自动解封");

    private final String title;
    private final String defaultValue;
    private final String remark;
}