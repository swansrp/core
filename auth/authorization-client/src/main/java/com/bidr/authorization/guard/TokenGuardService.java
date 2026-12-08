package com.bidr.authorization.guard;

import com.bidr.authorization.bo.token.TokenInfo;
import com.bidr.authorization.constants.token.TokenType;
import com.bidr.authorization.service.token.TokenService;
import com.bidr.kernel.event.ServiceExceptionEvent;
import com.bidr.platform.redis.service.RedisService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;

/**
 * Title: TokenGuardService
 * Description: 按账号统计服务端异常次数，超阈值后封禁账号并踢掉全部登录 token。
 * 只统计 FATAL/ERROR 级异常（{@link ServiceExceptionEvent#isSevere()}），
 * 业务校验类异常不计数，避免误伤正常用户。
 * 计数为滑动窗口：每次异常都把计数 key 的有效期续到 windowSeconds。
 *
 * @author Sharp
 * @since 2026/12/05
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TokenGuardService {

    private final TokenGuardProperties properties;
    private final RedisService redisService;
    private final TokenService tokenService;

    /**
     * 是否处于封禁期。
     */
    public boolean isBanned(String customerNumber) {
        return properties.isEnabled()
                && StringUtils.isNotBlank(customerNumber)
                && Boolean.TRUE.equals(redisService.hasKey(TokenGuardProperties.BAN_PREFIX + customerNumber));
    }

    /**
     * 记录一次异常；达到阈值时封禁账号并清除全部 token。
     */
    public void onException(ServiceExceptionEvent event, TokenInfo token) {
        if (!properties.isEnabled() || event == null || !event.isSevere() || token == null) {
            return;
        }
        TokenType type = token.getType();
        if (type == null || type == TokenType.GUEST_TOKEN || type == TokenType.CHANGE_PWD_TOKEN) {
            return;
        }
        String customerNumber = token.getCustomerNumber();
        if (StringUtils.isBlank(customerNumber) || isBanned(customerNumber)) {
            return;
        }
        String countKey = TokenGuardProperties.COUNT_PREFIX + customerNumber;
        Long count = redisService.incr(countKey);
        if (count != null) {
            // 滑动窗口：每次异常都把计数窗口续到 windowSeconds，
            // 计数 <=0 或异常停止后，最后一次异常起 windowSeconds 秒自动清零
            redisService.expire(countKey, properties.getWindowSeconds());
        }
        if (count != null && count >= properties.getMaxExceptions()) {
            ban(customerNumber, count);
        }
    }

    private void ban(String customerNumber, Long count) {
        try {
            tokenService.removeAllTokens(customerNumber);
        } catch (Exception e) {
            log.warn("token-guard 清理 token 失败, customer={}", customerNumber, e);
        }
        redisService.set(TokenGuardProperties.BAN_PREFIX + customerNumber, properties.getBanSeconds(), "1");
        redisService.delete(TokenGuardProperties.COUNT_PREFIX + customerNumber);
        log.warn("token-guard 已封禁账号: customer={}, exceptions={}, banSeconds={}",
                customerNumber, count, properties.getBanSeconds());
    }
}