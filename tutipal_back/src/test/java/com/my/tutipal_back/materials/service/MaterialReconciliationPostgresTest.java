package com.my.tutipal_back.materials.service;

import static com.my.tutipal_back.materials.service.MaterialReconciliation.Result.*;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import jakarta.servlet.Filter;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.apache.pdfbox.pdmodel.font.Standard14Fonts;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextImpl;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.RequestBuilder;
import org.springframework.test.web.servlet.request.AbstractMockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.context.WebApplicationContext;

import com.my.tutipal_back.ai.client.AiClient;
import com.my.tutipal_back.ai.client.AiSlots;
import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.common.realtime.SessionEvents;
import com.my.tutipal_back.learning.notice.dto.NoticeDtos.CreateNotice;
import com.my.tutipal_back.learning.notice.service.NoticeService;
import com.my.tutipal_back.learning.qna.dto.QnaDtos.CreateComment;
import com.my.tutipal_back.learning.qna.dto.QnaDtos.CreatePost;
import com.my.tutipal_back.learning.qna.service.QnaService;
import com.my.tutipal_back.materials.entity.Material.Status;
import com.my.tutipal_back.materials.repository.MaterialRepository;
import com.my.tutipal_back.rag.repository.RagSearchRepository;
import com.my.tutipal_back.users.repository.UserRepository;
import com.my.tutipal_back.users.service.SocialOAuth2UserService;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.retries.StandardRetryStrategy;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.S3Configuration;

/** Runs only via materialDbTest, with disposable PostgreSQL and an S3 HTTP fixture on loopback. */
@SpringBootTest(properties = {
        "spring.datasource.hikari.maximum-pool-size=6",
        "app.ai.agent.enabled=false"
})
class MaterialReconciliationPostgresTest {
    private static final long TEACHER = 10701L;
    private static final long OUTSIDER = 10702L;
    private static final long ADMIN = 10703L;
    private static final long STUDENT = 10704L;
    private static final long LESSON_A = 107001L;
    private static final long LESSON_B = 107002L;
    private static final String MODEL = "pt107-fixture:1024";
    private static final String BUCKET = "pt107-isolated";
    private static final float[] VECTOR = unitVector();
    private static final byte[] ORIGINAL = "Original material for PT-107".getBytes(StandardCharsets.UTF_8);
    private static final byte[] RESTORED = "Restored text for PT-107".getBytes(StandardCharsets.UTF_8);
    private static final S3Fixture S3 = new S3Fixture();

    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;
    @Autowired MaterialService service;
    @Autowired MaterialRepository materials;
    @Autowired MaterialReconciliation reconciliation;
    @Autowired MaterialObjectStore objects;
    @Autowired MaterialTextExtractor extractor;
    @Autowired SessionEvents events;
    @Autowired RagSearchRepository rag;
    @Autowired WebApplicationContext webContext;
    @Autowired NoticeService notices;
    @Autowired QnaService qna;
    @Autowired UserRepository users;

    // Tests run the real worker on demand, so the app scheduler cannot race the assertions.
    @MockitoBean MaterialIndexWorker scheduledWorker;
    @MockitoBean AiClient chatAi;

    private MockMvc mvc;

