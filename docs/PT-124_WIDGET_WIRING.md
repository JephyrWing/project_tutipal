# PT-124 위젯 저장 실제 화면 연결

예약: [11012](https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=11012).
원래 develop: `17b39e9fd5323eb03f2197ab86d084a8e12acebe`.
선행 결합 기준: `1d0fd173afca1e366d33147cf5c8bcbbe223d180`.

## 후속 브랜치와 보호

사용자 승인으로 별도 `feature/PT-124-widget-wiring`에서만 PR106·107·108·109·111·113의
기록된 head를 결합했다. 원 PR 브랜치를 수정하거나 develop에 병합하지 않았다.
develop 대비 PR diff에는 선행 여섯 PR이 포함된다. 위 결합 기준 대비 diff가 이번 새 배선이다.
PM의 선행 리뷰와 #106→#107 순서, 서버 적용/구형 호환 확인 조건은 유지한다.
이 브랜치로 선행 PR들을 한꺼번에 우회 병합하거나 배포하면 안 된다.

## 실제 연결

WidgetPage가 기존 저장 API 클라이언트, createStoredWidgetChat, createStoredWidgetAdapter,
desktop.openConversation을 연결한다. 개인/학생은 저장 경로 하나만 호출하고 화면 분석 API로
질문을 중복 전송하지 않는다. 교사는 확인된 수업 myRole이 TEACHER일 때만 기존 일반 채팅을 쓴다.

질문 직전 기존 `/api/users/me`, Main의 현재 경로 맥락, 선택 창 설정과 필요하면
`/api/sessions/{id}`의 myRole/ended/topic을 확인한다. 대화 생성 전후에도 저장 모듈이
getContext/getSummary를 호출해 같은 계정/역할/수업/주제/선택 창인지 확인한다.
이 UI 확인은 Spring 소유권·참여·종료 권한 검사를 대체하지 않는다.

Main 맥락은 명시 mode(personal/session/record/unavailable)를 포함한다.
기록 화면/알 수 없는 경로·참여 오류를 개인 대화로 추정하지 않는다.
새 저장 맥락을 확인하는 중에는 기존 기록 열기·재시도·중복 전송도 잠근다.
개인·학생 질문에는 요약 snapshot 최대4000 UTF-16만 전달하며 상세·이미지는 제외한다.
저장된 AI 답변 자체에는 화면 정보가 포함될 수 있다.

## 상태와 사용자 동작

* delta만 도착한 답변과 saved 확인을 구분한다. saved 미확인은 안내하고 같은 키·요약 snapshot의
  명시 재시도를 제공한다. saved 뒤 연결 오류/질문 중지는 저장 확인을 유지하고 중복 재시도하지 않는다.
* 저장 확인된 ID의 ‘이 대화 기록 열기’는 새 대화를 만들지 않고 IPC 하나로 Main을 연다.
  실패는 같은 ID 재열기, 성공은 위젯 연결 해제다. 서버 기록 삭제·자동 복원/병합은 하지 않는다.
* 기록에는 본문만 남고 과거 출처·도움 추천은 복원되지 않는다는 안내를 표시한다(PT132 후속).
* 질문 중지는 저장 ID/미확인 재시도 snapshot을 유지한다. 분석 중지·계정·수업·주제·선택 창 변경,
  창 종료/권한 상실은 분석/위젯 수명 경계에서 ID·재시도·초안을 해제한다.
* 같은 창 자동 요약 갱신은 기존 PT119처럼 열린 모달·작성 중 질문을 유지한다.
* 맥락 조회 오류는 폼/모달 뒤에 숨기지 않는다. 새 맥락으로 이동하면 옛 안내를 비우고,
  옛 조회의 늦은 오류는 새 분석 결과를 덮거나 중지시키지 않는다.
* CHAT 한도 잠금과 401/403/404/410 접근 상실 처리는 저장 경로에서도 유지한다.

## 검사 범위

신규 widgetStorageContext 단위와 기존 전체 front 단위/check/build를 실행한다.
`tests/widget-storage-ui.mjs`는 실제 React WidgetPage/저장 클라이언트/SSE reader를
sandboxed Electron에서 실행하고 계정·수업·캡처·API·IPC를 모의 제공한다.
저장 확인 전후·같은 기록 ID·중복/재시도·중지·계정/창/분석 중지·학생/교사/종료·늦은 오류를 검사한다.
기록 열기 IPC 자체의 Main 발신자·경로 보안은 PR111의 별도 실제 IPC 검사와 연결한다.
기존 widget-chat-ui/screen-detail-ui와 실제 Main/Preload 수명 검사, 원격 Electron 회귀도 대조한다.

실제 Spring/DB/모델에 위젯을 연결한 인수, OAuth·운영 배포·비전 정확성/정답 누출·GPU 즉시 취소는
이번 모의 UI 검사만으로 통과 처리하지 않는다. Agent OFF 요약 미사용과 create 응답 유실의
빈 대화 중복 가능성도 기존 한계다. 기존 환경/실env/서버/DB/모델·배포 설정·PT102 제품 파일은 변경하지 않는다.

## PR115 최신 기준 재결합 · 2026-11-30

기존 a567a13cd760fcfaeef05d0d8a5404ea47d7e7a7에 develop
 a05304338a8bc2e78ac9c16bad849689c00d52e4, PR107
 f4547a7c1cb85463f288a6611d7fabdb0b489161, PR109
 4fc6084a522177cda5b262ba0c277475e42dae24를 merge로 반영했다.
ScreenService 설명 주석 충돌은 화면 요약·상세/구형 질문과 MODEL_NAME 설명을 모두 보존했다.
자동 병합으로 중복된 WidgetPage sessions import는 하나로 정리했다.
위젯 모의 수업 응답은 hideAnswers 필드를 제공하고 상세 UI의 일반 수업 라우트가
정책 변경·실패용 라우트를 가리지 않도록 제거했다. 제품 권한 검사는 완화하지 않았다.

Windows Node 24.22.3에서 프론트 단위 517/517, check/build 성공.
Java 21 기존 Gradle 캐시에서 관련 Spring 44 suite/457 실행·통과, 실패/오류/skip 0 및 bootJar 성공.
위젯 저장 모의 UI 11/11, 실제 Main/Preload 인증·선택 수명 모의 API UI 6/6 통과.
최초 중복 import 빌드/UI 실패와 모의 수업 응답 누락 실패, 재실행 결과는
D:/Tutipal/outputs/pt124-pr115-conflict 및 pt124-pr115-spring.log에 구분 보존한다.
상세 정책 UI 최종 결과와 정확한 제출 SHA/원격 CI 상태는 Jira PT-124의
PR115-CONFLICT-20261130-v1 실행 기록을 따른다.

이 결합은 PR107/109의 PM 재검토나 원 PR의 develop 통합을 대체하지 않는다.
고정 제품의 과거 DB 검사를 새 SHA의 실제 DB/모델 종단 통과로 승계하지 않으며,
기존 취소·저장 경합은 미해결이다. PR123 검사 전용 후보와 모든 다른 worktree를 보존한다.