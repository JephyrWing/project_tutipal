# PT-102 U1: 제출 목록의 변형 연습 자격

기준: [PT-85 계약 10734](https://gad03302.atlassian.net/browse/PT-85?focusedCommentId=10734),
[PT-102 준비 11088](https://gad03302.atlassian.net/browse/PT-102?focusedCommentId=11088),
[U1 예약 11096](https://gad03302.atlassian.net/browse/PT-102?focusedCommentId=11096).
요구 FR-REV-04 / FR-TUT-06. 이 단위는 목록 DTO·Service 확장이며 변형 실행 UI는 후속이다.

## 응답과 권한

기존 `GET /api/learning-results`의 각 `items[]`에 `practiceEligibility`를 추가한다.

```json
{"eligible":true,"reason":null}
```

불가능한 항목은 `eligible=false`와 `OPEN`, `NOT_ANSWERED`, `PENDING`, `NOT_WRONG` 중
하나를 반환한다. 판단은 기존 `QuizVariantAccess.check(userId, sessionId, quizId)`를
재사용한다. 별도 SQL·프런트 판정식을 만들지 않는다. 권한·존재 오류는 기존 HTTP 예외를
그대로 전달하며 자격 사유로 바꾸지 않는다.

Service는 기존 Store가 허용한 페이지 항목만 검사한다. 본인·현재 학생 참여·미종료 수업의
rows/count/수업 필터 권한 조건, 페이지 크기 상한 100, 정렬과 총개수는 유지한다.
`totalCount`는 조회한 제출 기록 수이며 연습 가능한 문항 수가 아니다. 미마감 오답은
목록에 남고 `OPEN`으로 표시된다. 미응답은 제출 행이 없으므로 목록에 새 행을 만들지 않는다.

자격 값에는 정답·모범답안·해설·피드백·타인 ID를 넣지 않는다. 기존 허용 필드를 보존하고
불변 Item 사본에 자격만 결합한다. 기존 **12인자** Item 생성자는 Store mapper와 기존
호출자의 소스 호환을 위해 유지한다. 준비 기록의 13인자 표기는 잘못 센 값이다.

## 시점과 한계

조회는 기존 read-only REPEATABLE_READ 트랜잭션 안에서 처리한다. 목록 자격은 조회 시점의
안내이며 실행 권한을 부여하는 토큰이 아니다. 재판정·퇴장·종료 후 실제 변형 실행은 기존
서버 경로에서 다시 검사한다. 실행 중 상태 변경의 즉시 push/회수는 이 단위에서 추가하지 않는다.

공통 check 호출은 반환하는 페이지 항목당 한 번이며 최대 100번이다. 각 check가 수행하는
수업·문항·답안 조회로 추가 DB 비용이 생긴다. 20/100행의 호출 범위는 검사하지만 전체 DB
쿼리 수·성능 SLA를 확정하거나 batch 최적화를 구현한 것은 아니다. 별도 최적화가 필요하면
공통 판정을 보존하는 방식으로 범위를 조율한다.

## 검사와 후속

- `LearningResultsEligibilityTest`: ID/소유자 전달, 필드·페이지 보존, 재조회, 예외 전파,
  빈 페이지와 20/100항목 검사 범위.
- `LearningResultsWebTest`: 인증·기존 필드·입력 검증과 5개 자격 응답의 JSON 계약.
- `tests/e2e/learning-results.spec.js`: 실제 Spring·일회용 PostgreSQL·Electron에서 기존
  목록/필터/권한·마감/판정/재판정과 원답안 보존을 확인한다. 실제 모델을 호출하지 않는다.
- 실제 실행 SHA·명령·시각·건수·실패/회복·CI·통합 상태는 Jira PT-102의 U1 결과에 기록한다.

LearningResultsStore/Controller·QuizVariantAccess·변형 실행·공통 AI/한도·프런트 제품·위젯·
저장 대화·Electron·DB migration·환경·배포 설정은 변경하지 않는다. U2 오류 코드/요청 연결과
U3 전용 연습 패널은 별도 후속이며 U1 통과로 전체 PT-102 인수를 완료하지 않는다.
