package com.bidr.mineru;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.util.StringUtils;
import org.springframework.web.client.RestTemplate;

import java.net.InetSocketAddress;
import java.net.Proxy;

/**
 * Title: MineruLocalClient
 * Description: MinerU <b>自建</b>腿客户端（<b>V1 Router</b> 契约，异步任务式）：
 * {@code POST /v1/tasks} JSON 建任务（返回每文件 upload 回执）→ 按回执原样 {@code PUT} 上传
 * （文件就绪即入队）→ {@code GET /v1/tasks/{id}} 轮询 → 取 {@code files[0].result_url} 的 zip。
 * 2026-12 服务端升级 V1 Router 后替换原 mineru-api 3.x multipart 协议（旧
 * {@code POST /tasks} 已 404）；需要旧协议的项目按 core 戳钉版，不在本客户端保留双协议分支。
 * 实测约束全带：
 * <ul>
 *   <li>建任务 JSON 的 {@code files[]} 条目在未给 url 时 <b>必须带 bytes</b>（文件字节数），
 *       否则 400 {@code bytes is required when url is not supplied}；</li>
 *   <li>上传目标/请求头<b>原样用回执</b>（{@code files[0].upload.url/headers}），默认
 *       {@code Content-Type: application/octet-stream}；</li>
 *   <li>轮询 status 词表＝waiting-file/pending/running/completed/partial/failed/canceled，
 *       failed/canceled 的原因在 {@code files[].error.message}（兼容顶层 {@code error.message}）；
 *       {@code partial} 按可继续取件处理
 *       （单文件场景缺 md 会在取件阶段暴露）；</li>
 *   <li>结果 zip 条目含 {@code markdown.md}、{@code *_content_list_v2.json}、中间 json、images/，
 *       解码口径见 {@link MineruArtifactCodec}；</li>
 *   <li><b>瞬时错误重试</b>：建任务/上传/轮询/取件遇到 502/503（Router 上游 worker 瞬时失败）自动重试一次，
 *       1.5s 间隔；超时类不走重试（直接抛给调用方回落本地解析）。</li>
 * </ul>
 * 供后台任务链式消费方（自管轮询节奏）与 {@code tool/document} 的内置增强腿
 * {@code com.bidr.document.builtin.MineruTranscribeLeg} 共用。
 *
 * @author Sharp
 * @since 2026/10/17
 */
public class MineruLocalClient {

    private final MineruProperties properties;

    private final RestTemplate restTemplate;

    private final ObjectMapper objectMapper = new ObjectMapper();

    public MineruLocalClient(MineruProperties properties) {
        this.properties = properties;
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(properties.getConnectTimeoutMs());
        factory.setReadTimeout(properties.getReadTimeoutMs());
        Proxy proxy = buildProxy(properties.getProxy());
        if (proxy != null) {
            factory.setProxy(proxy);
        }
        this.restTemplate = new RestTemplate(factory);
    }

    /**
     * 建任务并上传文件。
     *
     * @param content       文件字节
     * @param filename      原始文件名（含扩展名，MinerU 据此识别类型）
     * @param lang          v1 协议不再消费（保留签名兼容调用方，传 null 即可）
     * @param extractImages v1 协议不再消费（zip 恒含 images/，由解码件按需收取）
     * @return taskId
     */
    public String submit(byte[] content, String filename, String lang, boolean extractImages) {
        if (content == null || content.length == 0) {
            throw new IllegalArgumentException("MinerU 解析内容为空: " + filename);
        }
        ObjectNode body = objectMapper.createObjectNode();
        ArrayNode files = body.putArray("files");
        ObjectNode file = files.addObject();
        file.put("file_name", filename);
        file.put("bytes", content.length);
        body.putArray("output_formats").add("default");
        MineruProperties.Local local = properties.getLocal();
        if (StringUtils.hasText(local.getOcrMode())) {
            body.put("ocr_mode", local.getOcrMode());
        }
        if (StringUtils.hasText(local.getTier())) {
            body.put("tier", local.getTier());
        }

        // 显式 application/json：RestTemplate 默认转换器链同时含 XML，JsonNode 体不加该头会被写成 XML（服务端 415）
        HttpHeaders jsonHeaders = new HttpHeaders();
        jsonHeaders.setContentType(MediaType.APPLICATION_JSON);
        JsonNode created = retryOnTransient(() -> restTemplate.postForObject(url("/v1/tasks"),
                new HttpEntity<>(body, jsonHeaders), JsonNode.class));
        String taskId = created == null ? "" : created.path("task_id").asText("");
        JsonNode upload = created == null ? null : created.path("files").path(0).path("upload");
        String uploadUrl = upload == null ? "" : upload.path("url").asText("");
        if (!StringUtils.hasText(taskId) || !StringUtils.hasText(uploadUrl)) {
            throw new IllegalStateException("MinerU 建任务失败: " + created);
        }
        HttpHeaders uploadHeaders = new HttpHeaders();
        if (upload.has("headers")) {
            upload.path("headers").fields()
                    .forEachRemaining(e -> uploadHeaders.add(e.getKey(), e.getValue().asText()));
        }
        if (uploadHeaders.getContentType() == null) {
            uploadHeaders.setContentType(MediaType.APPLICATION_OCTET_STREAM);
        }
        retryOnTransient(() -> restTemplate.exchange(uploadUrl, HttpMethod.PUT,
                new HttpEntity<>(content, uploadHeaders), Void.class));
        return taskId;
    }

