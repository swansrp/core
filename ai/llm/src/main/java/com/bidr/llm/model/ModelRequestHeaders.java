package com.bidr.llm.model;

import com.bidr.llm.usage.ModelCallContext;
import okhttp3.Request;

import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 模型调用上下文 → 出站请求附加头/请求体 user 的公共落点（2026-12-23，BILLING-PLAN §4.0）。
 *
 * <p>框架只做"原样带回"：头名与头值由业务侧经 {@link ModelCallContext} 提供，框架不持有
 * 任何业务协议常量。保留头（鉴权/内容类型/分帧/宿主）一律忽略，防业务值把请求写坏。</p>
 *
 * @author Sharp
 * @since 2026-12-23
 */
final class ModelRequestHeaders {

    private static final Set<String> RESERVED = new HashSet<>(Arrays.asList(
            "authorization", "content-type", "accept", "host", "content-length",
            "connection", "transfer-encoding", "keep-alive", "upgrade", "te",
            "trailer", "proxy-authorization", "proxy-authenticate"));

    private ModelRequestHeaders() {
    }

    /** 把上下文里的附加头逐项写入请求构造器（保留头/空白名/含换行值均跳过） */
    static void apply(Request.Builder builder, ModelCallContext ctx) {
        if (builder == null || ctx == null) {
            return;
        }
        Map<String, String> headers = ctx.getRequestHeaders();
        if (headers == null || headers.isEmpty()) {
            return;
        }
        for (Map.Entry<String, String> e : headers.entrySet()) {
            String name = e.getKey();
            String value = e.getValue();
            if (name == null || value == null) {
                continue;
            }
            String trimmed = name.trim();
            if (trimmed.isEmpty() || RESERVED.contains(trimmed.toLowerCase(Locale.ROOT))) {
                continue;
            }
            if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                continue; // OkHttp 会直接拒绝非法头值，这里先过滤防整请求失败
            }
            builder.header(trimmed, value);
        }
    }

    /** 上下文里的计费对象（body.user）；null/空白＝不带 */
    static String billingUserOf(ModelCallContext ctx) {
        if (ctx == null || ctx.getBillingUser() == null) {
            return null;
        }
        String value = ctx.getBillingUser().trim();
        return value.isEmpty() ? null : value;
    }
}