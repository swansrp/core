package com.bidr.authorization.guard;

import com.bidr.authorization.bo.token.TokenInfo;
import com.bidr.authorization.constants.token.TokenType;
import com.bidr.authorization.service.token.TokenService;
import com.bidr.kernel.constant.err.ErrCodeSys;
import com.bidr.kernel.event.ServiceExceptionEvent;
import com.bidr.kernel.exception.ServiceException;
import com.bidr.platform.redis.service.RedisService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TokenGuardServiceTest {

    @Mock
    private TokenGuardProperties properties;
    @Mock
    private RedisService redisService;
    @Mock
    private TokenService tokenService;
    @InjectMocks
    private TokenGuardService service;

    private ServiceExceptionEvent event;
    private TokenInfo token;

    @BeforeEach
    void setUp() {
        lenient().when(properties.isEnabled()).thenReturn(true);
        lenient().when(properties.getMaxExceptions()).thenReturn(2);
        lenient().when(properties.getWindowSeconds()).thenReturn(300);
        lenient().when(properties.getBanSeconds()).thenReturn(3600);
        event = new ServiceExceptionEvent(new ServiceException(ErrCodeSys.SYS_ERR));
        token = new TokenInfo("t", TokenType.WEB_ACCESS_TOKEN, "10000121", 100);
    }

    @Test
    void bansAfterThresholdAndClearsTokens() {
        when(redisService.hasKey(TokenGuardProperties.BAN_PREFIX + "10000121")).thenReturn(false);
        when(redisService.incr(TokenGuardProperties.COUNT_PREFIX + "10000121")).thenReturn(1L, 2L);

        service.onException(event, token);
        service.onException(event, token);

        verify(tokenService).removeAllTokens("10000121");
        verify(redisService).set(TokenGuardProperties.BAN_PREFIX + "10000121", 3600, "1");
        verify(redisService).delete(TokenGuardProperties.COUNT_PREFIX + "10000121");
        // 滑动窗口：每次异常都续期
        verify(redisService, times(2)).expire(TokenGuardProperties.COUNT_PREFIX + "10000121", 300);
    }

    @Test
    void ignoresGuestToken() {
        TokenInfo guest = new TokenInfo("g", TokenType.GUEST_TOKEN, "GUEST", 100);

        service.onException(event, guest);

        verifyNoInteractions(redisService);
    }
}