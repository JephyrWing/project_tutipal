package com.my.tutipal_back.seed;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * PT-56 demo seed (infra/seed/demo-seed.sql, demo-seed-reset.sql) against a disposable PostgreSQL: dedicated Gradle
 * task seedDbTest only (excluded from test). Loopback tutipal_seed_e2e database, Flyway clean + migrate before each
 * test; missing env fails instead of skipping. The SQL files run through the container's own psql
 * (docker exec, ON_ERROR_STOP, same PGOPTIONS as seed-demo.ps1), so psql-level behaviour is what is checked.
 * Covers: fresh load, re-run (row counts unchanged), existing dev accounts keep name and role (no ADMIN promotion),
 * reset then reload (only seeded rooms, other data untouched), reset refusing materials, rollback of a failing seed
 * or reset, -Reset as one transaction (a failing reload keeps the old rooms), files run on their own (psql -f),
 * the local-target guard, and FK drift (a new non-cascading FK to room data must be added to the reset).
 */
class DemoSeedPostgresTest {

    private static final String DB = "tutipal_seed_e2e";
    private static final Path SEED = Path.of("..", "infra", "seed", "demo-seed.sql");
    private static final Path RESET = Path.of("..", "infra", "seed", "demo-seed-reset.sql");
    private static final String LOCAL_TARGET = "PGOPTIONS=-ctutipal.seed_target=local";
    private static final List<String> COUNTED_TABLES = List.of("users", "study_sessions", "session_participants",
            "quizzes", "quiz_answers", "session_concepts", "quiz_concepts", "chat_questions", "help_requests",
            "notices", "posts", "comments");

    private static DriverManagerDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static String container;

