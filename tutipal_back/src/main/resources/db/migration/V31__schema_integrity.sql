-- 스키마 정합성 보강 (2026-11-30 DB 점검). 엔티티 · 서비스 코드 변경 없음: Hibernate validate 는 FK · UNIQUE · 인덱스를
-- 보지 않고, 기존 INSERT 는 모두 아래 제약을 이미 지킨다 (MaterialIndexWorker · JdbcConversationStore ·
-- QuizDraftApproval.markSent · ContentModerationRepository). 적용 전 운영 DB 에서 위반 행 0 건을 확인했다.
-- V28(PT-104) · V29(PT-134) · V30(PT-135) 뒤에 적용된다 (Flyway outOfOrder=false).
-- 잠금: FK 검증 · 인덱스 생성 동안 대상 테이블 쓰기가 막힌다. 2026-11-30 운영 규모(자료 1 · 수업 8 · 조각 0)에서는
-- 즉시 끝난다. lock_timeout 은 잠금 획득 대기만 5초로 제한한다: 다른 트랜잭션 때문에 잠금을 못 얻으면 줄을 서서
-- 뒤 요청까지 막지 않고 실패한다 (배포 스크립트가 먼저 백업한다). 잠금을 얻은 뒤의 검증 · 인덱스 생성 시간은
-- 제한하지 않으므로 데이터가 커진 환경에서는 적용 시간을 따로 확인한다.
SET LOCAL lock_timeout = '5s';

-- 0. 사전 검사: 기존 행이 새 제약을 어기면 FK 오류 대신 건수를 알려 주고 멈춘다 (데이터는 고치지 않는다).
DO $$
DECLARE
    chunks bigint;
    memories bigint;
    drafts bigint;
    moderation bigint;
BEGIN
    SELECT count(*) INTO chunks FROM material_chunks c JOIN materials m ON m.id = c.material_id
        WHERE c.session_id <> m.session_id;
    SELECT count(*) INTO memories FROM ai_memories a JOIN ai_conversations c ON c.id = a.conversation_id
        WHERE a.user_id <> c.user_id;
    SELECT count(*) INTO drafts FROM quiz_draft_approvals d JOIN quizzes q ON q.id = d.sent_quiz_id
        WHERE d.session_id <> q.session_id;
    SELECT count(*) INTO moderation FROM content_moderation_actions a
        WHERE NOT EXISTS (SELECT 1 FROM study_sessions s WHERE s.id = a.session_id);
    IF chunks + memories + drafts + moderation > 0 THEN
        RAISE EXCEPTION 'V31 blocked by existing rows: material_chunks session mismatch=%, ai_memories user mismatch=%, '
            'quiz_draft_approvals session mismatch=%, content_moderation_actions missing session=%',
            chunks, memories, drafts, moderation;
    END IF;
END $$;

-- 1. 자료 조각: 자료 삭제 · 재색인(DELETE ... WHERE material_id = ?) 이 벡터 테이블 전체를 훑지 않도록 인덱스.
--    session_id 는 RAG 검색 필터용 사본이라 자료의 수업과 다르면 다른 수업 자료가 검색된다. (material_id, session_id)
--    복합 FK 로 자료의 수업과 같게 강제한다. 아래 복합 FK 의 인덱스가 material_id 단독 조회도 처리한다.
ALTER TABLE materials ADD CONSTRAINT uk_materials_id_session UNIQUE (id, session_id);
ALTER TABLE material_chunks DROP CONSTRAINT material_chunks_material_id_fkey;
ALTER TABLE material_chunks ADD CONSTRAINT fk_material_chunks_material_session
    FOREIGN KEY (material_id, session_id) REFERENCES materials (id, session_id) ON DELETE CASCADE;
CREATE INDEX idx_chunks_material ON material_chunks (material_id, session_id);

-- 2. AI 기억: user_id 는 대화 주인의 사본이다. 다른 사람의 대화에 기억이 붙지 않도록 (conversation_id, user_id) 복합 FK.
--    session_id 는 NULL 을 허용해 복합 FK(MATCH SIMPLE)로 완전히 강제할 수 없어 코드 책임으로 남긴다.
ALTER TABLE ai_conversations ADD CONSTRAINT uk_ai_conversations_id_user UNIQUE (id, user_id);
ALTER TABLE ai_memories DROP CONSTRAINT ai_memories_conversation_id_fkey;
ALTER TABLE ai_memories ADD CONSTRAINT fk_ai_memories_conversation_user
    FOREIGN KEY (conversation_id, user_id) REFERENCES ai_conversations (id, user_id) ON DELETE CASCADE;
-- 기존 idx_ai_memories_conversation (conversation_id) 이 FK 조회를 처리한다.

-- 3. 퀴즈 초안 승인: 보낸 퀴즈는 초안과 같은 수업이어야 한다. sent_quiz_id 가 NULL(미발송)이면 검사하지 않는다.
ALTER TABLE quizzes ADD CONSTRAINT uk_quizzes_id_session UNIQUE (id, session_id);
ALTER TABLE quiz_draft_approvals DROP CONSTRAINT quiz_draft_approvals_sent_quiz_id_fkey;
ALTER TABLE quiz_draft_approvals ADD CONSTRAINT fk_quiz_draft_approvals_sent_quiz_session
    FOREIGN KEY (sent_quiz_id, session_id) REFERENCES quizzes (id, session_id);

-- 4. 숨김 처리 기록: session_id 에 FK 가 없었다. 수업은 물리 삭제하지 않으므로 ON DELETE 는 기본(NO ACTION).
--    content_id 는 kind 에 따라 posts / materials 를 가리켜 FK 를 걸 수 없다 (테이블 분리는 후속 과제).
ALTER TABLE content_moderation_actions ADD CONSTRAINT fk_content_moderation_actions_session
    FOREIGN KEY (session_id) REFERENCES study_sessions (id);
CREATE INDEX idx_content_moderation_actions_session ON content_moderation_actions (session_id);
CREATE INDEX idx_content_moderation_actions_actor ON content_moderation_actions (actor_id);

-- 5. 인덱스가 없던 사용자 FK (작성자별 조회 · 탈퇴 처리 · FK 검사).
CREATE INDEX idx_posts_author ON posts (author_id);
CREATE INDEX idx_comments_author ON comments (author_id);
CREATE INDEX idx_notices_author ON notices (author_id);
CREATE INDEX idx_materials_uploader ON materials (uploader_id);
CREATE INDEX idx_study_sessions_owner ON study_sessions (owner_id);
CREATE INDEX idx_help_user ON help_requests (user_id);
CREATE INDEX idx_help_accepted_by ON help_requests (accepted_by_user_id) WHERE accepted_by_user_id IS NOT NULL;
CREATE INDEX idx_help_chat_sender ON help_chat_messages (sender_id);
CREATE INDEX idx_quiz_answers_user ON quiz_answers (user_id);
CREATE INDEX idx_quiz_draft_approvals_teacher ON quiz_draft_approvals (teacher_id);
