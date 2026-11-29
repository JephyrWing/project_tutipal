# PT-124 독립 위젯 연결 어댑터

기준 develop `17b39e9fd5323eb03f2197ab86d084a8e12acebe`.
계약 [PM10950](https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=10950),
예약 [11005](https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=11005),
기준 보정 [11007](https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=11007).

## 범위

`createStoredWidgetAdapter`는 PR109의 `createStoredWidgetChat` factory,
유효한 선택 창의 `getSummary`, PR111의 ID 전용 `openConversation`을 주입받는다.
새 파일만 추가하며 WidgetPage/React 버튼·auth 조회·IPC·서버에는 연결하지 않는다.
독립 모듈 검사 통과는 실제 위젯 연결 완료나 PM 승인·통합 완료가 아니다.

`createChat(callbacks)`의 후속 배선 예:
`callbacks => createStoredWidgetChat({ ...callbacks, createConversation, sendMessage })`.
create/send는 기존 API 클라이언트다. 콜백을 덮어쓰지 않는다.

## 맥락과 수명

`setContext` 입력은 `{mode,userId,role,topic,windowId,analysisActive,sessionId?}`다.
개인은 명시적 `mode:'personal'`+USER/ADMIN, 수업은 `mode:'student'`+STUDENT와
양의 안전 정수 sessionId다. 계정 ID는 정규 십진 문자열 또는 안전 정수,
선택 창 ID와 1~30자 주제, 분석 활성 상태가 필요하다.
교사/기록 화면/불명확한 모드는 저장을 거절하며 개인으로 자동 전환하지 않는다.
이는 인증·권한 증명이 아니다. 실제 계정/참여 역할/동의창/현재 화면에서 값을
확인하는 배선은 후속이고 Spring이 소유권·수업 권한을 다시 검사한다.

같은 맥락 setContext는 질문 초안·저장 ID를 유지한다. 같은 창 요약 갱신도 유지한다.
계정·수업·역할·주제·선택창 변경, 분석 중지/창 종료/로그아웃은 즉시 invalidate한다.
이때 요청/ID/초안/버튼 연결을 해제하고 서버 대화를 삭제하지 않는다.
요약 조회는 매번 실제 대상 유효성을 확인해야 하며 무효하면 throw해야 한다.
텍스트가 없는 `undefined`만으로 대상 유효성을 보장하지 않는다.

## 화면 상태와 버튼 계약

view는 불변 snapshot이다. setDraft는 화면 초안만 바꾸고 자동 전송하지 않는다.

| 상태 | 표시/허용 기준 |
|---|---|
| detached | 저장 전송·재시도·기록 열기 금지. 새 유효 맥락 확인 필요 |
| idle | 명시 전송 가능. 질문은 공백 제외 1~500자 |
| sending / streaming | 전송·재시도·기록 열기 중복 금지, 질문 중지만 가능 |
| unconfirmed | 답변이 보여도 저장 확정 아님. 모듈 canRetry가 참일 때만 재시도 |
| saved | 유효한 saved 쌍 ID와 대화 ID 확인. 진행 중 작업이 끝나야 기록 열기 가능 |
| saved_error | 저장 확인 뒤 연결 오류. 기록 열기 가능, 동일 턴 중복 재시도 금지 |
| stopped | saved 전 중지: 모듈 ID/기존 키·요약 snapshot 유지, 명시 재시도 가능 |
| opening | IPC 1개만 호출. 전송·재시도·중복 열기 금지 |
| open_error | 같은 저장 ID로 명시 열기 재시도 가능. 새 대화 생성/다른 URL 후퇴 없음 |

saved 이후 질문 중지는 확인 상태를 유지한다. 새 질문은 이전 표시/확인을 비우며
최신 턴 saved 전에는 기록 열기 버튼을 제공하지 않는다. 답변 표시와 저장 확인을 구분한다.
UI는 view의 canSend/canRetry/canStop/canOpen/opening을 실제 버튼에 연결해야 한다.
질문 한도 잠금/인증 상태도 후속 UI에서 기존 규칙과 함께 적용해야 한다.

openRecord는 확인된 대화 ID 문자열만 IPC로 보낸다. `{opened:true}` 후 위젯 맥락을
해제한다. Main 탐색 이벤트로 먼저 맥락이 바뀐 경우 늦은 IPC 결과는 폐기한다.
이미 보낸 IPC의 실제 탐색을 취소하는 것은 아니며 서버 조회 권한 통과도 아니다.
IPC 실패/잘못된 영수증은 성공으로 표시하지 않는다. 새 맥락의 요청을 옛 finally가
풀거나 옛 답변이 덮어쓰지 못하게 epoch/요청별 토큰을 사용한다.

## 검사와 보호

`node --test tests/storedWidgetAdapter.test.mjs`: 함수주입 모의 factory/IPC 검사.
`tests/storedWidgetAdapter.contract.mjs`: 검증한 PR109 모듈 경로를
프로세스 환경변수 PT124_STORED_CHAT_MODULE로 전달하여 별도 실행한다.
PR109 head `4016cf7f2da6a3d8c98a9f676489e47925d88bd7`의 실제 모듈을 읽기만 하고,
모의 생성/저장 응답·IPC와 조합한다. 제품 기본 의존성을 미병합 코드에 연결하지 않는다.
이 변수는 검사 프로세스만 사용하며 env 파일/서버 설정을 변경하지 않는다.

PR106/107/108/109/111·PT102 제품 파일과 직접 겹침 없음.
실제 저장 서버/DB/모델/WidgetPage/IPC 통합은 미실행이다. PR108 서버 적용·구형호환 확인,
PR107 병합본 및 PR109/111 통합 후 실제 배선/화면·권한·저장 재개 검사가 필요하다.
Agent OFF 요약 미사용, 대화 생성 응답 유실의 빈 대화 중복 가능성은 기존 한계로 유지한다.
교사 일반 채팅 유지·과거 출처/도움 추천 복원 PT132 분리는 변경하지 않는다.
