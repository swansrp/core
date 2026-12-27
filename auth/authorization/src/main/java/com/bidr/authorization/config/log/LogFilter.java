/**
 * Bhfae.com Inc. Copyright (c) 2004-2020 All Rights Reserved.
 */
package com.bidr.authorization.config.log;


import com.bidr.authorization.bo.token.TokenInfo;
import com.bidr.authorization.utils.token.AuthTokenUtil;
import com.bidr.kernel.config.log.LogSuppressor;
import com.bidr.kernel.utils.HttpUtil;
import com.bidr.kernel.utils.RandomUtil;
import com.bidr.kernel.utils.StringUtil;
import com.bidr.platform.config.anno.ApiTrace;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.MapUtils;
import org.apache.commons.lang3.StringUtils;
import org.apache.tomcat.util.http.fileupload.FileUploadBase;
import org.apache.tomcat.util.http.fileupload.servlet.ServletRequestContext;
import org.slf4j.MDC;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpMethod;
import org.springframework.stereotype.Component;
import org.springframework.util.StopWatch;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerExecutionChain;
import org.springframework.web.servlet.HandlerMapping;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.io.UnsupportedEncodingException;
import java.util.Map;

import static com.bidr.platform.config.log.LogMdcConstant.*;

/**
 * description 请求日志
 * 1. 导出接口api必须含有export
 *
 * @author sharuopeng
 * @version V1.0.0
 */
@Slf4j
@Component
public class LogFilter extends OncePerRequestFilter {

