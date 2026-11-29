-- TUTIPAL 시연용 더미 데이터 (PT-56 · WBS-TUT-0048)
--
-- 로컬·개발 DB 전용입니다. 운영 DB에서는 실행하지 마세요.
-- 실행: infra/seed/seed-demo.ps1 (또는 docs/DEVELOPMENT.md 의 "시연용 더미 데이터")
-- 안전장치: 연결 설정 tutipal.seed_target=local 이 없으면 아무것도 바꾸지 않고 멈춥니다.
--   seed-demo.ps1 이 로컬 Compose DB 연결에만 이 값을 붙입니다. 운영 DB 연결에는 절대 붙이지 마세요.
--
-- 계정은 개발 로그인 계정(provider 'dev', 'dev-1'~'dev-9')과 같습니다.
-- app.dev-login=true 인 local 프로필에서 POST /dev/login?n=1~9 로 각 계정에 들어갈 수 있습니다.
--   n=1 김선생(코딩·수학 선생님) · n=2 이선생(영어 선생님) · n=3~8 학생 · n=9 관리자(ADMIN)
-- 이미 있는 계정은 이름·권한을 절대 바꾸지 않습니다(덮어쓰기·권한 승격 없음). 위 이름·권한은 계정을 새로
-- 만들 때만 쓰고, 이미 있는 계정이 다르면 NOTICE 로 알리기만 합니다. dev-9 의 ADMIN 도 새로 만들 때만입니다.
--
-- 다시 실행해도 안전합니다. 시연 방은 방마다 따로 확인해 초대 코드(DEMJAV·DEMENG·DEMMTH)가 이미 있는
-- 방은 건너뛰고 없는 방만 그 방의 질문·공지·게시글과 함께 만듭니다. 파일 전체가 한 트랜잭션이라 중간에
-- 실패하면 아무것도 남지 않습니다.
-- 방 안의 일부 데이터만 지운 경우는 채우지 않으므로 infra/seed/demo-seed-reset.sql 로 시연 방을 지운 뒤
-- 다시 실행하세요(seed-demo.ps1 -Reset 이 둘을 한 트랜잭션으로 실행합니다).
-- psql 전용 파일입니다. seed-demo.ps1 은 psql -1 -v demo_seed_one_tx=1 로 여러 파일을 한 트랜잭션에 묶으므로
-- 그때는 이 파일의 BEGIN/COMMIT 을 건너뜁니다. 혼자 실행하면 이 파일이 직접 BEGIN/COMMIT 합니다.

SET client_encoding = 'UTF8';

\if :{?demo_seed_one_tx}
\else
BEGIN;
\endif

-- 0. 운영 DB 방지: 로컬 시드 스크립트가 붙이는 연결 설정이 없으면 멈춘다.
DO $$
BEGIN
    IF current_setting('tutipal.seed_target', true) IS DISTINCT FROM 'local' THEN
        RAISE EXCEPTION 'tutipal.seed_target=local 연결 설정이 없어 멈춥니다. 로컬 DB에서 infra/seed/seed-demo.ps1 로 실행하세요.';
    END IF;
END $$;

-- 1. 계정 (없을 때만 만든다. 이미 있으면 이름·권한을 그대로 두고, 다르면 알리기만 한다)
DO $$
DECLARE
    r RECORD;
    existing RECORD;
BEGIN
    FOR r IN
        SELECT * FROM (VALUES
            ('dev-1', '김선생', 'USER'),
            ('dev-2', '이선생', 'USER'),
            ('dev-3', '박민준', 'USER'),
            ('dev-4', '최서연', 'USER'),
            ('dev-5', '정우진', 'USER'),
            ('dev-6', '강하은', 'USER'),
            ('dev-7', '윤지호', 'USER'),
            ('dev-8', '한소율', 'USER'),
            ('dev-9', '운영 관리자', 'ADMIN')
        ) AS t (provider_id, name, role)
    LOOP
        INSERT INTO users (created_at, updated_at, name, provider, provider_id, role)
        VALUES (now(), now(), r.name, 'dev', r.provider_id, r.role)
        ON CONFLICT (provider, provider_id) DO NOTHING;

        IF NOT FOUND THEN
            SELECT name, role INTO existing FROM users WHERE provider = 'dev' AND provider_id = r.provider_id;
            IF existing.role IS DISTINCT FROM r.role THEN
                RAISE NOTICE '% 계정이 이미 % 권한으로 있어 그대로 둡니다(시연 기본값 %). 시드는 권한을 바꾸지 않습니다.',
                    r.provider_id, existing.role, r.role;
            END IF;
            IF existing.name IS DISTINCT FROM r.name THEN
                RAISE NOTICE '% 계정이 이미 "%" 이름으로 있어 그대로 둡니다(시연 기본값 "%").',
                    r.provider_id, existing.name, r.name;
            END IF;
        END IF;
    END LOOP;
