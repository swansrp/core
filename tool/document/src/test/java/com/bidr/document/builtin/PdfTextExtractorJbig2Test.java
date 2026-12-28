package com.bidr.document.builtin;

import com.bidr.document.DocumentProperties;
import com.bidr.document.VisionTranscriber;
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
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * JBIG2 扫描页转图回归（2026-12-28 prod 实测）：PdfTextExtractor 的扫描页分支走 PDFRenderer，
 * 插件缺失时报 Cannot read JBIG2 image 并丢页图；本腿断言转出的 PNG 真的含 JBIG2 图像内容（黑像素）。
 *
 * @author sharp
 */
class PdfTextExtractorJbig2Test {

    @Test
    @DisplayName("含 JBIG2 图的扫描页：渲染 PNG 含实际图像内容（非空白页）")
    void scansJbig2PageIntoBlackPixelPng() throws Exception {
        VisionTranscriber transcriber = mock(VisionTranscriber.class);
        when(transcriber.transcribe(any(byte[].class), eq("image/png"), any())).thenReturn("OCR 文本");
        DocumentProperties props = new DocumentProperties();
        props.setRenderDpi(72f);

        String out = new PdfTextExtractor(props, transcriber).extract(jbig2Pdf(), null);

        assertTrue(out.contains("OCR 文本"));
        ArgumentCaptor<byte[]> png = ArgumentCaptor.forClass(byte[].class);
        verify(transcriber).transcribe(png.capture(), eq("image/png"), any());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png.getValue()));
        // A4 72DPI 渲染：左下角 100pt×100pt 画了 1×1 黑图；取图中心像素应为黑
        int rgb = image.getRGB(50, image.getHeight() - 50);
        assertEquals(0xFF000000, rgb, "JBIG2 图必须解码为黑色像素（缺插件时 PDFBox 画空白＝白）");
    }

    // ==================== 夹具：最小 JBIG2 PDF（PageInformation 段、无区域，defaultPixelValue=1） ====================

    private static byte[] minimalJbig2() {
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

    private static byte[] jbig2Pdf() throws Exception {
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
