# PT-106 AI 대화 저장 · 요약 · 이어가기 · 삭제

## 사용자 요청 요약 · PT-153 / PT-130 PM10964

FR-TUT-05의 요청 요약은 자동 앞부분 요약과 별도다. 대화 기록 상세의 `지금 대화 요약`은
`POST /api/conversations/{id}/requested-summary`를 호출한다. 로그인·CSRF·소유권 검사를 거치며,
수업 대화는 현재 참여 중인 학생만 생성할 수 있다. 종료·자진 퇴장·강제 퇴장 수업의 기록 열람과
기존 기억 저장 정책을 바꾸지 않는다. 소유권·참여 권한은 모델 직전과 직후에도 다시 확인한다.

- 요청 시점의 저장 메시지 스냅샷만 사용한다. 질문·답변 한 쌍 이상, 최대 40메시지·합계 12000자·
  메시지당 8000자(서버 UTF-16)다. 초과하면 400과 범위 안내를 반환하며 일부를 몰래 고르거나 자르지 않는다.
  이번 최소 구현에는 긴 대화의 범위 선택 UI가 없다. 생성 중 추가된 메시지는 다음 요청의 대상이다.
- SSE는 완성된 요약을 `delta {t}` 한 번과 `done {}`으로 보낸다. 출력은 최대 1000 UTF-16자다.
  실패는 `error {message}`, 사전 거절은 JSON이다. 저장 턴이 아니므로 `saved` 이벤트는 없다.
- 생성 결과는 현재 화면에만 있으며 재진입/새로고침으로 사라진다. `이 요약을 기억으로 저장`은
  기존 기억 입력란에 초안을 채울 뿐이다. 사용자가 확인·수정하고 별도로 `저장`을 눌러야 저장된다.
  기존 기억 범위·20개 상한·보관/삭제 규칙을 그대로 따른다. 자동 요약 행/활성 상태는 바꾸지 않는다.
- 기존 요약 서비스·AI 자리 제한을 재사용하고, 자동/요청 요약을 통틀어 대화별 동시 1개만 실행한다.
  요청 1회는 CHAT 예약 1개다. 모델 이전 중단·삭제·권한 회수와 자리 부족/AI 연결 실패는 기존 규칙대로 환불한다.
  모델 작업을 마친 뒤의 중단·권한 회수는 결과를 버려도 사용량을 차감한다. 별도 시간당 한도는 추가하지 않는다.
- 화면 이탈·대화 변경·중지는 응답 수신을 중단하고 늦은 결과를 버린다. 동기 내부 요약 호출은 이미 진행 중인
  모델/GPU 작업의 즉시 취소를 보장하지 않으며 끝날 때까지 자리와 대화 가드를 유지한다.
  이 동작을 PT-150의 저장 채팅 취소·확정 계약과 혼동하지 않는다.
- FastAPI의 하위 호환 `requested=true` 모드는 기존 자동 요약의 토큰 fitter를 사용하지 않는다.
  허용된 메시지 전체를 JSON 데이터로 전달한다. 모델 입력 컨텍스트 용량과 요약 품질은 실제 모델에서 별도 검증한다.

검사: `RequestedSummaryServiceTest`, `RequestedSummaryWebTest`, `AiClientSummarizeTest`,
Python `test_requested_summary.py`와 기존 요약 회귀, `node tests/requested-summary-ui.mjs`.
마지막 UI 검사는 실제 Electron Main/Preload/React와 모의 API를 사용하며 Spring·DB 종단 검사가 아니다.
실제 실행 SHA·수집 수·실패 이력·통합/배포 상태는 Jira PT-153에서 확인한다.

GAP-12 / FR-TUT-05 / NFR-SEC-11의 구현 원본. `docs/AI_WORKFLOW_CONTRACT.md` 6.5~6.7(저장 경계, 요약 호출, `ConversationMemory` 포트)을 따른다. 계약 문서 자체는 PT-113 병합 뒤 갱신한다(아래 "후속").

## 저장 경계

