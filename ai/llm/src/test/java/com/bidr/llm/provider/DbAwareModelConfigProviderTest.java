package com.bidr.llm.provider;

import com.bidr.kernel.constant.param.Param;
import com.bidr.llm.constant.param.LlmParam;
import com.bidr.platform.service.cache.SysConfigCacheService;
import org.junit.Assert;
import org.junit.Test;
import org.springframework.beans.factory.ObjectProvider;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Title: DbAwareModelConfigProviderTest
 * Description: 候选模型清单与默认地板钉桩（棒3 页面级模型切换，JUnit4）：
 * <ul>
 *     <li>{@code listModelNames}：仅 AGENT 用途供给清单、其余用途空；清单不可变；
 *     出厂归一（去空白/滤空项/保序去重）；</li>
     * <li>{@code getModelName} 地板链：sys_config MODEL_NAME（最高）→ yaml →
     * 清单第一项（yaml 空白时兜底）→ 空串。</li>
 * </ul>
 * 取值链每条腿都要钉住：管理页改参热生效靠 sys_config 现读，
 * 页面级切换的「默认地板」靠清单第一项兜住「两处都没配」的现场。
 *
 * @author Sharp
 * @since 2026/12/1
 */
public class DbAwareModelConfigProviderTest {

    /** 库值假实现（LlmRuntimeParamResolutionTest 同款形态）：只喂 getSysConfigValue(Param) */
    private static class FakeSysConfig extends SysConfigCacheService {
        private final AtomicReference<String> value;

        FakeSysConfig(AtomicReference<String> value) {
            this.value = value;
        }

        @Override
        public String getSysConfigValue(Param param) {
            return value.get();
        }
    }

    private static ObjectProvider<SysConfigCacheService> provider(SysConfigCacheService service) {
        return new ObjectProvider<SysConfigCacheService>() {
            @Override
            public SysConfigCacheService getObject() {
                return service;
            }

            @Override
            public SysConfigCacheService getObject(Object... args) {
                return service;
            }

            @Override
            public SysConfigCacheService getIfAvailable() {
                return service;
            }

            @Override
            public SysConfigCacheService getIfUnique() {
                return service;
            }
        };
    }

    private static DbAwareModelConfigProvider dbAware(String yamlModelName, List<String> candidates,
                                                      ObjectProvider<SysConfigCacheService> sysConfig) {
        return new DbAwareModelConfigProvider("http://yaml-gateway/v1", "sk-yaml-key", yamlModelName,
                120L, "", "", "", 180L, 600L, candidates, sysConfig);
    }

    // ----------------------------------------------------------- listModelNames

    @Test
    public void candidatesExposedForAgentPurposeOnly() {
        DbAwareModelConfigProvider provider = dbAware(null, Arrays.asList("m-a", "m-b"), provider(null));

        Assert.assertEquals("AGENT 用途返回清单（页面级切换的取数口）",
                Arrays.asList("m-a", "m-b"), provider.listModelNames("AGENT"));
        Assert.assertEquals("非 AGENT 用途一律空清单",
                Collections.emptyList(), provider.listModelNames("DEFAULT"));
        Assert.assertEquals(Collections.emptyList(), provider.listModelNames("VISION"));
    }

    @Test
    public void candidateListIsImmutable() {
        DbAwareModelConfigProvider provider = dbAware(null, Arrays.asList("m-a", "m-b"), provider(null));
        List<String> names = provider.listModelNames(DbAwareModelConfigProvider.PURPOSE_AGENT);

        try {
            names.add("injected");
            Assert.fail("候选清单必须不可变（调用方可直接持有，可变＝白名单可被运行期注入）");
        } catch (UnsupportedOperationException expected) {
            // 预期：不可变视图拒绝写入
        }
    }

    @Test
    public void candidatesNormalizedTrimBlankAndDedup() {
        DbAwareModelConfigProvider provider = dbAware(null,
                Arrays.asList("  m-a ", null, "", "m-a", "m-b"), provider(null));

        Assert.assertEquals("去空白/滤空项/保序去重：带空格的逗号切分项必须能对上 trim 后的请求值",
                Arrays.asList("m-a", "m-b"), provider.listModelNames("AGENT"));
    }

    @Test
    public void nullOrEmptyCandidatesMeanFeatureOff() {
        Assert.assertEquals(Collections.emptyList(),
                dbAware(null, null, provider(null)).listModelNames("AGENT"));
        Assert.assertEquals(Collections.emptyList(),
                dbAware(null, Collections.emptyList(), provider(null)).listModelNames("AGENT"));
    }

    // ------------------------------------------------------- getModelName 地板链

    @Test
    public void candidateFloorAppliesWhenYamlModelBlank() {
        DbAwareModelConfigProvider provider = dbAware(null, Arrays.asList("floor-model", "m-b"),
                provider(null));

        Assert.assertEquals("yaml 空白＋清单非空 ⇒ 清单第一项兜底（默认地板）",
                "floor-model", provider.getModelName(DbAwareModelConfigProvider.PURPOSE_AGENT));
        Assert.assertEquals("地板同样护住默认用途（AGENT 地址/密钥/模型回落默认）",
                "floor-model", provider.getModelName("DEFAULT"));
    }

    @Test
    public void explicitYamlModelBeatsCandidateFloor() {
        DbAwareModelConfigProvider provider = dbAware("yaml-model", Arrays.asList("floor-model", "m-b"),
                provider(null));

        Assert.assertEquals("yaml 显式配置压过清单地板", "yaml-model",
                provider.getModelName(DbAwareModelConfigProvider.PURPOSE_AGENT));
    }

    @Test
    public void sysConfigModelNameStillHighest() {
        DbAwareModelConfigProvider provider = dbAware("yaml-model", Arrays.asList("floor-model"),
                provider(new FakeSysConfig(new AtomicReference<>("db-model"))));

        Assert.assertEquals("sys_config MODEL_NAME 仍是最高优先（管理页热生效语义不回归）",
                "db-model", provider.getModelName(DbAwareModelConfigProvider.PURPOSE_AGENT));
    }

    @Test
    public void blankEverywhereYieldsEmptyString() {
        DbAwareModelConfigProvider provider = dbAware(null, Collections.emptyList(), provider(null));

        Assert.assertEquals("三处全空回空串（不抛、不 null，展示项口径）", "",
                provider.getModelName(DbAwareModelConfigProvider.PURPOSE_AGENT));
    }

    /** 出厂形态（清单未配）取值链零变化：yaml 有值 ⇒ 原样返回 */
    @Test
    public void legacyChainUnchangedWithoutCandidates() {
        Assert.assertEquals("yaml-model",
                dbAware("yaml-model", null, provider(null)).getModelName("AGENT"));
        Assert.assertEquals("db-model",
                dbAware(null, null, provider(new FakeSysConfig(new AtomicReference<>("db-model"))))
                        .getModelName("AGENT"));
    }
}
