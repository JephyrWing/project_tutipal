# PT-53 복습 제안·삭제·화면 분석 경계 검사

## U2 캡처·재시도·삭제 중 수집 경계 (2026-11-24)

기준 develop `4d50d891eb72010e4815ea55a045aab642223c9f`, FR-SCR-01·02 / FR-REV-01·02·03 / NFR-PRV-01.
아래 U1 결과는 당시 이력이며 U2 새 검사를 대신하지 않는다.

- `screenAnalysis.js`가 위젯의 캡처·분석·기록을 하나의 수명주기로 처리한다. 선택 창 종료 시 이후 캡처를 중단하고 명시적 재선택 때 다시 시작한다.
- 변경 감지 자체는 기존 Electron 해시를 사용하되, 자동 분석 성공 전까지 같은 화면도 다음 40초 주기에 재시도한다. 503·일반 오류 모두 적용한다. 원본 이미지나 실패 요청을 재시도용으로 보관하지 않고 다음 주기에 새로 캡처한다.
- 일시정지·끄기·창 변경·삭제 시작/종료는 이전 분석 응답과 수집 응답을 무효화하고 제안을 비운다. 삭제 중에는 새 캡처·분석·수집을 시작하지 않는다. 진행 중 HTTP 요청은 취소했다고 주장하지 않으며 결과 표시·후속 수집을 차단한다.
- 삭제 API 래퍼가 신뢰된 Electron Main에 시작을 알린다. Main은 위젯의 무효화 확인 응답을 기다린 뒤 DELETE를 허용한다. 5초 내 준비되지 않으면 삭제를 시작하지 않고 오류를 보여 준다. 삭제 성공/실패 모두 finally에서 수집 일시중단을 해제한다. 창이 닫히면 Main의 대기 상태도 해제한다.
- V15는 `users.review_generation BIGINT NOT NULL DEFAULT 0`만 추가한다. 기존 사용자·복습 기록과 V1~V14를 변경/삭제하지 않는다. 외부 API 요청·응답 계약과 별도 동의 없는 현행 정책은 유지한다.
- Spring은 수집 시작 세대를 읽고 임베딩을 **행 잠금 밖에서** 계산한다. 저장 시 사용자 행을 잠그고 세대가 같은 경우에만 묶음 생성/갱신·제안을 같은 트랜잭션에서 수행한다. 본인 개별/전체 삭제는 같은 사용자 행의 세대를 올리고 삭제한다. 따라서 삭제 전 계산 중이던 수집은 폐기되고, 먼저 저장 잠금을 잡은 수집은 완료 후 삭제된다. 다른 사용자의 세대·기록은 건드리지 않는다.
- 개별 삭제도 본인의 모든 진행 중인 옛 수집을 무효화한다. 다른 기존 기록을 삭제하는 의미는 아니다. 삭제는 분석 끄기와 독립적이며 완료 후 **새** 분석으로 기록이 다시 모일 수 있음을 삭제 확인창에서 안내한다.

검사 구분:

1. `node --test tests/*.test.mjs`: 고정 시계·지연 Promise로 종료/중지/실패/삭제 순서와 후속 쓰기 차단을 확인한다. 수집 응답 지연, 재개, 중복 작업 방지도 포함한다.
2. `reviewDbTest`: 기존 10건 + 임베딩 중 전체/개별 삭제, 세대 격리, 저장 잠금이 먼저인 순서 4건. 일회용 실제 PostgreSQL에서 V14 기존 행을 만든 뒤 V15 전진 적용·보존도 확인한다.
3. `review-widget.spec.js`: 실제 React 위젯·Main/preload·Spring/DB 삭제 경로를 실행한다. **캡처·분석·observe 응답은 합성**이며 실제 사용자 화면/외부 모델을 읽지 않는다. 창 종료, 같은 화면 503 재시도, pause/off/delete 제안 정리, 늦은 수집 응답, 삭제 실패 후 새 수집을 확인한다.

실제 장비의 창 종료/OS 캡처·모델 품질, 화면 이미지 로그 전수검사, FR-REV-04 오답 Agent 연동은 이 합성 UI 검사만으로 통과 처리하지 않는다. 운영 DB 적용·기존 서버 재시작/배포도 별도다.

U2 로컬 실행 증거 (Windows, Java 21.0.13.1 / Gradle 9.5.1 / Node 24.22.3):

