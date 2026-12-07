package com.my.tutipal_back.materials.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.AiSlots;
import com.my.tutipal_back.ai.client.AiUnavailableException;
import com.my.tutipal_back.common.realtime.SessionEvents;
import com.my.tutipal_back.materials.entity.Material;
import com.my.tutipal_back.materials.repository.MaterialRepository;

/** The worker runs page OCR between extraction and chunking; an unavailable AI node retries the material. */
class MaterialIndexWorkerOcrTest {

    private static final long ID = 21L;
    private static final long SESSION = 7L;
    private static final byte[] DATA = {1, 2, 3};
    private static final List<AiClient.Page> EXTRACTED = List.of(new AiClient.Page(1, "1. 신경망\n1.4 구조 (1/2)"));

    private final MaterialRepository materials = mock(MaterialRepository.class);
    private final MaterialObjectStore objects = mock(MaterialObjectStore.class);
    private final MaterialTextExtractor extractor = mock(MaterialTextExtractor.class);
    private final MaterialPageOcr ocr = mock(MaterialPageOcr.class);
    private final AiClient ai = mock(AiClient.class);
    private final AiSlots slots = mock(AiSlots.class);
    private final JdbcTemplate jdbc = mock(JdbcTemplate.class);
    private final PlatformTransactionManager tx = mock(PlatformTransactionManager.class);
    private final SessionEvents events = mock(SessionEvents.class);

    @SuppressWarnings("unchecked")
    private MaterialIndexWorker worker() {
        Material material = mock(Material.class);
        when(material.getId()).thenReturn(ID);
        when(material.getSessionId()).thenReturn(SESSION);
        when(material.getFilename()).thenReturn("slides.pdf");
        when(material.getStorageKey()).thenReturn("key");
        when(material.getIndexRetryCount()).thenReturn(0);
        when(jdbc.queryForList(anyString(), eq(Long.class))).thenReturn(List.of(ID));
        when(jdbc.queryForObject(anyString(), eq(Boolean.class), any(Object[].class))).thenReturn(true);
        when(materials.dueIndex(ID)).thenReturn(Optional.of(material));
        when(objects.get("key")).thenReturn(DATA);
        when(extractor.extract("slides.pdf", DATA)).thenReturn(EXTRACTED);
        when(slots.run(any(Duration.class), any(Supplier.class))).thenAnswer(inv -> ((Supplier<?>) inv.getArgument(1)).get());
        when(ai.embedWithModel(anyList())).thenAnswer(inv -> {
            List<float[]> vectors = new ArrayList<>();
            ((List<String>) inv.getArgument(0)).forEach(t -> vectors.add(new float[1024]));
            return new AiClient.EmbedResponse("bge-m3", vectors);
        });
        when(jdbc.update(anyString(), any(Object[].class))).thenReturn(1);
        return new MaterialIndexWorker(materials, objects, extractor, ocr, ai, slots, jdbc, tx, events, event -> { },
                Chunker.CHAR_V1);
    }

    @Test
    @SuppressWarnings("unchecked")
    void ocrTextReachesTheStoredChunks() {
        MaterialIndexWorker worker = worker();
        when(ocr.apply("slides.pdf", DATA, EXTRACTED)).thenReturn(List.of(new AiClient.Page(1,
                "1. 신경망\n1.4 구조 (1/2)\n\n인공신경망은 입력층(input layer), 은닉층(hidden layer), 출력층(output layer)")));

        worker.indexPending();

        ArgumentCaptor<List<Object[]>> rows = ArgumentCaptor.forClass(List.class);
        verify(jdbc).batchUpdate(anyString(), rows.capture());
        assertThat(rows.getValue()).hasSize(1);
        assertThat((String) rows.getValue().getFirst()[3]).contains("은닉층(hidden layer)").contains("1.4 구조");
        assertThat(rows.getValue().getFirst()[2]).isEqualTo(1);
    }

    @Test
    void unavailableOcrSchedulesARetryAndStoresNothing() {
        MaterialIndexWorker worker = worker();
        when(ocr.apply("slides.pdf", DATA, EXTRACTED)).thenThrow(new AiUnavailableException());

        worker.indexPending();

        verify(jdbc, never()).batchUpdate(anyString(), anyList());
        verify(ai, never()).embedWithModel(anyList());
        verify(jdbc).update(argThat((String sql) -> sql.contains("index_retry_count = index_retry_count + 1")),
                any(Object[].class));
    }
}