    /** 轮询任务状态（归一四态） */
    public MineruTaskStatus poll(String taskId) {
        JsonNode resp = retryOnTransient(() -> restTemplate.getForObject(url("/v1/tasks/" + taskId), JsonNode.class));
        MineruTaskStatus status = new MineruTaskStatus();
        if (resp == null) {
            status.setStatus(MineruTaskStatus.RUNNING);
            return status;
        }
        String raw = resp.path("status").asText("");
        switch (raw) {
            case "completed":
            case "partial":
                status.setStatus(MineruTaskStatus.COMPLETED);
                break;
            case "failed":
            case "canceled":
                status.setStatus(MineruTaskStatus.FAILED);
                status.setErrorMessage(errorMessageOf(resp));
                break;
            case "waiting-file":
            case "pending":
                status.setStatus(MineruTaskStatus.PENDING);
                break;
            default:
                status.setStatus(MineruTaskStatus.RUNNING);
        }
        String tier = resp.path("files").path(0).path("parse").path("tier").asText("");
        status.setPhase(StringUtils.hasText(tier) ? tier : raw);
        return status;
    }

    /**
     * failed/canceled 原因：V1 Router 单文件失败把原因放在 {@code files[].error.message}
     * （顶层只有 status/progress，无 error 字段）；顶层 error.message 保留兼容。
     */
    private static String errorMessageOf(JsonNode resp) {
        String top = resp.path("error").path("message").asText("");
        if (StringUtils.hasText(top)) {
            return top;
        }
        for (JsonNode file : resp.path("files")) {
            String message = file.path("error").path("message").asText("");
            if (StringUtils.hasText(message)) {
                return message;
            }
        }
        return "";
    }

    /** 取结果 zip 并归一（markdown/content_list/图片） */
    public MineruArtifact fetch(String taskId) {
        JsonNode detail = retryOnTransient(() -> restTemplate.getForObject(url("/v1/tasks/" + taskId), JsonNode.class));
        String resultUrl = detail == null ? "" : detail.path("files").path(0).path("result_url").asText("");
        if (!StringUtils.hasText(resultUrl)) {
            throw new IllegalStateException("MinerU 结果为空: " + taskId);
        }
        byte[] zip = retryOnTransient(() -> restTemplate.getForObject(resultUrl, byte[].class));
        return MineruArtifactCodec.readZip(zip, taskId);
    }

    /**
     * 瞬时错误重试（502/503：Router 上游 worker 瞬时失败，重试一次大概率成功）；
     * 其余异常原样抛出（超时类由调用方回落本地解析，不在此拖延）。
     */
    private <T> T retryOnTransient(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (org.springframework.web.client.HttpServerErrorException e) {
            int code = e.getRawStatusCode();
            if (code != 502 && code != 503) {
                throw e;
            }
            try {
                Thread.sleep(1500);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                throw e;
            }
            return action.get();
        }
    }

    private String url(String path) {
        String base = properties.getLocal().getBaseUrl();
        if (base != null && base.endsWith("/")) {
            base = base.substring(0, base.length() - 1);
        }
        return base + path;
    }

    /** 代理装配（enable+host+port 齐才生效；2026-11-18 健康自报腿共用——探活与业务链同代理口径） */
    public static Proxy buildProxy(MineruProperties.Proxy config) {
        if (config == null || !config.isEnable() || !StringUtils.hasText(config.getHost()) || config.getPort() <= 0) {
            return null;
        }
        return new Proxy(Proxy.Type.HTTP, new InetSocketAddress(config.getHost(), config.getPort()));
    }
}