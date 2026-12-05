package com.bidr.authorization.guard;

import com.bidr.authorization.bo.token.TokenInfo;
import com.bidr.authorization.holder.TokenHolder;
import com.bidr.kernel.event.ServiceExceptionEvent;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * Title: TokenGuardExceptionListener
 * Description: 监听服务端异常事件，把当前请求的 token 交给 {@link TokenGuardService} 计数。
 * 事件为同步发布，执行线程与请求线程一致，TokenHolder 仍有效。
 *
 * @author Sharp
 * @since 2026/12/05
 */
@Component
@RequiredArgsConstructor
public class TokenGuardExceptionListener {

    private final TokenGuardService tokenGuardService;

    @EventListener
    public void onServiceException(ServiceExceptionEvent event) {
        TokenInfo token = TokenHolder.get();
        tokenGuardService.onException(event, token);
    }
}