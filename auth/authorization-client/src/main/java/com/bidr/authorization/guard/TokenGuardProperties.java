package com.bidr.authorization.guard;

import com.bidr.authorization.constants.param.TokenGuardParam;
import com.bidr.kernel.constant.param.Param;
import com.bidr.platform.service.cache.SysConfigCacheService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * Title: TokenGuardProperties
 * Description: 异常熔断（token 防护）配置，运行值存 sys_config（系统参数 - Token防护），
 * 读取失败/参数缺失时按安全默认值处理（开关默认关闭）。
 *
 * @author Sharp
 * @since 2026/12/05
 */
@Component
@RequiredArgsConstructor
public class TokenGuardProperties {

    /**
     * 异常计数 key 前缀：TOKEN_GUARD_COUNT:&lt;customerNumber&gt;
     */
    public static final String COUNT_PREFIX = "TOKEN_GUARD_COUNT:";

    /**
     * 封禁 key 前缀：TOKEN_GUARD_BAN:&lt;customerNumber&gt;
     */
    public static final String BAN_PREFIX = "TOKEN_GUARD_BAN:";

    private static final int DEFAULT_MAX_EXCEPTIONS = 5;
    private static final int DEFAULT_WINDOW_SECONDS = 60;
    private static final int DEFAULT_BAN_SECONDS = 3600;

    private final SysConfigCacheService sysConfigCacheService;

    /**
     * 是否开启（默认关闭，避免共享框架误伤存量项目）。
     */
    public boolean isEnabled() {
        try {
            return sysConfigCacheService.getParamSwitch(TokenGuardParam.TOKEN_GUARD_ENABLED);
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 窗口内允许的服务端异常次数，达到即封禁。
     */
    public int getMaxExceptions() {
        return readInt(TokenGuardParam.TOKEN_GUARD_MAX_EXCEPTIONS, DEFAULT_MAX_EXCEPTIONS);
    }

    /**
     * 计数窗口（秒）。
     */
    public int getWindowSeconds() {
        return readInt(TokenGuardParam.TOKEN_GUARD_WINDOW_SECONDS, DEFAULT_WINDOW_SECONDS);
    }

    /**
     * 封禁时长（秒）。
     */
    public int getBanSeconds() {
        return readInt(TokenGuardParam.TOKEN_GUARD_BAN_SECONDS, DEFAULT_BAN_SECONDS);
    }

    private int readInt(Param param, int defaultValue) {
        try {
            return sysConfigCacheService.getParamInt(param);
        } catch (Exception e) {
            return defaultValue;
        }
    }
}