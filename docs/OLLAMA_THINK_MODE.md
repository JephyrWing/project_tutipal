# Ollama 생각(thinking) 모드 점검 (`MODEL_THINK`, 2026-11-29)

계약은 [AI 워크플로 계약](AI_WORKFLOW_CONTRACT.md) 10절. 이 문서는 수정 전 경로 조사와 실모델 측정 기록이다.

## 1. 문제

로컬 Ollama 0.40.18의 `qwen3.5:4b`(`capabilities`: completion, vision, tools, thinking)는 요청에 `think`가 없으면 생각을 켠다. PT-89 변형 평가에서 운영 경로 그대로 변형 생성을 부르자 생각이 `num_ctx` 4096을 다 써서(프롬프트 329 + 생각 3,767토큰, `done_reason=length`) 본문이 비고, 문항당 약 3분이 걸려 120초 한도로 `model_unavailable`이 됐다. 운영 채팅 모델은 `qwen3.5:4b`(AI 노드 = PC Ollama)다.

## 2. 생성 호출 경로 (수정 전, develop `aa797fd`)

FastAPI의 모든 텍스트 생성은 `inference_service.stream_chat` → `ollama_client.chat_stream`(Ollama `/api/chat`, 스트리밍) 하나를 거친다. 채팅이 Claude로 대체되면 `anthropic_client.chat_stream`(생각은 모델이 스스로 조절하며 `think`를 보내지 않는다).

| 경로 | 진입점 (호출하는 쪽) | think | options | format | num_ctx | 생각 조각 |
| --- | --- | --- | --- | --- | --- | --- |
| 일반 채팅 | `/v1/chat` (Spring `TutorService` → `AiClient.chatStream`, SSE) | 안 보냄 → 기본 켜짐 | 없음 | 없음 | 서버 기본 | `content`만 읽어 버려짐(본문으로 새지 않음) |
| 화면 요약·질문 | `/v1/chat` (Spring `ScreenService` → `AiClient.complete`, 이미지) | 안 보냄 | 없음 | 없음 | 서버 기본 | 버려짐 |
| 문제 만들기 | `/v1/chat` `json_mode` (Spring `QuizAi` → `AiClient.complete`) | 안 보냄 | 없음 | `json` | 서버 기본 | 버려짐 |
| 주관식 채점 (PT-88) | `/v1/chat` `purpose=grade` (`QuizAi.grade`) | `false` | temperature 0, seed 0, num_predict 512 | `json` | 서버 기본 | 버려짐 |
| Agent 답변 (PT-85) | `/v1/agent/chat` → `agent.service._answer` | 안 보냄 | 없음 | 없음 | 서버 기본 | 버려짐. 생각 동안 본문이 없어 첫 조각 한도(120초)에 걸릴 수 있음 |
| 문항 변형 생성·검증 (PT-84) | Agent `question_variant` 도구 → `question_variant_service._ask_json` | 안 보냄 | 없음 | `json` | 서버 기본 | 버려짐. 본문이 비면 `invalid_format` 재시도, 한도 초과 시 `model_unavailable` |
| 대화 요약 (PT-106) | `/v1/agent/summarize` → `summary_service.summarize` | 안 보냄 | 없음 | 없음 | 서버 기본 | 버려짐. 본문이 비면 502 `empty_summary` |
| 개념 태깅·군집 (PT-87) | `/v1/insights` | 모델 호출 없음(임베딩 + KMeans) | — | — | — | — |
| 임베딩 | `/v1/embed` → `/api/embed` | 해당 없음 | — | — | — | — |
| 평가 도구 (참고) | `tutipal_ai/training/eval/ollama_client.py` | 후보별 명시(기본 `false`) | 고정 | — | 4096 | 운영 경로 아님, 변경 없음 |

정리: 채점 외 7개 경로가 `think`를 보내지 않아 `qwen3.5:4b`에서 생각이 켜졌다. 생각 조각은 어디서도 본문으로 새지 않았지만, 생각이 시간과 문맥을 다 써서 빈 답변·시간 초과가 났다.

## 3. 수정

- `MODEL_THINK`(기본 `false`, `true`/`false` 외 값은 시작 거부, 시작 시에는 이 값만 검사)를 채점 외 모든 `chat_stream` 호출에 `think`로 명시한다. 채점은 그대로 `false`.
- `think=true`를 보냈는데 생각을 지원하지 않는 모델이 400(`does not support thinking`)으로 거절하면 `think` 없이 한 번만 다시 보낸다. `think=false`(기본·채점)가 거절되면 다시 보내지 않고 오류로 끝낸다(`think`를 빼면 Ollama가 생각을 켜므로). Ollama 0.40.18에서 `gemma3:4b`(생각 미지원)에 `think=true`를 보내면 모델을 올리기 전에 400 `"gemma3:4b" does not support thinking`이 온다. `think=false`는 Ollama 서버가 생각 미지원 모델에도 거절하지 않는다(거절 조건이 `think=true`일 때뿐). 이번 점검에서는 다른 모델을 올리지 않기 위해 `gemma3:4b`에 `think=false`를 실제로 보내 보지는 않았다. 만약 거절된다면 그 모델은 `llm_unavailable`이 되며(채점은 선생님 채점으로), 생각이 켜진 채로 몰래 다시 보내지 않는 쪽을 택했다.
- 생각 조각(`message.thinking`)은 답변으로 내보내지 않는다(기존 동작을 주석과 검사로 고정).

