package com.bidr.mineru;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.springframework.util.StringUtils;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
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
 * <p><b>4.5 几何归一（页面坐标与 InkHub 原页预览对齐）</b>：</p>
 * <ul>
 *   <li><b>OCR 页矫正</b>（4.5.0 起默认开）：块 bbox 落在矫正页上；{@code structured_content.json}
 *       的 {@code extensions.mineru_source_transforms} 按零基解析页号给出 3×3 逆变换矩阵
 *       （矫正页归一化坐标 → 原页归一化坐标）。这里按 MinerU 官方口径投影四角、取外接框、裁到页内；
 *       投影无效或退化＝不给 bbox（宁缺毋错）。</li>
 *   <li><b>长页/宽图自动分页</b>（4.4.0 起默认开）：{@code pagination/plan.json} 的
 *       {@code page_mappings} 把解析页映射回原页（{@code source_page_index}）与纵向切片范围
 *       （{@code source_y_range_pt}；原页高度取同源页切片终点最大值）；图片分页是
 *       {@code cuts}＋{@code axis} 的线性切分。解析出的 page_idx/bbox 一律换回<b>原页页码与坐标</b>——
 *       InkHub 的页图按原件/convert PDF 渲染，不换就会整本页码漂移。</li>
 * </ul>
 *
 * @author Sharp
 * @since 2026/10/17
 */
final class MineruArtifactCodec {

    /** 只认图片扩展名——zip 里还有 *_layout.pdf / *_span.pdf / 中间 json，一律不收 */
    private static final String[] IMAGE_EXTS = {"jpg", "jpeg", "png", "gif", "bmp", "webp", "tif", "tiff"};

