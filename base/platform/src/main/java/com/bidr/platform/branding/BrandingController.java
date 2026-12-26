package com.bidr.platform.branding;

import com.bidr.kernel.config.anno.IgnoreAuth;
import io.swagger.annotations.Api;
import io.swagger.annotations.ApiOperation;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Title: BrandingController
 * Description: 品牌端点（免登录）——前端 brandStore 启动时拉一次品牌四件套
 * （productName / logoUrl / themePrimary / loginSubtitle），逐字段回落本地默认，
 * 因此本端点任何字段都允许为空/缺失。
 *
 * <p>值源两腿：容器里有业务自建 {@link BrandingProvider} Bean ⇒ 用业务的（spi 腿）；
 * 没有 ⇒ 兜底 {@link DefaultBrandingProvider} 直读 {@code platform.branding.*} 参数（param 腿）。
 * 裁决在构造器一处完成（{@code ObjectProvider#getIfAvailable(Supplier)}），与 Bean 注册序无关。</p>
 *
 * @author Sharp
 * @since 2026-12-26
 */
@Api(tags = "系统基础 - 品牌接口")
@RestController
@RequestMapping(path = {"/web/branding"})
public class BrandingController {

    private final BrandingProvider provider;

    public BrandingController(ObjectProvider<BrandingProvider> providers, BrandingProperties properties) {
        this.provider = providers.getIfAvailable(() -> new DefaultBrandingProvider(properties));
    }

    @IgnoreAuth
    @RequestMapping(path = {""}, method = {RequestMethod.GET})
    @ApiOperation(value = "获取品牌四件套", notes = "productName/logoUrl/themePrimary/loginSubtitle，任意字段可为空（前端逐字段回落本地默认）")
    public Map<String, Object> branding() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("productName", provider.productName());
        payload.put("logoUrl", provider.logoUrl());
        payload.put("themePrimary", provider.themePrimary());
        payload.put("loginSubtitle", provider.loginSubtitle());
        return payload;
    }
}
