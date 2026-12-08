package com.my.tutipal_back.materials.service;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.rendering.ImageType;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.AiSlots;
import com.my.tutipal_back.ai.client.AiUnavailableException;
import com.my.tutipal_back.common.exception.ApiException;

/**
 * PDF 쪽 중 글자가 거의 없는 쪽(본문이 그림인 슬라이드·통째로 그림인 PDF)을 그려 AI 노드 비전 모델로 읽고, 그 글을 쪽 텍스트
 * 뒤에 붙인다. 근거: docs/RAG_PDF_PREPROCESS_FINDINGS.md (실제 수업 PDF 23%·보조 자료 96% 쪽이 그림), 계약 3.2.
 * <ul>
 *   <li>tutipal.materials.ocr.enabled 가 true 일 때만 동작한다 (기본 false). 바꾸면 새로 인덱싱하는 자료부터 적용된다.</li>
 *   <li>쪽은 가로 render-width(기본 1400px)로 그린다. qwen3.5 이미지 토큰이 기본 문맥 안에 들어가는 크기다.</li>
 *   <li>자료 하나에서 max-pages 쪽까지만 읽는다. 나머지 쪽은 PDFBox 글 그대로 둔다.</li>
 *   <li>OCR 호출 실패(AiUnavailableException)와 AI 슬롯 대기 초과는 AiUnavailableException 으로 올린다 → 작업자가 자료 단위로 다시 시도한다.
 *       쪽 하나를 그리지 못하는 경우만 그 쪽을 건너뛴다.</li>
 * </ul>
 */
@Component
public class MaterialPageOcr {

    private static final Logger log = LoggerFactory.getLogger(MaterialPageOcr.class);
    private static final Pattern LETTER = Pattern.compile("\\p{L}");
    /** FastAPI 입력 한도(base64 3,000,000자 ≈ 2.25MB)보다 작게. 넘으면 JPEG 로 다시 만든다. */
    static final int MAX_IMAGE_BYTES = 2_000_000;

    private final AiClient ai;
    private final AiSlots slots;
    private final boolean enabled;
    private final int minLetters;
    private final int maxPages;
    private final int renderWidth;

    public MaterialPageOcr(AiClient ai, AiSlots slots,
                           @Value("${tutipal.materials.ocr.enabled:false}") boolean enabled,
                           @Value("${tutipal.materials.ocr.min-letters:40}") int minLetters,
                           @Value("${tutipal.materials.ocr.max-pages:200}") int maxPages,
                           @Value("${tutipal.materials.ocr.render-width:1400}") int renderWidth) {
        if (minLetters < 1 || maxPages < 1 || renderWidth < 400 || renderWidth > 2400) {
            throw new IllegalArgumentException("tutipal.materials.ocr: min-letters·max-pages 는 1 이상, render-width 는 "
                    + "400~2400 이어야 해요");
        }
        this.ai = ai;
        this.slots = slots;
        this.enabled = enabled;
        this.minLetters = minLetters;
        this.maxPages = maxPages;
        this.renderWidth = renderWidth;
    }

    public boolean enabled() {
        return enabled;
    }

    static int letters(String text) {
        return (int) LETTER.matcher(text).results().count();
    }

    /** 이 자료를 인덱싱할 때 OCR 을 쓰는지 (켜져 있고 PDF). 작업자는 이런 자료의 일시 장애를 길게 다시 시도한다. */
    public boolean appliesTo(String filename) {
        return enabled && filename.toLowerCase(Locale.ROOT).endsWith(".pdf");
    }

    /** 꺼져 있거나 PDF 가 아니면 pages 를 그대로 돌려준다. 순서와 쪽 번호는 바뀌지 않는다. */
    public List<AiClient.Page> apply(String filename, byte[] data, List<AiClient.Page> pages) {
        if (!appliesTo(filename)) {
            return pages;
        }
        List<Integer> targets = new ArrayList<>();
        for (int i = 0; i < pages.size(); i++) {
            AiClient.Page page = pages.get(i);
            if (page.page() != null && letters(page.text()) < minLetters) {
                targets.add(i);
            }
        }
        if (targets.isEmpty()) {
            return pages;
        }
        if (targets.size() > maxPages) {
            log.info("material ocr capped: {} of {} sparse pages", maxPages, targets.size());
            targets = targets.subList(0, maxPages);
        }
        List<AiClient.Page> out = new ArrayList<>(pages);
        int read = 0;
        try (PDDocument doc = Loader.loadPDF(data)) {
            PDFRenderer renderer = new PDFRenderer(doc);
            for (int index : targets) {
                AiClient.Page page = pages.get(index);
                byte[] image = render(doc, renderer, page.page() - 1);
                if (image == null) {
                    continue;
                }
                AiClient.OcrResult result;
                try {
                    result = slots.run(Duration.ofMinutes(5), () -> ai.ocr(image));
                } catch (ApiException e) {
                    // AI 슬롯을 5분 동안 못 얻음(채팅이 몰림): AI 노드가 바쁜 것과 같으니 작업자가 자료 단위로 다시 시도하게 한다.
                    throw new AiUnavailableException();
                }
                String text = result.text().strip();
                if (!text.isEmpty()) {
                    String base = page.text().strip();
                    out.set(index, new AiClient.Page(page.page(), base.isEmpty() ? text : base + "\n\n" + text));
                    read++;
                }
            }
        } catch (IOException e) {
            // 추출 단계에서 이미 열린 파일이라 여기까지 오는 일은 드물다. OCR 없이 계속한다.
            log.warn("material ocr skipped: pdf could not be reopened ({})", e.getClass().getSimpleName());
            return pages;
        }
        log.info("material ocr: {} of {} sparse pages got text", read, targets.size());
        return out;
    }

    /** 0부터 센 쪽을 가로 renderWidth 로 그린 PNG (크면 JPEG). 그리지 못하면 null. */
    byte[] render(PDDocument doc, PDFRenderer renderer, int pageIndex) {
        try {
            PDRectangle box = doc.getPage(pageIndex).getCropBox();
            float width = Math.max(1f, box.getWidth());
            float scale = renderWidth / width;
            BufferedImage image = renderer.renderImage(pageIndex, scale, ImageType.RGB);
            byte[] png = encode(image, "png");
            if (png.length <= MAX_IMAGE_BYTES) {
                return png;
            }
            byte[] jpg = encode(image, "jpg");
            if (jpg.length <= MAX_IMAGE_BYTES) {
                return jpg;
            }
            // FastAPI 가 422 로 거절할 크기: 보내 봐야 자료 전체 재시도만 일으키므로 이 쪽만 건너뛴다.
            log.warn("material ocr page too large to send: page={}", pageIndex + 1);
            return null;
        } catch (IOException | RuntimeException e) {
            log.warn("material ocr page render failed: page={} {}", pageIndex + 1, e.getClass().getSimpleName());
            return null;
        }
    }

    private static byte[] encode(BufferedImage image, String format) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (!ImageIO.write(image, format, out)) {
            throw new IOException("no writer for " + format);
        }
        return out.toByteArray();
    }
}
