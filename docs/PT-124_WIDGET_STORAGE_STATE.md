# PT-124 독립 위젯 저장 상태 관리

기준 계약: [PM10950](https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=10950).
서버 최소 확장은 PR108, 화면 상세는 PR107이다. 이 변경은 API 클라이언트와 독립 모듈만 구현하며
WidgetPage·IPC·실서버에 연결하지 않는다. 화면 연결 완료나 실제 저장 서버 적용을 의미하지 않는다.

## API 호환

`createConversation(scope, signal?)`의 선택 signal과
`sendMessage(id, content, handlers, signal, clientMessageId, options?)`의 선택
`options.screenSummary`를 추가한다. 기존 호출 인자와 JSON은 그대로 동작한다.
기존 boundedScreenSummary를 읽기 재사용해 최대4000 UTF-16 단위/대리쌍을 보존한다.
빈값·문자열 외 값은 첨부하지 않으며 detail/이미지/기타 options는 보내지 않는다.
Abort 전후 CSRF 대기를 검사하고, 중지 뒤 늦은 event를 처리하지 않는다.
이미 saved를 받은 뒤 종료된 연결은 기존 계약대로 `{text,saved}`로 확정하며,
done만 받고 saved가 없는 경우는 기존대로 미확정 결과를 반환해 caller가 판단한다.

## 독립 모듈과 주입 계약

`createStoredWidgetChat`은 createConversation/sendMessage/getContext/getSummary를 주입받는다.
실제 auth/수업 정보/동의 창을 읽는 adapter는 후속 UI 작업이다. 주입값은 권한 증명이 아니며
Spring이 실제 소유권·참여·역할·종료를 계속 검사한다.

getContext는 `{userId,role,topic,windowId,sessionId?}`를 반환한다.
개인은 USER/ADMIN, 수업은 STUDENT와 양의 안전한 sessionId가 필요하다. TEACHER/불명확한 맥락은
저장 경로에서 거절한다. UI는 교사를 기존 일반 채팅 경로로 연결해야 하며 개인 대화로 대체하지 않는다.
STUDENT의 sessionId 생략/undefined/null은 개인 맥락이 아니다. 요약 조회·대화 생성·전송 전에
오류를 알리고 대화ID/재시도 연결을 해제한다. 실패 후 재시도 또는 느린 생성 응답 뒤에 수업ID가
사라져도 같은 검증을 적용한다. 이미 생성된 서버 행의 삭제나 생성 취소까지 보장하지 않는다.
유효한 수업ID가 다시 확인된 뒤에도 자동 재전송하지 않고 새 명시 질문을 기다린다.
주제는 필수30자, windowId는 동의한 선택 창의 불투명 ID다. getSummary는 호출 때마다
선택 대상·분석 수명의 유효성을 검사하고, 사용할 수 없으면 throw해야 한다. 모듈은 캡처하지 않는다.

* ask(질문): 명시 질문에서만 생성·전송. 대화ID는 같은 계정/수업/주제/선택 창 동안 메모리에 유지한다.
* retry(): 같은 질문·clientMessageId·요약 snapshot으로 명시 재시도. 최신 창 유효성은 다시 검사하지만
  자동 요약 갱신으로 snapshot을 교체하지 않는다. 다른 질문은 새 키/새 snapshot이다.
* stop(): 질문만 중지. saved 전에는 재시도 snapshot을 유지하고 saved 후에는 중복 재시도를 제공하지 않는다.
* invalidate(): 분석 중지/창 종료·선택 창/계정/수업/주제 변경 시 UI가 즉시 호출해야 한다.
  요청 Abort·대화ID/재시도 해제·늦은 event 폐기. 기존 서버 대화는 삭제하지 않는다.
* conversationId()/canRetry()/busy(): 상태 조회만. 로컬 저장·자동 복원·최근 대화 병합은 없다.

같은 창의 요약 갱신만으로 invalidate하지 않는다. UI는 생명주기 이벤트를 동기적으로 전달해야 한다.
모듈도 비동기 생성 전후 맥락/대상 상태를 재확인하지만 로그인/선택 창 이벤트를 스스로 감시하지 않는다.
onSaved는 유효한 서버 쌍 ID를 받은 경우에만 전달하고, onDone은 저장 확인된 결과에만 호출한다.
답변 표시만으로 완료를 판정하지 않는다. 401/403/404/410은 맥락/ID/재시도를 해제한다.
다른 오류는 자동 전송 없이 같은 snapshot의 명시 재시도를 제공한다.

## 한계와 후속

생성 중 중복 클릭은 막지만, create 응답 유실/중지 뒤 서버가 빈 대화 행을 만들었는지는 알 수 없다.
새 create API 멱등키가 없으므로 다음 명시 재시도에서 빈 대화가 중복될 가능성이 있다.
이 모듈은 이를 임의 검색·자동 병합·삭제하지 않는다. 서버 생성 멱등성은 별도 계약이다.
서버에 이미 저장된 같은키/질문은 PR108 기존 계약으로 재생하며 요약은 키 비교에 포함하지 않는다.

PR108 병합·실제 적용 뒤 서버 호환을 확인하고, PR107 병합본 위에서 WidgetPage/IPC를 연결한다.
Agent OFF legacyChat의 요약 미사용, 실제 모델 품질은 별도 확인한다.
변형 턴 저장(PT102), 과거 출처·도움 추천 영속 복원(PT132), GPU 즉시 취소는 구현하지 않는다.

## 검사

node:test의 모의 fetch/SSE와 주입 create/send로 API 본문/Abort/saved,
ID수명·snapshot·재시도·중복·맥락무효화·늦은응답·교사/권한 거절을 검사한다.
실제 모듈+API 클라이언트+모의 SSE를 함께 연결해 saved 유실 후 동일 본문 재시도도 검사한다.
기존 대화/위젯 검사와 전체 프론트 단위/check/build를 함께 확인한다.
실제 위젯 UI·IPC·Spring/DB/모델 연결 검증은 후속이다.

## PR109 PM 보완 · 2026-11-30

[PM 리뷰](https://github.com/JephyrWing/project_tutipal/pull/109#pullrequestreview-6103513883)와
[보완 예약](https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=11044)에 따라 학생 수업ID 누락을 차단했다.
기존 구현에 신규 회귀검사를 먼저 실행해 실패를 확인하고, 검증 조건을 보완했다.
PR115의 고정 a567a13cd760fcfaeef05d0d8a5404ea47d7e7a7에도 이전 모듈이 포함돼 있으므로
후속 통합 시 이 수정 커밋을 포함해야 한다. PR115 원본·WidgetPage·어댑터는 수정하지 않았다.
어댑터는 이미 학생 sessionId 필수 여부를 검사하고 전송/재시도 버튼을 비활성화한다.
이 독립 모듈의 오류는 onError로 전달되며 UI 권한 검사와 서버의 권한 검사를 대체하지 않는다.
중지·저장 경합 및 최신 develop의 실제 종단 검사는 이번 수정으로 완료되지 않는다.
