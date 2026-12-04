package com.bidr.kernel;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.autoconfigure.AutoConfigurationExcludeFilter;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.TypeExcludeFilter;
import org.springframework.boot.web.servlet.ServletComponentScan;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import org.springframework.retry.annotation.EnableRetry;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.transaction.annotation.EnableTransactionManagement;

/**
 * Title: BaseApplication
 * Description: Copyright: Copyright (c) 2022 Company: Sharp Ltd.
 *
 * @author Sharp
 * @since 2023/03/09 13:20
 */

@EnableRetry
@EnableScheduling
@ServletComponentScan
@SpringBootApplication
@EnableTransactionManagement
@MapperScan({"${kernel.scan.mapper-packages:com.bidr.**.dao.**.mapper}"})
@ComponentScan(
        basePackages = {"${kernel.scan.base-packages:com.bidr}"},
        // 🔴 与 @SpringBootApplication 的扫描过滤器对齐（2026-12-04 pre 多模态实锤）：
        // 裸 @ComponentScan("com.bidr") 会把所有 @AutoConfiguration 当普通 @Configuration 扫进来，
        // @AutoConfigureBefore/After 排序失效——DocumentAutoConfiguration 的 NoopVisionTranscriber
        // 会抢在 llm 真身之前注册（业务无论怎么配都报「多模态模型未配置」）。
        // 排除自动配置类后，它们只经 AutoConfiguration.imports 按排序装配。
        excludeFilters = {
                @ComponentScan.Filter(type = FilterType.CUSTOM, classes = TypeExcludeFilter.class),
                @ComponentScan.Filter(type = FilterType.CUSTOM, classes = AutoConfigurationExcludeFilter.class)
        })
public abstract class BaseApplication {
}
