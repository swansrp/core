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
import java.util.Base64;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * JPEG2000 扫描页转图回归（2026-12-28 prod 实测，巡检台账 #134）：PdfTextExtractor 的扫描页分支走
 * PDFRenderer，JP2 插件缺失时报 Cannot read JPEG2000 image 并丢页图（视觉 OCR 拿到白页＝整页文字丢失）；
 * 本腿断言转出的 PNG 真的含 JP2 图像内容（黑像素）。
 *
 * @author sharp
 */
class PdfTextExtractorJpeg2Test {

    @Test
    @DisplayName("含 JP2 图的扫描页：渲染 PNG 含实际图像内容（非空白页）")
    void scansJpxPageIntoBlackPixelPng() throws Exception {
        VisionTranscriber transcriber = mock(VisionTranscriber.class);
        when(transcriber.transcribe(any(byte[].class), eq("image/png"), any())).thenReturn("OCR 文本");
        DocumentProperties props = new DocumentProperties();
        props.setRenderDpi(72f);

        String out = new PdfTextExtractor(props, transcriber).extract(jpxPdf(), null);

        assertTrue(out.contains("OCR 文本"));
        ArgumentCaptor<byte[]> png = ArgumentCaptor.forClass(byte[].class);
        verify(transcriber).transcribe(png.capture(), eq("image/png"), any());
        BufferedImage image = ImageIO.read(new ByteArrayInputStream(png.getValue()));
        // A4 72DPI 渲染：左下角 100pt×100pt 画了 1×1 黑图；取图中心像素应为黑
        int rgb = image.getRGB(50, image.getHeight() - 50);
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