    private static final String SOURCE_TRANSFORMS = "mineru_source_transforms";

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
        String paginationPlan = null;
        MineruArtifact artifact = new MineruArtifact();
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(zip))) {
            ZipEntry entry;
            while ((entry = zin.getNextEntry()) != null) {
                String name = entry.getName();
                if (name.endsWith("_content_list_v2.json")) {
                    continue;
                }
                if (name.endsWith("pagination/plan.json")) {
                    paginationPlan = readUtf8(zin);
                } else if (name.endsWith(".md")) {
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
            if (StringUtils.hasText(contentList)) {
                // legacy content_list 坐标固定 0–1000；4.5 结果若同时带几何附件（分页/矫正）也要换回原页
                Geometry geometry = Geometry.of(transformsOf(structuredContent), paginationPlan);
                if (!geometry.isIdentity()) {
                    contentList = applyGeometryToContentList(contentList, geometry);
                }
            } else if (StringUtils.hasText(structuredContent)) {
                contentList = structuredToContentList(structuredContent, paginationPlan);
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

    /** 只取 structured_content 的矫正矩阵（legacy content_list 路径用；坏数据按缺席处理） */
    private static JsonNode transformsOf(String structuredContent) {
        if (!StringUtils.hasText(structuredContent)) {
            return null;
        }
        try {
            JsonNode root = MAPPER.readTree(structuredContent);
            JsonNode transforms = root == null ? null : root.path("extensions").path(SOURCE_TRANSFORMS);
            return transforms != null && transforms.isObject() && transforms.size() > 0 ? transforms : null;
        } catch (Exception e) {
            return null;
        }
    }

    /** 把 MinerU 4.3.0+ 的 structured_content.json 折算成 content_list v1 兼容的紧凑 JSON 数组 */
    private static String structuredToContentList(String raw, String planJson) throws Exception {
        JsonNode root = MAPPER.readTree(raw);
        JsonNode transforms = root == null ? null : root.path("extensions").path(SOURCE_TRANSFORMS);
        if (transforms == null || !transforms.isObject()) {
            transforms = null;
        }
        Geometry geometry = Geometry.of(transforms, planJson);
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
                        ObjectNode item = mapBlock(block, pageIdx, geometry);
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

    private static ObjectNode mapBlock(JsonNode block, int pageIdx, Geometry geometry) {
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
            } else if ("list".equals(type)) {
                // structured_content 的 list content 与 markdown 同为列表文本（含行首标记），走 text 探测
                item = MAPPER.createObjectNode();
                item.put("type", "list");
                item.put("text", content);
            } else if ("equation".equals(type)) {
                // 行间公式：markdown 为 $$ 包裹的 latex 原文，块文本取 latex 可逐字探测
                item = MAPPER.createObjectNode();
                item.put("type", "text");
                item.put("text", content);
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
        if (geometry.isIdentity()) {
            item.put("page_idx", pageIdx);
            JsonNode bbox = scaledBbox(block.get("bbox"));
            if (bbox != null) {
                item.set("bbox", bbox);
            }
            return item;
        }
        // 4.5 几何：先按解析页算 bbox（矫正逆变换 → 分页切片回原页），再把 page_idx 换回原页号
        double[] normalized = normalizedBbox(block.get("bbox"), false);
        double[] mapped = normalized == null ? null : geometry.mapBbox(pageIdx, normalized);
        if (mapped != null) {
            item.set("bbox", toThousand(mapped));
        }
        item.put("page_idx", geometry.page(pageIdx));
        return item;
    }

    /** legacy content_list（块坐标 0–1000）按几何附件换算：page_idx 换原页、bbox 0–1000 → 归一 → 映射 → 0–1000 */
    private static String applyGeometryToContentList(String raw, Geometry geometry) throws Exception {
        JsonNode root = MAPPER.readTree(raw);
        if (root == null || !root.isArray()) {
            return raw;
        }
        boolean changed = false;
        for (JsonNode node : root) {
            if (!node.isObject()) {
                continue;
            }
            ObjectNode item = (ObjectNode) node;
            int pageIdx = item.path("page_idx").asInt(0);
            double[] normalized = normalizedBbox(item.get("bbox"), true);
            if (normalized != null) {
                double[] mapped = geometry.mapBbox(pageIdx, normalized);
                if (mapped != null) {
                    item.set("bbox", toThousand(mapped));
                } else {
                    item.remove("bbox");
                }
                changed = true;
            }
            int outPage = geometry.page(pageIdx);
            if (outPage != pageIdx) {
                item.put("page_idx", outPage);
                changed = true;
            }
        }
        return changed ? MAPPER.writeValueAsString(root) : raw;
    }

    /**
     * structured_content 的 bbox 是双轴 0–1 归一，而 pagemap/证据链（{@code VisualCheckService}
     * 的 {@code BBOX_NORMALIZED_MAX}）沿用的是 MinerU content_list 的 0–1000 归一——这里统一
     * 折成 0–1000；若上游已是 0–1000 形态（任一值 &gt; 1）则原样保留（无几何附件路径逐字节兼容）。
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

    /** bbox → 双轴 [0,1] 归一；legacyContentList=true 时固定按 0–1000 折，否则按 max&gt;1 判定 */
    private static double[] normalizedBbox(JsonNode node, boolean legacyContentList) {
        if (!isBbox(node)) {
            return null;
        }
        double max = 0;
        for (JsonNode n : node) {
            max = Math.max(max, Math.abs(n.asDouble()));
        }
        double scale = legacyContentList || max > 1.0 ? 0.001 : 1.0;
        double[] out = new double[4];
        for (int i = 0; i < 4; i++) {
            out[i] = node.get(i).asDouble() * scale;
        }
        return out;
    }

    private static ArrayNode toThousand(double[] normalized) {
        ArrayNode scaled = MAPPER.createArrayNode();
        for (double v : normalized) {
            scaled.add(v * 1000.0);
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

    // ==================== 4.5 几何：页矫正 + 分页 ====================

    /**
     * 几何换算器：解析页号/坐标 → 原页号/坐标。
     * 无矫正矩阵且无分页计划时为 identity（走旧路径逐字节不变）。
     */
    private static final class Geometry {

        private final JsonNode transforms;

        private final PaginationPlan pagination;

        private Geometry(JsonNode transforms, PaginationPlan pagination) {
            this.transforms = transforms;
            this.pagination = pagination;
        }

        static Geometry of(JsonNode transforms, String planJson) {
            JsonNode t = transforms != null && transforms.isObject() && transforms.size() > 0 ? transforms : null;
            return new Geometry(t, PaginationPlan.parse(planJson));
        }

        boolean isIdentity() {
            return transforms == null && pagination == null;
        }

        /** 原页页码（解析页未在计划中 → 原样） */
        int page(int pageIdx) {
            return pagination == null ? pageIdx : pagination.sourcePage(pageIdx);
        }

        /** 归一化 bbox（解析页 0–1）→ 原页归一化 bbox；无效投影/缺切片范围返回 null（不给 bbox） */
        double[] mapBbox(int pageIdx, double[] normalized) {
            double[] b = normalized;
            boolean transformed = false;
            double[] matrix = matrixOf(pageIdx);
            if (matrix != null) {
                b = project(b, matrix);
                if (b == null) {
                    return null;
                }
                transformed = true;
            }
            if (pagination != null) {
                double[] mapped = pagination.map(pageIdx, b);
                if (mapped == null) {
                    return null;
                }
                b = mapped;
                transformed = true;
            }
            return transformed ? clip(b) : b;
        }

        /** {@code extensions.mineru_source_transforms} 的该页 3×3 逆变换矩阵（行主序）；无则 null */
        private double[] matrixOf(int pageIdx) {
            if (transforms == null) {
                return null;
            }
            JsonNode node = transforms.get(String.valueOf(pageIdx));
            if (node == null || !node.isArray()) {
                return null;
            }
            if (node.size() == 3 && node.get(0).isArray()) {
                double[] m = new double[9];
                for (int r = 0; r < 3; r++) {
                    JsonNode row = node.get(r);
                    if (!row.isArray() || row.size() != 3) {
                        return null;
                    }
                    for (int c = 0; c < 3; c++) {
                        if (!row.get(c).isNumber()) {
                            return null;
                        }
                        m[r * 3 + c] = row.get(c).asDouble();
                    }
                }
                return m;
            }
            if (node.size() == 9) {
                double[] m = new double[9];
                for (int i = 0; i < 9; i++) {
                    if (!node.get(i).isNumber()) {
                        return null;
                    }
                    m[i] = node.get(i).asDouble();
                }
                return m;
            }
            return null;
        }

        /** MinerU 官方口径：矫正页归一化点左乘 3×3 逆矩阵，四角投影取外接框并裁到原页内 */
        private static double[] project(double[] bbox, double[] m) {
            double left = 1.0;
            double top = 1.0;
            double right = 0.0;
            double bottom = 0.0;
            double[] xs = {bbox[0], bbox[2]};
            double[] ys = {bbox[1], bbox[3]};
            for (double x : xs) {
                for (double y : ys) {
                    double z = m[6] * x + m[7] * y + m[8];
                    if (!(z > 1e-6)) {
                        return null;
                    }
                    double u = (m[0] * x + m[1] * y + m[2]) / z;
                    double v = (m[3] * x + m[4] * y + m[5]) / z;
                    if (!Double.isFinite(u) || !Double.isFinite(v)) {
                        return null;
                    }
                    left = Math.min(left, u);
                    top = Math.min(top, v);
                    right = Math.max(right, u);
                    bottom = Math.max(bottom, v);
                }
            }
            left = Math.max(0.0, left);
            top = Math.max(0.0, top);
            right = Math.min(1.0, right);
            bottom = Math.min(1.0, bottom);
            if (!(left < right) || !(top < bottom)) {
                return null;
            }
            return new double[]{left, top, right, bottom};
        }

        private static double[] clip(double[] b) {
            double x0 = clamp01(b[0]);
            double y0 = clamp01(b[1]);
            double x1 = clamp01(b[2]);
            double y1 = clamp01(b[3]);
            if (!(x0 < x1) || !(y0 < y1)) {
                return null;
            }
            return new double[]{x0, y0, x1, y1};
        }

        private static double clamp01(double v) {
            return Math.max(0.0, Math.min(1.0, v));
        }
    }

    /**
     * {@code pagination/plan.json} 的页映射：PDF 形态＝{@code page_mappings[]
     * {output_page_index, source_page_index, source_y_range_pt}}；图片形态＝{@code cuts[] + axis}。
     */
    private static final class PaginationPlan {

        /** 解析页 → 原页；&lt;0 表示该解析页无映射（保持原样） */
        private final int[] sourcePages;

        /** 解析页在原页上的切片区间（PDF 为磅，图片为像素）；NaN 表示缺范围（不给坐标） */
        private final double[] rangeStart;

        private final double[] rangeEnd;

        /** 每张原页在切片轴上的全长（同源页切片终点最大值 / 图片宽高像素） */
        private final double[] sourceExtent;

        private final boolean mapX;

        private final boolean mapY;

        private PaginationPlan(int[] sourcePages, double[] rangeStart, double[] rangeEnd,
                double[] sourceExtent, boolean mapX, boolean mapY) {
            this.sourcePages = sourcePages;
            this.rangeStart = rangeStart;
            this.rangeEnd = rangeEnd;
            this.sourceExtent = sourceExtent;
            this.mapX = mapX;
            this.mapY = mapY;
        }

        static PaginationPlan parse(String raw) {
            if (!StringUtils.hasText(raw)) {
                return null;
            }
            try {
                JsonNode root = MAPPER.readTree(raw);
                if (root == null || !root.isObject()) {
                    return null;
                }
                JsonNode mappings = root.get("page_mappings");
                if (mappings != null && mappings.isArray() && mappings.size() > 0) {
                    return parsePdfMappings(mappings);
                }
                JsonNode cuts = root.get("cuts");
                if (cuts != null && cuts.isArray() && cuts.size() >= 2) {
                    return parseImageCuts(root, cuts);
                }
            } catch (Exception e) {
                // 可选几何附件坏掉不拖垮整份产物：退回无几何口径（只是坐标不换算）
                return null;
            }
            return null;
        }

        private static PaginationPlan parsePdfMappings(JsonNode mappings) {
            int count = mappings.size();
            int[] source = new int[count];
            Arrays.fill(source, -1);
            double[] rs = new double[count];
            double[] re = new double[count];
            Arrays.fill(rs, Double.NaN);
            Arrays.fill(re, Double.NaN);
            int maxSource = -1;
            for (int i = 0; i < count; i++) {
                JsonNode item = mappings.get(i);
                if (item == null || !item.isObject()) {
                    continue;
                }
                int out = item.path("output_page_index").asInt(i);
                if (out < 0 || out >= count) {
                    out = i;
                }
                int src = item.path("source_page_index").asInt(-1);
                if (src < 0) {
                    continue;
                }
                source[out] = src;
                maxSource = Math.max(maxSource, src);
                JsonNode range = item.get("source_y_range_pt");
                if (range != null && range.isArray() && range.size() == 2
                        && range.get(0).isNumber() && range.get(1).isNumber()) {
                    double a = range.get(0).asDouble();
                    double b = range.get(1).asDouble();
                    if (Double.isFinite(a) && Double.isFinite(b) && b > a) {
                        rs[out] = a;
                        re[out] = b;
                    }
                }
            }
            double[] extent = new double[maxSource + 1];
            for (int i = 0; i < count; i++) {
                int src = source[i];
                if (src >= 0 && !Double.isNaN(rs[i]) && re[i] > extent[src]) {
                    extent[src] = re[i];
                }
            }
            return new PaginationPlan(source, rs, re, extent, false, true);
        }

        private static PaginationPlan parseImageCuts(JsonNode root, JsonNode cuts) {
            int n = cuts.size();
            int[] points = new int[n];
            for (int i = 0; i < n; i++) {
                if (!cuts.get(i).isNumber()) {
                    return null;
                }
                points[i] = cuts.get(i).asInt();
                if (i > 0 && points[i] <= points[i - 1]) {
                    return null;
                }
            }
            if (points[0] != 0) {
                return null;
            }
            int pages = n - 1;
            int[] source = new int[pages];
            double[] rs = new double[pages];
            double[] re = new double[pages];
            for (int i = 0; i < pages; i++) {
                source[i] = 0;
                rs[i] = points[i];
                re[i] = points[i + 1];
            }
            boolean x = "x".equalsIgnoreCase(root.path("axis").asText("y"));
            return new PaginationPlan(source, rs, re, new double[]{points[n - 1]}, x, !x);
        }

        int sourcePage(int pageIdx) {
            if (pageIdx < 0 || pageIdx >= sourcePages.length || sourcePages[pageIdx] < 0) {
                return pageIdx;
            }
            return sourcePages[pageIdx];
        }

        /** 解析页归一化 bbox → 原页归一化 bbox；无该页映射原样返回；缺范围/退化返回 null */
        double[] map(int pageIdx, double[] b) {
            if (pageIdx < 0 || pageIdx >= sourcePages.length || sourcePages[pageIdx] < 0) {
                return b;
            }
            int src = sourcePages[pageIdx];
            if (Double.isNaN(rangeStart[pageIdx]) || Double.isNaN(rangeEnd[pageIdx])) {
                return null;
            }
            double total = src >= 0 && src < sourceExtent.length ? sourceExtent[src] : 0;
            double a = rangeStart[pageIdx];
            double e = rangeEnd[pageIdx];
            if (!(total > 0) || !(e > a)) {
                return null;
            }
            double[] out = b.clone();
            if (mapY) {
                out[1] = (a + b[1] * (e - a)) / total;
                out[3] = (a + b[3] * (e - a)) / total;
            } else if (mapX) {
                out[0] = (a + b[0] * (e - a)) / total;
                out[2] = (a + b[2] * (e - a)) / total;
            }
            return out;
        }
    }
}