    @DynamicPropertySource
    static void isolatedDb(DynamicPropertyRegistry props) {
        String url = System.getenv("MATERIAL_TEST_DB_URL");
        String password = System.getenv("MATERIAL_TEST_DB_PASSWORD");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/tutipal_pt107_e2e")
                || !"disposable".equals(System.getenv("MATERIAL_TEST_DB_ALLOW_RESET"))
                || password == null || password.isBlank()) {
            throw new IllegalStateException("Provide the explicit loopback tutipal_pt107_e2e disposable database");
        }
        props.add("spring.datasource.url", () -> url);
        props.add("spring.datasource.username", () -> "tutipal_pt107_e2e");
        props.add("spring.datasource.password", () -> password);
    }

    @TestConfiguration(proxyBeanMethods = false)
    static class TestStorage {
        @Bean
        @Primary
        MaterialObjectStore isolatedObjectStore() {
            return new MaterialObjectStore("s3", ".", BUCKET, "ap-northeast-2") {
                @Override
                S3Client s3() {
                    return S3Client.builder().endpointOverride(S3.endpoint()).forcePathStyle(true)
                            .region(Region.AP_NORTHEAST_2)
                            .serviceConfiguration(S3Configuration.builder().chunkedEncodingEnabled(false).build())
                            .credentialsProvider(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                                    "pt107-fixture-key", "pt107-fixture-secret")))
                            .overrideConfiguration(config -> config
                                    .apiCallAttemptTimeout(Duration.ofSeconds(2))
                                    .retryStrategy(StandardRetryStrategy.builder().maxAttempts(1).build()))
                            .build();
                }
            };
        }
    }

    @BeforeEach
    void seed() {
        mvc = MockMvcBuilders.webAppContextSetup(webContext)
                .addFilters(webContext.getBean("springSecurityFilterChain", Filter.class))
                .build();
        jdbc.update("DELETE FROM material_object_cleanup WHERE session_id IN (?, ?)", LESSON_A, LESSON_B);
        jdbc.update("DELETE FROM materials WHERE session_id IN (?, ?)", LESSON_A, LESSON_B);
        jdbc.update("""
                INSERT INTO users (id, created_at, updated_at, name, provider, provider_id, role)
                VALUES (?, now(), now(), 'PT107 teacher', 'dev', 'pt107-teacher', 'USER'),
                       (?, now(), now(), 'PT107 outsider', 'dev', 'pt107-outsider', 'USER'),
                       (?, now(), now(), 'PT7 admin', 'dev', 'pt7-admin', 'ADMIN'),
                       (?, now(), now(), 'PT7 student', 'dev', 'pt7-student', 'USER') ON CONFLICT DO NOTHING
                """, TEACHER, OUTSIDER, ADMIN, STUDENT);
        jdbc.update("""
                INSERT INTO study_sessions (id, created_at, updated_at, title, topic, invite_code, owner_id)
                VALUES (?, now(), now(), 'PT107 A', '코딩', 'PT107A', ?),
                       (?, now(), now(), 'PT107 B', '코딩', 'PT107B', ?) ON CONFLICT DO NOTHING
                """, LESSON_A, TEACHER, LESSON_B, TEACHER);
        jdbc.update("""
                INSERT INTO session_participants (created_at, updated_at, session_id, user_id, role)
                VALUES (now(), now(), ?, ?, 'TEACHER'), (now(), now(), ?, ?, 'TEACHER'),
                       (now(), now(), ?, ?, 'STUDENT'), (now(), now(), ?, ?, 'STUDENT') ON CONFLICT DO NOTHING
                """, LESSON_A, TEACHER, LESSON_B, TEACHER, LESSON_A, STUDENT, LESSON_B, STUDENT);
        S3.files.clear();
        S3.headFailures.clear();
        S3.deletes.set(0);
        S3.rejectDelete = false;
        S3.rejectBucket = false;
        S3.loseDeleteResponse = false;
        S3.stalledHead = null;
    }

    @AfterAll
    static void closeStorage() {
        S3.server.stop(0);
    }

    @Test
    void rolledBackUploadKeepsCandidateWhenS3DeletionFailsAndCanBeRetried() {
        S3.rejectDelete = true;
        var tx = new TransactionTemplate(transactions);
        assertThatThrownBy(() -> tx.executeWithoutResult(status -> {
            upload(LESSON_A);
            jdbc.queryForObject("SELECT 1 / 0", Integer.class);
        })).isInstanceOf(DataAccessException.class);

        var candidate = reconciliation.cleanupCandidates(LESSON_A).getFirst();
        assertThat(candidate.reason()).isEqualTo("UPLOAD");
        assertThat(candidate.lastError()).isEqualTo("DELETE_FAILED");
        assertThat(referenceCount(candidate.key())).isZero();
        assertThat(S3.files).containsKey(candidate.key());
        assertThat(list(LESSON_A)).contains("cleanup\t" + candidate.id() + "\tUPLOAD");
        assertThat(list(LESSON_B)).doesNotContain(candidate.key());
        assertThat(reconciliation.cleanup(candidate.id())).isEqualTo(RETRY);
        assertThat(S3.files).containsKey(candidate.key());

        S3.rejectDelete = false;
        assertThat(reconciliation.cleanup(candidate.id())).isEqualTo(DONE);
        int calls = S3.deletes.get();
        assertThat(reconciliation.cleanup(candidate.id())).isEqualTo(NO_CHANGE);
        assertThat(S3.deletes.get()).isEqualTo(calls);
        assertThat(S3.files).doesNotContainKey(candidate.key());
        assertThat(reconciliation.cleanupCandidates(LESSON_A)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void stillUncommittedUploadOrReuseHasNoVisibleReferenceButCannotBeDeleted(boolean reuse) throws Exception {
        long source = reuse ? upload(LESSON_B) : 0;
        var saved = new CountDownLatch(1);
        var commit = new CountDownLatch(1);
        try (var executor = Executors.newSingleThreadExecutor()) {
            var pending = executor.submit(() -> new TransactionTemplate(transactions).execute(status -> {
                long id = reuse ? service.reuse(TEACHER, LESSON_A, source, false).id() : upload(LESSON_A);
                saved.countDown();
                await(commit);
                return id;
            }));
            try {
                await(saved);
                var candidate = reconciliation.cleanupCandidates(LESSON_A).getFirst();
                assertThat(referenceCount(candidate.key())).isZero();
                assertThat(reconciliation.cleanup(candidate.id())).isEqualTo(BUSY);
                assertThat(S3.files).containsKey(candidate.key());
                assertThat(S3.deletes.get()).isZero();
                commit.countDown();
                assertThat(key(pending.get(10, TimeUnit.SECONDS))).isEqualTo(candidate.key());
                assertThat(referenceCount(candidate.key())).isEqualTo(1);
                assertThat(reconciliation.cleanup(candidate.id())).isEqualTo(NO_CHANGE);
                assertThat(S3.files).containsKey(candidate.key());
            } finally {
                commit.countDown();
            }
        }
    }

    @Test
    void failedDeletionKeepsCopyAndAnyLiveReferenceDespiteStaleCandidate() {
        long original = upload(LESSON_A);
        long copy = service.reuse(TEACHER, LESSON_B, original, false).id();
        String originKey = key(original);
        String copyKey = key(copy);
        assertThat(copyKey).isNotEqualTo(originKey);
        assertThatThrownBy(() -> service.delete(OUTSIDER, original)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.download(OUTSIDER, copy)).isInstanceOf(ApiException.class);
        assertThatThrownBy(() -> service.reuse(OUTSIDER, LESSON_B, original, false)).isInstanceOf(ApiException.class);
        S3.rejectDelete = true;
        service.delete(TEACHER, original);
        var candidate = reconciliation.cleanupCandidates(LESSON_A).getFirst();
        assertThat(candidate.reason()).isEqualTo("DELETE");
        assertThat(candidate.lastError()).isEqualTo("DELETE_FAILED");
        assertThat(referenceCount(originKey)).isZero();
        assertThat(S3.files).containsKeys(originKey, copyKey);
        S3.rejectDelete = false;

        jdbc.update("UPDATE materials SET storage_key = ? WHERE id = ?", originKey, copy);
        int calls = S3.deletes.get();
        assertThat(reconciliation.cleanup(candidate.id())).isEqualTo(REFERENCED);
        assertThat(S3.deletes.get()).isEqualTo(calls);
        assertThat(S3.files).containsKeys(originKey, copyKey);
        jdbc.update("UPDATE materials SET storage_key = ? WHERE id = ?", copyKey, copy);

        assertThat(reconciliation.cleanup(candidate.id())).isEqualTo(DONE);
        assertThat(S3.files).doesNotContainKey(originKey).containsKey(copyKey);
        assertThat(service.downloadData(service.download(TEACHER, copy))).isEqualTo(ORIGINAL);
        worker().indexPending();
        assertThat(search(LESSON_B)).containsExactly(new String(ORIGINAL, StandardCharsets.UTF_8));
        assertThat(search(LESSON_A)).isEmpty();
    }

    @Test
    void cleanupAfterAnUncertainDeleteDoesNotDeleteAnAlreadyMissingObjectAgain() {
        long original = upload(LESSON_A);
        String key = key(original);
        S3.loseDeleteResponse = true;
        service.delete(TEACHER, original);

        var candidate = reconciliation.cleanupCandidates(LESSON_A).getFirst();
        assertThat(candidate.lastError()).isEqualTo("DELETE_FAILED");
        assertThat(S3.files).doesNotContainKey(key);
        assertThat(S3.deletes.get()).isEqualTo(1);
        assertThat(reconciliation.cleanup(candidate.id())).isEqualTo(DONE);
        assertThat(S3.deletes.get()).isEqualTo(1);
        assertThat(reconciliation.cleanup(candidate.id())).isEqualTo(NO_CHANGE);
    }

    @Test
    void onlyConfirmedMissingHidesSearchAndOnlySuccessfulReindexRestoresIt() {
        long material = upload(LESSON_A);
        long copy = service.reuse(TEACHER, LESSON_B, material, false).id();
        String key = key(material);
        worker().indexPending();
        assertThat(rag.hasChunks(LESSON_A)).isTrue();
        assertThat(search(LESSON_A)).containsExactly(new String(ORIGINAL, StandardCharsets.UTF_8));

        S3.headFailures.put(key, 403);
        assertThat(reconciliation.markMissing(material)).isEqualTo(FORBIDDEN);
        S3.headFailures.put(key, 503);
        assertThat(reconciliation.markMissing(material)).isIn(UNKNOWN, TEMPORARY);
        S3.headFailures.remove(key);
        S3.stalledHead = key;
        assertThat(reconciliation.markMissing(material)).isEqualTo(TEMPORARY);
        S3.stalledHead = null;
        assertThat(rag.hasChunks(LESSON_A)).isTrue();
        assertThat(reconciliation.markMissing(material)).isEqualTo(PRESENT);

        S3.files.remove(key);
        S3.rejectBucket = true;
        assertThat(reconciliation.markMissing(material)).isEqualTo(UNKNOWN);
        S3.rejectBucket = false;
        assertThat(list(LESSON_A)).contains("original\t" + material + "\tMISSING");
        // Listing does not change the row or its previously published chunks.
        assertThat(rag.hasChunks(LESSON_A)).isTrue();
        assertThat(reconciliation.markMissing(material)).isEqualTo(DONE);
        assertThat(reconciliation.markMissing(material)).isEqualTo(NO_CHANGE);
        assertThat(rag.hasChunks(LESSON_A)).isFalse();
        assertThat(search(LESSON_A)).isEmpty();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM material_chunks WHERE material_id = ?", Integer.class,
                material)).isEqualTo(1);
        assertThatThrownBy(() -> service.download(TEACHER, material)).isInstanceOfSatisfying(
                ApiException.class, ex -> assertThat(ex.getStatus()).isEqualTo(HttpStatus.CONFLICT));
        assertThat(search(LESSON_B)).containsExactly(new String(ORIGINAL, StandardCharsets.UTF_8));
        assertThat(reconciliation.restore(material)).isEqualTo(MISSING);

        S3.files.put(key, new byte[] {' '});
        assertThat(list(LESSON_A)).contains("original\t" + material + "\tPRESENT");
        assertThat(reconciliation.restore(material)).isEqualTo(DONE);
        assertThat(reconciliation.restore(material)).isEqualTo(NO_CHANGE);
        assertThat(search(LESSON_A)).isEmpty();
        worker().indexPending();
        assertThat(search(LESSON_A)).isEmpty();

        S3.files.put(key, RESTORED);
        assertThat(reconciliation.restore(material)).isEqualTo(DONE);
        worker().indexPending();
        assertThat(rag.hasChunks(LESSON_A)).isTrue();
        assertThat(search(LESSON_A)).containsExactly(new String(RESTORED, StandardCharsets.UTF_8));
        assertThat(list(LESSON_A)).doesNotContain("original\t" + material);
        assertThat(service.downloadData(service.download(TEACHER, material))).isEqualTo(RESTORED);
        assertThat(service.downloadData(service.download(TEACHER, copy))).isEqualTo(ORIGINAL);
    }

    @Test
    void nonParticipantAdminIsDeniedOnLessonRoutesButCanModerateContent() throws Exception {
        long materialId = upload(LESSON_A);
        long noticeId = notices.create(TEACHER, LESSON_A, new CreateNotice("PT7 notice", "Notice body", false)).id();
        long postId = qna.createPost(TEACHER, LESSON_A, new CreatePost("PT7 post", "Post body")).id();
        long commentId = qna.comment(TEACHER, postId, new CreateComment("Existing comment")).comments().getFirst().id();

        MockHttpSession admin = login(ADMIN);
        MockHttpSession student = login(STUDENT);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM session_participants WHERE user_id = ?",
                Integer.class, ADMIN)).isZero();
        String lesson = "/api/sessions/" + LESSON_A;
        String material = "/api/materials/" + materialId;
        String postPath = "/api/posts/" + postId;
        String postBody = "{\"title\":\"PT7 new entry\",\"body\":\"Synthetic body\"}";
        String noticeBody = "{\"title\":\"PT7 new notice\",\"body\":\"Synthetic body\",\"alert\":false}";
        var upload = new MockMultipartFile("file", "forbidden.txt", "text/plain", ORIGINAL);

        assertDenied(admin, get(lesson + "/materials"));
        assertDenied(admin, get(lesson + "/materials/reusable"));
        assertDenied(admin, get(material + "/file"));
        assertDenied(admin, multipart(lesson + "/materials").file(upload));
        assertDenied(admin, post(lesson + "/materials/reuse/" + materialId));
        assertDenied(admin, post(material + "/index"));
        assertDenied(admin, delete(material));
        mvc.perform(withCsrf(chatRequest(LESSON_A, "Find the PT7 lesson material"), admin))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.status").value(404))
                .andExpect(request().asyncNotStarted());
        verifyNoInteractions(chatAi);

        assertDenied(admin, get(lesson + "/notices"));
        assertDenied(admin, post(lesson + "/notices").contentType(MediaType.APPLICATION_JSON).content(noticeBody));
        assertDenied(admin, delete("/api/notices/" + noticeId));

        assertDenied(admin, get(lesson + "/posts"));
        assertDenied(admin, get(postPath));
        assertDenied(admin, post(lesson + "/posts").contentType(MediaType.APPLICATION_JSON).content(postBody));
        assertDenied(admin, post(postPath + "/comments").contentType(MediaType.APPLICATION_JSON)
                .content("{\"body\":\"PT7 new comment\"}"));
        assertDenied(admin, delete(postPath));
        assertDenied(admin, delete("/api/comments/" + commentId));

        mvc.perform(get(material + "/file").session(student)).andExpect(status().isOk());
        mvc.perform(get(lesson + "/notices").session(student))
                .andExpect(status().isOk()).andExpect(jsonPath("$[?(@.id == " + noticeId + ")]").isNotEmpty());
        mvc.perform(get(postPath).session(student))
                .andExpect(status().isOk()).andExpect(jsonPath("$.comments[?(@.id == " + commentId + ")]").isNotEmpty());

        String adminList = "/api/admin/content";
        String moderateMaterial = adminList + "/MATERIAL/" + materialId;
        String hide = "{\"hidden\":true,\"version\":0,\"reason\":\"PT7 isolated moderation\"}";
        mvc.perform(get(adminList).param("kind", "MATERIAL").session(admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[?(@.id == " + materialId + ")]").isNotEmpty());
        mvc.perform(get(adminList).param("kind", "POST").session(admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$.items[?(@.id == " + postId + ")]").isNotEmpty());
        mvc.perform(withCsrf(put(moderateMaterial).contentType(MediaType.APPLICATION_JSON).content(hide), student))
                .andExpect(status().isForbidden());
        mvc.perform(withCsrf(put(moderateMaterial).contentType(MediaType.APPLICATION_JSON).content(hide), admin))
                .andExpect(status().isNoContent());
        mvc.perform(get(moderateMaterial + "/history").session(admin))
                .andExpect(status().isOk()).andExpect(jsonPath("$[0].reason").value("PT7 isolated moderation"));
        mvc.perform(get(material + "/file").session(student)).andExpect(status().isNotFound());
        assertThat(objects.get(key(materialId))).isEqualTo(ORIGINAL);
    }

    @Test
    void restoringTheSamePdfPublishesItsPageInChatOnlyAfterReindex() throws Exception {
        String filename = "pt7-restored-lesson.pdf";
        String sentence = "PT7 unique evidence for the recovered lesson.";
        byte[] pdf = onePagePdf(sentence);
        byte[] otherPdf = onePagePdf("PT7 evidence in another lesson.");
        long materialId = service.upload(TEACHER, LESSON_A,
                new MockMultipartFile("file", filename, "application/pdf", pdf), false).id();
        long otherId = service.upload(TEACHER, LESSON_B,
                new MockMultipartFile("file", "pt7-other-lesson.pdf", "application/pdf", otherPdf), false).id();
        String storageKey = key(materialId);
        byte[] backup = objects.get(storageKey);
        assertThat(backup).isEqualTo(pdf);
        assertThat(key(otherId)).isNotEqualTo(storageKey);
        doReturn(new AiClient.EmbedResponse(MODEL, List.of(VECTOR))).when(chatAi).embedWithModel(anyList());
        doAnswer(call -> {
            Consumer<String> delta = call.getArgument(2);
            delta.accept("PT7 synthetic answer");
            return null;
        }).when(chatAi).chatStream(anyString(), anyList(), any());

        MockHttpSession student = login(STUDENT);
        MaterialIndexWorker indexer = worker();
        indexer.indexPending();
        assertThat(search(LESSON_A)).containsExactly(sentence);
        assertThat(chat(student, LESSON_A)).contains(filename + " p.1");

        S3.files.remove(storageKey);
        assertThat(list(LESSON_A)).contains("original\t" + materialId + "\tMISSING");
        assertThat(MaterialOpsCommand.execute(reconciliation, "mark-missing", materialId, System.out)).isZero();
        assertThat(search(LESSON_A)).isEmpty();
        assertThat(chat(student, LESSON_A)).doesNotContain("event:sources", filename);

        objects.put(storageKey, backup);
        assertThat(MaterialOpsCommand.execute(reconciliation, "restore", materialId, System.out)).isZero();
        assertThat(materials.findById(materialId).orElseThrow().getStatus()).isEqualTo(Status.PROCESSING);
        assertThat(chat(student, LESSON_A)).doesNotContain("event:sources", filename);

        indexer.indexPending();
        assertThat(materials.findById(materialId).orElseThrow().getStatus()).isEqualTo(Status.DONE);
        assertThat(key(materialId)).isEqualTo(storageKey);
        assertThat(service.downloadData(service.download(TEACHER, materialId))).isEqualTo(pdf);
        assertThat(search(LESSON_A)).containsExactly(sentence);
        assertThat(chat(student, LESSON_A)).contains("event:sources", filename + " p.1")
                .doesNotContain("pt7-other-lesson.pdf");
        assertThat(chat(student, LESSON_B)).contains("pt7-other-lesson.pdf p.1").doesNotContain(filename);
    }

    private MockHttpSession login(long userId) {
        var principal = SocialOAuth2UserService.principalOf(users.findById(userId).orElseThrow());
        var authentication = UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities());
        var session = new MockHttpSession();
        session.setAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY,
                new SecurityContextImpl(authentication));
        return session;
    }

    private RequestBuilder withCsrf(AbstractMockHttpServletRequestBuilder<?> requestBuilder, MockHttpSession login)
            throws Exception {
        var token = mvc.perform(get("/api/auth/csrf").session(login)).andExpect(status().isOk())
                .andReturn().getResponse().getCookie("XSRF-TOKEN");
        assertThat(token).isNotNull();
        return requestBuilder.session(login).cookie(token).header("X-XSRF-TOKEN", token.getValue());
    }

    private void assertDenied(MockHttpSession login, AbstractMockHttpServletRequestBuilder<?> requestBuilder)
            throws Exception {
        mvc.perform(withCsrf(requestBuilder, login))
                .andExpect(result -> assertThat(result.getResponse().getStatus())
                        .as("%s %s", result.getRequest().getMethod(), result.getRequest().getRequestURI())
                        .isEqualTo(HttpStatus.NOT_FOUND.value()))
                .andExpect(jsonPath("$.status").value(404));
    }

    private static MockHttpServletRequestBuilder chatRequest(long lessonId, String question) {
        return post("/api/tutor/chat").accept(MediaType.TEXT_EVENT_STREAM).contentType(MediaType.APPLICATION_JSON)
                .content("""
                        {"topic":"math","sessionId":%d,"messages":[{"role":"user","content":"%s"}]}
                        """.formatted(lessonId, question));
    }

    private String chat(MockHttpSession student, long lessonId) throws Exception {
        var started = mvc.perform(withCsrf(chatRequest(lessonId, "Find PT7 evidence"), student))
                .andExpect(request().asyncStarted()).andReturn();
        started.getAsyncResult(10000);
        var result = mvc.perform(asyncDispatch(started)).andExpect(status().isOk()).andReturn()
                .getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(result).contains("event:done", "PT7 synthetic answer");
        return result;
    }

    private static byte[] onePagePdf(String sentence) throws IOException {
        try (var document = new PDDocument(); var bytes = new ByteArrayOutputStream()) {
            var page = new PDPage();
            document.addPage(page);
            try (var text = new PDPageContentStream(document, page)) {
                text.beginText();
                text.setFont(new PDType1Font(Standard14Fonts.FontName.HELVETICA), 12);
                text.newLineAtOffset(40, 700);
                text.showText(sentence);
                text.endText();
            }
            document.save(bytes);
            return bytes.toByteArray();
        }
    }

    private List<String> search(long session) {
        return rag.findNearest(session, MODEL, AiClient.pgVector(VECTOR), 10).stream()
                .map(hit -> hit.content()).toList();
    }

    private MaterialIndexWorker worker() {
        var ai = mock(AiClient.class);
        doReturn(new AiClient.EmbedResponse(MODEL, List.of(VECTOR))).when(ai).embedWithModel(anyList());
        AiSlots slots = new AiSlots(1, Duration.ofSeconds(1));
        return new MaterialIndexWorker(materials, objects, extractor, new MaterialPageOcr(ai, slots, false, 40, 200, 1400),
                ai, slots, jdbc, transactions, events, event -> { }, Chunker.CHAR_V1);
    }

    private long upload(long session) {
        return service.upload(TEACHER, session, new MockMultipartFile("file", "fixture.txt", "text/plain", ORIGINAL),
                false).id();
    }

    private String key(long id) {
        return jdbc.queryForObject("SELECT storage_key FROM materials WHERE id = ?", String.class, id);
    }

    private int referenceCount(String key) {
        return jdbc.queryForObject("SELECT count(*) FROM materials WHERE storage_key = ?", Integer.class, key);
    }

    private String list(long session) {
        var buffer = new ByteArrayOutputStream();
        try (var out = new PrintStream(buffer, true, StandardCharsets.UTF_8)) {
            assertThat(MaterialOpsCommand.execute(reconciliation, "list", session, out)).isZero();
        }
        return buffer.toString(StandardCharsets.UTF_8);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("Timed out waiting for the test transaction");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }

    private static float[] unitVector() {
        float[] vector = new float[1024];
        vector[0] = 1;
        return vector;
    }

    private static final class S3Fixture {
        private final HttpServer server;
        private final Map<String, byte[]> files = new ConcurrentHashMap<>();
        private final Map<String, Integer> headFailures = new ConcurrentHashMap<>();
        private final AtomicInteger deletes = new AtomicInteger();
        private volatile boolean rejectDelete;
        private volatile boolean rejectBucket;
        private volatile boolean loseDeleteResponse;
        private volatile String stalledHead;

        private S3Fixture() {
            try {
                server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
                server.createContext("/" + BUCKET, this::handle);
                server.start();
            } catch (IOException ex) {
                throw new IllegalStateException(ex);
            }
        }

        private URI endpoint() {
            return URI.create("http://127.0.0.1:" + server.getAddress().getPort());
        }

        private void handle(HttpExchange request) throws IOException {
            try (request) {
                String path = request.getRequestURI().getPath().substring(("/" + BUCKET).length());
                if (path.length() <= 1) {
                    request.sendResponseHeaders(rejectBucket ? 404 : 200, -1);
                    return;
                }
                String key = path.substring(1);
                byte[] file = files.get(key);
                switch (request.getRequestMethod()) {
                    case "PUT" -> {
                        files.put(key, request.getRequestBody().readAllBytes());
                        request.getResponseHeaders().set("ETag", "\"pt107-fixture\"");
                        request.sendResponseHeaders(200, -1);
                    }
                    case "HEAD" -> {
                        if (key.equals(stalledHead)) {
                            try {
                                Thread.sleep(Duration.ofMillis(2_500));
                            } catch (InterruptedException ex) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        request.sendResponseHeaders(headFailures.getOrDefault(key, file == null ? 404 : 200), -1);
                    }
                    case "GET" -> {
                        if (file == null) {
                            error(request, 404, "NoSuchKey");
                        } else {
                            request.sendResponseHeaders(200, file.length);
                            request.getResponseBody().write(file);
                        }
                    }
                    case "DELETE" -> {
                        deletes.incrementAndGet();
                        if (rejectDelete) {
                            error(request, 503, "SlowDown");
                        } else {
                            files.remove(key);
                            if (loseDeleteResponse) {
                                error(request, 503, "SlowDown");
                            } else {
                                request.sendResponseHeaders(204, -1);
                            }
                        }
                    }
                    default -> request.sendResponseHeaders(405, -1);
                }
            }
        }

        private static void error(HttpExchange request, int status, String code) throws IOException {
            byte[] body = ("<Error><Code>" + code + "</Code></Error>").getBytes(StandardCharsets.UTF_8);
            request.getResponseHeaders().set("Content-Type", "application/xml");
            request.sendResponseHeaders(status, body.length);
            request.getResponseBody().write(body);
        }
    }
}