    /** 预解析 handler 用（@ApiTrace(log=false) 判定）；非强制注入，缺失时回落默认记录 */
    @Autowired(required = false)
    private RequestMappingHandlerMapping requestMappingHandlerMapping;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain filterChain) throws ServletException, IOException {
        String requestId = request.getHeader("X-Request-Id");
        if (!org.springframework.util.StringUtils.hasText(requestId)) {
            requestId = RandomUtil.getUUID();
        }
        MultiReadHttpServletRequest wrappedRequest;
        MultiReadHttpServletResponse wrappedResponse;

        StopWatch stopWatch = new StopWatch();
        String requestBodyStr = "";
        try {
            stopWatch.start();
            // 防御性重置：确保每个请求开始时日志抑制状态为 false
            LogSuppressor.suppressLogs(false);

            HttpServletRequest temRequest = request;
            HttpServletResponse temResponse = response;
            boolean isMultipartContent = FileUploadBase.isMultipartContent(new ServletRequestContext(request));

            if (recordIgnore(request) || HttpMethod.OPTIONS.matches(request.getMethod())) {
                MDC.put(LOG_SILENT, "1");
                // 线程级静默：dispatch 后同线程回调（ServletRequestHandledEvent→BeanUtil 访问日志）
                // 经 DynamicLogFilter 统一 DENY；下一个请求入口防御性重置
                LogSuppressor.suppressLogs(true);
                filterChain.doFilter(temRequest, temResponse);
                return;
            }
            // @ApiTrace(log=false) 高频轮询类接口：访问日志整体隔绝（请求行/响应行均不落）
            if (apiLogSilent(request)) {
                MDC.put(LOG_SILENT, "1");
                LogSuppressor.suppressLogs(true);
                filterChain.doFilter(temRequest, temResponse);
                return;
            }
            TokenInfo tokenInfo = null;
            try {
                tokenInfo = AuthTokenUtil.extractToken(request);
                MDC.put(LOG_TOKEN, tokenInfo == null ? "" : tokenInfo.getToken());
            } catch (Exception e) {
                log.debug("token解析失败", e);
            }
            // 记录请求的消息体
            MDC.put(REQUEST_ID, requestId);
            MDC.put(URI, request.getRequestURI());
            MDC.put(METHOD, request.getMethod());
            MDC.put(STATUS, String.valueOf(response.getStatus()));
            MDC.put(IP, HttpUtil.getRemoteIp(request));

            if (!isMultipartContent) {
                wrappedRequest = new MultiReadHttpServletRequest(request);
                requestBodyStr = wrappedRequest.getBodyJsonStrByJson(wrappedRequest);
                temRequest = wrappedRequest;
            }
            if (!isFileDownload(request)) {
                wrappedResponse = new MultiReadHttpServletResponse(response);
                temResponse = wrappedResponse;
            }

            if (HttpMethod.GET.matches(request.getMethod())) {
                log.info(formatGetMsg(request, request.getParameterMap(), tokenInfo));
            } else {
                log.info(formatPostMsg(request, request.getParameterMap(), tokenInfo, requestBodyStr));
            }

            filterChain.doFilter(temRequest, temResponse);
            boolean traceResponse = true;
            try {
                HandlerMethod handlerMethod = (HandlerMethod) temRequest.getAttribute(
                        HandlerMapping.BEST_MATCHING_HANDLER_ATTRIBUTE);
                if (handlerMethod != null) {
                    if (handlerMethod.getBeanType().isAnnotationPresent(ApiTrace.class)) {
                        traceResponse = handlerMethod.getBeanType().getAnnotation(ApiTrace.class).response();
                    }
                    if (handlerMethod.getMethod().isAnnotationPresent(ApiTrace.class)) {
                        traceResponse = handlerMethod.getMethod().getAnnotation(ApiTrace.class).response();
                    }
                }
            } catch (ClassCastException ignored) {

            } catch (Exception e) {
                log.error("", e);
            }

            stopWatch.stop();
            MDC.put(TOTAL_TIME, String.valueOf(stopWatch.getTotalTimeMillis()));
            MDC.put(REQUEST_ID, requestId);
            // 记录响应的消息体
            String resultBodyStr;

            if (isJsonResponse(temResponse) && temResponse instanceof MultiReadHttpServletResponse) {
                resultBodyStr = extractResultPayload((MultiReadHttpServletResponse) temResponse);
                if (HttpMethod.GET.matches(request.getMethod())) {
                    log.info(formatGetRspMsg(String.valueOf(stopWatch.getTotalTimeMillis()), resultBodyStr,
                            traceResponse));
                } else {
                    log.info(formatPostRspMsg(String.valueOf(stopWatch.getTotalTimeMillis()), resultBodyStr,
                            traceResponse));
                }
            }


        } finally {
            MdcConfig.destroyMdc();
        }
    }

    private boolean recordIgnore(HttpServletRequest httpServletRequest) {
        return HttpUtil.systemRequest(httpServletRequest);
    }

    /** dispatch 前预解析 handler 判定 @ApiTrace(log=false)：方法注解优先于类注解；
     *  解析失败/无 handler 回落默认记录，不影响请求本身 */
    private boolean apiLogSilent(HttpServletRequest request) {
        if (requestMappingHandlerMapping == null) {
            return false;
        }
        try {
            HandlerExecutionChain chain = requestMappingHandlerMapping.getHandler(request);
            if (chain != null && chain.getHandler() instanceof HandlerMethod) {
                HandlerMethod handlerMethod = (HandlerMethod) chain.getHandler();
                ApiTrace anno = handlerMethod.getMethodAnnotation(ApiTrace.class);
                if (anno == null) {
                    anno = handlerMethod.getBeanType().getAnnotation(ApiTrace.class);
                }
                return anno != null && !anno.log();
            }
        } catch (Exception e) {
            log.debug("ApiTrace(log) 判定失败，按默认记录: {}", e.getMessage());
        }
        return false;
    }

    private boolean isFileDownload(HttpServletRequest httpServletRequest) {
        return httpServletRequest.getRequestURI().matches(".*/(export|captcha).*");
    }

    private String formatGetMsg(HttpServletRequest request, Map<String, String[]> parameterMap, TokenInfo tokenInfo) {
        return buildRequestMsg(request, parameterMap, tokenInfo).toString();
    }

    private String formatPostMsg(HttpServletRequest request, Map<String, String[]> parameterMap, TokenInfo tokenInfo,
                                 String requestJson) {
        StringBuffer sb = buildRequestMsg(request, parameterMap, tokenInfo);
        if (!StringUtils.isEmpty(requestJson)) {
            sb.append("\n");
            sb.append("[");
            sb.append(requestJson);
            sb.append("]");
        }
        return sb.toString();
    }

    public static boolean isJsonResponse(HttpServletResponse response) {
        String contentType = response.getContentType();
        return contentType != null && contentType.toLowerCase(java.util.Locale.ROOT).contains("json");
    }

    public static String extractResultPayload(MultiReadHttpServletResponse response) {
        byte[] buf = response.getBody();
        String payload = "";
        if (buf.length > 0) {
            try {
                payload = new String(buf, 0, buf.length, response.getCharacterEncoding());
            } catch (UnsupportedEncodingException ex) {
                payload = "[unknown]";
            }
        }
        return payload;
    }

    private String formatGetRspMsg(String totalTime, String resultJson, boolean detail) {
        return "<=======" + "[" + totalTime + "]" + (detail ? resultJson : "");
    }

    private String formatPostRspMsg(String totalTime, String resultJson, boolean detail) {
        return "<=======" + "[" + totalTime + "]" + (detail ? resultJson : "");
    }

    private StringBuffer buildRequestMsg(HttpServletRequest request, Map<String, String[]> parameterMap,
                                         TokenInfo tokenInfo) {
        StringBuffer sb = new StringBuffer();
        sb.append("=======>").append("[").append(request.getMethod()).append("]").append(request.getRequestURI());
        if (MapUtils.isNotEmpty(parameterMap)) {
            sb.append("?").append(request.getQueryString());
        }
        sb.append(" {");
        if (tokenInfo != null) {
            sb.append("token:").append(tokenInfo.getToken()).append(" operator:").append(tokenInfo.getCustomerNumber())
                    .append(" type:").append(tokenInfo.getType());
        } else {
            sb.append("token:").append(StringUtil.NULL).append(" operator:").append(StringUtil.NULL).append(" type:")
                    .append(StringUtil.NULL);
        }
        sb.append("}");
        return sb;
    }

}
