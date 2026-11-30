# PT-124 앱 재시작·저장 기록 보존 검사

예약: [11029](https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=11029).
검사 branch 기준 develop a7cb8c9048083adf8004e5172fcc9057065f6c1d,
제품 고정 PR115 a567a13cd760fcfaeef05d0d8a5404ea47d7e7a7,
읽기재사용 runner PR117 98ac060264a807121aeeb37631795cb2390fb9ff를 구분한다.

기존 패키지/모델/env를 바꾸지 않고 다음을 실행한다(새 검사 worktree/front).

```powershell
D:/Tutipal/tutipal_ai/.venv/Scripts/python.exe tests/widget-restart-run.py --source-root D:/Tutipal/.tmp/pt124-widget-wiring --output D:/Tutipal/outputs/pt124-widget-restart
```

의존 runner worktree는 D:/Tutipal/.tmp/pt124-widget-db-validation이며 SHA/clean을 확인한다.
기존 runner 소스는 변경하지 않고 해당 모듈의 Node 검사 선택만 바꾼다.
summary의 harnessSha는 의존 runner, restartHarnessSha는 실제 신규 검사 SHA다.

## 실제 검사 범위

1. 실제 Electron 위젯·Spring·DB에 질문/답변2행 저장. screen.json의 enabled=true와 요약 표시를
   확인한 뒤 로그아웃/renderer reset/프로필 삭제 없이 Electron을 실제 종료한다.
   같은 임시 프로필로 재실행해 설정OFF·실제Main 캡처계측0·화면API0·옛요약/기록버튼/재시도 복원0을 확인한다.
2. 재실행 직후 관측과 별도로 실제 Spring logout→me401→같은 개발 계정 재로그인을 거친다.
   기존 대화ID 조회·기록 UI 이어가기 후4행과 AI 입력의 이전 맥락 전달을 확인한다.
3. 미사용 previewToken을 발급해 사용하지 않은 채 다시 실제 종료/동일프로필 재실행한다.
   옛token으로 시작 거절·캡처0·요약/연결 자동복원0을 확인한다. 토큰 원문은 증거에 남기지 않는다.
4. 재로그인만으로 시작되지 않으며, 미리보기 없는 시작도 거절되는지 확인한다.
   새 미리보기→명시 분석 시작 뒤 새 위젯 질문만 별도 대화ID로 저장하고 기존4행은 유지한다.

재시작 시 프로필을 지워 초기화하지 않는다. 첫 두 프로세스의 실제 종료와 프로필 보존을 관측하고,
최종 종료 후에만 이번 임시 프로필을 제거한다. 재시작 전 로그아웃을 하지 않아 startup 자체의
분석 권한 비복원을 확인한다. 재시작=자동 로그아웃이라는 정책을 새로 만들지 않는다.

OS 창/픽셀·화면분석API·Agent 응답만 합성/모의이며 인증·대화생성/저장/조회·SQL은 실제다.
Spring/DB는 계속 살아 있고 Electron만 재실행한다. 실OAuth/모델품질/GPU/서버재시작 내구성,
취소·저장 경합 해결이나 최신 develop 제품통합 검증으로 확대하지 않는다.
기존 환경/PR·helper·PT102·배포 설정은 유지하며 실행 후 임시 서버/DB/provider/profile을 정리한다.
실제 수집/실행/실패/미실행·시각·관측·정리와 각SHA는 JSON/Jira에 연결한다.
기본CI가 이 수동 검사를 자동 실행하는 것은 아니다.
