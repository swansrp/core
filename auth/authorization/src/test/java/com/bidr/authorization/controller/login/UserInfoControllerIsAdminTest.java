package com.bidr.authorization.controller.login;

import com.bidr.authorization.authz.AuthzChecker;
import com.bidr.authorization.service.group.UserGroupService;
import com.bidr.authorization.service.user.UserInfoService;
import org.junit.Assert;
import org.junit.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Title: UserInfoControllerIsAdminTest
 * Description: {@code GET /web/user/is-admin} 端点判定的三条腿（纯 Mockito，不起 Spring）：
 * <ol>
 *   <li>AuthzChecker.isAdmin()=true ⇒ 端点 true；</li>
 *   <li>AuthzChecker.isAdmin()=false ⇒ 端点 false；</li>
 *   <li>SPI 未装配（ObjectProvider 空）=&gt; fail-closed 返回 false（不抛异常）。</li>
 * </ol>
 * 该端点与 {@code @Auth(AuthAdmin)} 闸门同走 {@code AuthzChecker} SPI（业务可 @Primary 重写口径）。
 * Copyright: Copyright (c) 2026 Company: PLSINTEC Ltd.
 *
 * @author Sharp
 * @since 2026/12/26
 */
public class UserInfoControllerIsAdminTest {

    private static UserInfoController controllerWith(ObjectProvider<AuthzChecker> provider) {
        return new UserInfoController(Mockito.mock(UserInfoService.class),
                Mockito.mock(UserGroupService.class), provider);
    }

    @Test
    @SuppressWarnings("unchecked")
    public void isAdmin_trueWhenCheckerSaysAdmin() {
        AuthzChecker checker = Mockito.mock(AuthzChecker.class);
        Mockito.when(checker.isAdmin()).thenReturn(true);
        ObjectProvider<AuthzChecker> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(checker);

        Assert.assertTrue(controllerWith(provider).isAdmin());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void isAdmin_falseWhenCheckerSaysNotAdmin() {
        AuthzChecker checker = Mockito.mock(AuthzChecker.class);
        Mockito.when(checker.isAdmin()).thenReturn(false);
        ObjectProvider<AuthzChecker> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(checker);

        Assert.assertFalse(controllerWith(provider).isAdmin());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void isAdmin_falseWhenSpiMissing_failClosed() {
        ObjectProvider<AuthzChecker> provider = Mockito.mock(ObjectProvider.class);
        Mockito.when(provider.getIfAvailable()).thenReturn(null);

        Assert.assertFalse(controllerWith(provider).isAdmin());
    }
}
