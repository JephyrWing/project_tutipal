package com.my.tutipal_back.learning.quiz.predraft;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import com.my.tutipal_back.learning.quiz.predraft.QuizPredraftStore.Claim;
import com.my.tutipal_back.learning.quiz.predraft.QuizPredraftStore.RunStatus;

/**
 * PT-138 V35 and QuizPredraftStore SQL against a disposable PostgreSQL: dedicated Gradle task predraftDbTest only
 * (excluded from test). PREDRAFT_TEST_DB_URL=jdbc:postgresql://127.0.0.1:PORT/tutipal_predraft_e2e,
 * PREDRAFT_TEST_DB_ALLOW_RESET=disposable, PREDRAFT_TEST_DB_PASSWORD (user tutipal_predraft_e2e). Flyway clean first;
 * missing env fails instead of skipping. Checks the claim conditions (toggle, indexed materials, cancelled/ended/started
 * rooms, window), exactly-once per material set under concurrency, the scan query, chunk sampling and the V35 constraints.
 */
class QuizPredraftStorePostgresTest {

    private static final long TEACHER = 9401L;
    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private static final Instant UNTIL = NOW.plus(Duration.ofHours(24));
    private static final AtomicInteger CODES = new AtomicInteger();

    private static JdbcTemplate jdbc;
    private static DriverManagerDataSource dataSource;
    private static long org;
    private QuizPredraftStore store;

