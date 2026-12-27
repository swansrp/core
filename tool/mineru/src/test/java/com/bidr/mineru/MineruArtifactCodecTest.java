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

    /** 4.5 页矫正：extensions.mineru_source_transforms 把矫正页坐标投回原页 */
    @Test
    public void sourceTransformsProjectRectifiedBboxBackToSourcePage() throws Exception {
        String structured = "{"
                + "\"extensions\":{\"mineru_source_transforms\":{"
                + "\"0\":[[0.5,0,0.25],[0,0.5,0.25],[0,0,1]]}},"
                + "\"pages\":[{\"page_idx\":0,\"blocks\":["
                + "{\"type\":\"text\",\"bbox\":[0.2,0.4,0.6,0.8],\"content\":\"rectified\"}"
                + "]}]}";
        byte[] zip = zipOf("markdown.md", "# md", "structured_content.json", structured);
        MineruArtifact artifact = MineruArtifactCodec.readZip(zip, "t5");
        JsonNode arr = MAPPER.readTree(artifact.getContentList());
        Assert.assertEquals(1, arr.size());
        JsonNode bbox = arr.get(0).get("bbox");
        Assert.assertEquals(4, bbox.size());
        Assert.assertEquals(350.0, bbox.get(0).asDouble(), 1e-6);
        Assert.assertEquals(450.0, bbox.get(1).asDouble(), 1e-6);
        Assert.assertEquals(550.0, bbox.get(2).asDouble(), 1e-6);
        Assert.assertEquals(650.0, bbox.get(3).asDouble(), 1e-6);
        Assert.assertEquals(0, arr.get(0).get("page_idx").asInt());
    }

    /** 投影无效/落出原页（外接框退化）＝不给 bbox，但块与页码仍在（不猜坐标） */
    @Test
    public void invalidSourceTransformDropsBboxButKeepsBlock() throws Exception {
        String structured = "{"
                + "\"extensions\":{\"mineru_source_transforms\":{"
                + "\"0\":[[1,0,5],[0,1,0],[0,0,1]]}},"
                + "\"pages\":[{\"page_idx\":0,\"blocks\":["
                + "{\"type\":\"text\",\"bbox\":[0.2,0.4,0.6,0.8],\"content\":\"out\"}"
                + "]}]}";
        byte[] zip = zipOf("markdown.md", "# md", "structured_content.json", structured);
        MineruArtifact artifact = MineruArtifactCodec.readZip(zip, "t6");
        JsonNode arr = MAPPER.readTree(artifact.getContentList());
        Assert.assertEquals(1, arr.size());
        Assert.assertEquals("out", arr.get(0).get("text").asText());
        Assert.assertNull(arr.get(0).get("bbox"));
        Assert.assertEquals(0, arr.get(0).get("page_idx").asInt());
    }

    /** 4.4/4.5 长页分页：pagination/plan.json 把解析页换回原页，并把切片 y 坐标映射回原页整页 */
    @Test
    public void paginationPlanMapsDerivedPagesBackToSourcePageAndCoordinates() throws Exception {
        String structured = "{\"pages\":["
                + "{\"page_idx\":0,\"blocks\":["
                + "{\"type\":\"text\",\"bbox\":[0.1,0.25,0.5,0.75],\"content\":\"top\"}]},"
                + "{\"page_idx\":1,\"blocks\":["
                + "{\"type\":\"text\",\"bbox\":[0.1,0.25,0.5,0.75],\"content\":\"bottom\"}]},"
                + "{\"page_idx\":2,\"blocks\":["
                + "{\"type\":\"text\",\"bbox\":[0.0,0.0,1.0,1.0],\"content\":\"page2\"}]}"
                + "]}";
        String plan = "{\"schema_version\":1,\"scope\":\"document\","
                + "\"source_page_count\":2,\"output_page_count\":3,\"page_mappings\":["
                + "{\"output_page_index\":0,\"source_page_index\":0,"
                + "\"source_y_range_pt\":[0,400],\"strategy\":\"vector_split\"},"
                + "{\"output_page_index\":1,\"source_page_index\":0,"
                + "\"source_y_range_pt\":[400,800],\"strategy\":\"vector_split\"},"
                + "{\"output_page_index\":2,\"source_page_index\":1,"
                + "\"source_y_range_pt\":[0,842],\"strategy\":\"passthrough\"}"
                + "]}";
        byte[] zip = zipOf("markdown.md", "# md", "structured_content.json", structured,
                "pagination/plan.json", plan);
        MineruArtifact artifact = MineruArtifactCodec.readZip(zip, "t7");
        JsonNode arr = MAPPER.readTree(artifact.getContentList());
        Assert.assertEquals(3, arr.size());

        JsonNode top = arr.get(0);
        Assert.assertEquals("切片 0 → 原页 0", 0, top.get("page_idx").asInt());
        Assert.assertEquals(100.0, top.get("bbox").get(0).asDouble(), 1e-6);
        Assert.assertEquals(125.0, top.get("bbox").get(1).asDouble(), 1e-6);
        Assert.assertEquals(500.0, top.get("bbox").get(2).asDouble(), 1e-6);
        Assert.assertEquals(375.0, top.get("bbox").get(3).asDouble(), 1e-6);

        JsonNode bottom = arr.get(1);
        Assert.assertEquals("切片 1 → 原页 0", 0, bottom.get("page_idx").asInt());
        Assert.assertEquals(625.0, bottom.get("bbox").get(1).asDouble(), 1e-6);
        Assert.assertEquals(875.0, bottom.get("bbox").get(3).asDouble(), 1e-6);

        JsonNode page2 = arr.get(2);
        Assert.assertEquals("未切分页 → 原页 1", 1, page2.get("page_idx").asInt());
        Assert.assertEquals(1000.0, page2.get("bbox").get(2).asDouble(), 1e-6);
    }

    /** 旧产物 legacy content_list（0–1000）同样按分页计划换回原页 */
    @Test
    public void paginationPlanAlsoAppliesToLegacyContentList() throws Exception {
        String legacy = "[{\"type\":\"text\",\"text\":\"old\",\"page_idx\":1,"
                + "\"bbox\":[100,250,500,750]}]";
        String plan = "{\"schema_version\":1,\"scope\":\"document\","
                + "\"source_page_count\":1,\"output_page_count\":2,\"page_mappings\":["
                + "{\"output_page_index\":0,\"source_page_index\":0,"
                + "\"source_y_range_pt\":[0,400],\"strategy\":\"vector_split\"},"
                + "{\"output_page_index\":1,\"source_page_index\":0,"
                + "\"source_y_range_pt\":[400,800],\"strategy\":\"vector_split\"}"
                + "]}";
        byte[] zip = zipOf("markdown.md", "# md", "doc_content_list.json", legacy,
                "pagination/plan.json", plan);
        MineruArtifact artifact = MineruArtifactCodec.readZip(zip, "t8");
        JsonNode arr = MAPPER.readTree(artifact.getContentList());
        Assert.assertEquals(0, arr.get(0).get("page_idx").asInt());
        Assert.assertEquals(625.0, arr.get(0).get("bbox").get(1).asDouble(), 1e-6);
        Assert.assertEquals(875.0, arr.get(0).get("bbox").get(3).asDouble(), 1e-6);
    }

    /** 4.5 structured_content 新增常见块型：list / equation 也要进页码映射（此前被丢弃） */
    @Test
    public void listAndEquationMapAsLocatableText() throws Exception {
        String structured = "{\"pages\":[{\"page_idx\":0,\"blocks\":["
                + "{\"type\":\"list\",\"bbox\":[0.1,0.1,0.9,0.3],\"content\":\"- 甲\\n- 乙\"},"
                + "{\"type\":\"equation\",\"bbox\":[0.2,0.5,0.8,0.6],\"content\":\"E=mc^2\"}"
                + "]}]}";
        byte[] zip = zipOf("markdown.md", "- 甲\n- 乙\n\n$$\nE=mc^2\n$$", "structured_content.json", structured);
        MineruArtifact artifact = MineruArtifactCodec.readZip(zip, "t9");
        JsonNode arr = MAPPER.readTree(artifact.getContentList());
        Assert.assertEquals(2, arr.size());
        Assert.assertEquals("list", arr.get(0).get("type").asText());
        Assert.assertEquals("- 甲\n- 乙", arr.get(0).get("text").asText());
        Assert.assertEquals("text", arr.get(1).get("type").asText());
        Assert.assertEquals("E=mc^2", arr.get(1).get("text").asText());
        Assert.assertEquals(4, arr.get(1).get("bbox").size());
    }
}