- `gradlew.bat test bootJar --no-daemon`: JUnit 96 수집/실행/통과, 실패·오류·skip 0, 종료 0. XML 시작 UTC 2026-11-24 03:08:15.149~03:08:21.052 (KST 12:08). 최초 일반 실행은 96 중 1 실패: 임베딩 실패 검사에서 기존 `verifyNoInteractions(store)`가 새 세대 조회까지 금지했다. 쓰기 없음은 유지하되 세대 조회만 허용하도록 검사 기대를 갱신한 후 재실행했다. 최초 실행 시작/종료 시각은 미수집이다.
- `gradlew.bat reviewDbTest --no-daemon`: 14 수집/실행/통과, 실패·오류·skip 0, 종료 0. UTC 03:06:04.618~03:06:31.825 (KST 12:06), XML 03:06:24.322Z. 전용 PostgreSQL17.12/pgvector, V14→V15 보존·경합 포함. 실제 기존 사용자 DB가 아닌 합성 사용자/행만 사용했다.
- `node --test tests/*.test.mjs`: 58 수집/실행/통과, 실패·skip 0 (신규 11 포함), 종료 0. `npm run check` 종료 0. UTC 03:11:13.305~03:11:15.307 (KST 12:11).
- `npm run build`: 종료 0. `npm run test:e2e -- review-widget.spec.js review-history.spec.js`: 7 수집/실행/통과, 실패·skip 0 (신규 위젯 4+기존 기록 3), 종료 0. UTC 03:11:45.321~03:12:22.356 (KST 12:11~12:12). 별도 빈 PostgreSQL V1~V15, Spring 28080, 임시 Electron 프로필·합성 캡처/분석/수집 응답. 이전 3건 UI 실행을 중복 합산하지 않는다.
- 빌드 성공은 기능 통과 수에 포함하지 않는다. 원격 실행·최종 SHA/PR/병합 여부는 PT-53·PT-73 Jira 원기록에서 확인한다.

---

## U1 당시 기준과 결과

기준: TUTIPAL-baseline-v2 / jira_drive-v3, FR-REV-01·02·03.
base develop: `7ba174d0664fd584b5896f9507eba293c54a1a9f`.

## 검사와 발견한 결함

고정 시계·모의 AI/저장소 단위 검사와 실제 SecurityConfig/Controller/Service 웹 검사, 실제 PostgreSQL/pgvector 검사를 구분한다. 외부 모델, 실제 화면 캡처, 운영 DB는 사용하지 않는다.

보완 전 실제 실패:

1. 이전 제안 후 정확히 24시간이 되면 `isBefore` 조건 때문에 재제안하지 않았다.
2. 같은 기존 묶음의 동일 조회 결과로 8개 요청이 동시에 제안하면 8개 모두 제안을 반환했다.
3. 조회 후 삭제된 기록의 오래된 결과로도 제안을 반환했다.

보완: 서비스의 24시간 경계는 포함한다. DB가 `suggested_at <= cutoff`와 현재 횟수/시간을 한 UPDATE에서 검사하고 갱신 성공한 요청만 제안을 반환한다. 행이 삭제되거나 집계가 초기화되거나 다른 요청이 이미 제안한 경우에는 갱신하지 않는다. API의 요청/응답과 스키마는 유지한다.

이 갱신은 이미 저장된 같은 묶음의 중복 제안을 방지한다. 동시에 새 요약을 최초 수집할 때 비슷한 묶음이 여러 개 생성되는 문제나 위젯에서 제안이 사용자에게 실제 노출됐는지에 대한 전달 보장은 이번 검사 범위가 아니다. 기존대로 서버가 제안을 발행할 때 시간을 기록한다.

## 유지하는 동작과 정책 한계

- 기본 제안 조건: 횟수 3회 이상 **또는** 시간 600초 이상.
- 재제안: 같은 묶음에서 직전 제안 후 24시간 이상. 한국 시간 자정으로 초기화하는 달력 날짜 정책으로 바꾸지 않는다.
- 기존 최근 7일 집계는 개별 관찰 이력이 없는 근사 창이다. first_seen이 창보다 오래되면 횟수/시간을 초기화한다. 정확한 rolling 7일 기록이나 새 테이블을 이번에 도입하지 않는다.
- 동일 화면 시간 추가는 마지막 관찰 이후 3분 이내에만 허용하고, 클라이언트 초는 0~120 범위로 제한한다.
- 임베딩/저장소 실패는 observe의 recorded=false로 처리한다. 실제 임베딩 품질과 모델 준비는 별도다.
- 본인 ID는 세션 principal에서만 얻는다. 목록·상세·삭제에 다른 userId를 보내도 대상을 바꾸지 않는다.
- 상세의 타인/없는 ID는 404. 개별/전체 DELETE는 기존대로 멱등 204이며, 타인/없는 ID는 실제 삭제 0행이다. 미인증과 CSRF 거절은 별도로 검사한다.
- 삭제는 본인 기록에만 적용하며 다른 사용자 행은 보존한다. 별도 복습 동의 UI/API를 다시 추가하지 않는다.

## 검사 실행