    @BeforeAll
    static void prepareDisposableDatabase() {
        String url = System.getenv("PREDRAFT_TEST_DB_URL");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/tutipal_predraft_e2e")
                || !"disposable".equals(System.getenv("PREDRAFT_TEST_DB_ALLOW_RESET"))) {
            throw new IllegalStateException("Provide an explicit loopback tutipal_predraft_e2e disposable database");
        }
        String password = System.getenv("PREDRAFT_TEST_DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Missing disposable DB password");
        }
        dataSource = new DriverManagerDataSource(url, "tutipal_predraft_e2e", password);
        Flyway.configure().dataSource(dataSource).cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        jdbc.update("INSERT INTO users(id,created_at,updated_at,name,provider,provider_id,role)"
                + " VALUES (?,now(),now(),'synthetic','dev','predraft-teacher','USER')", TEACHER);
        org = jdbc.queryForObject("INSERT INTO organizations(name,time_zone,created_by,created_at,updated_at)"
                + " VALUES ('사전 초안 학원','Asia/Seoul',?,now(),now()) RETURNING id", Long.class, TEACHER);
    }

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM quiz_draft_approvals");
        jdbc.update("DELETE FROM quiz_predraft_runs");
        jdbc.update("DELETE FROM quiz_predraft_settings");
        jdbc.update("DELETE FROM materials");
        jdbc.update("DELETE FROM session_participants");
        jdbc.update("DELETE FROM study_sessions");
        store = new QuizPredraftStore(jdbc);
    }

    private long room(String status, Instant scheduledAt, boolean ended) {
        return jdbc.queryForObject("INSERT INTO study_sessions(created_at,updated_at,title,topic,invite_code,owner_id,"
                + "org_id,scheduled_at,scheduled_end_at,status,ended_at) VALUES (now(),now(),'회차','자바',?,?,?,?,?,?,?)"
                + " RETURNING id", Long.class, "PD" + String.format("%04d", CODES.incrementAndGet()), TEACHER, org,
                utc(scheduledAt), utc(scheduledAt.plus(Duration.ofMinutes(50))), status,
                ended ? utc(NOW) : null);
    }

    private long material(long session, String status, String... chunks) {
        long id = jdbc.queryForObject("INSERT INTO materials(created_at,updated_at,session_id,uploader_id,filename,"
                + "size_bytes,storage_key,status,chunk_count) VALUES (now(),now(),?,?,'a.txt',10,'k',?,?) RETURNING id",
                Long.class, session, TEACHER, status, chunks.length);
        for (String chunk : chunks) {
            jdbc.update("INSERT INTO material_chunks(material_id,session_id,page,content,embedding)"
                    + " VALUES (?,?,1,?,array_fill(0.1::real, ARRAY[1024])::vector)", id, session, chunk);
        }
        return id;
    }

    private static java.time.OffsetDateTime utc(Instant value) {
        return value.atOffset(ZoneOffset.UTC);
    }

    private long upcomingEnabledRoomWithMaterial() {
        long session = room("SCHEDULED", NOW.plus(Duration.ofHours(2)), false);
        store.setEnabled(session, true, TEACHER, NOW);
        material(session, "DONE", "반복문");
        return session;
    }

    @Test
    void claimNeedsTheToggleAndAnIndexedMaterial() {
        long session = room("SCHEDULED", NOW.plus(Duration.ofHours(2)), false);
        material(session, "PROCESSING");
        assertThat(store.claim(session, NOW, UNTIL)).isEmpty();            // toggle off

        store.setEnabled(session, true, TEACHER, NOW);
        assertThat(store.claim(session, NOW, UNTIL)).isEmpty();            // not indexed yet
        assertThat(store.materialSet(session)).isEmpty();
        assertThat(store.dueSessions(NOW, UNTIL, 10)).isEmpty();

        long failed = material(session, "FAILED");
        long hidden = material(session, "DONE", "숨김");
        jdbc.update("UPDATE materials SET hidden_at = now() WHERE id = ?", hidden);
        assertThat(store.claim(session, NOW, UNTIL)).isEmpty();            // failed / hidden do not count
        assertThat(failed).isPositive();

        material(session, "DONE", "반복문");
        assertThat(store.dueSessions(NOW, UNTIL, 10)).containsExactly(session);
        Optional<Claim> claim = store.claim(session, NOW, UNTIL);
        assertThat(claim).get().satisfies(c -> {
            assertThat(c.sessionId()).isEqualTo(session);
            assertThat(c.teacherId()).isEqualTo(TEACHER);
        });

        store.setEnabled(session, false, TEACHER, NOW);
        assertThat(store.enabled(session)).isFalse();
    }

    @Test
    void cancelledEndedStartedAndFarRoomsAreSkipped() {
        List<Long> skipped = List.of(
                room("CANCELLED", NOW.plus(Duration.ofHours(2)), true),
                room("ENDED", NOW.plus(Duration.ofHours(2)), true),
                room("OPEN", NOW.minus(Duration.ofMinutes(5)), false),           // already started
                room("SCHEDULED", NOW.plus(Duration.ofDays(3)), false));         // outside the 24h window
        for (long session : skipped) {
            store.setEnabled(session, true, TEACHER, NOW);
            material(session, "DONE", "x");
            assertThat(store.claim(session, NOW, UNTIL)).as("session %d", session).isEmpty();
        }
        // a personal room (no org) with the setting row inserted directly
        long personal = jdbc.queryForObject("INSERT INTO study_sessions(created_at,updated_at,title,topic,invite_code,"
                + "owner_id) VALUES (now(),now(),'개인','자바','PDPERS',?) RETURNING id", Long.class, TEACHER);
        store.setEnabled(personal, true, TEACHER, NOW);
        material(personal, "DONE", "x");
        assertThat(store.claim(personal, NOW, UNTIL)).isEmpty();
        assertThat(store.dueSessions(NOW, UNTIL, 10)).isEmpty();

        // an OPEN room that has not started yet (opened 10 minutes early) still counts
        long openEarly = room("OPEN", NOW.plus(Duration.ofMinutes(8)), false);
        store.setEnabled(openEarly, true, TEACHER, NOW);
        material(openEarly, "DONE", "x");
        assertThat(store.claim(openEarly, NOW, UNTIL)).isPresent();
    }

    @Test
    void sameMaterialSetIsClaimedOnceEvenConcurrentlyAndANewMaterialMakesANewSet() throws Exception {
        long session = upcomingEnabledRoomWithMaterial();
        int threads = 8;
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        int won = 0;
        try {
            List<Future<Optional<Claim>>> results = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                results.add(pool.submit(() -> {
                    start.await();
                    return new QuizPredraftStore(new JdbcTemplate(dataSource)).claim(session, NOW, UNTIL);
                }));
            }
            start.countDown();
            for (Future<Optional<Claim>> result : results) {
                won += result.get().isPresent() ? 1 : 0;
            }
        } finally {
            pool.shutdownNow();
        }
        assertThat(won).isEqualTo(1);
        assertThat(store.claim(session, NOW, UNTIL)).isEmpty();             // retry after it finished/failed
        assertThat(store.dueSessions(NOW, UNTIL, 10)).isEmpty();

        material(session, "DONE", "배열");
        assertThat(store.dueSessions(NOW, UNTIL, 10)).containsExactly(session);
        assertThat(store.claim(session, NOW, UNTIL)).isPresent();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM quiz_predraft_runs WHERE session_id = ?", Long.class,
                session)).isEqualTo(2L);
        String both = store.materialSet(session).orElseThrow().key();
        assertThat(store.runFor(session, both)).isPresent();

        // hiding the new material brings the first set back: its earlier run is found again, nothing re-runs
        jdbc.update("UPDATE materials SET hidden_at = now() WHERE session_id = ? AND id = (SELECT max(id) FROM"
                + " materials WHERE session_id = ?)", session, session);
        String first = store.materialSet(session).orElseThrow().key();
        assertThat(first).isNotEqualTo(both);
        assertThat(store.runFor(session, first)).isPresent();
        assertThat(store.claim(session, NOW, UNTIL)).isEmpty();
    }

    @Test
    void finishFailStaleAndRunFor() {
        long session = upcomingEnabledRoomWithMaterial();
        Claim claim = store.claim(session, NOW.minus(Duration.ofHours(1)), UNTIL).orElseThrow();
        assertThat(store.runFor(session, store.materialSet(session).orElseThrow().key())).get().satisfies(r -> assertThat(r.status()).isEqualTo(RunStatus.RUNNING));

        assertThat(store.failStale(NOW.minus(Duration.ofMinutes(30)), "멈춤", NOW)).isEqualTo(1);
        assertThat(store.finish(claim.runId(), RunStatus.READY, 3, null, NOW)).isFalse(); // stale stays FAILED
        assertThat(store.runFor(session, store.materialSet(session).orElseThrow().key())).get().satisfies(r -> {
            assertThat(r.status()).isEqualTo(RunStatus.FAILED);
            assertThat(r.reason()).isEqualTo("멈춤");
            assertThat(r.finishedAt()).isEqualTo(NOW);
        });
    }

    @Test
    void sampleChunksSpreadsOverTheClaimedMaterialsOnly() {
        long session = room("SCHEDULED", NOW.plus(Duration.ofHours(2)), false);
        store.setEnabled(session, true, TEACHER, NOW);
        material(session, "DONE", "c0", "c1", "c2");
        material(session, "DONE", "c3", "c4", "c5");
        long hidden = material(session, "DONE", "hidden");
        jdbc.update("UPDATE materials SET hidden_at = now() WHERE id = ?", hidden);
        long run = store.claim(session, NOW, UNTIL).orElseThrow().runId();

        // indexed after the claim: belongs to the next material set, not to this run
        material(session, "DONE", "late0", "late1");

        assertThat(store.sampleChunks(run, 3)).containsExactly("c1", "c3", "c5");
        assertThat(store.sampleChunks(run, 10)).containsExactly("c0", "c1", "c2", "c3", "c4", "c5");
        assertThat(jdbc.queryForObject("SELECT material_count FROM quiz_predraft_runs WHERE id = ?", Integer.class,
                run)).isEqualTo(2);
    }

    @Test
    void predraftRowsNeedContentAndRoomDeletionCascades() {
        long session = upcomingEnabledRoomWithMaterial();
        Claim claim = store.claim(session, NOW, UNTIL).orElseThrow();
        assertThatThrownBy(() -> jdbc.update("INSERT INTO quiz_draft_approvals(session_id,teacher_id,predraft_run_id)"
                + " VALUES (?,?,?)", session, TEACHER, claim.runId())).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("INSERT INTO quiz_draft_approvals(session_id,teacher_id,predraft_run_id,draft_type,draft_question,"
                + "draft_choices,draft_answer_index) VALUES (?,?,?,'CHOICE','Q',ARRAY['a','b'],0)",
                session, TEACHER, claim.runId());

        jdbc.update("DELETE FROM quiz_draft_approvals WHERE session_id = ?", session);
        jdbc.update("DELETE FROM materials WHERE session_id = ?", session);
        jdbc.update("DELETE FROM session_participants WHERE session_id = ?", session);
        jdbc.update("DELETE FROM study_sessions WHERE id = ?", session);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM quiz_predraft_runs", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM quiz_predraft_settings", Long.class)).isZero();
    }
}
