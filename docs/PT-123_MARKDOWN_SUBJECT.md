# PT-123 챗봇 서식과 직접 입력 과목

기준: PT-123 / WBS-TUT-0152, 2026-11-30 KST. 기준 develop 82a6042c8b696b67c9f031eb2839bff5d86afdaa.
최종 커밋·PR·실행 결과의 원본은 Jira PT-123에 연결한다. 작성자는 체크/PM 확인 대기로 제출하며 PM 최종 확인을 대행하지 않는다.

## 변경
- 개인·수업 챗봇, 설명 진입 ChatPanel, 대화 기록의 assistant 본문에 공통 AnswerMarkdown을 사용한다. 사용자 메시지·오류·출처·도움 요청·저장/전송 계약은 유지한다.
- react-markdown **10.1.0** 고정 추가. [공식 문서](https://github.com/remarkjs/react-markdown)의 React 요소 렌더링을 사용하며 skipHtml, 태그 허용 목록, HTTP(S) 절대 링크만 허용한다. HTML 플러그인과 dangerouslySetInnerHTML을 사용하지 않는다. 이미지 요소를 허용하지 않아 모델이 지정한 이미지를 요청하지 않는다. 코드 블록 안의 HTML은 글자로 표시한다.
- SubjectPicker는 확정 과목과 입력 초안을 분리한다. 직접 입력 선택·타이핑은 기존 과목과 대화를 보존한다. 한글 조합이 끝난 Enter 또는 blur에서 공백을 제거한 비어 있지 않은 값만 확정한다. Enter는 상위 폼을 제출하지 않는다. 목록 과목은 선택 즉시 적용한다.
- 새 과목을 확정하면 기존 화면의 대화 key 변경 동작을 따른다. 이미 저장된 대화를 지우지 않으며 기록에서 다시 확인할 수 있다.

## 검사 범위
새 Electron 시나리오 6개:
1. 개인 답변·기록의 제목/굵게/순서 및 비순서 목록/코드, 사용자 평문.
2. HTML/script/iframe·원격 이미지·위험 URL 미실행, fenced HTML 평문.
3. 실제 Spring 저장 대화를 유지하며 과목 입력/IME/Enter/blur/빈값/목록 선택.
4. 응답 대기, HTTP 오류 평문, 재시도 후 서식.
5. 직접 입력 과목으로 실제 방 생성, Enter의 폼 제출 방지, 수업 답변 서식.
6. 기존 설명 진입 ChatPanel 답변 서식.

서식·보안 답변과 기록 본문은 Playwright route의 합성 SSE/JSON이다. 해당 합성 답변의 DB 저장이나 실제 LLM 품질 검사가 아니다. 방 생성/참여·과목 변경 전 PT106 대화는 격리 Spring/일회용 PostgreSQL 및 기존 합성 AI를 사용한다. 기존 개인/수업/기록 회귀가 저장 계약을 별도로 확인한다.

## 결과·제한
- 로컬 Windows: 고정 Node 24.22.3, npm install/문법 check/build/새 검사 수집 완료. 수집 6개는 실행 통과 수가 아니다. 기존 잠금 파일의 패키지 버전 변경 0개, 새 전이 의존성 포함 80개 추가.
- npm 설치 진단 7건(중간 6·높음 1)은 별도 의존성 검토 대상이며 강제 자동 업데이트하지 않았다. 실제 조치 대상/영향은 감사 원문과 기존 기준을 대조한다.
- 원격 CI 실제 실행 결과와 최종 SHA는 Jira에 기록한다. 로컬 기능 검사는 아직 실행하지 않았다.
- 운영 배포·실제 모델 품질·외부 두 PC WebRTC·Windows 11 정식 검사를 이 검사로 완료 처리하지 않는다.
- 파생 화면/설계/검사 산출물: doc_sync_owner=junseolmin999 / doc_sync_state=pending. 기존 과목 확정·Markdown 명세의 구현이며 API/DB/인증/화면 권한 설계 변경은 없다.