```powershell
# 외부 DB 없는 기본 검사(경계·인증·CSRF·principal 포함)
.\gradlew.bat test bootJar --no-daemon

# 실제 DB 검사, 이 검사만의 일회용 PostgreSQL/pgvector가 필요
.\gradlew.bat reviewDbTest --no-daemon
```

reviewDbTest 환경변수:

- REVIEW_TEST_DB_URL: `jdbc:postgresql://127.0.0.1:<port>/tutipal_review_e2e`
- REVIEW_TEST_DB_PASSWORD: 일회용 비밀값. 공개 로그/문서에 값을 기록하지 않는다.
- REVIEW_TEST_DB_ALLOW_RESET: `disposable`
- DB 사용자와 DB 이름은 모두 `tutipal_review_e2e`다. 로컬 .env를 읽지 않는다.

URL·명시적 초기화 허용·비밀번호가 없으면 검사는 실패한다. skip으로 통과시키지 않는다. 이 전용 DB에 Flyway V1~V14를 적용하고 합성 사용자 101/202의 복습 기록만 사용한다. 매 사례 전에 전용 DB의 review_items를 비우므로 개인/운영 DB를 지정하지 않는다.

기본 test는 ReviewStorePostgresTest를 제외하며 DB 없는 검사만 실행한다. reviewDbTest는 같은 컴파일 결과에서 해당 DB 클래스만 실행한다. 보고서는 각각 build/test-results/test와 build/test-results/reviewDbTest이며, 기본 검사와 DB 검사를 중복 집계하지 않는다. 새 라이브러리나 lockfile 변경은 없다.

CI의 Review PostgreSQL checks 워크플로는 기존 infra/postgres/Dockerfile로 일회용 DB를 만들고, 마스킹한 난수 비밀번호와 loopback 포트를 사용한다. 전용 task의 실제 수집·실행·실패·skip을 집계하고 보고서를 게시하며, 해당 실행의 컨테이너만 종료한다. 실행 결과와 전체 SHA·환경·UTC/KST 시각은 Jira PT-53·PT-73에서 추적한다.

## 범위와 인계

PT-54 PR #27의 history 목록·페이지·설정 변경과 별도다. ReviewService/ReviewStore가 공유 파일이므로 해당 변경을 보존하고 실제 병합 전 충돌을 대조한다. 위젯 육안 확인, 실계정 OAuth, 실제 모델 품질, 오답 조회·Agent/PT-85·변형 문제 종단 연결과 정확한 보관/삭제 정책은 이번 단위에서 완료 처리하지 않는다.

직접 Drive 산출물은 없다. 제안 경계/원자적 발행·추가 검사와 CI에 대한 파생 설계·검사 현황의 중앙 반영 필요는 Jira에서 Aileron에 인계한다. PM 완료와 실제 develop 병합/운영 적용은 별도다.


## PT53-VISIT-POLICY-20261130-v1 후속 — PT-129 확정 정책