| 종류 | 위치 | 만드는 시점 | Agent 요청에 들어가는 방식 |
| --- | --- | --- | --- |
| 원문 메시지 | `ai_conversation_messages` | 턴이 **끝까지 완료**됐을 때 질문·답변 한 쌍을 한 트랜잭션으로 | 활성 요약 이후 최근 39개(각 8000자 자름) = `context.messages` |
| 요약 | `ai_conversation_summaries` | 턴 응답이 끝난 뒤 Spring이 FastAPI `POST /v1/agent/summarize`로 따로 생성 | 턴 시작 때 활성이던 요약 1개 = `context.summary` (`s_<id>`) |
| 기억 | `ai_memories` | 사용자가 "기억 저장"으로 직접 쓴 글(1~1000자). 화면이 요약 → 마지막 답변 순으로 미리 채운다 | 같은 (사용자, 범위) 최신 20개 = `context.memories` (`m_<id>`) |
| Agent 단기 컨텍스트 | 저장 안 함 | 턴마다 위 세 가지를 다시 조회해 조립 (캐시 없음) | `AgentContextAssembler`가 무효 요약·범위/소유자 불일치를 거른다 |

- 범위(scope): 수업 대화는 `{"kind":"session","sessionId"}`, 개인 대화는 `{"kind":"personal"}`. 기억은 같은 범위끼리만 쓰인다(수업 10의 기억은 수업 11·개인 대화에 안 들어감).
- 실패·중지·연결 끊김·도중 삭제된 턴은 아무것도 저장하지 않는다(부분 답변 저장 없음). 답변은 최대 32000자까지 저장한다.
- 중지와 저장이 겹칠 때의 확정 지점은 DB 커밋이다(PT-150). `savePair`는 대화 행 잠금을 얻은 뒤 INSERT 직전에 연결 확인을 한 번 더 하므로, **커밋 전에 감지된 중지·끊김**(잠금 대기 중 포함)은 트랜잭션을 되돌려 아무것도 저장하지 않는다. **커밋 후의 중지**는 쌍을 보존하고 뒤늦은 취소로 지우지 않는다. 이 경우 화면은 같은 질문을 같은 `clientMessageId`로 다시 보내 저장된 답을 재생받아 확인한다(새 API·실행 ID 없음). 커밋과 `saved` 전송 사이의 짧은 구간은 남으며 그때는 "저장됨"이 맞다.
- 요약 규칙(`app.ai.conversations.summary.*`): 활성 요약 뒤 메시지 중 최신 6개를 뺀 수가 20 이상이면 가장 오래된 것부터 최대 40개를 이전 요약과 함께 요약한다(첫 요약은 26번째 메시지 뒤). 요약은 원본 범위(`from_message_id`~`to_message_id`)를 저장하고, 새 요약이 생기면 이전 것은 `superseded_at`으로 남는다(활성 요약은 부분 UNIQUE로 대화당 1개).
- 요약 입력은 메시지 최대 40개이면서 글자 합계 `max-input-chars`(12000) 이내다(첫 메시지는 항상 포함, 나머지는 다음 요약으로). FastAPI는 받은 입력을 Agent와 같은 토큰 추정으로 약 2400토큰(이전 요약 600토큰 포함)에 다시 맞춘다.
- 요약은 대화당 동시에 1개, 서버 전체 `max-concurrent`개(운영 설정 1, 코드 기본 2)까지만 돈다. 자리가 없으면 기다리지 않고 건너뛴다. AiSlots 자리도 짧게(기본 5초)만 기다리고 못 얻으면 건너뛴다. CHAT 한도를 쓰지 않고, Agent 경로가 꺼져 있으면 만들지 않는다. 실패하면 이전 요약을 유지하고 로그에는 대화 id와 오류 종류만 남긴다. 저장 직전에 활성 요약이 바뀌었거나 대화가 지워졌으면 결과를 버린다.
- `AI_MAX_CONCURRENT=1`이면 요약 동안 채팅이 최대 30초 기다릴 수 있음 — 그때는 요약 동시 실행을 0/agent 요약을 끄거나 자리를 2 이상으로.
- FastAPI `/v1/agent/summarize`: 내부 키 전용, 알 수 없는 필드 422, 메시지 1~40개(각 8000자), `previousSummary` ≤4000. 빈 출력 502 `empty_summary`, 모델·스트림의 어떤 실패도 503 `llm_unavailable`. 입력·출력 본문은 로그에 남기지 않는다. 시스템 지시문에는 고정 문구만 두고, 이전 요약과 메시지는 user 메시지 안의 JSON 문자열로 보내서 그 안의 태그·화자 표시가 경계를 넘지 못한다.

