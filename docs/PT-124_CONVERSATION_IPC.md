# PT-124 같은 대화 기록 열기 IPC

기준 develop: aa797fdf81074c4d2797e2db2d6ad98e310ce343.
예약: https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=10997

`desktop.openConversation(id)`는 Promise를 반환한다. 양의 정규 십진 문자열
(Java long 최댓값 이하) 또는 양의 안전 정수를 받고, Main이 고정된
`/conversations/{id}` 경로를 생성한다. 큰 ID는 문자열로 유지한다.
URL·경로·쿼리·객체·앞뒤 공백·선행 0·안전하지 않은 숫자는 거절한다.

현재 Main/위젯의 살아 있는 webContents와 최상위 senderFrame, 앱 origin을
매번 확인한다. 같은 origin이어도 다른 창/하위 프레임은 허용하지 않는다.
검증 실패 시 이동하지 않는다. 탐색 완료 뒤 `{ opened: true }`를 반환하며
탐색 실패는 reject한다. 이 결과는 대화의 존재·소유권·저장·조회 성공을
뜻하지 않는다. 기록 화면의 인증과 Spring 소유권/수업 권한 검사는 유지한다.

이 IPC는 대화를 생성·병합·삭제하거나 위젯 ID를 복원하지 않는다.
위젯 버튼/저장 상태 모듈 연결은 후속이며, 기록 열기 시 위젯 맥락을
해제하는 처리는 해당 연결 단계에서 검증해야 한다. 기존 Main 탐색 이벤트는 유지한다.
PR #106~109, PT-102의 서버/위젯/공통 AI 변경은 포함하지 않는다.

`tests/conversationNavigation.test.mjs`는 실제 preload와 실제 등록 handler를
모의 Electron으로 연결해 ID/발신자/고정 경로/탐색 실패를 검사한다.
실제 Electron UI·서버 기록 조회·OAuth·모델 품질 검사를 대신하지 않는다.
기존 환경·배포 설정·보안 webPreferences·의존성은 변경하지 않는다.

`electron tests/conversationNavigation.integration.cjs`는 별도의 임시 프로필,
숨긴 실제 BrowserWindow와 loopback fixture로 preload/IPC를 실행한다.
큰 ID의 정확한 경로, 미등록 창, 외부 origin과 URL/경로 거절 10건을 검사한다.
기존 앱 프로필/서버는 사용하지 않는다. 출력 `PROFILE`의 정확한 임시 경로는
프로세스 종료 후 검사 실행자가 확인하여 정리한다.