기준 develop `ef5c0c3e0f1b9813abea4d086afeeca888362cf0`, 예약 [11270](https://gad03302.atlassian.net/browse/PT-53?focusedCommentId=11270).
정책 원본 [PT-129 10953](https://gad03302.atlassian.net/browse/PT-129?focusedCommentId=10953)·[10963](https://gad03302.atlassian.net/browse/PT-129?focusedCommentId=10963), 명세557059 d1:4013의 11/29 PM 결정 절. 기존 위 검사들은 당시 버전의 증거이며 새 집계 검사를 대신하지 않는다.

| 항목 | 이전 코드 | 후속 구현 |
| --- | --- | --- |
| 집계 창 | 7일 근사 | 30일 근사. 별도 visit_window_start 기준 초기화 |
| 횟수 | 유사 요약마다 +1 | 해당 묶음 마지막 관찰 공백 >=180초인 다음 관찰만 +1 |
| 연속 관찰/짧은 전환 | 재요약으로 증가 가능 | 해당 내용 공백 <180초이면 같은 방문 |
| 이전 데이터 | 과거 요약 횟수 | V37 legacy_seen_count/seconds 보존, 새 집계0부터 시작 |
| 시간 | 입력 초 합산 | 첫 관찰/긴 공백0, 서버 간격·클라이언트 확인시간·120초 상한 중 최소 |
| 재전송 | 식별 없음 | 선택 observationId 사용자별30일 중복방지. 삭제 후에도 ID만 유지 |
| 제안 | 3회 OR600초, 서버제안24시간 | 유지. 동시 제안 CAS 유지 |

기존 V1~35, 실제 env/DB·이미지·모델·대화/화면 취소 계약·배포는 수정하지 않는다. 적용은 신규 V37을 포함하는 배포가 필요하다. 기존 기록의 최초/최근/서버제안 시각·요약·벡터는 보존한다. 정확한 rolling·실제 집중도·학습 효과는 검증 범위 밖이다.

실행 결과·시각·최종 SHA·최초 실패·재실행·통합 및 PM 대기는 PT-53의 이번 실행 댓글에 기록한다. 명령:

```powershell
# Java21, 일회용 loopback tutipal_review_e2e만 사용
./gradlew.bat test --tests 'com.my.tutipal_back.learning.review.*' --no-daemon --offline
./gradlew.bat reviewDbTest --no-daemon --offline
# Node24.22.3
node --test tests/screenAnalysis.test.mjs
npm run check
npm run build
# 실제 Main/Preload/React + 일회용 Spring/DB, 화면/API 일부는 합성
npx --no-install playwright test tests/e2e/review-widget.spec.js
```


### 로컬 실행 (2026-11-30 KST)

- Java21/Gradle9.5.1: 15:18:28~15:20:30 `test --tests 'com.my.tutipal_back.learning.review.*' reviewDbTest bootJar --no-daemon --offline` exit0. JUnit38/38, PostgreSQL20/20, 실패/오류/skip0. V14 기존행→V36 이행 및 V1→V36 새설치 확인. 일회용 PostgreSQL17.12/pgvector, 합성 임베딩.
- Node24.22.3: 15:17:41~15:18:00 수명주기39/39, check/build exit0. 빌드는 기능 검사 수에 포함하지 않음.
- 실제 Electron/Main/Preload/React + 별도 Spring/DB: 15:20:51~15:22:07 `playwright test tests/e2e/review-widget.spec.js` 4/4, 실패/skip0. 캡처·화면분석 응답·관찰 응답은 합성, 삭제는 실제 API/DB. 관찰 ID 전달·정지·끄기·실패·늦은 응답·삭제 성공/실패 검증.
- JAR SHA256 `c14fcecb2a619a37c33bb1595fcfecc47ef937e3c854409c4a7bf0254f3468f7`.
- 최초 실행 장애: 샌드박스 기본 Gradle cache 경로(C:/.gradle) 생성 실패 후 기존 사용자 캐시로 실행; Gradle 복합 명령에서 --tests 위치 오류(15:17:42~15:18:02, exit1)를 위 최종 명령으로 수정. Electron 최초15:19:51~15:20:24는 전용DB의 vector 확장 생성 권한으로 앱 기동 실패(기능 검사0). 해당 일회용DB에 확장을 미리 생성해 위 재실행4/4 통과. 제품 원인 수정으로 보고하지 않음.
- 검사 뒤 원격 develop `44712146ff0b35d3adac3b1da0d8ca8eb0f8e9d2`로 기준 이동. 추가 변경은 auth-recovery.spec.js 한 파일이며 이 실행의 제품/검사 경로와 겹치지 않음. 최종 head의 CI·실제 merge·브랜치 정리·중앙 반영/PM 확인은 Jira 별도 기록.


## PT53-MIGRATION-RENUMBER-20261130-v1 — 통합 번호 중복 보완

PR149 merge `f03686f1a30a0eff221a71a385865b3e8abd7e5d`의 통합 확인에서 PT142 PR147의 `V36__quiz_answer_gradings.sql`(검사 대기 중 먼저 병합)과 복습 V36 중복을 발견했다. 열린 PR의 번호 예약 대조 누락을 [PT53 11321](https://gad03302.atlassian.net/browse/PT-53?focusedCommentId=11321)에 정정했다. 이전 최종 head CI 성공과 실제 통합 결과를 구분한다.

사용자의 명시 예외 승인 [11322](https://gad03302.atlassian.net/browse/PT-53?focusedCommentId=11322)으로 **복습 파일만 V37로 이름을 변경**한다. SQL 본문 SHA256은 원래 V36과 동일하며 PT142 V36 및 이미 적용된 DB 이력은 수정하지 않는다. 관련 공유 범위는 [PT142 11323](https://gad03302.atlassian.net/browse/PT-142?focusedCommentId=11323)에 연결했다. 기능·API·집계 임계값·보관 정책 변경은 없다. 운영 DB repair/초기화·배포는 수행하지 않는다.

이번 기준 `f03686f1a30a0eff221a71a385865b3e8abd7e5d`에서 reviewDbTest는 V14 기존 기록을 보존한 채 **V36 퀴즈 선적용→V37 복습 이행**을 명시적으로 검증한다. schemaDbTest의 기존 퀴즈 V36 이관·제약 검사도 함께 실행한다. 과거 V36 단독 head의 검사 기록은 당시 증거로 보존하며, 아래 새 결과·최종 head CI와 혼동하지 않는다. 실제 명령/시각/수집·실행·통과·실패·skip·SHA와 후속 PR·통합은 같은 Jira 작업에 기록한다.
