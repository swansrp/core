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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * JBIG2 页图渲染回归（2026-12-28 prod 实测：PDFBox 2.0.31 默认不带 JBIG2 解码插件，
 * 含 JBIG2 图的扫描 PDF 每张图报 {@code Cannot read JBIG2 image: jbig2-imageio is not installed}
 * 且页图缺图）。
 *
 * <p>测试钉的是「图真的被解码出来」而不是「没抛异常」——PDFBox 的 PDFStreamEngine 遇
 * MissingImageReaderException 只记 ERROR 并继续画空白，所以必须断言渲染出的像素颜色：
 * 夹具是一页 1×1、defaultPixelValue=1（黑）的 JBIG2 图，放大画在 A4 左下角；
 * 插件缺失时 PDFBox 画空白（白像素），插件在时中心像素为黑。</p>
 *
 * @author sharp
 */
class PageImageRendererJbig2Test {

    @Test
    @DisplayName("含 JBIG2 图的 PDF：页图渲染出实际图像内容（非空白页）")
    void rendersJbig2ImageContent() throws Exception {
        byte[] pdf = jbig2Pdf();
        BlobStore storage = mock(BlobStore.class);
        PageImageRenderer renderer = new PageImageRenderer(storage);

        int rendered = renderer.render("sha-jbig2", pdf);

        assertEquals(1, rendered, "页图必须渲染成功（含 1 页）");
        ArgumentCaptor<byte[]> png = ArgumentCaptor.forClass(byte[].class);
        verify(storage).put(eq(BlobStore.thumbKey("sha-jbig2", 1)), png.capture(), eq("image/png"));
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png.getValue()));
        assertNotNull(image);
        // A4 120DPI 渲染：左下角 100pt×100pt 画了 1×1 黑图；取图中心像素应为黑
        int px = (int) Math.round(50 * 120 / 72.0);
        int rgb = image.getRGB(px, image.getHeight() - px);
        assertEquals(0xFF000000, rgb, "JBIG2 图必须解码为黑色像素（缺插件时 PDFBox 画空白＝白）");
    }

    // ==================== 夹具：最小 JBIG2 PDF（PageInformation 段、无区域，defaultPixelValue=1） ====================

    /** 30 字节最小 JBIG2 流：1 个 PageInformation 段（type=48，page=1，1×1，defaultPixelValue=1） */
    static byte[] minimalJbig2() {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(0); o.write(0); o.write(0); o.write(1); // 段号 1
        o.write(0x30);                                   // flags: retain=0, pageAssocSize=1B, type=48
        o.write(0x00);                                   // 引用段数 0 + retain bits 00000
        o.write(1);                                      // 页关联 1
        o.write(0); o.write(0); o.write(0); o.write(19); // 数据长度 19
        o.write(0); o.write(0); o.write(0); o.write(1);  // width=1
        o.write(0); o.write(0); o.write(0); o.write(1);  // height=1
        o.write(0); o.write(0); o.write(0); o.write(0);  // resX=0
        o.write(0); o.write(0); o.write(0); o.write(0);  // resY=0
        o.write(0x04);                                   // flags: defaultPixelValue=1（bit2）
        o.write(0); o.write(0);                          // striping=0
        return o.toByteArray();
    }

    static byte[] jbig2Pdf() throws Exception {
        try (PDDocument doc = new PDDocument()) {
            PDImageXObject img = new PDImageXObject(doc, new ByteArrayInputStream(minimalJbig2()),
                    COSName.JBIG2_DECODE, 1, 1, 1, PDDeviceGray.INSTANCE);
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