END $$;

-- 2. 시연 방 (방마다 따로: 진행 중 Java·영어, 종료된 수학)
DO $$
DECLARE
    t1 BIGINT; t2 BIGINT;
    s3 BIGINT; s4 BIGINT; s5 BIGINT; s6 BIGINT; s7 BIGINT; s8 BIGINT;
    sid BIGINT;
    q1 BIGINT; q2 BIGINT; q3 BIGINT; q4 BIGINT;
    c1 BIGINT; c2 BIGINT; c3 BIGINT;
    p1 BIGINT; p2 BIGINT; p3 BIGINT;
BEGIN
    IF EXISTS (SELECT 1 FROM study_sessions WHERE invite_code = 'DEMJAV') THEN
        RAISE NOTICE 'Java 방(DEMJAV)이 이미 있어 건너뜁니다.';
        RETURN;
    END IF;

    SELECT id INTO t1 FROM users WHERE provider = 'dev' AND provider_id = 'dev-1';
    SELECT id INTO t2 FROM users WHERE provider = 'dev' AND provider_id = 'dev-2';
    SELECT id INTO s3 FROM users WHERE provider = 'dev' AND provider_id = 'dev-3';
    SELECT id INTO s4 FROM users WHERE provider = 'dev' AND provider_id = 'dev-4';
    SELECT id INTO s5 FROM users WHERE provider = 'dev' AND provider_id = 'dev-5';
    SELECT id INTO s6 FROM users WHERE provider = 'dev' AND provider_id = 'dev-6';
    SELECT id INTO s7 FROM users WHERE provider = 'dev' AND provider_id = 'dev-7';
    SELECT id INTO s8 FROM users WHERE provider = 'dev' AND provider_id = 'dev-8';

    INSERT INTO study_sessions (created_at, updated_at, title, topic, invite_code, owner_id,
                                difficulty, hide_answers, prefer_materials, ai_retention_days)
    VALUES (now() - interval '3 days', now(), 'Java 객체지향 기초', '코딩', 'DEMJAV', t1, 3, FALSE, TRUE, 90)
    RETURNING id INTO sid;

    INSERT INTO session_participants (created_at, updated_at, session_id, user_id, role, pinned)
    VALUES
        (now() - interval '3 days', now(), sid, t1, 'TEACHER', TRUE),
        (now() - interval '3 days', now(), sid, s3, 'STUDENT', TRUE),
        (now() - interval '3 days', now(), sid, s4, 'STUDENT', FALSE),
        (now() - interval '3 days', now(), sid, s5, 'STUDENT', FALSE),
        (now() - interval '3 days', now(), sid, s6, 'STUDENT', FALSE),
        (now() - interval '3 days', now(), sid, s7, 'STUDENT', FALSE),
        (now() - interval '3 days', now(), sid, s8, 'STUDENT', FALSE);

    -- 이해도 질문과 답안 (모두 마감: 채점·집계 화면 확인용)
    INSERT INTO quizzes (created_at, updated_at, session_id, type, question, choices, answer_index, closes_at)
    VALUES (now() - interval '2 days', now() - interval '2 days', sid, 'CHOICE',
            '클래스로부터 만들어진 실체를 무엇이라고 하나요?',
            ARRAY['메서드', '객체(인스턴스)', '패키지', '인터페이스'], 1, now() - interval '2 days' + interval '5 minutes')
    RETURNING id INTO q1;

    INSERT INTO quizzes (created_at, updated_at, session_id, type, question, choices, answer_index, closes_at)
    VALUES (now() - interval '2 days', now() - interval '2 days', sid, 'CHOICE',
            '자식 클래스가 부모 클래스를 물려받을 때 쓰는 키워드는?',
            ARRAY['implements', 'extends', 'super', 'this'], 1, now() - interval '2 days' + interval '10 minutes')
    RETURNING id INTO q2;

    INSERT INTO quizzes (created_at, updated_at, session_id, type, question, choices, answer_index, closes_at)
    VALUES (now() - interval '1 day', now() - interval '1 day', sid, 'CHOICE',
            '필드를 private 으로 두고 getter/setter 로만 접근하게 하는 원칙은?',
            ARRAY['다형성', '상속', '캡슐화', '추상화'], 2, now() - interval '1 day' + interval '5 minutes')
    RETURNING id INTO q3;

    INSERT INTO quizzes (created_at, updated_at, session_id, type, question, model_answer, closes_at)
    VALUES (now() - interval '1 day', now() - interval '1 day', sid, 'TEXT',
            '캡슐화를 쓰면 좋은 점을 한두 문장으로 설명해 보세요.',
            '객체 내부 데이터를 외부에서 직접 바꾸지 못하게 막아 잘못된 값이 들어가는 것을 방지하고, 내부 구현을 바꿔도 사용하는 쪽 코드는 그대로 둘 수 있다.',
            now() - interval '1 day' + interval '10 minutes')
    RETURNING id INTO q4;

    INSERT INTO quiz_answers (created_at, updated_at, quiz_id, user_id, choice_index, correct, graded_by)
    VALUES
        (now() - interval '2 days', now() - interval '2 days', q1, s3, 1, TRUE,  'AUTO'),
        (now() - interval '2 days', now() - interval '2 days', q1, s4, 1, TRUE,  'AUTO'),
        (now() - interval '2 days', now() - interval '2 days', q1, s5, 0, FALSE, 'AUTO'),
        (now() - interval '2 days', now() - interval '2 days', q1, s6, 1, TRUE,  'AUTO'),
        (now() - interval '2 days', now() - interval '2 days', q1, s7, 1, TRUE,  'AUTO'),
        (now() - interval '2 days', now() - interval '2 days', q2, s3, 1, TRUE,  'AUTO'),
        (now() - interval '2 days', now() - interval '2 days', q2, s4, 0, FALSE, 'AUTO'),
        (now() - interval '2 days', now() - interval '2 days', q2, s5, 0, FALSE, 'AUTO'),
        (now() - interval '2 days', now() - interval '2 days', q2, s6, 1, TRUE,  'AUTO'),
        (now() - interval '2 days', now() - interval '2 days', q2, s8, 2, FALSE, 'AUTO'),
        (now() - interval '1 day', now() - interval '1 day', q3, s3, 2, TRUE,  'AUTO'),
        (now() - interval '1 day', now() - interval '1 day', q3, s4, 2, TRUE,  'AUTO'),
        (now() - interval '1 day', now() - interval '1 day', q3, s5, 3, FALSE, 'AUTO'),
        (now() - interval '1 day', now() - interval '1 day', q3, s7, 2, TRUE,  'AUTO');

    INSERT INTO quiz_answers (created_at, updated_at, quiz_id, user_id, text, correct, graded_by, feedback,
                              ai_original_correct, ai_original_feedback)
    VALUES
        (now() - interval '1 day', now() - interval '1 day', q4, s3,
         '데이터를 밖에서 마음대로 못 바꾸게 해서 값이 안전해져요.', TRUE, 'AI',
         '외부 변경을 막는다는 핵심을 잘 짚었어요.', TRUE, '외부 변경을 막는다는 핵심을 잘 짚었어요.'),
        (now() - interval '1 day', now() - interval '1 day', q4, s4,
         '코드를 짧게 쓸 수 있어서요.', FALSE, 'AI',
         '코드 길이보다 데이터 보호와 변경의 영향 범위에 초점을 맞춰 보세요.', FALSE,
         '코드 길이보다 데이터 보호와 변경의 영향 범위에 초점을 맞춰 보세요.'),
        (now() - interval '1 day', now() - interval '1 day', q4, s5,
         '내부를 숨기니까 나중에 구현을 바꿔도 다른 코드는 그대로 둬도 돼요.', TRUE, 'TEACHER',
         '구현 변경의 영향을 줄인다는 점도 정답으로 인정합니다.', FALSE,
         '데이터 보호에 대한 언급이 없어요.');

    -- 개념 태그와 학생 질문 (이해도 대시보드·질문 군집화 확인용)
    INSERT INTO session_concepts (session_id, name, normalized_name, created_at)
    VALUES (sid, '클래스와 객체', '클래스와 객체', now() - interval '3 days') RETURNING id INTO c1;
    INSERT INTO session_concepts (session_id, name, normalized_name, created_at)
    VALUES (sid, '상속', '상속', now() - interval '3 days') RETURNING id INTO c2;
    INSERT INTO session_concepts (session_id, name, normalized_name, created_at)
    VALUES (sid, '캡슐화', '캡슐화', now() - interval '3 days') RETURNING id INTO c3;

    INSERT INTO quiz_concepts (quiz_id, concept_id, source, created_at)
    VALUES
        (q1, c1, 'TEACHER', now() - interval '2 days'),
        (q2, c2, 'TEACHER', now() - interval '2 days'),
        (q3, c3, 'AI',      now() - interval '1 day'),
        (q4, c3, 'TEACHER', now() - interval '1 day');

    INSERT INTO chat_questions (session_id, user_id, question_text, created_at)
    VALUES
        (sid, s3, '클래스랑 객체 차이가 정확히 뭐예요?', now() - interval '2 days'),
        (sid, s4, '객체를 new 로 만들면 메모리 어디에 생겨요?', now() - interval '2 days'),
        (sid, s5, '클래스는 설계도고 객체는 실제 물건이라는 비유가 맞나요?', now() - interval '2 days'),
        (sid, s5, 'extends 랑 implements 는 언제 각각 써요?', now() - interval '2 days'),
        (sid, s8, '부모 클래스 생성자는 자식에서 어떻게 불러요?', now() - interval '2 days'),
        (sid, s4, 'super() 를 안 쓰면 어떻게 되나요?', now() - interval '1 day'),
        (sid, s6, 'private 필드는 왜 직접 못 바꿔요?', now() - interval '1 day'),
        (sid, s7, 'getter 랑 setter 를 꼭 다 만들어야 하나요?', now() - interval '1 day'),
        (sid, s3, '캡슐화가 보안이랑 관련 있나요?', now() - interval '1 day');

    -- 도움 요청 (대기 1 · 끝남 1)
    INSERT INTO help_requests (created_at, updated_at, session_id, user_id, message, share_screen, status)
    VALUES (now() - interval '10 minutes', now() - interval '10 minutes', sid, s5,
            'extends 를 썼는데 부모 메서드가 안 불려요. 화면 같이 봐 주세요.', TRUE, 'PENDING');

    INSERT INTO help_requests (created_at, updated_at, session_id, user_id, message, share_screen, status,
                               accepted_by_user_id)
    VALUES (now() - interval '1 day', now() - interval '1 day', sid, s4,
            'getter 가 null 을 돌려줘요.', FALSE, 'DONE', t1);

    -- 공지
    INSERT INTO notices (created_at, updated_at, session_id, author_id, title, body)
    VALUES
        (now() - interval '3 days', now() - interval '3 days', sid, t1, '첫 수업 안내',
         '이번 주는 클래스·상속·캡슐화를 다룹니다. 수업 중 모르는 건 AI 튜터에게 먼저 물어보고, 막히면 도움 요청을 눌러 주세요.'),
        (now() - interval '1 day', now() - interval '1 day', sid, t1, '이해도 질문 결과',
         '캡슐화 주관식은 "데이터 보호"와 "변경 영향 축소" 둘 다 정답으로 인정했습니다.');

    -- 게시판 글과 댓글
    INSERT INTO posts (created_at, updated_at, session_id, author_id, title, body)
    VALUES (now() - interval '2 days', now() - interval '2 days', sid, s3, '상속 예제 코드 공유',
            'Animal → Dog, Cat 으로 만든 예제예요. speak() 를 오버라이드하면 각자 다른 소리가 나요.')
    RETURNING id INTO p1;

    INSERT INTO posts (created_at, updated_at, session_id, author_id, title, body)
    VALUES (now() - interval '1 day', now() - interval '1 day', sid, s6, '캡슐화 정리 노트',
            'private 필드 + public 메서드. 값 검사는 setter 안에서 한다. 오늘 배운 것 요약입니다.')
    RETURNING id INTO p2;

    INSERT INTO posts (created_at, updated_at, session_id, author_id, title, body)
    VALUES (now() - interval '5 hours', now() - interval '5 hours', sid, s8, '스터디 같이 하실 분',
            '수요일 저녁에 과제 같이 풀 사람 구해요.')
    RETURNING id INTO p3;

    INSERT INTO comments (created_at, updated_at, post_id, author_id, body)
    VALUES
        (now() - interval '2 days', now() - interval '2 days', p1, t1, '좋은 예제네요. @Override 도 붙여 보세요.'),
        (now() - interval '2 days', now() - interval '2 days', p1, s5, '저도 이걸로 다시 해 볼게요!'),
        (now() - interval '1 day', now() - interval '1 day', p2, s7, '정리 감사합니다.'),
        (now() - interval '4 hours', now() - interval '4 hours', p3, s3, '저 참여할게요.');

    RAISE NOTICE 'Java 방(DEMJAV)을 만들었습니다.';