## HTTP (Spring, 로그인 필요, id는 문자열)

- `GET /api/conversations?sessionId=&cursor=&limit=20` → `{items:[{id,topic,title,sessionId,messageCount,lastMessageAt,saved,savedAt}], nextCursor, hasMore, personalRetentionDays}`. `personalRetentionDays`는 서버가 실제로 쓰는 개인 보관 일수(아래 "보관 기간" B)다. sessionId가 없으면 개인 대화만, 있으면 그 수업의 내 대화만. 최근 순 keyset, limit 1~50, 잘못된 cursor 400.
- `POST /api/conversations {topic?, sessionId?}` → 201 + Location. 개인 대화는 topic(1~30자) 필수, 수업 대화는 진행 중인 수업의 학생만(참가자 아님 404, 종료 410, 선생님 403)이며 수업 주제를 쓴다. 빈 대화는 제목 없이("새 대화") 목록에 보인다.
- `GET /api/conversations/{id}` → `{id, topic, title, sessionId, messageCount, createdAt, lastMessageAt, summary:{text,updatedAt}|null, memories:[{id,text,createdAt}], saved, savedAt, personalRetentionDays}` (`POST` 201 응답도 같은 모양).
- `PUT /api/conversations/{id}/saved {saved: true|false}` → 200 `{id, saved, savedAt}`. 주인만(남의 대화·없는 대화·지운 대화 404, DB 쓰기 없음), `saved` 빠짐·null 400. 살아 있는 행을 `FOR UPDATE`로 잠근 뒤 바꾼다. 뜻은 아래 "보관 기간".
- `GET /api/conversations/{id}/messages?before=&limit=50` → 최신 페이지부터, 페이지 안은 오래된 순 `{items:[{id,role,content,createdAt}], nextBefore, hasMore}`. limit 1~100.
- `POST /api/conversations/{id}/messages {content 1..8000, clientMessageId?}` → SSE `sources` → `delta {t}` … → `agent` → `saved {userMessageId, assistantMessageId}` → `done`, 실패 시 `error {message}`. 스트림 전 거절(400/403/404/409/410/429)은 JSON `{status, message}`(한도 429는 공통 ProblemDetail). 같은 사용자의 대화 턴이 진행 중이면 429. 스트림 중 대화가 지워지면 `error "대화가 삭제되어 저장하지 않았어요"`.
- 중복 저장 방지(`clientMessageId`, UUID, HELP_CHAT과 같은 방식): 화면은 질문마다 새 UUID를 만들고, `saved` 전에 끊기거나 실패·중지된 질문을 **글자 그대로** 다시 보내면 같은 값을 쓴다(글을 고치면 새 값, 409면 버림). 서버는 소유·수업 확인(404/410/403) 뒤, 한도·모델 호출 전에 그 대화의 질문 행에서 이 값을 찾는다. 같은 질문이면 모델을 부르지 않고 SSE로 저장된 답을 다시 보낸다(`delta` 1개(저장된 답 전체) → `saved {저장된 ids}` → `done`, CHAT 한도·요약 없음). 다른 질문이면 409 JSON. 값은 질문 행 `client_message_id`에 저장되고 부분 UNIQUE `(conversation_id, client_message_id)`다. 같은 값으로 두 요청이 모두 모델까지 간 경우(다중 서버)에도 `savePair`가 대화 행 잠금 뒤 다시 찾아 이미 있으면 그 쌍을 돌려주고, 그래도 UNIQUE에 걸리면 되돌린 뒤 저장된 쌍을 `saved`로 보낸다(쌍·`message_count` 한 번만). 이때 방금 스트리밍한 답이 저장된 답과 다르면 `saved {userMessageId, assistantMessageId, answer, replaced:true}`로 저장된 답을 함께 보내고, 화면은 말풍선을 그 글로 바꾼다(새로 고침과 같게). 값이 없는 요청은 예전처럼 매번 새 턴이다.
- `POST /api/conversations/{id}/memories {text 1..1000}` → 201 `{id,text,createdAt}`. 범위당 살아 있는 기억 20개 초과 409. `DELETE /api/conversations/{id}/memories/{memoryId}` → 204(soft delete).
- `DELETE /api/conversations/{id}` → 204(soft delete). 지운 대화는 다시 지우면 404.
- 남의 대화·없는 대화·지운 대화는 목록에서 빠지고 조회·메시지·이어가기(SSE)·같은 `clientMessageId` 재생·삭제·기억 저장/삭제 모두 404이며 DB 쓰기·한도·모델 호출이 일어나지 않는다. 끝난 수업의 대화도 주인은 보고 지울 수 있다(이어가기만 410).

