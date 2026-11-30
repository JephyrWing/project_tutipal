# PT-45 화면 요약·상세 생성

기준: PM [10957](https://gad03302.atlassian.net/browse/PT-45?focusedCommentId=10957),
인수 [10958](https://gad03302.atlassian.net/browse/PT-45?focusedCommentId=10958).
PR #106의 `AI_WORKFLOW_CONTRACT.md`·공통 오류/한도 변경은 이 작업에서 수정하지 않는다.

## 요청·응답

`POST /api/screen`: `{image, question?, sessionId?}`. 양수 sessionId가 있으면 Spring이
진행 중 수업의 참가·역할·설정을 조회한다. 클라이언트의 역할·정답 정책은 받지 않는다.
수업 접근 실패를 개인 분석으로 대체하지 않는다. 명시적 개인 요청은 sessionId를 생략한다.

question이 없거나 공백이면 같은 이미지 한 장으로 JSON 모드 AI 호출 한 번을 실행한다.
자동 2차 생성·모달을 열 때 재생성·스트리밍/응답 분리는 없다.

```json
{"schemaVersion":1,"status":"ready","summary":"현재 화면 요약","detail":"화면에서 확인한 개념의 설명","warnings":[],"text":"현재 화면 요약"}
```

- ready: summary 1..400 UTF-16, detail 1..6000 UTF-16. 생성 목표는 요약 약 80자·상세 1500자 이하다.
- needs_confirmation / no_text: summary·detail은 null, text는 서버의 고정 안내다.
  no_text는 실제 화면이 비어 있다는 독립적인 증명이 아니다.
- warnings는 모델이 반환한 `insufficient_evidence`·`unsupported_content`만 허용한다.
  자체 OCR 검출·보정이나 신뢰도 수치가 아니며, 경고가 없다고 정확함을 보증하지 않는다.
- 모델 JSON은 status/summary/detail/warnings 네 필드만 받는다. 잘못된 JSON·상태·필수 값·길이는
  고정 문구의 HTTP 502로 거절한다. 모델 원문을 오류/로그에 넣거나 잘라 성공시키지 않는다.
- 구형 question 요청은 기존 `{text}`와 SCREEN_MANUAL을 유지하며 같은 수업 정책을 적용한다.
  현재 위젯 질문은 이 경로를 호출하지 않고 기존 공통 채팅 한 곳으로 보낸다.

## 권한·정산·보관

수업 접근은 한도 예약 전, 자리 대기 뒤 모델 호출 전, 생성 뒤 표시 전에 다시 확인한다.
학생의 hideAnswers가 켜지면 요약·상세에 정답·완성 코드를 주지 않도록 지시한다.
생성 도중 정책이 더 엄격해졌으면 결과를 거절한다. **프롬프트만으로 정답 누출 방지를
완료했다고 판정하지 않는다.** 실제 모델의 누출/민감정보/화면 내 지시문 사례 평가는 별도다.

SCREEN_AUTO는 생성 한 번에 한 번 예약한다. 모델 전 거절·자리 대기 실패는 사용하지 않은
예약을 반납한다. 모델 출력 후 JSON 형식 실패는 기존 일반 실패 정산(차감)이다.
AI 연결 실패/출력 후 오류는 기존 AiQuotaTicket 규칙을 따른다. 공통 정산 코드는 변경하지 않는다.

이미지와 상세는 저장·로그하지 않는다. 프런트는 ready.summary만 복습 관찰과 현재 질문의
screenSummary(최대 4000 UTF-16)에 사용한다. 비ready 안내와 detail은 전달하지 않는다.
상세는 현재 창/계정/수업의 메모리 상태이며 창 전환·중지·삭제·종료·권한 상실에 지운다.
수업 분석은 생성 전후·같은 화면의 자동 주기·모달 열기·채팅 첨부 전에 기존 수업 조회 API로
역할·정답 숨김·종료를 재확인한다. 정책 차이 또는 조회 실패에는 캐시와 늦은 응답을 폐기한다.
수업의 settings/ended/removed/reconnect 알림과 알림 연결 상실도 열린 상세를 즉시 무효화한다.
알림은 권한 증명이 아니며 다음 사용 시 REST로 확인한다. 전달 전 네트워크 지연 동안의 즉시 회수나
서버 정책 변경과 화면 표시 사이의 원자성을 보장하지는 않는다. 모달 열기에는 AI를 호출하지 않는다.
구형 질문도 자리 대기 뒤 최신 정책으로 모델을 호출하며 대기 중 권한 상실은 이미지 전송 없이
거절하고 미사용 SCREEN_MANUAL 예약을 반납한다. 호출 후 실패는 기존 정산을 유지한다.
늦은 응답은 기존 revision으로 폐기한다. PT-17 서버 AI 취소 전달은 별도 미확정 계약이다.
같은 선택 창의 자동 갱신 중에는 이전 결과만 비우고 열린 모달·작성 중 질문을 유지한다(PT-119).
갱신 결과가 도착하면 같은 모달에 반영한다. 오류·창/계정/수업 변경과 이 경우를 구분한다.

구형 `{text}`/summary 응답은 구형 요약으로 표시하며 detail을 채택하지 않는다.
schemaVersion/status가 있는 응답은 먼저 구조를 검사하고 legacy text로 후퇴하지 않는다.

## 검사와 남은 인수

- Spring: ScreenDetailServiceTest / ScreenDetailWebTest와 기존 화면 한도 검사.
  실제 AiClient와 loopback NDJSON 제공자 fixture를 통해 이미지·JSON 모드·호출 1회와 단일 응답 조립도 검사한다.
  이 fixture는 실제 FastAPI/모델 실행이 아니다.
- 프런트: screenResult·screenAnalysis·screenApi·widgetChat 단위 및 screen-detail-ui.mjs,
  기존 위젯/수명 UI, e2e/widget-chat의 실제 Main/renderer 흐름.
- 모의 AI 검사는 JSON 계약·권한·오류·상태·표시·중복 요청과 보관 경계를 확인한다.
  실제 비전 모델의 교육 정확성·이미지 인식·정답 누출·처리 시간 통과로 확대하지 않는다.
- 필수 대표 화면 5종(K01/K02/E01/E02/C01)의 핵심 값·식별자·연산자 5/5, 빈 화면·민감정보·
  지시문 방어 및 잠정 p50/p90/상한 기준 실측은 PM10958에 따른 별도 인수다.
- 실제 실행 수·최종 SHA·최초 실패/회복·원격 CI·PM 확인은 Jira PT-45에 기록한다.
  PR #106 선행 통합과 이번 변경의 통합을 구분하고 기존 서버/모델/배포 설정을 유지한다.
