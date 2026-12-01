-- TUTIPAL 시연 방 정리 (PT-56 · WBS-TUT-0048)
--
-- infra/seed/demo-seed.sql 이 만든 시연 방 3개와 그 방 안의 행만 지웁니다. 로컬·개발 DB 전용입니다.
-- 실행: infra/seed/seed-demo.ps1 -Reset (정리와 demo-seed.sql 재적재를 psql -1 로 한 트랜잭션에 묶어,
--   재적재가 실패하면 정리도 함께 되돌립니다. 그때는 아래 BEGIN/COMMIT 을 건너뜁니다)
-- 안전장치: 연결 설정 tutipal.seed_target=local 이 없으면 아무것도 바꾸지 않고 멈춥니다.
--
-- 지우는 대상: 초대 코드와 방장이 시드와 같은 방(DEMJAV·DEMMTH = dev-1, DEMENG = dev-2)만.
--   같은 초대 코드라도 방장이 다르면 시드가 만든 방이 아니므로 건드리지 않고 NOTICE 로 알립니다.
-- 지우지 않는 것: 계정(users)과 계정 단위 데이터(복습·집중도 동의 등), 시연 방 밖의 모든 방과 그 하위 행.
-- 시연 방에 자료(PDF)가 있으면 저장소 파일이 고아로 남지 않도록 멈춥니다. 앱의 자료 화면에서 먼저 삭제하세요.
--
-- 파일 전체가 한 트랜잭션입니다(psql 전용). 중간에 실패하면 아무것도 지워지지 않습니다.
-- 삭제 순서는 Flyway 마이그레이션의 FK 기준입니다(ON DELETE CASCADE 가 없는 자식부터).
--   quiz_draft_approvals(session_id, sent_quiz_id) → quiz_answers → quizzes(→ quiz_concepts CASCADE)
--   → help_requests(→ help_chat_messages CASCADE) → notices → posts(→ comments CASCADE) → session_participants
--   → chat_questions(V38: 연결 질문 사본) → study_sessions(→ session_concepts · focus_samples · focus_states · ai_conversations ·
--     ai_memories CASCADE). content_moderation_actions 는 V31 부터 session_id FK(CASCADE 없음)가 있어 맨 먼저 지웁니다.
-- 새 마이그레이션이 CASCADE 없는 FK 를 study_sessions 쪽에 추가하면 DemoSeedPostgresTest 가 실패합니다.

SET client_encoding = 'UTF8';

\if :{?demo_seed_one_tx}
\else
BEGIN;
\endif

DO $$
BEGIN
    IF current_setting('tutipal.seed_target', true) IS DISTINCT FROM 'local' THEN
        RAISE EXCEPTION 'tutipal.seed_target=local 연결 설정이 없어 멈춥니다. 로컬 DB에서 infra/seed/seed-demo.ps1 -Reset 으로 실행하세요.';
    END IF;
END $$;

CREATE TEMP TABLE demo_seed_rooms ON COMMIT DROP AS
SELECT s.id, s.invite_code
FROM study_sessions s
JOIN users u ON u.id = s.owner_id
JOIN (VALUES ('DEMJAV', 'dev-1'), ('DEMENG', 'dev-2'), ('DEMMTH', 'dev-1')) AS seed (invite_code, owner_provider_id)
    ON seed.invite_code = s.invite_code
WHERE u.provider = 'dev' AND u.provider_id = seed.owner_provider_id;

DO $$
DECLARE
    r RECORD;
BEGIN
    FOR r IN
        SELECT s.invite_code FROM study_sessions s
        WHERE s.invite_code IN ('DEMJAV', 'DEMENG', 'DEMMTH')
          AND s.id NOT IN (SELECT id FROM demo_seed_rooms)
    LOOP
        RAISE NOTICE '초대 코드 % 방은 시드 계정이 연 방이 아니라 건드리지 않습니다.', r.invite_code;
    END LOOP;

    IF EXISTS (SELECT 1 FROM materials WHERE session_id IN (SELECT id FROM demo_seed_rooms)) THEN
        RAISE EXCEPTION '시연 방에 자료가 있어 멈춥니다. 저장소 파일이 남지 않도록 앱의 자료 화면에서 먼저 삭제한 뒤 다시 실행하세요.';
    END IF;
END $$;

DELETE FROM content_moderation_actions WHERE session_id IN (SELECT id FROM demo_seed_rooms);
DELETE FROM quiz_draft_approvals WHERE session_id IN (SELECT id FROM demo_seed_rooms);
DELETE FROM quiz_answers
WHERE quiz_id IN (SELECT id FROM quizzes WHERE session_id IN (SELECT id FROM demo_seed_rooms));
DELETE FROM quizzes WHERE session_id IN (SELECT id FROM demo_seed_rooms);
DELETE FROM help_requests WHERE session_id IN (SELECT id FROM demo_seed_rooms);
DELETE FROM notices WHERE session_id IN (SELECT id FROM demo_seed_rooms);
DELETE FROM posts WHERE session_id IN (SELECT id FROM demo_seed_rooms);
DELETE FROM session_participants WHERE session_id IN (SELECT id FROM demo_seed_rooms);
DELETE FROM chat_questions WHERE session_id IN (SELECT id FROM demo_seed_rooms);
DELETE FROM study_sessions WHERE id IN (SELECT id FROM demo_seed_rooms);
DROP TABLE demo_seed_rooms;

\if :{?demo_seed_one_tx}
\else
COMMIT;
\endif