## 삭제

사용자가 지우는 대화·기억은 **soft delete**다(PM 결정, 2026-11-25). 물리 삭제는 유예 기간 뒤 정리 작업이 한다.

- 대화 삭제: 살아 있는 대화 행을 `FOR UPDATE`로 잠근 뒤 `UPDATE ai_conversations SET deleted_at = now` 한 번. 그 순간부터 모든 사람에게 없는 대화와 같다: 목록·상세·메시지·이어가기·재생·기억 저장/삭제가 404이고, 그 대화의 메시지·요약·기억은 어떤 조회에도 나오지 않는다. 저장소의 모든 조회가 `deleted_at IS NULL`(메시지·요약·기억은 부모 대화가 살아 있는지 `EXISTS`)로 거르므로 `StoredConversationMemory`의 이력·요약·기억(`memories(userId, scope)`도 지운 대화의 기억은 뺌), 요약기의 입력·저장(`saveSummary`가 잠글 행이 없어 버림)에 들어가지 않는다. 스트리밍 중에 지워지면 `savePair`가 잠글 행을 못 찾아 기존 `error "대화가 삭제되어 저장하지 않았어요"`로 끝난다.
- 기억 삭제: 살아 있는 대화 행을 `FOR UPDATE`로 잠근 뒤(동시에 들어온 대화 삭제는 먼저 끝났으면 404, 아니면 이 트랜잭션을 기다림) `UPDATE ai_memories SET deleted_at = now`. UPDATE 자체도 부모 대화가 살아 있어야 하며 0행이면 404. 즉시 상세·다음 턴 기억·20개 상한에서 빠진다(계약 6.6의 `deletedAt IS NULL`). 지운 대화의 기억도 상한에 세지 않는다.
- 물리 삭제(유예): `app.ai.conversations.deleted-purge-days`(환경변수 `AI_CONVERSATION_DELETED_PURGE_DAYS`) 기본 **30일**(PT-13 결정 2026-11-26으로 유지). 1시간마다 `deleted_at < 지금 - N일`인 대화(메시지·요약·기억은 `ON DELETE CASCADE`)와 기억을 `retention-batch-size`(500)개씩 지운다. 지금 잠긴 행은 `FOR UPDATE SKIP LOCKED`로 건너뛰고, 바깥 `DELETE`가 `deleted_at < ?`를 다시 확인한다. **값은 1 이상만 허용**하고 0·음수는 시작할 때 설정 오류로 막는다("0 = 삭제 즉시 물리 삭제"는 삭제 경로가 둘이 되어 지원하지 않음).
- 인덱스(V21): 목록 `(user_id, session_id, last_message_at DESC, id DESC) WHERE deleted_at IS NULL`, 기억 범위 `(user_id, session_id, created_at DESC, id DESC) WHERE deleted_at IS NULL`, 정리 대상 `(deleted_at, id) WHERE deleted_at IS NOT NULL`(대화·기억 각각). 보관 기간용 인덱스는 V24(아래 "보관 기간")가 바꿨다.
- 회원 탈퇴: 대화·메시지·요약·기억을 지우지 않는다. PM 결정(2026-11-26, PT-13)으로 `users` 행을 익명화(`AccountCleanup.anonymize`)만 하므로 FK `ON DELETE CASCADE`가 동작하지 않는다.
- 수업 삭제: `session_id` FK가 `ON DELETE CASCADE`라 그 수업의 대화도 물리 삭제된다.
- 계약 문서: `docs/AI_WORKFLOW_CONTRACT.md` 6.6의 "대화 삭제 → 메시지·요약 삭제" 문구는 PR #60 병합 뒤 "soft delete 후 유예 기간 뒤 물리 삭제"로 고쳐야 한다(이 PR에서는 계약 문서를 고치지 않음).
- 남은 위험: 턴이 열린 뒤 대화가 지워지면 Agent 경로는 저장 이력·요약을 쓰지 않는다(같은 범위의 살아 있는 다른 대화의 기억은 씀). `StoredConversationMemory`는 턴 시작 때 사본을 쓰지 않고 recall 시점에 `ConversationRecallReader.read` 한 번으로 생존 확인·묶인 요약·이력(묶인 요약 범위 뒤 최근 39개, 각 8000자)·기억을 **읽기 전용 REPEATABLE READ 트랜잭션 하나**(같은 스냅샷)에서 읽는다. 그래서 결과는 전부 아니면 전무다: 살아 있던 시점의 일관된 내용이거나, 지워졌으면 이력·요약이 비어 있다(같은 범위의 살아 있는 다른 대화 기억만 씀). 남는 창은 스냅샷을 잡은 뒤 삭제가 끝난 경우뿐이다(삭제 전의 일관된 내용으로 그 턴의 Agent 요청 하나가 만들어짐, 저장은 막힘). JUnit은 MVCC를 흉내낼 수 없어 트랜잭션 속성과 읽기 경로가 이 메서드 하나뿐인지만 확인한다. 같은 `clientMessageId` 재생은 SSE로 보내기 직전에 live 경로로 저장된 쌍을 다시 읽고, 그사이 지워졌으면 `delta`·`saved` 없이 `error "대화를 찾을 수 없어요"`(지운 대화를 물었을 때와 같은 404 의미)로 끝난다.
 Agent가 꺼진 기존 경로는 턴을 열 때 만든 `ChatRequest.messages` 사본을 그대로 쓴다(그 턴의 저장은 막힘). 요약기는 자리(요약 자리·AiSlots)를 얻은 뒤 모델 호출 직전에 대화가 살아 있는지 다시 확인하고 지워졌으면 건너뛴다. 그 확인과 모델 호출 사이(또는 호출 도중)에 지워지면 그 대화의 메시지가 요약 모델에 한 번 갈 수 있다(결과는 저장 직전 확인에서 버려짐) — 남은 아주 짧은 창이다.
