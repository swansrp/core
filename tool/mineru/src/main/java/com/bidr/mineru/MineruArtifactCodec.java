package com.bidr.mineru;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.util.StringUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * Title: MineruArtifactCodec
 * Description: MinerU 结果 zip 的公共解码件（两腿共用）。归一自两份参照实现（InkHub 引擎侧
 * 与 pm-hse 业务侧），实测口径：
 * <ul>
 *   <li>zip 条目＝{@code full.md}、{@code <id>_content_list.json}、{@code <id>_content_list_v2.json}、
 *       {@code images/*.jpg}、{@code layout.json}、{@code *_origin.pdf} 等；<b>v2 与中间 json 一律跳过</b>；</li>
 *   <li>parser_version 4.3.0 起结果 zip 改为 {@code markdown.md}、{@code middle_json.json}、
 *       {@code structured_content.json}、{@code images/*}，不再有 {@code *_content_list.json}：
 *       无 legacy content_list 时以 {@code structured_content.json} 兜底，折算成 content_list v1
 *       兼容的 JSON 数组（text/table/image 块，含 page_idx/bbox）；</li>
 *   <li>markdown 缺失＝失败（两腿都必产 md）；content_list 缺席不判失败（判分类消费方只要 md）；</li>
 *   <li>图片只认扩展名，layout/span 调试 PDF 不收；条目名剥掉打包外层目录归一成 md 引用形态。</li>
 * </ul>
 *
 * @author Sharp
 * @since 2026/10/17
 */
final class MineruArtifactCodec {

    /** 只认图片扩展名——zip 里还有 *_layout.pdf / *_span.pdf / 中间 json，一律不收 */
    private static final String[] IMAGE_EXTS = {"jpg", "jpeg", "png", "gif", "bmp", "webp", "tif", "tiff"};

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private MineruArtifactCodec() {
    }

    /**
     * 解 MinerU 结果 zip 并归一。
     *
     * @param zip    zip 原始字节
     * @param handle 任务标识（taskId/batchId），只用于报错时指认是哪一单
     */
    static MineruArtifact readZip(byte[] zip, String handle) {
        if (zip == null || zip.length == 0) {
            throw new IllegalStateException("MinerU 结果为空: " + handle);
        }
        String markdown = null;
        String contentList = null;
        String structuredContent = null;
        MineruArtifact artifact = new MineruArtifact();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.endsWith("_content_list_v2.json")) {
                    continue;
                }
                if (name.endsWith(".md")) {
                    markdown = readUtf8(zin);
                } else if (name.endsWith("_content_list.json")) {
                    contentList = readUtf8(zin);
                } else if (name.endsWith("structured_content.json")) {
                    structuredContent = readUtf8(zin);
                } else if (isImage(name)) {
                    MineruArtifact.MineruImage image = new MineruArtifact.MineruImage();
                    image.setName(productName(name));
                    image.setData(readBytes(zin));
                    artifact.getImages().add(image);
                }
            }
            if (!StringUtils.hasText(contentList) && StringUtils.hasText(structuredContent)) {
                contentList = structuredToContentList(structuredContent);
            }
        } catch (Exception e) {
            throw new IllegalStateException("解析 MinerU zip 失败: " + handle, e);
        }
        if (!StringUtils.hasText(markdown)) {
            throw new IllegalStateException("MinerU 结果缺 markdown: " + handle);
        }
        artifact.setMarkdown(markdown.trim());
        artifact.setContentList(StringUtils.hasText(contentList) ? contentList : null);
        return artifact;
    }

    /** 把 MinerU 4.3.0 的 structured_content.json 折算成 content_list v1 兼容的紧凑 JSON 数组 */
    private static String structuredToContentList(String raw) throws Exception {
        JsonNode root = MAPPER.readTree(raw);
        ArrayNode out = MAPPER.createArrayNode();
        JsonNode pages = root == null ? null : root.get("pages");
        if (pages != null && pages.isArray()) {
            int pageIndex = 0;
            for (JsonNode page : pages) {
                int pageIdx = page.has("page_idx") && page.get("page_idx").isNumber()
                        ? page.get("page_idx").intValue() : pageIndex;
                JsonNode blocks = page.get("blocks");
                if (blocks != null && blocks.isArray()) {
                    for (JsonNode block : blocks) {
                        ObjectNode item = mapBlock(block, pageIdx);
                        if (item != null) {
                            out.add(item);
                        }
                    }
                }
                pageIndex++;
            }
        }
        return MAPPER.writeValueAsString(out);
    }

    private static ObjectNode mapBlock(JsonNode block, int pageIdx) {
        if (block == null || !block.isObject()) {
            return null;
        }
        String type = textOf(block.get("type"));
        if ("header".equals(type) || "footer".equals(type) || "page_number".equals(type)) {
            return null;
        }
        String content = textOf(block.get("content"));
        ObjectNode item = null;
        if (StringUtils.hasText(content)) {
            if ("table".equals(type)) {
                item = MAPPER.createObjectNode();
                item.put("type", "table");
                item.put("table_body", content);
            } else if ("text".equals(type) || "doc_title".equals(type)
                    || "paragraph_title".equals(type) || "index".equals(type)) {
                item = MAPPER.createObjectNode();
                item.put("type", "text");
                item.put("text", content);
                if ("doc_title".equals(type)) {
                    item.put("text_level", 1);
                } else if ("paragraph_title".equals(type)) {
                    item.put("text_level", 2);
                }
            }
        }
        if (item == null) {
            String imageSource = textOf(block.get("image_source"));
            if (StringUtils.hasText(imageSource)) {
                item = MAPPER.createObjectNode();
                item.put("type", "image");
                item.put("img_path", imageSource);
            }
        }
        if (item == null) {
            return null;
        }
        item.put("page_idx", pageIdx);
        JsonNode bbox = scaledBbox(block.get("bbox"));
        if (bbox != null) {
            item.set("bbox", bbox);
        }
        return item;
    }

    /**
     * structured_content 的 bbox 是双轴 0–1 归一，而 pagemap/证据链（{@code VisualCheckService}
     * 的 {@code BBOX_NORMALIZED_MAX}）沿用的是 MinerU content_list 的 0–1000 归一——这里统一
     * 折成 0–1000；若上游已是 0–1000 形态（任一值 &gt; 1）则原样保留。
     */
    private static JsonNode scaledBbox(JsonNode node) {
        if (!isBbox(node)) {
            return null;
        }
        boolean normalizedToOne = true;
        for (JsonNode n : node) {
            if (n.asDouble() > 1.0) {
                normalizedToOne = false;
                break;
            }
        }
        if (!normalizedToOne) {
            return node.deepCopy();
        }
        ArrayNode scaled = MAPPER.createArrayNode();
        for (JsonNode n : node) {
            scaled.add(n.asDouble() * 1000.0);
        }
        return scaled;
    }

    private static boolean isBbox(JsonNode node) {
        if (node == null || !node.isArray() || node.size() != 4) {
            return false;
        }
        for (JsonNode n : node) {
            if (!n.isNumber()) {
                return false;
            }
        }
        return true;
    }

    private static String textOf(JsonNode node) {
        return node == null || node.isNull() ? null : node.asText();
    }

    /** zip 内图片条目：只收图片扩展名，layout/span 等调试 PDF 与中间 json 一律丢弃 */
    private static boolean isImage(String entryName) {
        String lower = entryName.toLowerCase();
        for (String ext : IMAGE_EXTS) {
            if (lower.endsWith("." + ext)) {
                return true;
            }
        }
        return false;
    }

    /** zip 条目名归一为 markdown 里的引用形态（去掉打包时可能带上的外层目录） */
    private static String productName(String entryName) {
        int idx = entryName.indexOf("images/");
        return idx > 0 ? entryName.substring(idx) : entryName;
    }

    private static String readUtf8(ZipInputStream zin) throws Exception {
        return new String(readBytes(zin), StandardCharsets.UTF_8);
    }

    private static byte[] readBytes(ZipInputStream zin) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int len;
        while ((len = zin.read(buf)) > 0) {
            out.write(buf, 0, len);
        }
        return out.toByteArray();
    }
}