END $$;

DO $$
DECLARE
    t1 BIGINT; t2 BIGINT;
    s3 BIGINT; s4 BIGINT; s5 BIGINT; s6 BIGINT; s7 BIGINT; s8 BIGINT;
    sid BIGINT;
    q1 BIGINT; q2 BIGINT; q3 BIGINT; q4 BIGINT;
    c1 BIGINT; c2 BIGINT; c3 BIGINT;
    p1 BIGINT; p2 BIGINT; p3 BIGINT;
BEGIN
    IF EXISTS (SELECT 1 FROM study_sessions WHERE invite_code = 'DEMENG') THEN
        RAISE NOTICE '영어 방(DEMENG)이 이미 있어 건너뜁니다.';
        RETURN;
    END IF;

    SELECT id INTO t1 FROM users WHERE provider = 'dev' AND provider_id = 'dev-1';
    SELECT id INTO t2 FROM users WHERE provider = 'dev' AND provider_id = 'dev-2';
    SELECT id INTO s3 FROM users WHERE provider = 'dev' AND provider_id = 'dev-3';
    SELECT id INTO s4 FROM users WHERE provider = 'dev' AND provider_id = 'dev-4';
    SELECT id INTO s5 FROM users WHERE provider = 'dev' AND provider_id = 'dev-5';
    SELECT id INTO s6 FROM users WHERE provider = 'dev' AND provider_id = 'dev-6';
    SELECT id INTO s7 FROM users WHERE provider = 'dev' AND provider_id = 'dev-7';
    SELECT id INTO s8 FROM users WHERE provider = 'dev' AND provider_id = 'dev-8';

    INSERT INTO study_sessions (created_at, updated_at, title, topic, invite_code, owner_id,
                                difficulty, hide_answers, prefer_materials, ai_retention_days)
    VALUES (now() - interval '2 days', now(), '중학 영어 독해', '영어', 'DEMENG', t2, 2, TRUE, FALSE, 90)
    RETURNING id INTO sid;

    INSERT INTO session_participants (created_at, updated_at, session_id, user_id, role, pinned)
    VALUES
        (now() - interval '2 days', now(), sid, t2, 'TEACHER', FALSE),
        (now() - interval '2 days', now(), sid, s3, 'STUDENT', FALSE),
        (now() - interval '2 days', now(), sid, s4, 'STUDENT', FALSE),
        (now() - interval '2 days', now(), sid, s5, 'STUDENT', FALSE);

    -- 영어 수업 질문
    INSERT INTO quizzes (created_at, updated_at, session_id, type, question, choices, answer_index, closes_at)
    VALUES (now() - interval '1 day', now() - interval '1 day', sid, 'CHOICE',
            'Choose the word closest in meaning to "rapid".',
            ARRAY['slow', 'quick', 'heavy', 'quiet'], 1, now() - interval '1 day' + interval '5 minutes')
    RETURNING id INTO q1;

    INSERT INTO quizzes (created_at, updated_at, session_id, type, question, model_answer, closes_at)
    VALUES (now() - interval '1 day', now() - interval '1 day', sid, 'TEXT',
            '지문의 주제를 우리말 한 문장으로 쓰세요.',
            '규칙적인 운동이 집중력과 학습 효과를 높인다.', now() - interval '1 day' + interval '10 minutes')
    RETURNING id INTO q2;

    INSERT INTO quiz_answers (created_at, updated_at, quiz_id, user_id, choice_index, correct, graded_by)
    VALUES
        (now() - interval '1 day', now() - interval '1 day', q1, s3, 1, TRUE,  'AUTO'),
        (now() - interval '1 day', now() - interval '1 day', q1, s4, 1, TRUE,  'AUTO'),
        (now() - interval '1 day', now() - interval '1 day', q1, s5, 3, FALSE, 'AUTO');

    INSERT INTO quiz_answers (created_at, updated_at, quiz_id, user_id, text, correct, graded_by, feedback,
                              ai_original_correct, ai_original_feedback)
    VALUES
        (now() - interval '1 day', now() - interval '1 day', q2, s3,
         '운동을 꾸준히 하면 공부에 집중이 잘 된다.', TRUE, 'AI', '주제를 정확히 요약했어요.',
         TRUE, '주제를 정확히 요약했어요.');

    -- 공지
    INSERT INTO notices (created_at, updated_at, session_id, author_id, title, body)
    VALUES (now() - interval '2 days', now() - interval '2 days', sid, t2, '독해 자료 업로드 예정',
            '다음 수업 전까지 지문 3개를 자료실에 올려 둘게요.');

    -- 게시판 글과 댓글
    INSERT INTO posts (created_at, updated_at, session_id, author_id, title, body)
    VALUES (now() - interval '1 day', now() - interval '1 day', sid, s4, '모르는 단어 모음',
            'rapid, consistent, improve, attention — 뜻 같이 정리해요.')
    RETURNING id INTO p1;

    INSERT INTO comments (created_at, updated_at, post_id, author_id, body)
    VALUES
        (now() - interval '1 day', now() - interval '1 day', p1, t2, 'consistent 는 "꾸준한"이에요.');

    RAISE NOTICE '영어 방(DEMENG)을 만들었습니다.';
