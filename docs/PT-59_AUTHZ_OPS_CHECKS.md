# PT-59 권한 거절 검사와 운영 준비 대조

대상: [PT-59](https://gad03302.atlassian.net/browse/PT-59) (WBS-TUT-0026, 0111, 0073, 0074, 0076). 기준 develop `9641c1954aa0999279e3c6dae5c52f811088fb9b`.
이 문서는 현재 코드의 동작과 그것을 확인하는 JUnit 검사를 정리한다. 실제 운영 서버 확인(PT-19/76)과 격리 복원 리허설·배포 실패 복구(PT-108)는 포함하지 않는다. 문서와 로컬 검사만으로 PM 확인이나 완료가 되지는 않는다.

## 1. 승인 단계와 토큰 수명

명세의 예전 "LiveKit 토큰 10분"과 현재 코드의 "60초"는 서로 다른 단계를 가리킬 수 있어 단계별로 나눠 적는다. 현재 코드에서 **10분짜리 토큰은 없다.**

| 단계 | 누가 확인 | 수명 | 클라이언트가 받는가 | 코드 |
| --- | --- | --- | --- | --- |
| Spring 승인(로그인 세션) | Spring Security 세션 쿠키 + Service의 수업 참가/선생님 검사 | 유휴 `SESSION_IDLE_TIMEOUT`(기본 2h), 절대 `SESSION_ABSOLUTE_TIMEOUT`(기본 12h). backend 재시작 시 사라짐 | 세션 쿠키만(HttpOnly) | `application.yaml`, `SessionAbsoluteTimeoutFilter`, `StudySessionService` |
| 클라이언트 입장 키 | `LiveKitAccess.resolve` | 발급한 로그인 세션이 유효한 동안(최대 절대 제한). 발급 세션이 아니면 401 | `/livekit/<무작위 키>`와 `token: "session-bound"`. JWT가 아니다 | `LiveKitAccess` |
| 내부 중계 JWT | LiveKit 서버가 서명 검사 | **60초**(`LiveKitTokens.TTL`), `nbf` 5초 앞 | 받지 않는다. Spring 중계가 업스트림 연결마다 새로 만들어 붙인다 | `LiveKitTokens.mint`, `LiveKitProxy.upstreamUri` |
| LiveKit 참가 유지 | `LiveKitProxy` 5초 주기 재검사 | JWT는 참가 순간에만 쓰인다. 참가 뒤에는 로그인·참가·수업 상태가 유효한 동안 유지되고, 깨지면 연결을 닫고 `RemoveParticipant`를 보낸다 | - | `LiveKitProxy.check/revoke` |
| LiveKit 관리자 JWT | LiveKit 서버 | 60초, 방 하나의 `roomAdmin` 또는 `roomList` | 받지 않는다 | `LiveKitTokens.adminToken`, `LiveKitAdmin` |
| 앱 로그인 교환 코드 | Spring | 60초 1회용(PKCE) | 딥링크로 받음 | `API_SPEC.md` 로그인 경로 |
| AI 내부 키 | FastAPI | 수명 없음(고정 공유 키, 교체는 `DEPLOYMENT.md` 3장 운영 점검) | 받지 않는다 | `AiClient` `X-Internal-Key` |

정리: LiveKit 관련 "60초"는 서버 내부 중계 JWT와 관리자 JWT에만 적용된다(앱 로그인 교환 코드의 60초는 별개의 로그인 단계다). 재접속은 만료된 JWT를 다시 쓰는 것이 아니라 입장 키로 Spring 승인을 다시 받고 새 60초 JWT를 받는다. 예전 10분 값은 현재 어떤 토큰에도 쓰이지 않으며, 세션 재검사 주기(5초)와 로그인 세션 제한(2h/12h)이 실제 회수 시점을 정한다. 이 차이는 중앙 명세 반영 대상이다.

## 2. 거절 검사 (PT-59에서 추가)

| 검사 | 거절하는 것 |
| --- | --- |
| `SessionOwnershipRejectionTest.teacherOfAnotherRoomIsAnOutsiderOnSomeoneElsesRoom` | 다른 방의 선생님이 남의 방 참가자 목록·설정·AI 보관일·종료·강퇴·선생님 확인·조회를 시도 → 404, 방은 그대로 |
| `...teacherWhoJoinedAnotherRoomAsStudentGetsForbiddenThere` | 다른 방 선생님이 그 방에 학생으로 들어온 경우 선생님 기능 → 403 |
| `...kickCannotReachAParticipantOfAnotherRoomThroughOwnRoomId` | 내 방 id + 남의 방 학생 id로 강퇴(IDOR) → 404, 차단·삭제 없음 |
| `...teacherCannotKickTheOwnerTeacher` | 방장 선생님 강퇴 → 400 |
| `...orgAdminIsNotTreatedAsTheRoomOwner` | PT-134: ORG_ADMIN은 기관 회차의 방장·참가자가 아니다 → 모든 수업 기능 404, STOMP 역할 없음 |
| `...previousOwnerLosesEveryTeacherRightAfterOwnerTransfer` | 담당 교체 뒤 이전 방장의 선생님 기능 → 404 |
| `...ownerIdAloneGivesNoTeacherRightOnceTheTeacherRowIsDetached` | PT-146 유예: `owner_id`만 남고 TEACHER 참가가 없으면 선생님 기능 → 404 |
| `...kickedStudentCannotComeBackByInviteCode` | 강퇴된 학생의 초대 코드 재참가 → 403 |
| `LiveKitJoinRejectionTest.clientTicketIsNotAJwtAndTheRelayJwtIsBoundToOneRoomForSixtySeconds` | 클라이언트는 JWT를 받지 않고, 내부 JWT는 그 방·그 사용자·60초·`canPublishData=false`로 묶인다 |
| `...outsiderTeacherOfAnotherRoomAndOrgAdminGetNoClassTicket` | 비참가자·다른 방 선생님·ORG_ADMIN의 수업 입장권 → 404 |
| `...ticketOfOneUserDoesNotWorkFromAnotherUsersLoginOrWithAGuessedKey` | 다른 사용자·다른 로그인 세션·세션 없음·추측한 키 → 401 |
| `...ticketStopsWorkingWhenTheSameLoginSessionNowBelongsToAnotherAccount` | 같은 세션이 다른 계정으로 바뀐 경우 → 401 |
| `...kickedStudentsTicketAndRunningRelayAreRejectedOnTheNextCheck` | 강퇴 뒤 핸드셰이크와 진행 중 중계 재검사 → 404 |
| `...endedRoomRejectsTicketsWithGone` | 종료된 수업의 입장 키·새 입장권 → 410 |
| `...reconnectAfterTheRelayJwtExpiredGetsAFreshJwtOnlyWhileStillAllowed` | 10분 뒤 재접속은 새 60초 JWT를 받고, 로그아웃 뒤에는 401 |
| `...helpRoomTicketOnlyForTheRequestingStudentAndThatRoomsTeacher` | 도움 방: 다른 방 선생님·ORG_ADMIN 404, 같은 반 학생 403. 선생님은 발행 불가, 학생은 화면 공유만 |
| `...helpTicketNeedsAnAcceptedRequest` | 수락 전·끝난 도움 요청의 입장권 → 409 |
| `...studentCannotSkipTheTeacherStepsByCallingTheApiDirectly` | 화면 흐름을 건너뛴 직접 호출: 학생의 수락·나중에·판서 → 403, 다른 방 선생님 → 404, 같은 반 학생의 종료 → 403 |
| `LiveKitProxyUpstreamUriTest` | 클라이언트가 쿼리에 넣은 위조·다른 방 `access_token`, `room`, `identity`, 권한 값은 업스트림에 가지 않고 서버가 만든 JWT 하나만 간다 |

검사 보조: `sessions/service/InMemoryRooms`(실제 `StudySessionService` + 메모리 저장소). DB를 쓰지 않는다.

## 3. 기존 거절 검사 (이번에 바꾸지 않음)

- 계정 관리자 전용: `SecurityConfigWebTest`(`/api/admin/**` 비로그인 401, USER 403), `AdminUserWebTest`, `OrgWebSecurityTest`(`/api/admin/orgs` USER 403). ORG_ADMIN은 기관 역할일 뿐 Spring 권한은 USER라 같은 403을 받는다.
- 기관 관리자 전용: `OrgWebSecurityTest`, `OrgImportWebSecurityTest`, `OrgAttendanceWebSecurityTest`.
- 수업 참가/선생님: `StudySessionServiceAuthTest`, `StudySessionOrgRoomTest`, `SecurityConfigWebTest`(404/403/410 응답 형식).
- 관리자 도움 방 우회: `HelpAdminAccessWebSecurityTest`, `LiveKitAccessTest`(로그아웃·유휴·절대 만료).
- 실시간 구독: `SessionWebSocketGuardTest`, `StompAuthInterceptorTest`, `SessionEventAccessInterceptorTest`.
- 토큰 서명: `LiveKitTokensTest`.

이번 대조에서 실제 권한 구멍은 발견하지 못했다. 수업 권한은 계정 역할·기관 역할·`owner_id`가 아니라 그 방의 참가 행(TEACHER/STUDENT)으로만 정해진다.

## 4. 백업·재시작·비밀값 대조

| 항목 | 스크립트·설정 | 문서 | 결과 |
| --- | --- | --- | --- |
| 배포 전 백업 | `deploy.sh`: DB 먼저 기동 → `pg_dump -Fc` → 실패 시 중단, 10개 보관, 700/600 | `DEPLOYMENT.md` 3장 | 일치 |
| 수동 경로 백업 | `IMAGE_REGISTRY=local` 수동 `up`은 백업 없음 | 3장 | 일치. 운영 점검 목록에 다시 적음 |
| 서버 밖 사본 | 없음 | 없었음 | 문서에 "자동 사본 없음"을 추가 |
| 재시작 | `restart: unless-stopped`, `restart`는 env 재적용 안 함, 메모리 세션 소멸 | "단순 재시작은 restart"만 있었음 | env 변경 시 `up -d`, 재로그인·중계 끊김을 추가 |
| 비밀값 위치 | EC2는 `.env.prod`, PC AI 노드는 `infra/.env.ai-node`(`AI_INTERNAL_KEY` 등)만, `.gitignore`가 `.env*` 제외, `.dockerignore` | 3·6장 | 일치 |
| `.env.prod` 권한 | 600 확인 명령만 있었음 | 6장 | 만들 때 `chmod 600` 안내 추가, `deploy.sh`가 넓은 권한이면 경고(배포는 계속) |
| 비밀값 교체 | LiveKit 키 쌍은 livekit·backend 공용, `AI_INTERNAL_KEY`는 두 호스트, `DB_PW`는 볼륨 초기화 때만 적용 | 없었음 | 교체 순서를 추가 |

## 5. 범위 밖

- 실제 격리 복원 리허설, 배포 실패 복구: PT-108.
- 운영 서버·외부 환경(Cloudflare, LiveKit 미디어 경로, EC2) 확인: PT-19, PT-76.
- LiveKit 서버 자체의 JWT 만료·서명 거절은 LiveKit이 검사한다. 이번 JUnit은 Spring이 그 JWT를 클라이언트에 주지 않고, 60초로 만들며, 매번 권한을 다시 확인하는 부분까지 확인한다.
