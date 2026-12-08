package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import javax.imageio.ImageIO;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.http.HttpStatus;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.AiSlots;
import com.my.tutipal_back.ai.client.AiUnavailableException;
import com.my.tutipal_back.common.exception.ApiException;

/** Page OCR (docs/RAG_PDF_PREPROCESS_FINDINGS.md 6, contract 3.2) on real PDFs built here with PDFBox. */
class MaterialPageOcrTest {

    private static final String BODY = "Neural networks have an input layer, hidden layers and an output layer.";

    private final AiClient ai = mock(AiClient.class);
    private final AiSlots slots = new AiSlots(1, Duration.ofSeconds(1));
    private final List<byte[]> sent = new ArrayList<>();
    private final MaterialTextExtractor extractor = new MaterialTextExtractor();

    private MaterialPageOcr ocr(boolean enabled, int maxPages) {
        return new MaterialPageOcr(ai, slots, enabled, 40, maxPages, 1400);
    }

    private void ocrReturns(String text) {
        when(ai.ocr(any())).thenAnswer(inv -> {
            sent.add(inv.getArgument(0));
            return new AiClient.OcrResult("ollama:qwen3.5:4b", text, false);
        });
    }

    /** One page per entry: null = picture only (a filled box, no text), otherwise that text in Helvetica. */
    private static byte[] pdf(String... pages) throws IOException {
        try (PDDocument doc = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            for (String text : pages) {
                PDPage page = new PDPage(new PDRectangle(720, 540));   // 4:3 slide
                doc.addPage(page);
                try (PDPageContentStream content = new PDPageContentStream(doc, page)) {
                    if (text == null) {
                        content.setNonStrokingColor(Color.DARK_GRAY);
                        content.addRect(100, 100, 400, 200);
                        content.fill();
                    } else {
                        content.beginText();
                        content.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 14);
                        content.newLineAtOffset(40, 480);
                        content.showText(text);
                        content.endText();
                    }
                }
            }
            doc.save(out);
            return out.toByteArray();
        }
    }

    @Test
    void disabledLeavesPagesAloneAndCallsNothing() throws IOException {
        byte[] data = pdf(BODY, null);
        List<AiClient.Page> pages = extractor.extract("s.pdf", data);
        assertThat(ocr(false, 200).apply("s.pdf", data, pages)).isSameAs(pages);
        verify(ai, never()).ocr(any());
    }

    @Test
    void nonPdfIsNeverRendered() {
        List<AiClient.Page> pages = List.of(new AiClient.Page(null, "짧다"));
        assertThat(ocr(true, 200).apply("notes.md", "짧다".getBytes(), pages)).isSameAs(pages);
        verify(ai, never()).ocr(any());
    }

    @Test
    void onlySparsePagesAreReadAndTheirTextIsAppended() throws IOException {
        ocrReturns("인공신경망은 입력층, 은닉층, 출력층으로 이루어진다");
        byte[] data = pdf(BODY, "1.4 Structure (1/2)", null);
        List<AiClient.Page> pages = extractor.extract("s.pdf", data);

        List<AiClient.Page> out = ocr(true, 200).apply("s.pdf", data, pages);

        verify(ai, times(2)).ocr(any());
        assertThat(out).extracting(AiClient.Page::page).containsExactly(1, 2, 3);
        assertThat(out.get(0)).isEqualTo(pages.get(0));                       // enough text: untouched
        assertThat(out.get(1).text()).startsWith("1.4 Structure (1/2)").endsWith("\n\n인공신경망은 입력층, 은닉층, 출력층으로 이루어진다");
        assertThat(out.get(2).text()).isEqualTo("인공신경망은 입력층, 은닉층, 출력층으로 이루어진다");   // picture only
    }

    @Test
    void pagesAreSentAsImages1400PixelsWide() throws IOException {
        ocrReturns("본문");
        byte[] data = pdf((String) null);
        ocr(true, 200).apply("s.pdf", data, extractor.extract("s.pdf", data));

        BufferedImage image = ImageIO.read(new ByteArrayInputStream(sent.getFirst()));
        assertThat(image.getWidth()).isBetween(1399, 1401);
        assertThat(image.getHeight()).isBetween(1049, 1051);
        assertThat(sent.getFirst().length).isLessThanOrEqualTo(MaterialPageOcr.MAX_IMAGE_BYTES);
    }

    @Test
    void readsAtMostMaxPagesPerMaterial() throws IOException {
        ocrReturns("본문");
        byte[] data = pdf(null, null, null);
        List<AiClient.Page> out = ocr(true, 2).apply("s.pdf", data, extractor.extract("s.pdf", data));

        verify(ai, times(2)).ocr(any());
        assertThat(out.get(2).text()).isBlank();
    }

    @Test
    void blankOcrResultKeepsThePage() throws IOException {
        ocrReturns("   ");
        byte[] data = pdf("1.4 Structure");
        List<AiClient.Page> pages = extractor.extract("s.pdf", data);
        assertThat(ocr(true, 200).apply("s.pdf", data, pages)).isEqualTo(pages);
    }

    @Test
    void unavailableAiNodeIsPassedUpForTheWorkerToRetry() throws IOException {
        when(ai.ocr(any())).thenThrow(new AiUnavailableException());
        byte[] data = pdf((String) null);
        List<AiClient.Page> pages = extractor.extract("s.pdf", data);
        assertThatThrownBy(() -> ocr(true, 200).apply("s.pdf", data, pages)).isInstanceOf(AiUnavailableException.class);
    }

    @Test
    void busyAiSlotsAreReportedAsUnavailableSoTheWorkerRetries() throws IOException {
        AiSlots busy = mock(AiSlots.class);
        when(busy.run(any(Duration.class), any())).thenThrow(
                new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "지금 질문이 많아요. 잠시 후 다시 시도해 주세요"));
        byte[] data = pdf((String) null);
        List<AiClient.Page> pages = extractor.extract("s.pdf", data);
        assertThatThrownBy(() -> new MaterialPageOcr(ai, busy, true, 40, 200, 1400).apply("s.pdf", data, pages))
                .isInstanceOf(AiUnavailableException.class);
    }

    @ParameterizedTest
    @CsvSource({"0,200,1400", "40,0,1400", "40,200,300", "40,200,5000"})
    void invalidSettingsFailAtStartup(int minLetters, int maxPages, int width) {
        assertThatThrownBy(() -> new MaterialPageOcr(ai, slots, true, minLetters, maxPages, width))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
