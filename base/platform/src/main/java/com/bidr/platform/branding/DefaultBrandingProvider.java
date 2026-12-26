package com.bidr.platform.branding;

/**
 * Title: DefaultBrandingProvider
 * Description: 品牌默认实现＝四件套直读 {@link BrandingProperties}（param 腿）。
 *
 * <p>🔴 <b>刻意不注册成 Bean</b>：由 {@link BrandingController} 在容器里没有业务
 * {@link BrandingProvider} Bean 时兜底 {@code new} 出。若改成 {@code @Component +
 * ConditionalOnMissingBean}，默认件与业务件同为组件扫描件、注册序不分先后，
 * 扫描相位的 {@code @ConditionalOnMissingBean} 求值可能早于业务件注册而永远让默认件赢
 * （agent-capability 的 AutoConfiguration 注释留档过同一类相位坑）；
 * Controller 侧 {@code ObjectProvider#getIfAvailable(Supplier)} 一处裁决，顺序无关。</p>
 *
 * @author Sharp
 * @since 2026-12-26
 */
public class DefaultBrandingProvider implements BrandingProvider {

    private final BrandingProperties properties;

    public DefaultBrandingProvider(BrandingProperties properties) {
        this.properties = properties;
    }

    @Override
    public String productName() {
        return properties.getProductName();
    }

    @Override
    public String logoUrl() {
        return properties.getLogoUrl();
    }

    @Override
    public String themePrimary() {
        return properties.getThemePrimary();
    }

    @Override
    public String loginSubtitle() {
        return properties.getLoginSubtitle();
    }
}
