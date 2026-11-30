package com.my.tutipal_back.learning.conversation.repository;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import com.my.tutipal_back.common.exception.ApiException;
import com.my.tutipal_back.learning.conversation.service.ConversationService;
import com.my.tutipal_back.sessions.service.StudySessionService;

/**
 * PT-150 against a disposable PostgreSQL (Gradle task conversationDbTest only, same env as
 * ConversationRetentionPostgresTest). The commit decides: a stop noticed while savePair waits for the conversation
 * row lock rolls back (0 rows), one after the commit keeps the pair and the same key replays it. Every lock-wait
 * case first confirms in pg_stat_activity that the save really is blocked on the lock, so a sequential pass cannot
 * count as a race.
 */
class ConversationCancelSavePostgresTest {

    private static final long STUDENT = 9201L;
    private static final long OTHER = 9202L;
    private static final Instant NOW = Instant.now().truncatedTo(ChronoUnit.SECONDS);
    private static final String LOCK_SQL = "SELECT id FROM ai_conversations WHERE id = ? FOR UPDATE";

    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static TransactionTemplate tx;
    private static ExecutorService pool;

    private JdbcConversationStore store;
    private ConversationService conversations;
    private long conversationId;

    @BeforeAll
    static void prepareDisposableDatabase() {
        String url = System.getenv("CONVERSATION_TEST_DB_URL");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/tutipal_conversation_e2e")
                || !"disposable".equals(System.getenv("CONVERSATION_TEST_DB_ALLOW_RESET"))) {
            throw new IllegalStateException("Provide an explicit loopback tutipal_conversation_e2e disposable database");
        }
        String password = System.getenv("CONVERSATION_TEST_DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Missing disposable DB password");
        }
        dataSource = new DriverManagerDataSource(url, "tutipal_conversation_e2e", password);
        Flyway.configure().dataSource(dataSource).cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).load().migrate();
        jdbc = new JdbcTemplate(dataSource);
        tx = new TransactionTemplate(new DataSourceTransactionManager(dataSource));
        pool = Executors.newFixedThreadPool(2);
    }

    @AfterAll
    static void stopPool() {
        if (pool != null) {
            pool.shutdownNow();
        }
    }

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM ai_conversations");
        for (long id : new long[] {STUDENT, OTHER}) {
            jdbc.update("INSERT INTO users(id,created_at,updated_at,name,provider,provider_id,role)"
                    + " VALUES (?,now(),now(),'synthetic','dev',?,'USER') ON CONFLICT DO NOTHING", id, "pt150-" + id);
        }
        store = new JdbcConversationStore(jdbc);
        conversations = new ConversationService(store, mock(StudySessionService.class),
                Clock.fixed(NOW, ZoneOffset.UTC));
        conversationId = store.insertConversation(STUDENT, null, "java", NOW).id();
    }

    @Test
    void stopWhileWaitingForTheLockSavesNothingAndTheNextTurnStillSaves() throws Exception {
        AtomicBoolean gone = new AtomicBoolean(false);
        RuntimeException stopped = new IllegalStateException("client gone");
        UUID key = UUID.randomUUID();

        Future<?> save = whileLocked(() -> gone.set(true), () -> conversations.savePair(STUDENT, conversationId,
                "질문", "답", key, () -> {
                    if (gone.get()) {
                        throw stopped;
                    }
                }));

        assertThatThrownBy(save::get).isInstanceOf(ExecutionException.class).hasCause(stopped);
        assertThat(messages()).isZero();
        assertThat(messageCount()).isZero();

        // the stopped turn left nothing behind: resending the same key runs (and saves) as a new turn
        ConversationStore.SavedPair retried = inTx(() -> conversations.savePair(STUDENT, conversationId, "질문", "답",
                key, () -> { }));
        assertThat(messages()).isEqualTo(2);
        assertThat(messageCount()).isEqualTo(2);
        assertThat(retried.user().content()).isEqualTo("질문");
    }

    @Test
    void stillConnectedWhileWaitingForTheLockIsSaved() throws Exception {
        Future<?> save = whileLocked(() -> { }, () -> conversations.savePair(STUDENT, conversationId, "질문", "답",
                UUID.randomUUID(), () -> { }));

        save.get(10, TimeUnit.SECONDS);
        assertThat(messages()).isEqualTo(2);
        assertThat(messageCount()).isEqualTo(2);
    }

    @Test
    void stopAfterTheCommitKeepsThePairAndTheSameKeyReplaysIt() {
        UUID key = UUID.randomUUID();
        ConversationStore.SavedPair saved = inTx(() -> conversations.savePair(STUDENT, conversationId, "질문", "답",
                key, () -> { }));
        // the screen stops now (or the saved event is lost): the committed pair stays

        ConversationStore.SavedPair again = inTx(() -> conversations.savePair(STUDENT, conversationId, "질문",
                "다른 답", key, () -> {
                    throw new IllegalStateException("client gone");
                }));

        assertThat(again.user().id()).isEqualTo(saved.user().id());
        assertThat(again.assistant().id()).isEqualTo(saved.assistant().id());
        assertThat(again.assistant().content()).isEqualTo("답");
        assertThat(conversations.findSaved(STUDENT, conversationId, key, "질문")).get()
                .extracting(pair -> pair.assistant().id()).isEqualTo(saved.assistant().id());
        assertThat(messages()).isEqualTo(2);
    }

    @Test
    void deleteWhileWaitingForTheLockIsGoneAndSavesNothing() throws Exception {
        Future<?> save = whileLocked(
                () -> jdbc.update("UPDATE ai_conversations SET deleted_at = now() WHERE id = ?", conversationId),
                () -> conversations.savePair(STUDENT, conversationId, "질문", "답", UUID.randomUUID(), () -> { }));

        assertThatThrownBy(save::get).isInstanceOf(ExecutionException.class).cause()
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.GONE));
        assertThat(messages()).isZero();
    }

    @Test
    void someoneElsesConversationIsGoneAndSavesNothing() {
        assertThatThrownBy(() -> inTx(() -> conversations.savePair(OTHER, conversationId, "질문", "답",
                UUID.randomUUID(), () -> { })))
                .isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.getStatus()).isEqualTo(HttpStatus.GONE));
        assertThat(messages()).isZero();
    }

    /**
     * Holds the conversation row lock in another transaction, starts {@code save} in its own transaction, waits
     * until PostgreSQL reports it blocked on that lock, runs {@code beforeRelease} inside the holding transaction,
     * then commits it. Returns the save's future.
     */
    private Future<?> whileLocked(Runnable beforeRelease, Supplier<?> save) throws Exception {
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Future<?> holder = pool.submit(() -> tx.executeWithoutResult(status -> {
            jdbc.queryForObject(LOCK_SQL, Long.class, conversationId);
            locked.countDown();
            try {
                if (!release.await(20, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("release not signalled");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            beforeRelease.run();
        }));
        try {
            assertThat(locked.await(10, TimeUnit.SECONDS)).isTrue();
            Future<?> saving = pool.submit(() -> inTx(save::get));
            awaitBlockedSave();
            return saving;
        } finally {
            release.countDown();
            holder.get(20, TimeUnit.SECONDS);
        }
    }

    private static void awaitBlockedSave() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            Long waiting = jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE datname = current_database()"
                    + " AND pid <> pg_backend_pid() AND wait_event_type = 'Lock' AND query LIKE '%FROM ai_conversations WHERE id = % AND user_id = % FOR UPDATE%'",
                    Long.class);
            if (waiting != null && waiting > 0) {
                return;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("savePair never blocked on the conversation row lock");
    }

    private static <T> T inTx(Supplier<T> work) {
        return tx.execute(status -> work.get());
    }

    private long messages() {
        Long n = jdbc.queryForObject("SELECT count(*) FROM ai_conversation_messages WHERE conversation_id = ?",
                Long.class, conversationId);
        return n == null ? 0 : n;
    }

    private int messageCount() {
        Integer n = jdbc.queryForObject("SELECT message_count FROM ai_conversations WHERE id = ?", Integer.class,
                conversationId);
        return n == null ? 0 : n;
    }
}
