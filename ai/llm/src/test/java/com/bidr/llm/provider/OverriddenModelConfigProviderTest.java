package com.bidr.llm.provider;

import org.junit.Assert;
import org.junit.Test;

import java.util.Arrays;
import java.util.Collections;

/**
 * Title: OverriddenModelConfigProviderTest
 * Description: 页面级模型切换装饰器钉桩（JUnit4）：override 面（getModelName 恒返回选定模型、
 * 签名含 override 段且不同 override 必不同签）＋委托面（端点/密钥/超时/候选清单透传 delegate）。
 * 签名腿是承重墙：流式 client 缓存与同步腿 RefreshableChatModel cacheKey 都以签名为键，
 * 签名不随 override 变＝切换静默失效。
 *
 * @author Sharp
 * @since 2026/12/1
 */
public class OverriddenModelConfigProviderTest {

    private static final StubModelConfigProvider DELEGATE = new StubModelConfigProvider(
            "m-default", Arrays.asList("m-a", "m-b"),
            "http://delegate-gateway/v1", "sk-delegate-key", 300L);

    @Test
    public void getModelNameAlwaysReturnsOverride() {
        OverriddenModelConfigProvider provider = new OverriddenModelConfigProvider(DELEGATE, "m-b");

        Assert.assertEquals("选定模型对任意用途恒生效（装饰器只服务单次装配点，见类注）",
                "m-b", provider.getModelName("AGENT"));
        Assert.assertEquals("m-b", provider.getModelName("DEFAULT"));
        Assert.assertNotEquals("delegate 模型不得漏出", DELEGATE.getModelName("AGENT"),
                provider.getModelName("AGENT"));
    }

    @Test
    public void signatureCarriesOverrideSegmentAndDifferentiatesModels() {
        OverriddenModelConfigProvider overriddenB = new OverriddenModelConfigProvider(DELEGATE, "m-b");
        OverriddenModelConfigProvider overriddenA = new OverriddenModelConfigProvider(DELEGATE, "m-a");
        OverriddenModelConfigProvider overriddenBAgain = new OverriddenModelConfigProvider(DELEGATE, "m-b");

        String delegateSig = DELEGATE.getConfigSignatureWithoutKey("AGENT");
        String sigB = overriddenB.getConfigSignatureWithoutKey("AGENT");

        Assert.assertTrue("override 签名必须以 delegate 签名为前缀（端点/超时变化仍感知）",
                sigB.startsWith(delegateSig));
        Assert.assertTrue("override 段必须带选定模型名", sigB.endsWith("|model-override=m-b"));

        Assert.assertNotEquals("不同 override 必不同签（client 缓存/同步腿 cacheKey 据此重建）",
                sigB, overriddenA.getConfigSignatureWithoutKey("AGENT"));
        Assert.assertEquals("同 override 稳定同签（不引发无谓重建）",
                sigB, overriddenBAgain.getConfigSignatureWithoutKey("AGENT"));
        Assert.assertNotEquals("override 后签名与 delegate 原签名可区分", delegateSig, sigB);
    }

    @Test
    public void delegatesEverythingExceptModelNameAndSignature() {
        OverriddenModelConfigProvider provider = new OverriddenModelConfigProvider(DELEGATE, "m-b");

        Assert.assertEquals("端点透传", DELEGATE.getBaseUrl("AGENT"), provider.getBaseUrl("AGENT"));
        Assert.assertEquals("端点透传（VISION 用途同样透传）",
                DELEGATE.getBaseUrl("VISION"), provider.getBaseUrl("VISION"));
        Assert.assertEquals("密钥透传", DELEGATE.getApiKey("AGENT", 42L),
                provider.getApiKey("AGENT", 42L));
        Assert.assertEquals("超时透传", DELEGATE.getTimeoutSeconds("AGENT"),
                provider.getTimeoutSeconds("AGENT"));
        Assert.assertEquals("候选清单透传（白名单是配置面，不随本次选择变化）",
                DELEGATE.listModelNames("AGENT"), provider.listModelNames("AGENT"));
    }

    @Test
    public void overrideEqualsCurrentModelIsHarmlessButDistinctSignature() {
        // 白名单含当前生效模型：命中走 override 包装（与现值同名的合法选择）
        OverriddenModelConfigProvider provider = new OverriddenModelConfigProvider(DELEGATE, "m-default");

        Assert.assertEquals("m-default", provider.getModelName("AGENT"));
        Assert.assertNotEquals("与 delegate 签名可区分（多一段 override 标记，无害）",
                DELEGATE.getConfigSignatureWithoutKey("AGENT"),
                provider.getConfigSignatureWithoutKey("AGENT"));
    }

    /** 空清单 delegate：listModelNames default 语义（空）不被装饰器破坏 */
    @Test
    public void delegatesEmptyCandidateListAsEmpty() {
        StubModelConfigProvider bare = new StubModelConfigProvider("m-only", null);
        OverriddenModelConfigProvider provider = new OverriddenModelConfigProvider(bare, "m-only");

        Assert.assertEquals(Collections.emptyList(), provider.listModelNames("AGENT"));
    }
}
