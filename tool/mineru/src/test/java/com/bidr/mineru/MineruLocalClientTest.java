package com.bidr.mineru;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Assert;
import org.junit.Before;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Title: MineruLocalClientTest
 * Description: 自建腿协议离线单测（本地 HttpServer 伪 V1 Router）。判据全部来自实测约束：
 * 建任务 JSON 的 files[].bytes 必带、output_formats=default、ocr_mode/tier 透传、
 * 按回执 PUT 上传原样二进制、status 词表归一（含 partial/canceled）、result_url 取 zip、缺 md 判失败。
 * CI 可跑、零外部依赖。
 *
 * @author Sharp
 * @since 2026/10/17
 */
public class MineruLocalClientTest {

    private HttpServer server;

    private final AtomicReference<String> submitBody = new AtomicReference<>();

    private final AtomicReference<byte[]> uploadBody = new AtomicReference<>();

    private final AtomicReference<String> uploadContentType = new AtomicReference<>();

    /** 502 重试腿：retry.pdf 首次建任务返 502，第二次正常 */
    private final java.util.concurrent.atomic.AtomicInteger retryAttempts = new java.util.concurrent.atomic.AtomicInteger();

    /** 非 502 不重试腿：err500.pdf 恒 500 */
    private final java.util.concurrent.atomic.AtomicInteger err500Attempts = new java.util.concurrent.atomic.AtomicInteger();