- 요약이 밀린 경우(자리 없음·모델 실패·Agent를 나중에 켬): 활성 요약 끝과 최근 39개 사이의 메시지는 요약에도 이력에도 들어가지 않는다. 다음 요약이 따라잡을 때까지의 차이이며 리코 테스트(AC-1·AC-19)가 이 창 계산을 고정하고 있다. 단일 메시지 삭제(요약 `invalidated_at`)는 이번 범위가 아니다(컬럼만 준비).

## 보관 기간 (PT-13 PM 결정, 2026-11-26)

`ConversationRetention`이 1시간마다(시작 10분 뒤부터) 세 단계를 따로 돌린다: 삭제 유예 → A 수업 → B 개인. 한 단계가 실패해도(로그에는 오류 종류만) 나머지는 돈다. 모두 **물리 삭제**(기존 보관 작업과 같음)이며 메시지·요약·그 대화의 기억은 `ON DELETE CASCADE`로 같이 지워진다. 한 문장에 `retention-batch-size`(500)개씩, 잠긴 행(저장 중인 턴·저장 토글)은 `FOR UPDATE SKIP LOCKED`로 건너뛰고 다음 시간에 다시 본다.

| 종류 | 언제 지우나 | 설정 | "저장"한 대화 |
| --- | --- | --- | --- |
| A. 수업 대화 (`session_id` 있음) | 수업이 끝나고(`ended_at`) 그 수업의 `ai_retention_days`일이 지난 뒤(`ended_at + N일 < 지금`). 0 = 종료 직후(다음 정리 때). **진행 중인 수업은 지우지 않는다** | 선생님이 수업마다 정함: 0~90일, 방 만들 때 **필수**(기본값 없음), 나중에 바꿀 수 있음 | 남김 |
| A'. 그 수업의 수업 범위 기억 (`ai_memories.session_id`) | A와 같은 때. 기억은 대화가 아니라 (사용자, 범위) 단위라 **저장한 대화에서 쓴 기억도 지운다** | A와 같음 | 기억은 지워짐 |
| B. 개인 대화 (`session_id` 없음) | 마지막 활동(`last_message_at`, 메시지가 없으면 만든 시각) 뒤 30일 | `app.ai.conversations.personal-retention-days`(환경변수 `AI_CONVERSATION_PERSONAL_RETENTION_DAYS`) 기본 30, 1 이상(0·음수는 시작할 때 설정 오류) | 남김 |
| 사용자가 지운 대화·기억 | `deleted_at` 뒤 30일 | `deleted-purge-days` 기본 30, 1 이상 (위 "삭제") | 지운 것은 저장 여부와 관계없이 유예 뒤 삭제 |