END $$;

DO $$
DECLARE
    t1 BIGINT; t2 BIGINT;
    s3 BIGINT; s4 BIGINT; s5 BIGINT; s6 BIGINT; s7 BIGINT; s8 BIGINT;
    sid BIGINT;
    q1 BIGINT; q2 BIGINT; q3 BIGINT; q4 BIGINT;
    c1 BIGINT; c2 BIGINT; c3 BIGINT;
    p1 BIGINT; p2 BIGINT; p3 BIGINT;
BEGIN
    IF EXISTS (SELECT 1 FROM study_sessions WHERE invite_code = 'DEMMTH') THEN
        RAISE NOTICE '수학 방(DEMMTH)이 이미 있어 건너뜁니다.';
        RETURN;
    END IF;

    SELECT id INTO t1 FROM users WHERE provider = 'dev' AND provider_id = 'dev-1';
    SELECT id INTO t2 FROM users WHERE provider = 'dev' AND provider_id = 'dev-2';
    SELECT id INTO s3 FROM users WHERE provider = 'dev' AND provider_id = 'dev-3';
    SELECT id INTO s4 FROM users WHERE provider = 'dev' AND provider_id = 'dev-4';
    SELECT id INTO s5 FROM users WHERE provider = 'dev' AND provider_id = 'dev-5';
    SELECT id INTO s6 FROM users WHERE provider = 'dev' AND provider_id = 'dev-6';
    SELECT id INTO s7 FROM users WHERE provider = 'dev' AND provider_id = 'dev-7';
    SELECT id INTO s8 FROM users WHERE provider = 'dev' AND provider_id = 'dev-8';

    INSERT INTO study_sessions (created_at, updated_at, title, topic, invite_code, owner_id,
                                difficulty, hide_answers, prefer_materials, ai_retention_days, ended_at)
    VALUES (now() - interval '7 days', now() - interval '6 days', '일차함수 복습', '수학', 'DEMMTH', t1, 3,
            FALSE, FALSE, 90, now() - interval '6 days')
    RETURNING id INTO sid;

    INSERT INTO session_participants (created_at, updated_at, session_id, user_id, role, pinned)
    VALUES
        (now() - interval '7 days', now(), sid, t1, 'TEACHER', FALSE),
        (now() - interval '7 days', now(), sid, s6, 'STUDENT', FALSE),
        (now() - interval '7 days', now(), sid, s7, 'STUDENT', FALSE);

    -- 종료된 수학 수업 질문
    INSERT INTO quizzes (created_at, updated_at, session_id, type, question, choices, answer_index, closes_at)
    VALUES (now() - interval '7 days', now() - interval '7 days', sid, 'CHOICE',
            'y = 2x + 3 의 y절편은?', ARRAY['2', '3', '-3', '1.5'], 1,
            now() - interval '7 days' + interval '5 minutes')
    RETURNING id INTO q1;

    INSERT INTO quiz_answers (created_at, updated_at, quiz_id, user_id, choice_index, correct, graded_by)
    VALUES
        (now() - interval '7 days', now() - interval '7 days', q1, s6, 1, TRUE,  'AUTO'),
        (now() - interval '7 days', now() - interval '7 days', q1, s7, 0, FALSE, 'AUTO');

    RAISE NOTICE '수학 방(DEMMTH)을 만들었습니다.';
END $$;

\if :{?demo_seed_one_tx}
\else
COMMIT;
\endif
