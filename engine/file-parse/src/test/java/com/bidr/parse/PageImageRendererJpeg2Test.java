package com.bidr.parse;

import com.bidr.blob.BlobStore;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.graphics.color.PDDeviceGray;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * JPEG2000 页图渲染回归（2026-12-28 prod 实测，巡检台账 #134：PDFBox 2.0.31 默认不带 JP2 解码插件，
 * 含 JP2 图的扫描 PDF 每张图报 {@code Cannot read JPEG2000 image: Java Advanced Imaging (JAI)
 * Image I/O Tools are not installed} 且页图缺图）。
 *
 * <p>与 {@link PageImageRendererJbig2Test} 同款思路——钉「图真的被解码出来」而不是「没抛异常」：
 * 夹具是一页 1×1 全黑（像素值 0）灰度的 JPEG2000 <b>裸 codestream</b>（SOC/SIZ 开头，OpenJPEG 2.5.1
 * 生成后嵌入常量，不依赖测试机上的编码器），放大画在 A4 左下角；插件缺失时 PDFBox 画空白（白像素），
 * 插件在时中心像素为黑。</p>
 *
 * @author sharp
 */
class PageImageRendererJpeg2Test {

    @Test
    @DisplayName("含 JP2 图的 PDF：页图渲染出实际图像内容（非空白页）")
    void rendersJpxImageContent() throws Exception {
        byte[] pdf = jpxPdf();
        BlobStore storage = mock(BlobStore.class);
        PageImageRenderer renderer = new PageImageRenderer(storage);

        int rendered = renderer.render("sha-jpx2000", pdf); // ≥8 字符：render 内线程名取 sha256 前 8 位

        assertEquals(1, rendered, "页图必须渲染成功（含 1 页）");
        ArgumentCaptor<byte[]> png = ArgumentCaptor.forClass(byte[].class);
        verify(storage).put(eq(BlobStore.thumbKey("sha-jpx2000", 1)), png.capture(), eq("image/png"));
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png.getValue()));
        assertNotNull(image);
        // A4 120DPI 渲染：左下角 100pt×100pt 画了 1×1 黑图；取图中心像素应为黑
        int px = (int) Math.round(50 * 120 / 72.0);
        int rgb = image.getRGB(px, image.getHeight() - px);
        assertEquals(0xFF000000, rgb, "JP2 图必须解码为黑色像素（缺插件时 PDFBox 画空白＝白）");
    }

    // ==================== 夹具：最小 JPEG2000 裸 codestream（1×1 灰度全黑，SOC/SIZ 开头） ====================

    /** 124 字节最小 codestream（OpenJPEG 2.5.1 生成，Pillow 导出后剥离 JP2 wrapper 得裸流） */
    static byte[] minimalJp2Codestream() {
        return Base64.getDecoder().decode(
                "/0//UQApAAAAAAABAAAAAQAAAAAAAAAAAAAAAQAAAAEAAAAAAAAAAAABBwEB"
                        + "/1IADAAAAAEAAAQEAAH/XAAEQED/ZAAlAAFDcmVhdGVkIGJ5IE9wZW5KUEVH"
                        + "IHZlcnNpb24gMi41LjT/kAAKAAAAAAASAAH/k9+ACAf/2Q==");
    }

    static byte[] jpxPdf() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDImageXObject img = new PDImageXObject(doc, new ByteArrayInputStream(minimalJp2Codestream()),
                    COSName.JPX_DECODE, 1, 1, 8, PDDeviceGray.INSTANCE);
            PDPage page = new PDPage(PDRectangle.A4);
            doc.addPage(page);
            PDResources res = new PDResources();
            res.put(COSName.getPDFName("Im1"), img);
            page.setResources(res);
            try (PDPageContentStream cs = new PDPageContentStream(doc, page)) {
                cs.drawImage(img, 0, 0, 100, 100);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            doc.save(out);
            return out.toByteArray();
        }
    }
}
