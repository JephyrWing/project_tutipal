package com.my.tutipal_back.common;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.FlywayException;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

/**
 * V31 스키마 정합성: dedicated Gradle task schemaDbTest only (excluded from test). Disposable loopback PostgreSQL,
 * synthetic data, no env files or production DB. Missing env fails instead of skipping. Flyway clean runs first.
 * Checks that the copied columns (material_chunks.session_id, ai_memories.user_id, quiz_draft_approvals.session_id)
 * must match their parent, that cascades still work, the new moderation session FK and the added FK indexes.
 */
class SchemaIntegrityPostgresTest {

    private static final long TEACHER = 9101L;
    private static final long STUDENT = 9102L;
    private static final long SESSION = 91001L;
    private static final long OTHER_SESSION = 91002L;
    private static final String VECTOR = "[" + "0,".repeat(1023) + "1]";

    private static JdbcTemplate jdbc;
    private static DriverManagerDataSource dataSource;

    @BeforeAll
    static void prepareDisposableDatabase() {
        String url = System.getenv("SCHEMA_TEST_DB_URL");
        if (url == null || !url.matches("jdbc:postgresql://127\\.0\\.0\\.1:[0-9]+/tutipal_schema_e2e")
                || !"disposable".equals(System.getenv("SCHEMA_TEST_DB_ALLOW_RESET"))) {
            throw new IllegalStateException("Provide an explicit loopback tutipal_schema_e2e disposable database");
        }
        String password = System.getenv("SCHEMA_TEST_DB_PASSWORD");
        if (password == null || password.isBlank()) {
            throw new IllegalStateException("Missing disposable DB password");
        }
        dataSource = new DriverManagerDataSource(url, "tutipal_schema_e2e", password);
        Flyway flyway = Flyway.configure().dataSource(dataSource).cleanDisabled(false).load();
        flyway.clean();
        flyway.migrate();
        jdbc = new JdbcTemplate(dataSource);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version = '31' AND success",
                Long.class)).isEqualTo(1L);
    }

    @BeforeEach
    void seed() {
        jdbc.update("DELETE FROM content_moderation_actions");
        jdbc.update("DELETE FROM quiz_draft_approvals");
        jdbc.update("DELETE FROM quiz_answers");   // PT-142 tests (gradings go with them by CASCADE)
        jdbc.update("DELETE FROM quizzes");
        jdbc.update("DELETE FROM material_chunks");
        jdbc.update("DELETE FROM materials");
        jdbc.update("DELETE FROM ai_conversations");
        jdbc.update("DELETE FROM study_sessions");
        jdbc.update("DELETE FROM users");
        for (long user : List.of(TEACHER, STUDENT)) {
            jdbc.update("INSERT INTO users(id,created_at,updated_at,name,provider,provider_id,role)"
                    + " VALUES (?,now(),now(),'synthetic','dev',?,'USER')", user, "schema-" + user);
        }
        session(SESSION, "SCH001");
        session(OTHER_SESSION, "SCH002");
    }

    @Test
    void chunkSessionMustMatchItsMaterial() {
        long material = material(SESSION);
        chunk(material, SESSION);
        assertThatThrownBy(() -> chunk(material, OTHER_SESSION)).isInstanceOf(DataIntegrityViolationException.class);
        assertThat(count("material_chunks")).isEqualTo(1L);
    }

    @Test
    void deletingMaterialStillCascadesToChunks() {
        long material = material(SESSION);
        chunk(material, SESSION);
        chunk(material, SESSION);
        jdbc.update("DELETE FROM materials WHERE id = ?", material);
        assertThat(count("material_chunks")).isZero();
    }

    @Test
    void memoryUserMustOwnTheConversation() {
        long conversation = conversation(STUDENT);
        memory(STUDENT, conversation);
        assertThatThrownBy(() -> memory(TEACHER, conversation)).isInstanceOf(DataIntegrityViolationException.class);
        jdbc.update("DELETE FROM ai_conversations WHERE id = ?", conversation);
        assertThat(count("ai_memories")).isZero();
    }

    @Test
    void sentQuizMustBelongToTheDraftSession() {
        long quiz = quiz(SESSION);
        long otherQuiz = quiz(OTHER_SESSION);
        long unsent = draft(SESSION, null);
        assertThat(unsent).isPositive();
        draft(SESSION, quiz);
        assertThatThrownBy(() -> draft(SESSION, otherQuiz)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void moderationSessionMustExist() {
        long material = material(SESSION);
        moderation(material, SESSION, 1);
        assertThatThrownBy(() -> moderation(material, 99999L, 2)).isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void foreignKeyIndexesExist() {
        List<String> indexes = jdbc.queryForList("SELECT indexname FROM pg_indexes WHERE schemaname = 'public'",
                String.class);
        assertThat(indexes).contains("idx_chunks_material", "idx_content_moderation_actions_session",
                "idx_content_moderation_actions_actor", "idx_posts_author", "idx_comments_author",
                "idx_notices_author", "idx_materials_uploader", "idx_study_sessions_owner", "idx_help_user",
                "idx_help_accepted_by", "idx_help_chat_sender", "idx_quiz_answers_user",
                "idx_quiz_draft_approvals_teacher");
    }

    @Test
    void v36MovesExistingVerdictsIntoTheGradingHistory() {
        // PT-142: AI original → final verdict, oldest first; pending answers get no row
        Flyway flyway = Flyway.configure().dataSource(dataSource).cleanDisabled(false).load();
        try {
            flyway.clean();
            // V33 is on develop; V34 (PT-146) · V35 (PT-141) may not be on this branch yet, and later versions only add
            Flyway.configure().dataSource(dataSource).target("33").load().migrate();
            seed();
            long quiz = quiz(SESSION);
            long aiOnly = answer(quiz, 1, "AI", true, "ok", true, "ok");
            long teacher = answer(quiz, 2, "TEACHER", false, null, true, "ok");
            long auto = answer(quiz, 3, "AUTO", true, null, null, null);
            long pending = answer(quiz, 4, null, null, null, null, null);

            flyway.migrate();

            assertThat(history(aiOnly)).containsExactly("AI:true");
            assertThat(history(teacher)).containsExactly("AI:true", "TEACHER:false");
            assertThat(history(auto)).containsExactly("AUTO:true");
            assertThat(history(pending)).isEmpty();
            // migrated verdicts carry no invented time (Codex 주요)
            assertThat(jdbc.queryForObject("SELECT count(*) FROM quiz_answer_gradings WHERE NOT migrated"
                    + " OR created_at IS NOT NULL OR actor_id IS NOT NULL", Long.class)).isZero();
        } finally {
            flyway.clean();
            flyway.migrate();
        }
    }

    @Test
    void gradingHistoryGoesWithItsAnswerAndOnlyTeacherRowsHaveAnActor() {
        long answer = answer(quiz(SESSION), 1, "AI", true, "ok", true, "ok");
        jdbc.update("INSERT INTO quiz_answer_gradings(answer_id,correct,graded_by,actor_id,created_at)"
                + " VALUES (?,false,'TEACHER',?,now())", answer, TEACHER);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO quiz_answer_gradings(answer_id,correct,graded_by,actor_id,"
                + "created_at) VALUES (?,true,'AI',?,now())", answer, TEACHER))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThatThrownBy(() -> jdbc.update("INSERT INTO quiz_answer_gradings(answer_id,correct,graded_by)"
                + " VALUES (?,true,'AI')", answer)).as("an app row needs a time")
                .isInstanceOf(DataIntegrityViolationException.class);

        jdbc.update("DELETE FROM quiz_answers WHERE id = ?", answer);
        assertThat(count("quiz_answer_gradings")).isZero();
    }

    private static long answer(long quiz, long n, String gradedBy, Boolean correct, String feedback,
                               Boolean aiCorrect, String aiFeedback) {
        long user = 9200L + n;
        jdbc.update("INSERT INTO users(id,created_at,updated_at,name,provider,provider_id,role)"
                + " VALUES (?,now(),now(),'synthetic','dev',?,'USER') ON CONFLICT DO NOTHING", user, "grading-" + user);
        return jdbc.queryForObject("INSERT INTO quiz_answers(created_at,updated_at,quiz_id,user_id,text,correct,"
                + "graded_by,feedback,ai_original_correct,ai_original_feedback) VALUES (now(),now(),?,?,'a',?,?,?,?,?)"
                + " RETURNING id", Long.class, quiz, user, correct, gradedBy, feedback, aiCorrect, aiFeedback);
    }

    private static List<String> history(long answer) {
        return jdbc.queryForList("SELECT graded_by || ':' || correct FROM quiz_answer_gradings WHERE answer_id = ?"
                + " ORDER BY id", String.class, answer);
    }

    @Test
    void v40RenamesTheOldGeneralSubjectLabelOnly() {
        // PT-81: V10 mapped GENERAL to '자유', the app uses '자유 주제'; other subjects stay as they are
        Flyway flyway = Flyway.configure().dataSource(dataSource).cleanDisabled(false).load();
        try {
            flyway.clean();
            Flyway.configure().dataSource(dataSource).target("39").load().migrate();
            seed();
            jdbc.update("UPDATE study_sessions SET topic = '자유' WHERE id = ?", SESSION);
            jdbc.update("UPDATE study_sessions SET topic = '자유 학습' WHERE id = ?", OTHER_SESSION);

            flyway.migrate();

            assertThat(topic(SESSION)).isEqualTo("자유 주제");
            assertThat(topic(OTHER_SESSION)).isEqualTo("자유 학습");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version = '40'"
                    + " AND success", Long.class)).isEqualTo(1L);
        } finally {
            flyway.clean();
            flyway.migrate();
        }
    }

    private static String topic(long session) {
        return jdbc.queryForObject("SELECT topic FROM study_sessions WHERE id = ?", String.class, session);
    }

    @Test
    void existingMismatchStopsV31WithCounts() {
        Flyway flyway = Flyway.configure().dataSource(dataSource).cleanDisabled(false).load();
        try {
            flyway.clean();
            Flyway.configure().dataSource(dataSource).target("27").load().migrate();
            seed();
            long material = material(SESSION);
            chunk(material, OTHER_SESSION);

            assertThatThrownBy(flyway::migrate).isInstanceOf(FlywayException.class)
                    .hasStackTraceContaining("V31 blocked by existing rows: material_chunks session mismatch=1");
            assertThat(jdbc.queryForObject("SELECT count(*) FROM flyway_schema_history WHERE version = '31'"
                    + " AND success", Long.class)).isZero();
        } finally {
            flyway.clean();
            flyway.migrate();
        }
    }

    private static void session(long id, String inviteCode) {
        jdbc.update("INSERT INTO study_sessions(id,created_at,updated_at,title,topic,invite_code,owner_id)"
                + " VALUES (?,now(),now(),'synthetic','java',?,?)", id, inviteCode, TEACHER);
    }

    private static long material(long session) {
        return jdbc.queryForObject("INSERT INTO materials(created_at,updated_at,session_id,uploader_id,filename,"
                + "size_bytes,storage_key,status) VALUES (now(),now(),?,?,'a.pdf',1,?,'DONE') RETURNING id",
                Long.class, session, TEACHER, "k-" + System.nanoTime());
    }

    private static void chunk(long material, long session) {
        jdbc.update("INSERT INTO material_chunks(material_id,session_id,page,content,embedding)"
                + " VALUES (?,?,1,'text',?::vector)", material, session, VECTOR);
    }

    private static long conversation(long user) {
        return jdbc.queryForObject("INSERT INTO ai_conversations(user_id,session_id,topic) VALUES (?,?,'java')"
                + " RETURNING id", Long.class, user, SESSION);
    }

    private static void memory(long user, long conversation) {
        jdbc.update("INSERT INTO ai_memories(user_id,session_id,conversation_id,text) VALUES (?,?,?,'note')",
                user, SESSION, conversation);
    }

    private static long quiz(long session) {
        return jdbc.queryForObject("INSERT INTO quizzes(created_at,updated_at,session_id,type,question,model_answer,"
                + "closes_at) VALUES (now(),now(),?,'TEXT','q','a',now()) RETURNING id", Long.class, session);
    }

    private static long draft(long session, Long sentQuiz) {
        return jdbc.queryForObject("INSERT INTO quiz_draft_approvals(session_id,teacher_id,sent_quiz_id)"
                + " VALUES (?,?,?) RETURNING id", Long.class, session, TEACHER, sentQuiz);
    }

    private static void moderation(long material, long session, long version) {
        jdbc.update("INSERT INTO content_moderation_actions(kind,content_id,session_id,actor_id,version,hidden,"
                + "reason,created_at) VALUES ('MATERIAL',?,?,?,?,true,'r',now())", material, session, TEACHER, version);
    }

    private static long count(String table) {
        return jdbc.queryForObject("SELECT count(*) FROM " + table, Long.class);
    }
}
