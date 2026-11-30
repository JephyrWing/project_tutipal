# PT-17 화면 출력 검증기

학생 정답 숨김 정책은 Spring이 요청 전후 확인한다. 이 정책이 적용된 화면 분석에서 자유 생성 요약·상세·구형 화면 질문 답변의 안전성을 판단할 수 없으므로 전체 본문을 차단한다. 모델의 ready나 안전한 힌트라는 주장은 허용 근거가 아니다. 유용한 자유 힌트도 차단되는 제한이며 PM 최종 인수는 별도다.

화면 분석은 기존처럼 요청당 생성 1회를 유지한다. 검증기는 재생성하지 않는다. 차단 응답은 schemaVersion=1, status=needs_confirmation, summary/detail=null, warnings=[unsupported_content], 서버 전용 선택 필드 reason=ANSWER_HIDDEN이다. 수동 질문은 기존 text에 같은 선택 사유를 전달한다. 모델 JSON 스키마에는 reason을 추가하지 않으며 모델이 이를 내보내면 기존 파서가 거절한다. no_text는 서버 고정 안내로 재구성한다.

앱은 알려진 사유와 상태 조합을 검증하고 고정된 안내만 표시한다. 임의 서버 text를 표시하지 않으며 잘못된 사유·조합은 거절한다. 차단 결과는 학습 요약이 아니므로 기존 screenAnalysis의 observe·채팅 screenSummary에 전달되지 않는다.

공통 WidgetPage·screenAnalysis·대화 저장/취소·AI 클라이언트·한도/슬롯·migration은 변경하지 않는다. 따라서 서버 차단기를 먼저 반영해야 한다. 구 앱은 새 선택 필드를 무시하고 기존 일반 확인 안내를 표시할 수 있으나 본문은 서버에서 제거된다. 차단기가 없는 구 서버와 구 앱의 조합은 안전하지 않다. 수업 맥락 없는 개인 요청, 기존 저장 기록, 직접 복습 API, Agent 자체의 답변 정책은 이 검증기의 보호 범위가 아니다.

정책과 근거: [PT-17 정책 검토안 11363](https://gad03302.atlassian.net/browse/PT-17?focusedCommentId=11363), [혼합 버전 검사 11397](https://gad03302.atlassian.net/browse/PT-17?focusedCommentId=11397), [실제 WidgetPage 검사 11403](https://gad03302.atlassian.net/browse/PT-17?focusedCommentId=11403). 최신 서버/Agent 검사와 제품 PR의 최종 SHA·검사·통합 상태는 PT-17의 최신 댓글을 따른다. 이전 격리 후보의 WidgetPage 보완 차단은 이 변경에 포함하지 않는다.

검사:

```powershell
# tutipal_back
.\gradlew.bat test --tests '*ScreenOutputGuardTest' bootJar
# tutipal_front
node --test tests/screenResult.test.mjs tests/screenHiddenReason.test.mjs tests/screenAnalysis.test.mjs
```

실제 모델 품질·운영 배포·실제 캡처는 별도 검증 대상이다. 정책 제한과 안내 채택의 PM 확인 여부는 Jira에 구분해 남긴다.
