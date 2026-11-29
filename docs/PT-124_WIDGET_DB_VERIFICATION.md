# PT-124 위젯 → 실제 Spring/DB 저장·조회·재개 검사

예약 [11018](https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=11018),
기준 확인 [11019](https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=11019).

## 검사 원본과 제품 분리

검사 코드 기준은 develop `704acb759a2f6894ef5472bb5c633af8c5bcd1e2`다.
제품 대상은 별도 PR115의 확정 `a567a13cd760fcfaeef05d0d8a5404ea47d7e7a7`다.
이 검사 PR에는 제품 코드를 복사/변경하지 않고 대상 경로를 명시적으로 받는다.
실행기는 제품 SHA와 tracked clean 상태를 검사하며 실제 .env를 읽지 않는다.
새 대상 SHA를 검사하려면 Jira 기준을 다시 확인하고 실행기의 명시 대상을 갱신한다.

## 실행과 격리

Windows의 기존 Java21/Node24/Python3.12/Docker/Gradle 캐시를 사용한다. 새 패키지·모델 설치는 없다.
먼저 제품 대상에서 `gradlew bootJar --offline --no-daemon`, 필요한 경우 `npm run build`를 실행한다.
기존 node_modules를 재사용하고 소스/잠금 파일은 수정하지 않는다.

검사 브랜치의 front에서 다음을 실행한다.

```powershell
python tests/widget-db-run.py --source-root D:/Tutipal/.tmp/pt124-widget-wiring --output D:/Tutipal/outputs/pt124-widget-db
```

실제 Python 실행 경로는 해당 PC의 기존 venv를 사용해도 된다.
Docker 접근과 Electron 실행 권한이 필요하지만 ACL/보안 설정을 바꾸지 않는다.
실행기는 기존 DB 컨테이너의 이미지 ID만 읽어 새 일회용 DB를 만들며 기존 DB에 접속하지 않는다.
동적으로 확보한 loopback 포트에서 별도 Spring과 모의 Agent를 실행한다.
DEV_LOGIN/AI_AGENT_ENABLED=true와 내부 키는 검사 프로세스에만 주고 외부 제공자 키는 비운다.

실제 Main/Preload·브리지·WidgetPage·저장 API·SQL을 사용한다. 기존 합성 OS 창 진입점을 읽기 재사용하고,
화면 분석/복습 관찰 응답만 모의로 분리한다. 대화 생성/저장/조회/이어가기 API는 실제 Spring/DB를 통과한다.
따라서 실제 DB 저장 검증이며 실계정 OAuth나 화면 인식·LLM 교육 품질 검증은 아니다.

## 수집하는 10개 시나리오

1. 위젯 중복 제출: 전송 1회·AI 1회·DB 질문/답변 2행.
2. 실제 기록 열기 IPC: 같은 대화 ID·API/SQL 2행·기록 이어가기 4행·새로고침 후 보존.
3. 실제 서버가 저장한 뒤 saved만 잃은 전송 fixture: 같은 키 재시도에서 DB 2행/AI 추가0 유지.
4. 모의 제공자 HTTP503: 실제 Spring 실패 처리 뒤 같은 키 명시 재시도 1쌍만 저장.
5. saved 전 중지: 늦은 제공자 완료 뒤 새 행 없음, 같은 키 재시도 성공 시 1쌍 추가.
6. DB commit/saved 후 전송 완료를 붙잡는 fixture: 중지 뒤 DB/저장 확인 유지·추가 전송0·retry없음.
7. 진행 중 로그아웃·계정 전환: 이전 연결 해제·기존 소유자 기록 보존·다른 계정 GET404.
8. 새 계정: 새 미리보기 필수·새 ID/소유자·목록 격리.
9. 학생 수업: 실제 수업 생성/학생 참여·위젯 저장·같은 수업 대화의 기록 이어가기 4행.
10. 요약 원문: 실제 Agent 입력 포함, conversation/messages/memory/summary SQL 원문 미저장.

모의 AI 답변에는 요약을 되풀이하지 않는다. 이 검사는 요약 요청 필드를 별도 영속화하지 않는지 확인하며,
실제 AI가 화면 정보를 답변에 포함하면 그 답변은 저장될 수 있다는 기존 경계는 유지한다.
저장 전 중지 검사는 전송/DB 경계다. 모의 AI는 명시 해제 후 완료되므로 GPU 즉시 취소를 주장하지 않는다.
응답 유실/저장 후 중지 fixture는 실제 서버 응답을 변형할 뿐 가짜 saved로 저장 성공을 만들지 않는다.

## 증거와 정리

출력 폴더에 ui-result.json(실행/통과/실패/미실행과 정리), summary.json(제품 SHA·JAR해시·자원 정리),
provider.json(합성 입력/호출), ui.log·spring.log·합성 화면을 남긴다. 키·실제 화면·환경값은 게시하지 않는다.
실패는 실패한 사례와 남은 미실행을 구분한다. setup/cleanup 실패는 기능 전체 성공으로 처리하지 않는다.

finally에서 일회용 Electron/profile·Spring·제공자·DB·runtime만 정리한다.
기존 4컨테이너 ID/image/StartedAt, 기존 env 파일 hash, 기존 포트 상태와 제품 SHA/clean을 대조한다.
임시 포트 폐쇄와 컨테이너/runtime 부재까지 확인한다. 파일 삭제는 확인된 temp 루트와 명시 prefix만 허용한다.

이 실행은 수동 통합 검사다. 기본 node:test/CI에 자동 포함되거나 다른 제품 SHA에서도 통과했다고 보고하지 않는다.
PR106 실제 병합과 별개로 나머지 선행 PR 리뷰/통합·최신 develop 적용·운영·PM 최종 완료는 별도다.
