package com.bidr.authorization.controller.login;

import com.bidr.authorization.annotation.auth.Auth;
import com.bidr.authorization.annotation.auth.AuthToken;
import com.bidr.authorization.annotation.msg.MsgCodeVerify;
import com.bidr.authorization.authz.AuthzChecker;
import com.bidr.authorization.service.group.UserGroupService;
import com.bidr.authorization.service.user.UserInfoService;
import com.bidr.authorization.vo.group.UserGroupTreeRes;
import com.bidr.authorization.vo.login.MsgLoginReq;
import com.bidr.authorization.vo.user.UserExistedReq;
import com.bidr.authorization.vo.user.UserInfoReq;
import com.bidr.authorization.vo.user.UserInfoRes;
import com.bidr.authorization.vo.user.UserRes;
import com.bidr.kernel.config.response.Resp;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;

/**
 * Title: UserInfoController
 * Description: Copyright: Copyright (c) 2023
 *
 * @author Sharp
 * @since 2023/05/18 08:59
 */
@Api(tags = "系统基础 - 用户信息")
@RestController("UserInfoController")
@RequestMapping(value = "/web/user")
@RequiredArgsConstructor
public class UserInfoController {

    private final UserInfoService userInfoService;
    private final UserGroupService userGroupService;

    /**
     * 平台管理员判定 SPI（{@code AuthzChecker}，ObjectProvider 延迟取用，与 {@code AuthAdmin} 同一口径）：
     * server 宿主＝{@code LocalAuthzChecker}（委托 {@code PermitService.isAdmin()}，读
     * AccountContext → token ROLE_MAP 回落 × sys_config ACCOUNT_ADMIN_ROLE_ID）；
     * <b>业务可注册 @Primary 的 {@code AuthzChecker} Bean 重写口径</b>（此时 admin 闸门与本端点同步按新口径判）；
     * SPI 未装配 ⇒ 端点 fail-closed 返回 false（不抛，登录态可用）。
     */
    private final ObjectProvider<AuthzChecker> authzChecker;

    @RequestMapping(value = "/bind/phoneNumber", method = RequestMethod.POST)
    @MsgCodeVerify("BIND_MSG_CODE")
    public void bindPhoneNumber(@Validated MsgLoginReq req) {
        userInfoService.bindPhoneNumber(req.getPhoneNumber());
        Resp.notice("绑定手机号码成功");
    }

    @RequestMapping(value = "/info", method = RequestMethod.GET)
    public UserInfoRes getUserInfo() {
        return userInfoService.getUserInfo();
    }

    @RequestMapping(value = "/info", method = RequestMethod.POST)
    public void updateUserInfo(@RequestBody UserInfoReq req) {
        userInfoService.updateUserInfo(req);
        Resp.notice("更新个人信息成功");
    }

    /**
     * 当前登录用户是否平台管理员（isAdmin 端点）。
     *
     * <p>登录态即可访问（不挂 {@code AuthAdmin} 平台闸）——供页面判断"我是不是管理员"以决定
     * 按钮/记录可见性，取代拿管理员端点当探针的旧法（探针法一次网络抖动会误标"需管理员"）。
     * 判定<b>走 {@link AuthzChecker} SPI</b>（与 {@code @Auth(AuthAdmin)} 闸门同一 SPI）：
     * server 宿主＝{@code LocalAuthzChecker} 委托 {@code PermitService.isAdmin()}；
     * 业务可注册 @Primary 的 {@code AuthzChecker} Bean 重写口径（闸门与本端点同步生效）；
     * SPI 未装配 ⇒ fail-closed 返回 false。</p>
     */
    @ApiOperation(value = "当前登录用户是否平台管理员",
            notes = "登录即可访问（不挂平台闸）。判定走 AuthzChecker SPI（业务可 @Primary 重写）；SPI 缺失 fail-closed 返回 false")
    @RequestMapping(value = "/is-admin", method = RequestMethod.GET)
    public boolean isAdmin() {
        AuthzChecker checker = authzChecker.getIfAvailable();
        return checker != null && checker.isAdmin();
    }

    @Auth(AuthToken.class)
    @RequestMapping(value = "/existed", method = RequestMethod.GET)
    public UserRes userExisted(UserExistedReq req) {
        return userInfoService.userExisted(req);
    }

    @Auth(AuthToken.class)
    @RequestMapping(value = "/already/existed", method = RequestMethod.GET)
    public boolean userNotExisted(UserExistedReq req) {
        userInfoService.userAlreadyExisted(req);
        return true;
    }

    @RequestMapping(value = "/group/tree", method = RequestMethod.GET)
    public List<UserGroupTreeRes> getGroup(String groupName) {
        return userGroupService.getGroupTreeByUserDataScope(groupName);
    }
}