## 4. 실모델 스모크

조건: 2026-11-29, 로컬 Ollama 0.40.18, `qwen3.5:4b`만(100% GPU, RTX 6GB, `num_ctx` 4096 서버 기본), 시작 전 `ollama ps` 비어 있음·여유 RAM 3.05GB, 끝난 뒤 `ollama stop`. 서버를 띄우지 않고 저장소 밖 임시 스크립트로 서비스 함수(`stream_chat`, `run_agent`, `generate_question_variant`, `summarize`)를 직접 불렀다. 수정 전 = develop `aa797fd`의 `tutipal_ai/app`, 수정 후 = 이 브랜치(`MODEL_THINK` 미설정 = false). 생각 글자 수·`done_reason`·출력 토큰은 Ollama 원본 줄에서 읽었다. 한 번씩 잰 값이라 시간은 참고치다.

### 4.1 일반 채팅 (`/v1/chat` 경로, 3문장)

| 문장 | 수정 전 첫 조각 / 총 시간 | 수정 전 본문 / 생각 글자 / 출력 토큰 / done_reason | 수정 후 첫 조각 / 총 시간 | 수정 후 본문 / 생각 / 출력 토큰 / done_reason |
| --- | --- | --- | --- | --- |
| 리스트와 튜플 차이 | 14.3초 / 15.6초 | 223자 / 1,497 / 591 / stop | 0.6초 / 1.1초 | 63자 / 0 / 40 / stop |
| range(5) 값 | 20.6초 / 21.0초 | 61자 / 4,359 / 1,710 / stop | 0.3초 / 0.5초 | 28자 / 0 / 21 / stop |
| NullPointerException 원인 | 7.7초 / 9.3초 | 332자 / 1,833 / 737 / stop | 0.3초 / 0.9초 | 123자 / 0 / 48 / stop |

### 4.2 Agent 한 턴 (개인 Agent, 화면 요약 포함, 도구 없음)

| | 첫 조각 | 총 시간 | 본문 | 생각 글자 / 출력 토큰 | 결과 |
| --- | --- | --- | --- | --- | --- |
| 수정 전 | 22.5초 | 23.3초 | 137자 | 6,173 / 1,877 | 답변(첫 조각 한도 120초 안) |
| 수정 후 | 0.3초 | 2.9초 | 557자 | 0 / 214 | 답변 |

### 4.3 문항 변형 생성 3문항 (PT-84, 한도 120초)

| 문항 | 수정 전 status / 시도 / 시간 | 수정 전 모델 호출 | 수정 후 status / 시도 / 시간 | 수정 후 실패 이유 |
| --- | --- | --- | --- | --- |
| CHOICE 속력·거리 | failed / 2 / 120.0초 | 생성 1회차 생각 3,767토큰 `length`(본문 없음), 3번째 호출 중 한도 | failed / 3 / 5.6초 | `invalid_format` |
| CHOICE `len([1,2,3])` | failed / 3 / 120.0초 | 생성 1·2회차 모두 `length`, 3회차 중 한도 | failed / 3 / 5.1초 | `invalid_format` |
| TEXT 끓는점 | failed / 3 / 120.0초 | 생성·검증 호출마다 생각 2천~3천 토큰, 4번째 호출 중 한도 | failed / 3 / 9.8초 | `no_material_difference`(검증까지 감) |

수정 전 실패 이유는 모두 `model_unavailable`(120초 한도). 수정 후에는 호출마다 1~2초 안에 끝나 한도에 닿지 않지만, 생성기가 형식에 맞는 변형을 만들지 못해 3문항 모두 실패한다(PT-89 평가에서 본 "입력 JSON을 되돌리는" 출력 문제로 보인다). 생성기 프롬프트는 이 작업에서 고치지 않았다(PT-84 담당 결정 대기).

### 4.4 대화 요약 1건 (PT-106)

| | 시간 | 결과 | 생각 글자 / 출력 토큰 |
| --- | --- | --- | --- |
| 수정 전 | 32.7초 | 127자 | 8,959 / 2,640 |
| 수정 후 | 0.9초 | 77자 | 0 / 40 |

### 4.5 요약

- 생각을 끄자 채팅 첫 조각이 7.7~22.5초에서 0.3~0.6초로, 요약이 32.7초에서 0.9초로 줄었다. 수정 전 채팅·Agent·요약은 이번 짧은 입력에서는 끝까지 답했지만(생각 1.5천~9천 자), 입력이 길면 변형 생성처럼 생각이 문맥을 다 써서 본문이 빌 수 있다.
- 변형 생성은 수정 전 3문항 모두 시간 초과(`model_unavailable`), 수정 후에는 시간 안에 끝나지만 생성 품질 문제로 실패한다.
- 생각을 끈 답변은 더 짧다(채팅 본문 28~123자). 답변 길이·품질 판단은 이 작업 범위 밖이다.