- 지운(soft delete) 대화도 A·B 기준이 지나면 바로 물리 삭제한다(예전 비활성 보관과 같음). 단, 저장한 뒤 지운 대화는 A·B가 건너뛰고 삭제 유예가 지운다.
- 저장(C): 주인이 `PUT /api/conversations/{id}/saved {"saved":true}`로 표시하면 `saved_at`이 채워지고 A·B 모두에서 빠진다. 사용자가 직접 지울 때까지 남는다. `{"saved":false}`면 다시 보관 기간을 따른다(이미 기준이 지났으면 다음 정리 때 지워짐). 다시 저장해도 처음 시각을 유지하고, 저장은 마지막 활동 시각을 바꾸지 않는다. 끝난 수업의 대화도 저장할 수 있다.
- 수업 보관 일수: `study_sessions.ai_retention_days SMALLINT CHECK (0..90)`. `POST /api/sessions`에 `aiRetentionDays`(Integer, `@NotNull @Min(0) @Max(90)`, 빠지거나 범위 밖이면 400)가 필수이고, 세션 응답(`SessionResponse.aiRetentionDays`)에 모두(학생 포함) 보인다. 선생님은 `PUT /api/sessions/{id}/ai-retention {"aiRetentionDays":0..90}`으로 바꾼다(비참가자 404, 학생 403, **끝난 수업도 가능** — 줄이면 이미 지난 대화는 다음 정리 때 지워짐).
- 기존 수업(V24 이전): 마이그레이션이 **90일(최대)** 로 채웠다. 이 결정 전에 쌓인 대화가 허용 최대보다 일찍 지워지지 않게 하려는 값이다. 컬럼은 nullable로 두었고(API 밖에서 넣은 행, 예: DB 검사용 합성 행), 정리 작업은 NULL을 90으로 본다.
- 수업 쪽 남은 차이: 끝난 수업의 저장한 대화에서도 "기억 저장"은 막지 않으므로, 보관 기간이 지난 수업에서 새로 저장한 기억은 다음 정리 때 지워진다. 화면은 저장한 수업 대화에 "이 수업의 기억은 수업 보관 기간이 지나면 지워져요"라고 알린다.
- 인덱스(V24): 개인 후보 `(last_message_at, id) WHERE session_id IS NULL AND saved_at IS NULL`, 수업 후보 `(session_id, id) WHERE session_id IS NOT NULL AND saved_at IS NULL`, 끝난 수업 `study_sessions (ended_at) WHERE ended_at IS NOT NULL`(쿼리는 `ended_at < 지금`을 같이 걸어 이 인덱스로 좁힌다). 예전 비활성 보관용 `idx_ai_conversations_last_message`(모든 행)는 지웠다.
- SQL 모양: A는 `DELETE FROM ai_conversations WHERE saved_at IS NULL AND id IN (SELECT c.id FROM ai_conversations c JOIN study_sessions s ... ORDER BY c.id LIMIT ? FOR UPDATE OF c SKIP LOCKED FOR SHARE OF s SKIP LOCKED)`, A'는 같은 조건·잠금의 `ai_memories`, B는 바깥 `DELETE`가 `session_id IS NULL AND saved_at IS NULL AND last_message_at < ?`를 다시 확인한다(그사이 저장되거나 새 턴이 저장된 대화는 남음).
- 기간 변경과 정리의 경합(Codex P1): A·A'는 수업 행을 `FOR SHARE OF s SKIP LOCKED`로 잠근다. 이 잠금은 선생님의 기간 변경(·수업 종료) `UPDATE study_sessions`의 행 잠금과 충돌한다(`FOR KEY SHARE`는 키가 아닌 열의 UPDATE와 충돌하지 않아 쓰지 않음). 변경 트랜잭션이 열려 있으면 그 수업은 이번 정리에서 건너뛰고(다음 시간에 새 기간으로 판단), 변경이 정리 문장의 스냅샷 뒤에 커밋됐으면 행을 잠글 때 READ COMMITTED가 최신 행으로 `ended_at + ai_retention_days`를 다시 평가하며, 정리가 먼저 잠그면 변경이 그 문장(자동 커밋 한 문장)이 끝날 때까지 기다린다. 정리 쪽 잠금은 모두 `SKIP LOCKED`라 기다리지 않으므로 교착이 생기지 않는다.
- 화면: 방 만들기와 선생님 설정 탭에서 0~90 사이 아무 정수(일)를 숫자 칸에 쓰거나 빠른 선택(종료 직후·7·30·60·90일)을 누른다. 기본값은 없고, 비었거나 정수가 아니거나 범위 밖이면 버튼이 막히고 안내가 나온다.
- 개인 보관 안내(Codex 2회차): 화면은 개인 대화 일수를 고정하지 않고 대화 목록·상세 응답의 `personalRetentionDays`(= `app.ai.conversations.personal-retention-days`, 운영에서 `AI_CONVERSATION_PERSONAL_RETENTION_DAYS`로 바꾼 값)를 안내에 쓴다. 응답에 없거나 1 이상 정수가 아니면(예: 예전 서버) 30으로 대체한다. 수업 대화 안내는 그 수업의 `aiRetentionDays`를 쓴다.
- 예전 설정 `app.ai.conversations.retention-days`(`AI_CONVERSATION_RETENTION_DAYS`, 0 = 끔)는 없앴다. 그 환경변수를 넣어도 이제 아무 효과가 없다.