    @BeforeAll
    static void prepareDisposableDatabase() throws Exception {
        String url = System.getenv("SEED_TEST_DB_URL");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/" + DB)
                || !"disposable".equals(System.getenv("SEED_TEST_DB_ALLOW_RESET"))) {
            throw new IllegalStateException("Provide an explicit loopback " + DB + " disposable database");
        }
        String password = System.getenv("SEED_TEST_DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Missing disposable DB password");
        }
        container = System.getenv("SEED_TEST_DB_CONTAINER");
        if (container == null || !container.matches("tutipal-seed-[A-Za-z0-9_-]+")) {
            throw new IllegalStateException("Provide the disposable container name (tutipal-seed-*) for psql");
        }
        if (!Files.exists(SEED) || !Files.exists(RESET)) {
            throw new IllegalStateException("Run from tutipal_back: seed files not found at " + SEED.toAbsolutePath());
        }
        dataSource = new DriverManagerDataSource(url, DB, password);
        jdbc = new JdbcTemplate(dataSource);
        docker("cp", SEED.toString(), container + ":/tmp/demo-seed.sql");
        docker("cp", RESET.toString(), container + ":/tmp/demo-seed-reset.sql");
    }

    @BeforeEach
    void freshSchema() {
        Flyway.configure().dataSource(dataSource).cleanDisabled(false).load().clean();
        Flyway.configure().dataSource(dataSource).load().migrate();
    }

    @Test
    void freshLoadCreatesTheDemoData() {
        assertThat(psql(true, "/tmp/demo-seed.sql").exit).isZero();

        Map<String, Long> counts = counts();
        assertThat(counts).containsEntry("users", 9L).containsEntry("study_sessions", 3L)
                .containsEntry("session_participants", 14L).containsEntry("quizzes", 7L)
                .containsEntry("quiz_answers", 23L).containsEntry("session_concepts", 3L)
                .containsEntry("quiz_concepts", 4L).containsEntry("chat_questions", 9L)
                .containsEntry("help_requests", 2L).containsEntry("notices", 3L).containsEntry("posts", 4L)
                .containsEntry("comments", 5L);
        assertThat(account("dev-1")).isEqualTo("김선생/USER");
        assertThat(account("dev-9")).isEqualTo("운영 관리자/ADMIN");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE role = 'ADMIN'", Long.class)).isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_sessions WHERE invite_code = 'DEMMTH'"
                + " AND ended_at IS NOT NULL", Long.class)).isEqualTo(1L);
    }

    @Test
    void rerunKeepsEveryRowCount() {
        assertThat(psql(true, "/tmp/demo-seed.sql").exit).isZero();
        Map<String, Long> first = counts();

        Psql again = psql(true, "/tmp/demo-seed.sql");

        assertThat(again.exit).isZero();
        assertThat(counts()).isEqualTo(first);
        assertThat(again.output).contains("DEMJAV", "DEMENG", "DEMMTH");
    }

    @Test
    void existingDevAccountsKeepTheirNameAndRole() {
        user("dev", "dev-1", "개발 사용자", "USER");
        user("dev", "dev-3", "내가 바꾼 이름", "ADMIN");
        user("dev", "dev-9", "개발 사용자 9", "USER");

        Psql result = psql(true, "/tmp/demo-seed.sql");

        assertThat(result.exit).isZero();
        assertThat(account("dev-1")).isEqualTo("개발 사용자/USER");
        assertThat(account("dev-3")).isEqualTo("내가 바꾼 이름/ADMIN");
        assertThat(account("dev-9")).as("an existing dev-9 is never promoted").isEqualTo("개발 사용자 9/USER");
        assertThat(account("dev-2")).isEqualTo("이선생/USER");
        assertThat(result.output).contains("dev-9", "USER", "dev-1", "개발 사용자");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users WHERE role = 'ADMIN'", Long.class)).isEqualTo(1L);
    }

    @Test
    void resetThenReloadRestoresOnlyTheSeededRooms() {
        long outsider = user("google", "g-1", "실제 사용자", "USER");
        // a room with a demo invite code but a different owner is not a seeded room
        long foreignRoom = room("DEMENG", outsider);
        assertThat(psql(true, "/tmp/demo-seed.sql").exit).isZero();
        long devOne = jdbc.queryForObject("SELECT id FROM users WHERE provider_id = 'dev-1'", Long.class);
        long otherRoom = room("OTHER1", devOne);
        long otherQuiz = jdbc.queryForObject("INSERT INTO quizzes (created_at, updated_at, session_id, type, question,"
                + " model_answer, closes_at) VALUES (now(), now(), ?, 'TEXT', 'q', 'a', now()) RETURNING id", Long.class,
                otherRoom);
        jdbc.update("INSERT INTO quiz_answers (created_at, updated_at, quiz_id, user_id, text) VALUES (now(), now(), ?, ?, 't')",
                otherQuiz, outsider);
        jdbc.update("INSERT INTO notices (created_at, updated_at, session_id, author_id, title, body)"
                + " VALUES (now(), now(), ?, ?, 'keep', 'keep')", otherRoom, devOne);
        long java = jdbc.queryForObject("SELECT id FROM study_sessions WHERE invite_code = 'DEMJAV'", Long.class);
        // rows users add during a rehearsal, in tables the seed itself does not fill
        long help = jdbc.queryForObject("SELECT id FROM help_requests WHERE session_id = ? AND status = 'DONE'",
                Long.class, java);
        jdbc.update("INSERT INTO help_chat_messages (help_id, sequence, sender_id, client_message_id, message_text, created_at)"
                + " SELECT ?, 1, user_id, gen_random_uuid(), 'hi', now() FROM help_requests WHERE id = ?", help, help);
        jdbc.update("INSERT INTO quiz_draft_approvals (session_id, teacher_id) VALUES (?, ?)", java, devOne);
        jdbc.update("INSERT INTO content_moderation_actions (kind, content_id, session_id, actor_id, version, hidden,"
                + " reason, created_at) VALUES ('POST', 1, ?, ?, 1, TRUE, 'demo', now())", java, devOne);
        long demoConversation = jdbc.queryForObject(
                "INSERT INTO ai_conversations (user_id, session_id, topic) VALUES (?, ?, 'java') RETURNING id",
                Long.class, devOne, java);
        long otherConversation = jdbc.queryForObject(
                "INSERT INTO ai_conversations (user_id, session_id, topic) VALUES (?, ?, 'java') RETURNING id",
                Long.class, devOne, otherRoom);
        jdbc.update("""
                INSERT INTO chat_questions (session_id, user_id, conversation_id, question_text, created_at)
                VALUES (?, ?, ?, '시연 수업 질문', now()), (?, ?, ?, '다른 수업 질문', now())
                """, java, devOne, demoConversation, otherRoom, devOne, otherConversation);
        // partial loss inside a seeded room: a plain re-run would not refill it
        jdbc.update("DELETE FROM notices WHERE session_id = ?", java);
        long usersBefore = jdbc.queryForObject("SELECT count(*) FROM users", Long.class);

        Psql result = psql(true, "/tmp/demo-seed-reset.sql", "/tmp/demo-seed.sql");

        assertThat(result.exit).as(result.output).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Long.class)).isEqualTo(usersBefore);
        assertThat(jdbc.queryForObject("SELECT owner_id FROM study_sessions WHERE id = ?", Long.class, foreignRoom))
                .isEqualTo(outsider);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM quiz_answers WHERE quiz_id = ?", Long.class, otherQuiz))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notices WHERE session_id = ?", Long.class, otherRoom))
                .isEqualTo(1L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_sessions WHERE invite_code IN ('DEMJAV', 'DEMMTH')",
                Long.class)).isEqualTo(2L);
        long newJava = jdbc.queryForObject("SELECT id FROM study_sessions WHERE invite_code = 'DEMJAV'", Long.class);
        assertThat(newJava).isNotEqualTo(java);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notices WHERE session_id = ?", Long.class, newJava))
                .isEqualTo(2L);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM help_chat_messages", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM quiz_draft_approvals", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM content_moderation_actions", Long.class)).isZero();
        assertThat(jdbc.queryForList("SELECT id FROM ai_conversations", Long.class)).containsExactly(otherConversation);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM chat_questions WHERE session_id = ?", Long.class, java))
                .isZero();
        assertThat(jdbc.queryForList("SELECT conversation_id FROM chat_questions WHERE session_id = ?",
                Long.class, otherRoom)).containsExactly(otherConversation);
        assertThat(result.output).contains("DEMENG");
    }

    @Test
    void resetThenReloadMatchesAFreshLoad() {
        assertThat(psql(true, "/tmp/demo-seed.sql").exit).isZero();
        Map<String, Long> fresh = counts();

        assertThat(psql(true, "/tmp/demo-seed-reset.sql").exit).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_sessions", Long.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM users", Long.class)).isEqualTo(9L);
        assertThat(psql(true, "/tmp/demo-seed.sql").exit).isZero();

        assertThat(counts()).isEqualTo(fresh);
    }

    @Test
    void resetStopsWhenADemoRoomHasMaterials() {
        assertThat(psql(true, "/tmp/demo-seed.sql").exit).isZero();
        jdbc.update("INSERT INTO materials (created_at, updated_at, session_id, uploader_id, filename, size_bytes,"
                + " storage_key, status) SELECT now(), now(), id, owner_id, 'a.pdf', 1, 'k', 'DONE'"
                + " FROM study_sessions WHERE invite_code = 'DEMJAV'");
        Map<String, Long> before = counts();

        Psql result = psql(true, "/tmp/demo-seed-reset.sql");

        assertThat(result.exit).isNotZero();
        assertThat(counts()).isEqualTo(before);
    }

    @Test
    void failingSeedLeavesNothingBehind() {
        // the last room fails after accounts and the first two rooms were inserted in the same transaction
        failOnDemmthInsert();

        Psql result = psql(true, "/tmp/demo-seed.sql");

        assertThat(result.exit).isNotZero();
        assertThat(result.output).contains("injected failure");
        counts().forEach((table, count) -> assertThat(count).as(table).isZero());
    }

    @Test
    void failingReloadAfterResetKeepsTheOldRooms() {
        assertThat(psql(true, "/tmp/demo-seed.sql").exit).isZero();
        Map<String, Long> before = counts();
        long java = jdbc.queryForObject("SELECT id FROM study_sessions WHERE invite_code = 'DEMJAV'", Long.class);
        failOnDemmthInsert();

        // seed-demo.ps1 -Reset: the reset succeeds, then the reload fails in the same transaction
        Psql result = psql(true, "/tmp/demo-seed-reset.sql", "/tmp/demo-seed.sql");

        assertThat(result.exit).isNotZero();
        assertThat(result.output).contains("injected failure");
        assertThat(counts()).isEqualTo(before);
        assertThat(jdbc.queryForObject("SELECT id FROM study_sessions WHERE invite_code = 'DEMJAV'", Long.class))
                .isEqualTo(java);
    }

    @Test
    void standaloneFilesAreTransactionalToo() {
        failOnDemmthInsert();
        Psql failed = psqlStandalone("/tmp/demo-seed.sql");
        assertThat(failed.exit).isNotZero();
        counts().forEach((table, count) -> assertThat(count).as(table).isZero());

        jdbc.execute("DROP TRIGGER fail_demmth ON study_sessions");
        assertThat(psqlStandalone("/tmp/demo-seed.sql").exit).isZero();
        Map<String, Long> loaded = counts();
        assertThat(psqlStandalone("/tmp/demo-seed.sql").exit).isZero();
        assertThat(counts()).isEqualTo(loaded);
        assertThat(psqlStandalone("/tmp/demo-seed-reset.sql").exit).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM study_sessions", Long.class)).isZero();
    }

    private static void failOnDemmthInsert() {
        jdbc.execute("CREATE FUNCTION fail_demmth() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
                + " IF NEW.invite_code = 'DEMMTH' THEN RAISE EXCEPTION 'injected failure'; END IF; RETURN NEW; END $$");
        jdbc.execute("CREATE TRIGGER fail_demmth BEFORE INSERT ON study_sessions FOR EACH ROW EXECUTE FUNCTION fail_demmth()");
    }

    @Test
    void failingResetDeletesNothing() {
        assertThat(psql(true, "/tmp/demo-seed.sql").exit).isZero();
        Map<String, Long> before = counts();
        jdbc.execute("CREATE FUNCTION fail_delete() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN"
                + " RAISE EXCEPTION 'injected failure'; END $$");
        jdbc.execute("CREATE TRIGGER fail_delete BEFORE DELETE ON study_sessions FOR EACH ROW EXECUTE FUNCTION fail_delete()");

        Psql result = psql(true, "/tmp/demo-seed-reset.sql");

        assertThat(result.exit).isNotZero();
        assertThat(result.output).contains("injected failure");
        assertThat(counts()).isEqualTo(before);
    }

    @Test
    void withoutTheLocalTargetNothingChanges() {
        Psql seed = psql(false, "/tmp/demo-seed.sql");
        assertThat(seed.exit).isNotZero();
        assertThat(seed.output).contains("tutipal.seed_target");
        counts().forEach((table, count) -> assertThat(count).as(table).isZero());

        assertThat(psql(true, "/tmp/demo-seed.sql").exit).isZero();
        Map<String, Long> loaded = counts();
        Psql reset = psql(false, "/tmp/demo-seed-reset.sql");
        assertThat(reset.exit).isNotZero();
        assertThat(counts()).isEqualTo(loaded);
    }

    @Test
    void everyNonCascadingForeignKeyToRoomDataIsHandledByTheReset() {
        // FKs without ON DELETE CASCADE pointing at a room or a row inside it. The reset deletes these children
        // first (materials make it stop instead). A new one must be added to demo-seed-reset.sql and to this list.
        List<String> rows = jdbc.queryForList("""
                SELECT c.conrelid::regclass::text || '.' || a.attname || ' -> ' || c.confrelid::regclass::text
                FROM pg_constraint c
                JOIN pg_attribute a ON a.attrelid = c.conrelid AND a.attnum = ANY (c.conkey)
                WHERE c.contype = 'f' AND c.confdeltype <> 'c'
                  AND c.confrelid::regclass::text IN ('study_sessions', 'quizzes', 'help_requests', 'notices',
                      'posts', 'session_participants', 'materials', 'session_concepts', 'ai_conversations')
                """, String.class);

        // V31: content_moderation_actions got a session FK; the draft's sent quiz FK became (sent_quiz_id, session_id).
        assertThat(new TreeSet<>(rows)).isEqualTo(new TreeSet<>(Set.of(
                "chat_questions.conversation_id -> ai_conversations",
                "content_moderation_actions.session_id -> study_sessions",
                "help_requests.session_id -> study_sessions",
                "materials.session_id -> study_sessions",
                "notices.session_id -> study_sessions",
                "posts.session_id -> study_sessions",
                "quiz_answers.quiz_id -> quizzes",
                "quiz_draft_approvals.sent_quiz_id -> quizzes",
                "quiz_draft_approvals.session_id -> quizzes",
                "quiz_draft_approvals.session_id -> study_sessions",
                "quizzes.session_id -> study_sessions",
                "session_participants.session_id -> study_sessions")));
    }

    private static Map<String, Long> counts() {
        Map<String, Long> counts = new LinkedHashMap<>();
        for (String table : COUNTED_TABLES) {
            counts.put(table, jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class));
        }
        return counts;
    }

    private static String account(String providerId) {
        return jdbc.queryForObject("SELECT name || '/' || role FROM users WHERE provider = 'dev' AND provider_id = ?",
                String.class, providerId);
    }

    private static long user(String provider, String providerId, String name, String role) {
        return jdbc.queryForObject("INSERT INTO users (created_at, updated_at, name, provider, provider_id, role)"
                + " VALUES (now(), now(), ?, ?, ?, ?) RETURNING id", Long.class, name, provider, providerId, role);
    }

    private static long room(String inviteCode, long owner) {
        return jdbc.queryForObject("INSERT INTO study_sessions (created_at, updated_at, title, topic, invite_code,"
                + " owner_id) VALUES (now(), now(), 'room', 'java', ?, ?) RETURNING id", Long.class, inviteCode, owner);
    }

    private record Psql(int exit, String output) {
    }

    /** Same psql options as seed-demo.ps1: every file in one transaction (-1, demo_seed_one_tx). */
    private static Psql psql(boolean localTarget, String... remoteFiles) {
        return psql(localTarget, true, remoteFiles);
    }

    /** A file run on its own (psql -f without -1): the file's own BEGIN/COMMIT applies. */
    private static Psql psqlStandalone(String remoteFile) {
        return psql(true, false, remoteFile);
    }

    private static Psql psql(boolean localTarget, boolean oneTransaction, String... remoteFiles) {
        List<String> command = new ArrayList<>(List.of("docker", "exec"));
        if (localTarget) {
            command.add("-e");
            command.add(LOCAL_TARGET);
        }
        command.addAll(List.of(container, "psql", "-X", "-v", "ON_ERROR_STOP=1", "-U", DB, "-d", DB));
        if (oneTransaction) {
            command.addAll(List.of("-1", "-v", "demo_seed_one_tx=1"));
        }
        for (String file : remoteFiles) {
            command.add("-f");
            command.add(file);
        }
        return run(command);
    }

    private static void docker(String... args) {
        List<String> command = new ArrayList<>(List.of("docker"));
        command.addAll(List.of(args));
        Psql result = run(command);
        if (result.exit != 0) {
            throw new IllegalStateException("docker " + String.join(" ", args) + " failed: " + result.output);
        }
    }

    private static Psql run(List<String> command) {
        try {
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            process.getOutputStream().close();
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            try (InputStream in = process.getInputStream()) {
                in.transferTo(out);
            }
            if (!process.waitFor(2, TimeUnit.MINUTES)) {
                process.destroyForcibly();
                throw new IllegalStateException("timed out: " + command);
            }
            return new Psql(process.exitValue(), out.toString(StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException(e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }
}