    private MineruProperties properties;

    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/", this::handleV1);
        server.start();
        properties = new MineruProperties();
        properties.getLocal().setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort());
        properties.setPollIntervalMs(10);
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    @Test
    public void 建任务与上传的实测约束全量在场() {
        properties.getLocal().setTier("standard");
        MineruLocalClient client = new MineruLocalClient(properties);
        byte[] content = "pdf-bytes".getBytes(StandardCharsets.UTF_8);
        String taskId = client.submit(content, "a.pdf", null, false);
        Assert.assertEquals("t1", taskId);
        String body = submitBody.get();
        Assert.assertNotNull("伪端点没收到建任务", body);
        // files[0].bytes 未给 url 时必带（否则服务端 400）
        Assert.assertTrue("必须声明文件名", body.contains("\"file_name\":\"a.pdf\""));
        Assert.assertTrue("必须声明字节数", body.contains("\"bytes\":" + content.length));
        // v1：只要 default 输出（markdown 在 zip 里）
        Assert.assertTrue("output_formats 必须含 default", body.contains("\"output_formats\":[\"default\"]"));
        Assert.assertTrue("ocr_mode 缺省 auto 须透传", body.contains("\"ocr_mode\":\"auto\""));
        Assert.assertTrue("配置了 tier 须透传", body.contains("\"tier\":\"standard\""));
        // 按回执 PUT 上传原样二进制
        Assert.assertArrayEquals("上传内容必须与提交字节一致", content, uploadBody.get());
        Assert.assertEquals("application/octet-stream", uploadContentType.get());
    }

    @Test
    public void 轮询状态词表归一() {
        MineruLocalClient client = new MineruLocalClient(properties);
        MineruTaskStatus completed = client.poll("t1");
        Assert.assertEquals(MineruTaskStatus.COMPLETED, completed.getStatus());
        Assert.assertNull("completed 无错误信息", completed.getErrorMessage());
        Assert.assertEquals("phase 取文件档位", "standard", completed.getPhase());

        MineruTaskStatus failed = client.poll("t2");
        Assert.assertEquals(MineruTaskStatus.FAILED, failed.getStatus());
        Assert.assertEquals("boom", failed.getErrorMessage());

        Assert.assertEquals(MineruTaskStatus.PENDING, client.poll("t3").getStatus());
        Assert.assertEquals("waiting-file 归一 PENDING", MineruTaskStatus.PENDING, client.poll("t7").getStatus());
        Assert.assertEquals("running 归一 RUNNING", MineruTaskStatus.RUNNING, client.poll("t5").getStatus());
        MineruTaskStatus canceled = client.poll("t6");
        Assert.assertEquals("canceled 归一 FAILED", MineruTaskStatus.FAILED, canceled.getStatus());
        Assert.assertEquals("canceled-msg", canceled.getErrorMessage());
        MineruTaskStatus fileFailed = client.poll("t9");
        Assert.assertEquals("files[].status=failed 顶层 failed 归一 FAILED",
                MineruTaskStatus.FAILED, fileFailed.getStatus());
        Assert.assertEquals("V1 Router 单文件失败原因在 files[].error.message",
                "Unsupported file type: 核验.json", fileFailed.getErrorMessage());
        Assert.assertEquals("partial 归一 COMPLETED（缺 md 在取件时暴露）",
                MineruTaskStatus.COMPLETED, client.poll("t8").getStatus());
    }

    @Test
    public void 取结果并归一产物() {
        MineruLocalClient client = new MineruLocalClient(properties);
        MineruArtifact artifact = client.fetch("t1");
        Assert.assertEquals("# 标题\n\n正文", artifact.getMarkdown());
        Assert.assertNotNull("content_list 应在场", artifact.getContentList());
        Assert.assertTrue(artifact.getContentList().contains("\"type\""));
        Assert.assertEquals(1, artifact.getImages().size());
        Assert.assertEquals("images/x.jpg", artifact.getImages().get(0).getName());
        Assert.assertEquals(3, artifact.getImages().get(0).getData().length);
    }

    @Test
    public void 建任务遇502自动重试一次() {
        MineruLocalClient client = new MineruLocalClient(properties);
        String taskId = client.submit("pdf-bytes".getBytes(StandardCharsets.UTF_8), "retry.pdf", null, false);
        Assert.assertEquals("t1", taskId);
        Assert.assertEquals("502 应触发且只触发一次重试", 2, retryAttempts.get());
    }

    @Test
    public void 非502错误不重试() {
        MineruLocalClient client = new MineruLocalClient(properties);
        try {
            client.submit("pdf-bytes".getBytes(StandardCharsets.UTF_8), "err500.pdf", null, false);
            Assert.fail("500 必须原样抛出");
        } catch (org.springframework.web.client.HttpServerErrorException e) {
            Assert.assertEquals(500, e.getRawStatusCode());
        }
        Assert.assertEquals("非 502/503 不得重试", 1, err500Attempts.get());
    }

    @Test
    public void 缺markdown的zip判失败() {
        MineruLocalClient client = new MineruLocalClient(properties);
        try {
            client.fetch("t4");
            Assert.fail("缺 md 必须抛");
        } catch (IllegalStateException e) {
            Assert.assertTrue(e.getMessage().contains("缺 markdown"));
        }
    }

    // ---------------- 伪端点（V1 Router） ----------------

    private void handleV1(HttpExchange exchange) throws IOException {
        String path = exchange.getRequestURI().getPath();
        String method = exchange.getRequestMethod();
        if ("/v1/tasks".equals(path) && "POST".equals(method)) {
            String body = new String(readAll(exchange.getRequestBody()), StandardCharsets.UTF_8);
            submitBody.set(body);
            if (body.contains("retry.pdf") && retryAttempts.incrementAndGet() == 1) {
                respond(exchange, 502, "<html>504 proxy error</html>");
                return;
            }
            if (body.contains("err500.pdf")) {
                err500Attempts.incrementAndGet();
                respond(exchange, 500, "{}");
                return;
            }
            respond(exchange, 202, "{\"task_id\":\"t1\",\"status\":\"waiting-file\",\"files\":[{\"file_id\":\"f1\","
                    + "\"file_name\":\"a.pdf\",\"status\":\"waiting-file\",\"upload\":{\"url\":\"" + basePath(server)
                    + "/v1/tasks/t1/uploads/f1\",\"headers\":{\"Content-Type\":\"application/octet-stream\"},"
                    + "\"expires_at\":1}}]}");
            return;
        }
        if ("/v1/tasks/t1/uploads/f1".equals(path) && "PUT".equals(method)) {
            uploadBody.set(readAll(exchange.getRequestBody()));
            uploadContentType.set(exchange.getRequestHeaders().getFirst("Content-Type"));
            respond(exchange, 200, "{\"task_id\":\"t1\",\"file_id\":\"f1\",\"status\":\"pending\"}");
            return;
        }
        if ("/v1/files/f1/content".equals(path)) {
            respond(exchange, 200, zipOf("# 标题\n\n正文",
                    "[{\"type\":\"text\",\"text\":\"正文\",\"page_idx\":0,\"bbox\":[1,2,3,4]}]",
                    "img".getBytes(StandardCharsets.UTF_8)));
            return;
        }
        if ("/v1/files/f4/content".equals(path)) {
            // 只回 content_list，缺 md ⇒ 解码必须判失败
            respond(exchange, 200, zipOf(null, "[]", null));
            return;
        }
        if (path.startsWith("/v1/tasks/t")) {
            respond(exchange, 200, taskDetail(path.substring("/v1/tasks/".length())));
            return;
        }
        respond(exchange, 404, "{}");
    }

    private String taskDetail(String taskId) {
        switch (taskId) {
            case "t1":
                return "{\"task_id\":\"t1\",\"status\":\"completed\",\"files\":[{\"file_id\":\"f1\","
                        + "\"status\":\"completed\",\"parse\":{\"tier\":\"standard\"},\"result_url\":\""
                        + basePath(server) + "/v1/files/f1/content\"}]}";
            case "t2":
                return "{\"task_id\":\"t2\",\"status\":\"failed\",\"error\":{\"code\":\"parse_failed\","
                        + "\"message\":\"boom\"}}";
            case "t3":
                return "{\"task_id\":\"t3\",\"status\":\"pending\"}";
            case "t4":
                return "{\"task_id\":\"t4\",\"status\":\"completed\",\"files\":[{\"file_id\":\"f4\","
                        + "\"status\":\"completed\",\"result_url\":\"" + basePath(server) + "/v1/files/f4/content\"}]}";
            case "t5":
                return "{\"task_id\":\"t5\",\"status\":\"running\"}";
            case "t6":
                return "{\"task_id\":\"t6\",\"status\":\"canceled\",\"error\":{\"code\":\"canceled\","
                        + "\"message\":\"canceled-msg\"}}";
            case "t7":
                return "{\"task_id\":\"t7\",\"status\":\"waiting-file\"}";
            case "t8":
                return "{\"task_id\":\"t8\",\"status\":\"partial\",\"files\":[{\"file_id\":\"f8\","
                        + "\"status\":\"failed\"}]}";
            case "t9":
                return "{\"task_id\":\"t9\",\"status\":\"failed\",\"progress\":{\"completed\":0,\"failed\":1,"
                        + "\"total\":1},\"files\":[{\"file_id\":\"f9\",\"file_name\":\"核验.json\","
                        + "\"status\":\"failed\",\"bytes\":242,\"error\":{\"code\":\"parse_failed\","
                        + "\"message\":\"Unsupported file type: 核验.json\"}}]}";
            default:
                return "{}";
        }
    }

    static byte[] zipOf(String markdown, String contentList, byte[] image) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(bos)) {
            if (markdown != null) {
                zos.putNextEntry(new ZipEntry("markdown.md"));
                zos.write(markdown.getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            if (contentList != null) {
                zos.putNextEntry(new ZipEntry("t1_content_list.json"));
                zos.write(contentList.getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
                zos.putNextEntry(new ZipEntry("t1_content_list_v2.json"));
                zos.write("[]".getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
            if (image != null) {
                zos.putNextEntry(new ZipEntry("extra/images/x.jpg"));
                zos.write(image);
                zos.closeEntry();
            }
        }
        return bos.toByteArray();
    }

    static byte[] readAll(InputStream in) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int len;
        while ((len = in.read(buf)) > 0) {
            out.write(buf, 0, len);
        }
        return out.toByteArray();
    }

    static void respond(HttpExchange exchange, int code, byte[] body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
        exchange.sendResponseHeaders(code, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    static void respond(HttpExchange exchange, int code, String body) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(code, bytes.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(bytes);
        }
    }

    static String basePath(HttpServer server) {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }
}