package com.bidr.mineru;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.Assert;
import org.junit.Test;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * Title: MineruArtifactCodecTest
 * Description: MineruArtifactCodec 离线单测：legacy content_list 优先、structured_content 4.3.0 兜底折算、
 * 两者皆缺保持 null、图片块映射。
 *
 * @author Sharp
 * @since 2026/12/16
 */
public class MineruArtifactCodecTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static byte[] zipOf(String... nameContentPairs) throws Exception {
        Map<String, String> entries = new LinkedHashMap<>();
        for (int i = 0; i < nameContentPairs.length; i += 2) {
            entries.put(nameContentPairs[i], nameContentPairs[i + 1]);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(out)) {
            for (Map.Entry<String, String> e : entries.entrySet()) {
                zos.putNextEntry(new ZipEntry(e.getKey()));
                zos.write(e.getValue().getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return out.toByteArray();
    }

    @Test
    public void legacyContentListWinsOverStructured() throws Exception {
        String legacy = "[{\"type\":\"text\",\"text\":\"legacy\",\"page_idx\":0}]";
        String structured = "{\"pages\":[{\"page_idx\":0,\"blocks\":["
                + "{\"type\":\"text\",\"content\":\"new\"}]}]}";
        byte[] zip = zipOf(
                "full.md", "# md",
                "doc_content_list.json", legacy,
                "structured_content.json", structured);
        MineruArtifact artifact = MineruArtifactCodec.readZip(zip, "t1");
        Assert.assertEquals(legacy, artifact.getContentList());
    }

    @Test
    public void structuredContentMapsBlocks() throws Exception {
        String structured = "{"
                + "\"pages\":["
                + "{\"page_idx\":0,\"blocks\":["
                + "{\"type\":\"header\",\"content\":\"ICS 27.140\"},"
                + "{\"type\":\"doc_title\",\"bbox\":[0.1,0.0,0.9,0.1],\"content\":\"Title\"},"
                + "{\"type\":\"paragraph_title\",\"content\":\"Section\"},"
                + "{\"type\":\"text\",\"bbox\":[0.1,0.2,0.8,0.3],\"content\":\"some text\"},"
                + "{\"type\":\"table\",\"bbox\":[0.1,0.4,0.8,0.9],\"content\":\"<table>...</table>\"},"
                + "{\"type\":\"footer\",\"content\":\"footer\"},"
                + "{\"type\":\"page_number\",\"content\":\"1\"},"
                + "{\"type\":\"text\",\"content\":\"   \"},"
                + "{\"type\":\"index\",\"bbox\":[1,2,3],\"content\":\"idx\"}"
                + "]},"
                + "{\"page_idx\":2,\"blocks\":["
                + "{\"type\":\"text\",\"bbox\":[\"x\",1,2,3],\"content\":\"p2\"}"
                + "]}"
                + "]}";
        byte[] zip = zipOf("markdown.md", "# md", "structured_content.json", structured);
        MineruArtifact artifact = MineruArtifactCodec.readZip(zip, "t2");
        Assert.assertNotNull(artifact.getContentList());
        JsonNode arr = MAPPER.readTree(artifact.getContentList());
        Assert.assertTrue(arr.isArray());
        Assert.assertEquals(6, arr.size());

        JsonNode title = arr.get(0);
        Assert.assertEquals("text", title.get("type").asText());
        Assert.assertEquals("Title", title.get("text").asText());
        Assert.assertEquals(1, title.get("text_level").asInt());
        Assert.assertEquals(0, title.get("page_idx").asInt());
        Assert.assertEquals(4, title.get("bbox").size());
        // structured_content 的 bbox 是 0–1 归一，须折成 pagemap/证据链沿用的 0–1000
        Assert.assertEquals(100.0, title.get("bbox").get(0).asDouble(), 1e-9);
        Assert.assertEquals(900.0, title.get("bbox").get(2).asDouble(), 1e-9);

        JsonNode section = arr.get(1);
        Assert.assertEquals(2, section.get("text_level").asInt());
        Assert.assertNull(section.get("bbox"));

        JsonNode text = arr.get(2);
        Assert.assertEquals("some text", text.get("text").asText());
        Assert.assertEquals(200.0, text.get("bbox").get(1).asDouble(), 1e-9);

        JsonNode table = arr.get(3);
        Assert.assertEquals("table", table.get("type").asText());
        Assert.assertEquals("<table>...</table>", table.get("table_body").asText());
        Assert.assertEquals(0, table.get("page_idx").asInt());
        Assert.assertEquals(4, table.get("bbox").size());

        JsonNode idx = arr.get(4);
        Assert.assertEquals("text", idx.get("type").asText());
        Assert.assertNull(idx.get("bbox"));

        JsonNode p2 = arr.get(5);
        Assert.assertEquals("p2", p2.get("text").asText());
        Assert.assertEquals(2, p2.get("page_idx").asInt());
        Assert.assertNull(p2.get("bbox"));
    }

    @Test
    public void missingContentListStaysNullWithMarkdown() throws Exception {
        byte[] zip = zipOf("markdown.md", "# only md");
        MineruArtifact artifact = MineruArtifactCodec.readZip(zip, "t3");
        Assert.assertNull(artifact.getContentList());
        Assert.assertEquals("# only md", artifact.getMarkdown());
    }

    @Test
    public void imageBlockMapsToImgPath() throws Exception {
        String structured = "{\"pages\":[{\"page_idx\":5,\"blocks\":["
                + "{\"type\":\"image\",\"bbox\":[0.0,0.0,1.0,1.0],\"image_source\":\"images/a.jpg\"}"
                + "]}]}";
        byte[] zip = zipOf("markdown.md", "# md", "structured_content.json", structured);
        MineruArtifact artifact = MineruArtifactCodec.readZip(zip, "t4");
        JsonNode arr = MAPPER.readTree(artifact.getContentList());
        Assert.assertEquals(1, arr.size());
        JsonNode img = arr.get(0);
        Assert.assertEquals("image", img.get("type").asText());
        Assert.assertEquals("images/a.jpg", img.get("img_path").asText());
        Assert.assertEquals(5, img.get("page_idx").asInt());
        Assert.assertEquals(4, img.get("bbox").size());
    }
}
