package com.bidr.platform.branding;

import lombok.Data;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Title: BrandingProperties
 * Description: 品牌四件套参数（{@code /web/branding} 的默认值源）——业务容器里没有自建
 * {@link BrandingProvider} Bean 时，由 {@link BrandingController} 落到
 * {@link DefaultBrandingProvider} 直读本参数（param 腿）；四个键全部允许为空，
 * 空值原样下发、由前端逐字段回落本地默认品牌（productName 回落、logo 用本地文件、不渲染副标题）。
 *
 * <p>换值的两条路：①改参数（yml {@code platform.branding.*} / 环境变量 {@code BRANDING_*}），不动代码；
 * ②业务自建 {@link BrandingProvider} Bean——param 腿整体让位，不再读本参数。</p>
 *
 * @author Sharp
 * @since 2026-12-26
 */
@Data
@Component
@ConfigurationProperties(prefix = "platform.branding")
public class BrandingProperties {

    /**
     * 产品名（登录页标题 / 浏览器标题），空＝前端回落默认
     */
    private String productName;

    /**
     * logo 图片地址（仅接受 data:image/、http(s)://、站内根相对路径 / 三种形态，
     * 其余形态前端按缺失处理），空＝前端用本地 logo
     */
    private String logoUrl;

    /**
     * 主题主色（CSS 色值，如 #2F54EB，登录页主按钮与强调色），空＝前端不做点缀
     */
    private String themePrimary;

    /**
     * 登录页副标题文案（产品名下方一句说明），空＝前端不渲染副标题元素
     */
    private String loginSubtitle;
}
