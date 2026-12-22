package com.bidr.llm.model;

import com.bidr.llm.usage.ModelCallContext;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import okhttp3.Request;
import org.junit.Assert;
import org.junit.Test;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 计费载体（BILLING-PLAN §4.0，2026-12-23）：ModelCallContext billingUser/requestHeaders 落到
 * Raw 三腿的 body.user 与出站请求头；保留头被过滤；未提供时旧行为零变化。
 *
 * @author Sharp
 */
public class ModelBillingRequestTest {

    private static final List<ChatMessage> MSGS = Collections.singletonList(UserMessage.from("hi"));

    @Test
    public void contextWithBillingIsImmutableSnapshot() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("x-litellm-tags", "system:inkhub,bill:initiator");
        ModelCallContext base = new ModelCallContext("s-1", "writer", "2022344");
        ModelCallContext enriched = base.withBilling("inkhub:user:2022344", headers);
        Assert.assertEquals("s-1", enriched.getSessionId());
        Assert.assertEquals("writer", enriched.getAgentKey());
        Assert.assertEquals("2022344", enriched.getAskedBy());
        Assert.assertEquals("inkhub:user:2022344", enriched.getBillingUser());
        Assert.assertEquals("system:inkhub,bill:initiator",
                enriched.getRequestHeaders().get("x-litellm-tags"));
        Assert.assertNull("原上下文不可变", base.getBillingUser());
        Assert.assertSame("无计费载体时 withBilling 返回原对象", base, base.withBilling(null, null));
    }

    @Test
    public void rawSyncBodyCarriesBillingUserOnlyWhenProvided() throws Exception {
        RawSyncChatModel model = new RawSyncChatModel(null, "AGENT", null);
        String oldBody = model.buildRequestBody("m", MSGS, null);
        Assert.assertFalse(oldBody.contains("\"user\":\""));
        String body = model.buildRequestBody("m", MSGS, null, "inkhub:user:2022344");
        Assert.assertTrue(body, body.contains("\"user\":\"inkhub:user:2022344\""));
        Assert.assertTrue(body, body.contains("\"model\":\"m\""));
    }

    @Test
    public void rawVisionAndSseBodyCarryBillingUser() throws Exception {
        RawVisionChatModel vision = new RawVisionChatModel(null, "VISION", null);
        String visionBody = vision.buildRequestBody("m", "sys", "hi", null, "inkhub:user:1");
        Assert.assertTrue(visionBody, visionBody.contains("\"user\":\"inkhub:user:1\""));

        RawSseStreamingChatModel sse = new RawSseStreamingChatModel(null, "AGENT", null);
        String sseBody = sse.buildRequestBody("m", MSGS, null, "inkhub:user:2");
        Assert.assertTrue(sseBody, sseBody.contains("\"user\":\"inkhub:user:2\""));
        Assert.assertTrue(sseBody, sseBody.contains("\"stream\":true"));
    }

    @Test
    public void requestHeadersAreAppliedAndReservedOrIllegalEntriesSkipped() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("x-litellm-tags", "system:inkhub,bill:initiator");
        headers.put("Authorization", "Bearer evil");          // 保留头：忽略
        headers.put("content-type", "text/plain");            // 保留头：忽略
        headers.put("x-bad", "line1\nline2");                 // 换行：忽略
        ModelCallContext ctx = new ModelCallContext(null, null, null, "inkhub:user:1", headers);

        Request.Builder rb = new Request.Builder().url("http://example.invalid/v1")
                .header("Authorization", "Bearer real");
        ModelRequestHeaders.apply(rb, ctx);
        Request request = rb.build();
        Assert.assertEquals("Bearer real", request.header("Authorization"));
        Assert.assertEquals("system:inkhub,bill:initiator", request.header("x-litellm-tags"));
        Assert.assertNull(request.header("content-type"));
        Assert.assertNull(request.header("x-bad"));
    }
}