## 대화 전달(명시적 인자)과 후속

`ConversationTurnService`가 `tutor.openChat` / `tutor.chat`을 직접 부른다. 저장 대화 턴은 `ConversationService.prepareTurn`이 서버에서 만든 `ConversationMemory.StoredConversation`(사용자, 범위, 대화, 요약 id, 이력 창 시작)을 `TutorService.chat`의 마지막 인자로 넘기고, `AgentContextAssembler.assemble` → `ConversationMemory.recall`까지 인자로 그대로 간다. `StoredConversationMemory`는 이 값이 있고 사용자·범위가 같을 때만 저장 데이터를 쓰고, 없으면(`/api/tutor/chat`) 화면 이력만 쓴다(기존 동작과 같음). 화면 입력(`ChatRequest`)에는 대화 정보를 싣지 않는다.

- 예전에는 `ConversationBinding`(ThreadLocal)에 묶었다. 이 방식은 컨텍스트를 호출 스레드에서 동기로 조립해야만 맞았다: SSE 스트림이 다른 스레드에서 이어지면 비고, 재사용 스레드에 남을 위험이 있었다. 지금은 스레드와 무관하며 `ConversationExplicitPassingTest`와 `ConversationTurnAgentIntegrationTest`(다른 스레드에서 recall, 재사용 스레드에 남지 않음)가 지킨다.
- 남은 후속: `ConversationTurnController`와 `TutorController`의 SSE 처리 통합, `src/api/sse.js`와 `tutor.js` 파서 통합, ChatPage · SessionPage · 위젯의 자동 저장과 진입 링크, 계약 6.5의 기억 생성 기준 갱신, 계약 6.6의 대화 삭제 문구를 soft delete로 갱신.
- 알려진 차이: 실패한 턴도 답변 조각이 나온 뒤면 CHAT 한도는 차감된다(PT-97 규칙) — 저장은 안 됨. 저장 직후 연결이 끊긴 턴은 화면에 실패로 보이지만 저장은 됐다: 같은 글을 다시 보내면 위 재생으로 한 번만 보이고, 글을 고쳐 보내거나 화면을 새로 고쳐 입력이 사라지면 새 턴이 된다(그때는 목록·새로 고침에서 앞 쌍이 보인다). 재생도 턴 자리를 잠깐 쓰므로 앞 턴이 아직 정리 중이면 429일 수 있다. 빈 대화 행 수에 상한이 없다(후속). 기억 20개 상한은 범위 단위 advisory 잠금(`pg_advisory_xact_lock`)으로 세운다. 상세 화면은 이 대화의 기억만 보여 주므로 범위 전체 기억 목록 화면은 후속이다. 턴 중복 방지·요약 자리는 서버 메모리 기준이라 다중 서버 잠금은 없다.

