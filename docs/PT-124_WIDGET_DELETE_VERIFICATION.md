# PT-124 실제 대화 삭제와 위젯 연결 검사

예약: [PT124 11024](https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=11024).
검사 branch는 develop 704acb759a2f6894ef5472bb5c633af8c5bcd1e2 기준이다.
제품은 PR115 a567a13cd760fcfaeef05d0d8a5404ea47d7e7a7 고정이며 수정하지 않는다.
기존 PR117 runner 의존 SHA는 98ac060264a807121aeeb37631795cb2390fb9ff다.
runner를 D:/Tutipal/.tmp/pt124-widget-db-validation에서 읽기 재사용하며 원 파일을 변경하지 않는다.
그 worktree가 없거나 HEAD/clean이 달라지면 실행을 거절한다.

## 실행

기존 Java/Node/Python/Docker와 빌드된 제품 JAR가 필요하다. 설치/env 파일 변경 없이:

```powershell
D:/Tutipal/tutipal_ai/.venv/Scripts/python.exe tests/widget-delete-run.py --source-root D:/Tutipal/.tmp/pt124-widget-wiring --output D:/Tutipal/outputs/pt124-widget-delete
```

wrapper는 pinned runner 모듈에서 Node 프로세스의 검사 파일 선택만 바꾼다.
전역 subprocess나 제품 소스를 monkeypatch하지 않는다. runner의 기존 자원 생성/정리와
기존 컨테이너/env/포트/소스 보존 검사를 그대로 사용한다. summary.json에 의존 runner와
신규 삭제 검사 SHA/파일 해시를 따로 기록한다. 실제 .env/인증값을 출력하지 않는다.

실제 Electron Main/Preload/Widget, 개발 로그인, Spring/PostgreSQL을 사용한다.
OS 창·분석 결과와 Agent 응답은 합성/모의이며, 대화 생성·질문·삭제·조회와 SQL은 실제다.

## 4개 사례

1. 개인 저장 대화 삭제 후 다음 위젯 질문 거절.
2. 개인 실패 질문의 재시도 가능 상태에서 삭제 후 동일키 재시도 거절.
3. 학생 수업 저장 대화 삭제 후 다음 위젯 질문 거절.
4. 학생 수업 실패 질문 상태에서 삭제 후 동일키 재시도 거절.

각각 실제 DELETE 204 완료를 기다린 뒤 요청한다. 삭제 후 상세/메시지 404·목록 제외,
위젯 POST404·기록 열기/재시도 연결 해제, 추가 대화/AI호출/메시지0과
학생의 개인 대화 생성0을 대조한다. 기존 저장키 직접 재생도 404여야 한다.
소프트 삭제이므로 기존 물리 메시지는 유지되지만 조회에서는 제외되어야 한다.
새 질문 명시 제출로 새 대화를 만드는 일반 기능 전체를 금지하는 검사가 아니다.

응답 후 300ms 자발적 재전송 관찰과 실제 SQL/API 대조를 사용한다.
이는 무기한 부재 증명이 아니며 제품 타이밍을 늘리거나 취소 검사를 완화하는 설정이 아니다.
시작/종료·실제 수집/실행/실패/미실행·cleanup을 ui-result.json에 기록한다.
실패 시 제품을 수정하지 않고 원인과 후속 예약 범위를 보고한다.

## 경계

삭제 확정 후 동작만 검사하며 취소·저장 동시 경합(PT124 11020/11022),
실제 OAuth/모델 품질/GPU 취소/최신 develop 제품 통합까지 통과 처리하지 않는다.
새 검사/문서 파일 3개 외 원PR·공통 helper·PT102·기존 환경·배포 설정은 유지한다.
기본 CI는 이 수동 격리 검사를 자동 실행하지 않는다.

## 첫 실제 실행 기록

2026-11-30 09:00:23–09:01:11 KST(00:00:23–00:01:11 UTC),
검사 SHA 2b2f5971c870bc0d8c262d6392a9c4ed6b985b41,
4수집/4실행/4통과·실패0/미실행0, runner exit0.
실제 UI 실행은 09:00:42.745–09:01:10.819 KST다.
증거는 D:/Tutipal/outputs/pt124-widget-delete-first의 ui-result.json·summary.json·provider.json·로그에 있다.
화면과 Agent만 모의이며 삭제/질문/조회 응답은 실제다.

모든 DELETE204 뒤 widget POST404와 같은 키 직접 재생404를 확인했다.
저장 성공 대화의 기존 메시지2행/실패 대화0행을 유지했고, 추가 대화·메시지·AI호출·학생의 개인대화0.
5개 Electron의 정리20단계 통과, 기존자원 보존/임시자원 부재7항목 true.
첫 git diff --check에서 파일 끝 빈 줄 경고가 있어 검사파일 끝 개행만 정리했다.
이 경고는 기능 실패가 아니며 최종 SHA에서 실제 검사를 다시 실행해 별도 Jira 근거로 남긴다.
기존 취소·저장 경합을 해결한 변경은 없으며 전체 PT124 완료가 아니다.