## 검증 경계

JUnit(`learning.conversation.*`, `AiClientSummarizeTest`)은 DB 없이 메모리 저장소와 SQL 문자열 검사로 확인한다(soft delete 필터·정리 SQL 모양·V21 컬럼/인덱스 문자열 포함, 실제 PostgreSQL 실행 계획은 확인 안 함). pytest `tests/test_agent_summarize.py`는 모델을 가짜로 바꿔 확인한다. node:test `tests/conversations.test.mjs`는 API 모듈과 화면 상태 함수다. 실제 PostgreSQL에서의 V21(CASCADE · 부분 UNIQUE) 적용, Playwright·Electron 실행, 실제 모델 요약 품질은 확인하지 않았다.

보관 기간(PT-13): JUnit `ConversationRetentionTest`(메모리 저장소: 수업 만료 삭제 · 기간 안 유지 · 진행 중 수업 유지 · 0일 · NULL=90 · 저장 유지와 수업 기억 삭제 · 개인 30일 · 빈 대화 · 저장 해제), `JdbcConversationStoreRetentionSqlTest`(SQL 모양), `ConversationRetentionMigrationTest`(V24 문자열), `ConversationSaveToggleWebTest`(저장 토글 권한 · 응답 필드), `ConversationPersonalRetentionWebTest`(목록·상세·생성 응답의 `personalRetentionDays`가 설정값을 따름, Spring 바인딩 포함), `StudySessionAiRetentionTest` · `StudySessionAiRetentionWebTest`(필수 · 0..90 검증 400, 선생님만). 실제 PostgreSQL 검사는 `./gradlew conversationDbTest`(`ConversationRetentionPostgresTest`, `test`에서 제외, 일회용 DB `CONVERSATION_TEST_DB_URL=jdbc:postgresql://127.0.0.1:PORT/tutipal_conversation_e2e`, `CONVERSATION_TEST_DB_ALLOW_RESET=disposable`, `CONVERSATION_TEST_DB_PASSWORD`; env가 없으면 skip 대신 실패)로 V23 → 기존 수업 → V24 채움 · CHECK · 수업/개인 보관 삭제 · CASCADE · 저장 토글 · SKIP LOCKED · 기간 변경이 열린 수업 건너뛰기 · 정리 중 기간 변경 대기를 확인하며, CI `review-checks.yml`이 돌린다. node:test `tests/aiRetention.test.mjs`는 보관 기간 선택 · 안내 문구 · 저장 API다.


## PT-124 저장 API의 화면 요약 (2026-11-29)

PM10950/10952 승인. `POST /api/conversations/{id}/messages`에 선택 필드 `screenSummary`를 추가한다.
문자열 최대4000 UTF-16 단위, 초과/숫자/boolean/배열/객체는400. 생략/null/빈 문자열은 허용하고 구형 요청은 그대로 동작한다.
MessageRequest → ConversationTurnController → ConversationTurnService → ConversationService.prepareTurn에서
해당 턴의 ChatRequest에만 전달한다. topic/sessionId는 서버 소유 대화에서 결정하며 client가 변경하지 않는다.
요약 원문을 질문·대화DB·요약·기억에 저장하지 않는다. AI 답변에 화면 유래 내용이 포함될 수 있으므로
화면 관련 정보가 전혀 저장되지 않는다고 안내하지 않는다. 다음 요청에서 요약이 없으면 null이며 이전 요약은 복원하지 않는다.

동일 clientMessageId/content는 요약 변경 여부와 관계없이 기존 쌍을 먼저 재생한다(AI/CHAT 추가 없음).
위젯 구현 시 같은 키와 같은 요약 snapshot을 재사용하고, 맥락 무효화 시 옛 요약을 사용하지 않는 책임은 화면에 있다.
권한·동시턴·saved/done·중지·삭제·보관 조건은 기존 계약을 유지한다. 새 endpoint/migration 없음.
이번 변경은 서버 최소 확장만이며 위젯 저장 전송·대화ID 수명·기록열기 IPC와 과거 출처/추천 복원은 포함하지 않는다.
