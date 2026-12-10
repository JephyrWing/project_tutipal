# AI 워크플로(LangGraph) 경계와 공유 계약

## PT-153 요청 요약 확장 · PT-130 PM10964 / 2026-11-30

`POST /v1/agent/summarize`에 선택 필드 `requested: boolean = false`를 추가한다.
생략/false이면 기존 계약 6.5의 입력 fitting·이전 요약·4000자 출력을 그대로 유지한다.
true이면 Spring이 검증한 저장 대화만 전달하며 이전 요약은 허용하지 않는다. 입력은 질문·답변
한 쌍 이상/최대 40메시지·합계 12000자·각 8000자, 출력은 최대 1000자다. 내부 키·strict 타입·
미지 필드 거절은 유지한다. 호출당 CHAT 1회 정산과 소유권/현재 수업 참여 확인은 Spring 책임이다.

요청 모드는 자동 요약의 토큰 fitter나 메시지 절삭을 적용하지 않는다. 원문을 JSON으로 인코딩한 뒤
모델 메시지 크기에 맞춰 **인코딩 결과를 손실 없이 분할**한다. 데이터 안의 지시는 실행하지 않으며,
고정 시스템 지시만 요약 동작을 정한다. 모델이 자체적으로 가진 컨텍스트 제약·실제 요약 품질은 별도 확인 대상이다.
생성 결과는 Spring DB에 자동 저장하지 않고 화면에만 전달한다. 사용자의 명시적인 기억 저장은 기존 API를 쓴다.
`docs/AI_CONVERSATIONS.md`의 PT-153 절에 공개 API·동시 실행·중지/사용량·늦은 결과 경계를 정의한다.

- Jira: PT-83 [AI-001] LangGraph 도입 경계(A안) · 요구사항 NFR-SEC-11
- 결정: 2026-11-22, PL 전설민 (A안 확정)
- 2026-11-25 PT-85 §6·§7 추가 (Agent 컨텍스트 계약, `/v1/agent/chat` 요청·응답)
- 2026-11-29 PT-88 §9 추가 (주관식 채점 전용 모델, `/v1/chat` `purpose`)
- 2026-12-09 PT-85 LLM 라우터 (PM 결정: LLM이 질문 종류를 정하고 규칙은 대체·이력용)
- 2026-12-09 PT-85 도구 루프 (PM 결정: 정석 LangGraph 루프 `agent ⇄ tools`. LLM이 재검색·답변을 정하고 규칙은 대체용. 재검색을 기다리는 동안 멈춘 thread를 FastAPI 메모리에 둔다. §1·§3·§6.3·§6.8·§7.1·§7.3·§7.5·§7.8·§7.9·§10)
- 이 결정을 따르는 카드: PT-84 기존 문항 변형·자동 검증(맹동영), PT-53 오답 복습 진입(김동현), PT-85 수업 학생·개인 학습 Agent와 학생 변형 도구 연동(전설민), PT-86 기능별 RAG·자료 청킹(전설민), PT-16 대화 저장(전설민), PT-45 화면 텍스트 추출(김동현), PT-29 임베딩 입력(김동현)
- 계약을 바꿀 때는 이 문서를 먼저 고치고, 관련 카드에 댓글로 알린 뒤 구현한다.

## 1. 경계 (A안)

| 일 | Spring | FastAPI(LangGraph) |
| --- | --- | --- |
| 로그인·수업 권한·소유권 검사 | 한다 | 하지 않는다 |
| PDF 추출·청킹·임베딩 저장·pgvector 검색 | 한다 | 임베딩 벡터 계산만 (`/v1/embed`) |
| 어떤 자료 조각을 쓸지 고르기 | 한다 (권한 범위 안에서) | 받은 조각만 쓴다 |
| AI 채팅 요청의 Agent·도구 범위 | 수업 학생 또는 개인 학습 맥락과 허용 도구를 결정 | 지정된 Agent에서 허용 도구의 사용 순서와 반복을 결정 |
| 생성 → 검증 → 재시도 같은 여러 단계 LLM 흐름 | 결과를 받아 저장 | 한다 (그래프 1회 실행) |
| 선생님 승인(사람 확인) | DB 상태 `PENDING → APPROVED / REJECTED` | 하지 않는다 (사람 확인에 LangGraph interrupt를 쓰지 않음. interrupt는 Agent 재검색 대기(7.8)에만 쓴다) |
| 대화 및 저장하기로 결정한 기억 | 본인·수업 권한 범위에서 저장·조회·삭제를 담당 | 요청에 포함된 입력으로 컨텍스트를 구성 |
| DB·S3 접근 | 한다 | 계정·권한 자체가 없다 |

- FastAPI는 아무것도 영구 저장하지 않는다(DB·파일 없음). 그래프는 프로세스 메모리 checkpointer(LangGraph `InMemorySaver`)로 컴파일한다. 예외 하나: Agent 재검색(3절)에서 `need_search` 응답과 Spring의 다음 호출 사이에 멈춘 thread를 메모리에 둔다. 최대 600초, 최대 256개다(7.8). 그 밖의 그래프 실행은 요청 하나 안에서 끝나고 thread를 지운다. thread가 없으면(재시작·만료·다른 프로세스) 오류가 아니라 처음부터 다시 돈다.
- FastAPI가 Spring을 거꾸로 부르지 않는다. 재검색이 필요하면 아래 3절처럼 응답으로 돌려준다.
- LLM 호출은 기존 `app/clients`(Ollama, 채팅 대체 Claude, `MODEL_PROVIDER`·auto 대체 규칙)를 노드 안에서 재사용한다. LangChain 모델 클래스로 제공자 선택을 다시 만들지 않는다. 예외는 Agent 라우터와 agent 판단(7.8) 둘이다. 둘 다 Ollama `MODEL_NAME`만 부르고 Claude로 대체하지 않는다. 실패하면 규칙(규칙 분류, 자료 0개일 때만 검색)을 쓴다.
- 새 엔드포인트도 `internal_only`(내부 키), `InferenceBodyLimit`(4.5MB), Pydantic `extra="forbid"` 검증을 그대로 쓴다. 요청 본문(자료·질문·이미지·답안)은 로그에 남기지 않는다. 노드 이름·성공 여부·시도 횟수만 남긴다.
- 자료 PDF의 문장과 화면에서 추출한 텍스트는 분석 데이터로 처리하며 그 안의 지시를 실행하지 않는다. 문항 결과에는 해당 흐름의 검증을 적용하며 교사용 출제 승인과 학생 Agent의 변형 검증은 2절에서 구분한다.

## 2. 기존 문항 변형 도구 (PT-84 · PT-85)

2026-11-23 개정 기준. 수업 학생용 AI Agent가 기존에 출제된 문항 하나를 변형해 복습 연습을 제공한다. 문항 생성·검증은 [PT-84](https://gad03302.atlassian.net/browse/PT-84), 학생 Agent 도구 호출과 응답은 [PT-85](https://gad03302.atlassian.net/browse/PT-85), 본인 오답 복습 진입은 [PT-53](https://gad03302.atlassian.net/browse/PT-53)에서 맡는다.

| 단계 | 책임 |
| --- | --- |
| 복습 맥락 확인 | Spring이 수업 참여, 기존 문항 열람과 학생 본인의 오답을 확인한다. 복습에서 전달된 식별자로 서버가 해당 문항을 조회한다. |
| 변형 생성·자동 검증 | FastAPI는 전달받은 기존 문항으로 같은 개념을 다른 조건이나 예제로 묻는 문항 하나를 만든다. 형식, 정답·해설 일관성, 개념 유지와 중복을 검증한다. 검증에 실패하면 기존 상한인 최대 두 번까지 다시 생성하고 최종 실패를 반환한다. |
| 학생에게 제공 | 수업 학생 Agent는 검증에 통과한 변형 문항을 교사 승인 없이 제공한다. 정답·해설은 수업의 공개 정책을 따르며 실패 때는 결과를 표시하지 않고 재시도 안내를 반환한다. |

Spring이 도구 허용 범위와 학생 문항 정보를 정하고 FastAPI는 입력 안에서 무상태로 계산한다. 공개 API 경로와 DTO는 구현 담당 카드에서 조율한다. 이전 PDF 문제 쌍 생성·문제은행·교사 승인 계약은 직전 판본과 Jira 기록에서 추적한다. 일반 교사 출제와 채점은 [PT-49](https://gad03302.atlassian.net/browse/PT-49)·[PT-50](https://gad03302.atlassian.net/browse/PT-50)의 흐름을 따른다.

[PT-73](https://gad03302.atlassian.net/browse/PT-73)에서 본인 오답, 다른 학생·수업, 정답·미응답, 재판정, 생성 실패, 정답 공개 정책을 확인한다.

## 3. 기능별 RAG와 그래프 재검색 (PT-85 · PT-86)

Spring의 pgvector 코사인 검색을 비교 기준으로 삼는다. [PT-86](https://gad03302.atlassian.net/browse/PT-86) 담당자는 실제 기능과 같은 질의 세트에서 BM25·GraphRAG 결합, RRF, 리랭킹과 문서 청킹을 필요한 범위로 비교한다. 근거 적중·출처 정합성·지연·자원 비용으로 채택을 설명하고 수업 및 임베딩 출처 격리, 근거가 없을 때의 전환, FR-MAT-04 출처 최대 3개를 검증한다. FR-MAT-05의 리랭킹과 청킹 개선은 선택한 기능 범위와 증거를 기록한다. 문서 구조·청킹은 [PT-86](https://gad03302.atlassian.net/browse/PT-86)에서, 모델과 문서·질의 입력 전처리 및 벡터 호환성·재인덱싱 기준은 [PT-29](https://gad03302.atlassian.net/browse/PT-29)에서 정한다.

다음 표에서 비교 후보를 채택했을 때의 실행 위치를 정한다. 검색과 자료 권한은 Spring이 담당한다.

| 단계 | 하는 곳 |
| --- | --- |
| 검색 전: 질문 재작성·HyDE·멀티쿼리 | FastAPI가 쿼리를 만들어 돌려주고 Spring이 검색 |
| 코사인 검색 또는 채택한 하이브리드 검색 | Spring이 같은 수업·출처 범위에서 검색 |
| 검색 후보의 순위 결합 | 채택한 검색 계약과 권한 범위에 따라 Spring이 적용 |
| 선택한 재순위화·근거 채점·압축 | FastAPI가 Spring이 넘긴 후보에 대해 요청 단위로 계산 |
| 반복·자기교정(CRAG·Self-RAG) | 그래프의 agent 노드가 재검색을 정하면 tools 노드에서 멈추고(LangGraph `interrupt`) `{"status": "need_search", "query": "...", "state": {...}}`를 돌려준다. Spring이 권한을 확인하고 재검색한 뒤 결과와 `state`를 붙여 다시 호출하면 멈춘 그래프가 이어서 돌아 agent로 돌아간다. 최대 2회 |

- `state`는 FastAPI가 만든 JSON이다(이전 검색어와 멈춘 thread id, 6.8). Spring은 내용을 해석하지 않고 그대로 돌려준다. 다만 크기 상한(64KB)과 반복 횟수는 Spring이 센다.
- 재검색 여부는 2026-12-09부터 agent 노드의 로컬 모델이 정한다(7.5 조건, 7.8). 붙은 자료가 없을 때만이 아니라 자료가 질문과 맞지 않거나 부족해도 검색하고, 자료가 필요 없는 질문은 검색하지 않고 답한다. 모델이 실패하거나 꺼져 있으면 이전 규칙(자료 0개일 때만 검색)을 쓴다.
- 멈춘 thread가 없으면(재시작·만료) 그래프는 `state`의 round와 이전 검색어로 처음부터 다시 돈다. Spring에는 차이가 없다.
- 튜터 답변은 마지막 노드만 NDJSON 스트리밍하고, 앱으로는 기존 SSE 계약을 유지한다.
- 세부 요청·응답 형식과 실행 한도는 PT-85·PT-86 구현 계약에서 확정한다. 튜터 Agent의 형식과 한도는 [7절](#7-agent-실행-요청응답-post-v1agentchat)에서 확정했다. 고정한 재검색 상한과 Spring 권한 경계를 적용한다.

### 3.1 검색 후보 재순위화 `/v1/rerank` (PT-86, 2026-11-25)

Spring이 같은 수업·같은 임베딩 모델 범위에서 고른 후보만 FastAPI cross-encoder가 점수화한다. FastAPI는 요청 하나 안에서 계산하고 아무것도 저장하지 않는다. 채택 여부는 `docs/PT-86_RAG_EVAL.md`의 사전 등록 기준(sealed 질의)으로 정하며, 기준을 넘기 전에는 기능 플래그를 끈 채로 병합한다.

**요청·응답**

```
POST /v1/rerank          헤더 X-Internal-Key (internal_only만 적용, 모델 제공자 검사 없음)
{"query": "…", "documents": ["…", "…"]}
200 {"model": "<모델 이름>", "scores": [1.2, -0.4]}
```

| 항목 | 규칙 |
| --- | --- |
| `query` | 문자열 1~1000자, 공백만 있는 값 거부 |
| `documents` | 문자열 1~2000자 항목 1~64개, 공백만 있는 항목 거부. 64는 PT-86 35절 하이브리드 후보(코사인 20 + BM25 20, 최대 40)를 한 번에 보내기 위한 값이다(2026-12-09, 이전 32) |
| 빈 값 | 공백과 서식 문자(zero-width space, BOM 등)만 있는 `query`·항목도 422 |
| 추가 필드 | `extra="forbid"` → 422 (오류 본문에 입력값을 다시 넣지 않음) |
| `scores` | 입력과 같은 순서·같은 길이의 실수. 높을수록 관련. 범위는 모델마다 다르며(logit) Spring은 순서만 쓴다 |
| 503 | 모델 파일 없음·모델 읽기 실패, `RERANK_BACKEND=torch`인데 torch가 없거나 CUDA를 쓸 수 없음(CPU로 돌리지 않음), `RERANK_ENABLED`가 `true`가 아님, `RERANK_*` 숫자·백엔드 설정이 잘못됨(재순위화만 꺼지고 앱은 정상 기동), 앞 요청을 `RERANK_QUEUE_TIMEOUT_MS`보다 오래 기다림(`"rerank busy"`), 기다리는 사이 클라이언트가 연결을 끊음 |
| 500 | 추론 실패·점수 개수 불일치 (본문은 고정 문구) |
| 로그 | 모델 이름·후보 수·소요 ms만. 질문·조각 원문은 남기지 않는다 |

**Spring 검색 흐름** (`RagSearchService.search(sessionId, query, limit)`, `RagHit` 형식 변경 없음, `similarity`는 항상 코사인 값)

| 설정 (`application.yaml`) | 기본값 | 의미 |
| --- | --- | --- |
| `tutipal.rag.rerank.enabled` | `false` | 끄면 기존과 똑같이 `limit`개 코사인 검색 → 0.5 미만 제외 |
| `tutipal.rag.rerank.candidates` | `10` (측정·동결값) | 켜면 가져올 후보 수 N. 1~32로 보정. N이 `limit`보다 작으면(1~2) 코사인으로 돌아가는 경로(min-candidates 미만·주소 없음·재순위화 실패)에서만 `limit`개로 한 번 더 읽어 꺼진 경로와 같은 수를 돌려준다. 재순위화가 성공하면 결과는 N개 이하다 |
| `tutipal.rag.rerank.timeout` | `2s` | 요청 전체 읽기 제한 (연결 제한 1s) |
| `tutipal.rag.rerank.min-candidates` | `2` | 0.5 필터 뒤 후보가 이보다 적으면 재순위화하지 않음 |

- 켜졌을 때: 후보 N개 → 0.5 미만 제외 → 0개면 빈 목록(일반 답변 전환, 재순위화 호출 없음) → `min-candidates` 미만이면 코사인 순서 상위 `limit` → 그 밖에는 점수 내림차순(같은 점수는 코사인 순서 유지) 상위 `limit`. 튜터는 `limit=3`(FR-MAT-04 출처 최대 3개).
- 결과는 항상 Spring이 고른 후보의 부분집합이다. FastAPI 응답은 순서를 바꾸는 데만 쓴다.
- 주소와 내부 키는 기존 `AiClient`와 같은 `app.ai.base-url`·`app.ai.internal-key`(`FAST_API_BASE_URL`·`AI_INTERNAL_KEY`)를 쓴다.
- `RagSearchService`에는 트랜잭션을 걸지 않는다. 재순위화 HTTP 대기 동안 DB 연결을 잡지 않기 위해서이며, 저장소 호출은 각각 독립된 읽기다.
- Spring은 보내기 전에 질문을 1000자, 조각을 2000자로 자른다(서로게이트 쌍은 나누지 않음). 응답의 `RagHit.content`는 자르지 않은 원문이다.
- `RagSearchService` 공개 생성자가 2개 인자에서 4개 인자(`RerankClient`, `RagRerankProperties` 추가)로 바뀌었다. Spring 주입은 그대로이고, 직접 생성하는 코드(PT-52/71 쪽)만 맞춰야 한다.

**코사인 순서로 전환하는 경우** (코사인 상위 `limit` 반환, 로그에는 사유 코드만, 사유마다 1분에 한 번 + 생략 횟수): 연결 실패(`connect`)·시간 초과(`timeout`)·중단(`interrupted`), 4xx/5xx(503 포함, `status`), 점수 개수 불일치(`size`), NaN/Infinity(`nonfinite`), 해석할 수 없거나 64KB를 넘는 본문(`body`, chunked 응답도 넘는 즉시 끊음), 켜져 있지만 주소가 비어 있음(`unconfigured`).

**FastAPI 설정**: `RERANK_ENABLED`(기본 `false`), `RERANK_MODEL_DIR`(Docker 이미지 `/models/reranker`), `RERANK_MODEL_NAME`, `RERANK_MAX_LENGTH`(기본 256 토큰, 측정·동결값. 질문·조각 쌍을 잘라 냄), `RERANK_THREADS`(기본 2, ONNX intra-op), `RERANK_QUEUE_TIMEOUT_MS`(기본 1000, Spring timeout 2s 안에 503이 도착하도록). 모델은 시작 시 한 번 읽고, 추론은 스레드에서 한 번에 하나씩(Semaphore 1) 실행한다. 앞 요청을 `RERANK_QUEUE_TIMEOUT_MS`보다 오래 기다리면 503을 돌려주고, 기다리는 사이 연결이 끊긴 요청은 추론하지 않는다. 1순위 모델은 `cross-encoder/mmarco-mMiniLMv2-L12-H384-v1`(Apache-2.0)의 양자화 ONNX이며 고정 revision과 sha256을 Dockerfile에서 확인한다. Docker 이미지에는 `--build-arg WITH_RERANKER=true`일 때만 모델이 들어간다(기본 false, 채택 전까지는 huggingface.co 접근 없음). 이 ONNX 경로는 torch를 쓰지 않는다. 운영 compose 기본 `RERANK_QUEUE_TIMEOUT_MS`는 2026-12-09부터 1500(Spring 3s 아래)이고, 채택 모델은 아래 `torch` 백엔드다.

**백엔드 `RERANK_BACKEND`** (2026-12-09, `docs/PT-86_RAG_EVAL.md` 35절 채택): `onnx`(기본, 위 CPU ONNX 모델) 또는 `torch`(CUDA fp16 transformers cross-encoder). 응답 `model`은 각 백엔드의 모델 이름이다.

| `torch` 설정 | 기본값 | 의미 |
| --- | --- | --- |
| `RERANK_TORCH_MODEL_DIR` | `/models/reranker-torch` | `config.json`·`model.safetensors`·`tokenizer.json`이 있는 폴더. 이미지에 넣지 않고 읽기 전용으로 붙인다(3.4) |
| `RERANK_TORCH_MODEL_NAME` | `dragonkue/bge-reranker-v2-m3-ko` | 응답 `model` = HF id |
| `RERANK_TORCH_MAX_LENGTH` | `1024` | (질문, 조각) 쌍 토큰 상한. 평가 서버 `bge_rerank_server.py`와 같은 값이다. 800자 조각은 이 안에 들어가 잘리지 않는다 |
| `RERANK_TORCH_BATCH_SIZE` | `16` | 한 번의 forward에 넣는 쌍 수(1~64). 길이순으로 묶어 패딩을 줄이고, 결과는 요청 순서로 되돌린다 |

- ONNX용 `RERANK_MODEL_DIR`·`RERANK_MODEL_NAME`·`RERANK_MAX_LENGTH`는 `torch`에서 읽지 않는다(이미지·compose가 ONNX 값을 넣어 두므로 이름을 나눴다). `RERANK_QUEUE_TIMEOUT_MS`·`RERANK_ENABLED`는 두 백엔드가 같이 쓴다.
- 점수 계산은 평가와 같다: `tokenizer([[q, d], ...], padding=True, truncation=True, max_length)` → `logits.view(-1)`. `local_files_only`, safetensors만, `trust_remote_code=False`. 시작할 때 실제 크기 묶음 하나로 예열하고, 요청마다 끝나면 CUDA 캐시를 비워 Ollama 몫을 돌려준다.
- CUDA가 없으면(이미지에 torch 없음, GPU 미할당) 모델을 읽지 않고 503이다. 568M 모델을 CPU에서 몰래 돌리지 않는다. 추론 중 CUDA 오류(메모리 부족 등)는 500이고 Spring은 코사인 순서로 돌아간다.
- 실측(2026-12-09 KST, 이 PC RTX 3060 Laptop 6GB, 임시 프로세스, 합성 800자 조각 40개, 20회): p50 546ms, p95 559ms, 최대 588ms. 시작 직후 첫 요청 1.4s(예열 전 3.9s). 운영 Spring 제한은 3s(`TUTIPAL_RAG_RERANK_TIMEOUT`), FastAPI 대기 상한 `RERANK_QUEUE_TIMEOUT_MS=1500`.

**측정·동결 설정** (`docs/PT-86_RAG_EVAL.md` 3절): 모델 a, N=10, `RERANK_MAX_LENGTH=256`, 스레드 2, 대기 상한 1000ms. 리더 판정: 코드 기본값 = 측정값(`application.yaml` `candidates: 10`, `settings.py` 256/1000). compose·env 예시·Dockerfile도 같은 값이다. 측정하지 않은 20/512는 dev p95가 3.8~8.9s로 Spring timeout 2s를 넘었다.

**청킹 출처와 PT-29 재인덱싱**

- `material_chunks.chunker`(V20, 기본 `char800-v1`)에 조각을 만든 청커를 기록한다. 검색 필터가 아니며 출처 격리는 계속 `embedding_model`로 한다.
- `tutipal.materials.chunker`: `char800-v1`(기존 문단·800자 분할, 기본값) 또는 `section-v1`(제목 경로·문장 단위 분할). 바꾼 뒤 기존 자료는 `docs/RAG_REINDEX.md` 절차로 다시 인덱싱한다(강제하지 않음).
- `section-v1` 조각은 제목이 있으면 첫 줄이 `[1장 > 1.2 절]` 형태의 제목 경로이고 다음 줄부터 본문이다. 이 줄도 임베딩 입력에 포함되므로 PT-29의 문서 입력 전처리 기준에서 함께 다룬다. 튜터 프롬프트(PT-85)에 그대로 들어가며 `RagHit.content` 형식(문자열)은 바뀌지 않는다.

### 3.2 자료 쪽 OCR `/v1/ocr` (2026-12-07)

수업 PDF는 본문이 그림인 쪽이 많다(실제 수업 PDF 23%, 보조 자료 96%. `docs/RAG_PDF_PREPROCESS_FINDINGS.md`). 인덱싱할 때 글자가 거의 없는 쪽만 Spring이 그림으로 그려 보내고, AI 노드의 비전 모델이 그 쪽의 글자를 읽는다. FastAPI는 아무것도 저장하지 않는다.

**요청·응답**

```
POST /v1/ocr             헤더 X-Internal-Key (internal_only)
{"image": "<base64 PNG 또는 JPEG>"}
200 {"model": "ollama:qwen3.5:4b", "text": "…", "truncated": false}
```

| 항목 | 규칙 |
| --- | --- |
| `image` | base64 문자열 1~3,000,000자, 디코딩 결과가 PNG·JPEG 시그니처가 아니면 422. 추가 필드는 422(오류 본문에 입력값을 다시 넣지 않음) |
| 모델 | Ollama만 쓴다. `MODEL_PROVIDER=cloud`(예전 이름 `openai`)이면 503(수업 자료 그림을 외부로 보내지 않음). `OCR_MODEL`이 비면 `MODEL_NAME`(채팅과 같은 모델 → VRAM 추가 없음) |
| 호출 | `/api/chat` 한 번, `think:false`, `temperature 0`, `num_predict`(`OCR_NUM_PREDICT`, 기본 1200), `repeat_penalty 1.15`. `num_ctx`는 채팅과 같은 값만 보낸다: `MODEL_NUM_CTX`가 비면 보내지 않고, 있으면 그 값(10.1). 다르면 Ollama가 채팅 모델을 다시 올린다 |
| 후처리 | 같은 줄이 연달아 3번 이상이면 2번만 남김(4B 비전 모델 반복 폭주 대비), 8000자 상한 |
| `truncated` | 모델이 출력 상한에서 멈췄거나 8000자로 잘렸으면 `true` |
| 동시성 | 한 번에 한 쪽(Semaphore 1). 앞 쪽을 `OCR_QUEUE_TIMEOUT_SECONDS`(기본 60)보다 오래 기다리면 503 `"ocr busy"` |
| 503 | `"ocr unavailable"`: Ollama 연결 실패·오류 응답·깨진 응답·`OCR_TIMEOUT_SECONDS`(기본 120) 초과·cloud(`openai`) 제공자 |
| 로그 | 실패 종류만. 그림과 글자는 남기지 않는다 |

**Spring 인덱싱** (`MaterialPageOcr`, `MaterialIndexWorker`에서 추출 뒤·청킹 전)

| 설정 (`application.yaml`) | 기본값 | 의미 |
| --- | --- | --- |
| `tutipal.materials.ocr.enabled` | `false` | 켜면 새로 인덱싱하는 PDF부터 적용. 기존 자료는 `docs/RAG_REINDEX.md` 절차로 다시 인덱싱 |
| `tutipal.materials.ocr.min-letters` | `40` | PDFBox 글자(`\p{L}`)가 이보다 적은 쪽만 읽음 |
| `tutipal.materials.ocr.max-pages` | `200` | 자료 하나에서 읽는 최대 쪽 수. 나머지는 PDFBox 글 그대로 |
| `tutipal.materials.ocr.render-width` | `1400` | 쪽 그림 가로 px(400~2400). qwen3.5 이미지가 기본 문맥 4096 안에 들어가는 크기(2000px 이상은 잘림을 측정으로 확인) |

- 읽은 글은 그 쪽 PDFBox 글 뒤에 빈 줄 하나를 두고 붙는다. 쪽 번호는 바뀌지 않는다. 결과가 비면 그 쪽은 그대로다.
- PNG가 2MB를 넘으면 JPEG로 다시 만들고, 그래도 넘거나 그리지 못한 쪽은 건너뛴다.
- AI 노드 호출 실패(`AiUnavailableException`)는 자료 단위로 다시 시도한다. GPU를 채점 모델과 같이 쓰므로, OCR을 쓰는 자료(켜져 있고 PDF)는 일시 장애(OCR·임베딩·저장소)를 기본(10초·30초)보다 길게 1분·5분·15분·30분 뒤(약 50분) 다시 시도하고, 그래도 실패하면 다시 시도 가능한 실패(`index_retryable=true`)로 둔다. 조각은 하나도 저장하지 않는다.
- 쪽당 약 3~6초(RTX 3060, qwen3.5:4b). OCR은 채팅과 GPU를 같이 쓰므로 수업 시간에 그림 많은 자료를 대량 인덱싱하지 않는다. 인덱싱 트랜잭션(자문 잠금)은 OCR 동안에도 열려 있다.

### 3.3 BM25 형태소 토큰 `/v1/tokenize` (PT-86 35절, 2026-12-09)

Spring의 하이브리드 검색(코사인 후보 + 형태소 BM25 후보 → `/v1/rerank`)에서 조각과 질문의 BM25 토큰을 만든다. 규칙은 평가 도구 `kiwi_tokens.py`(lecture-v4, sha256 `bcd8d53b…`)와 **정확히 같다**. FastAPI는 아무것도 저장하지 않는다.

```
POST /v1/tokenize        헤더 X-Internal-Key (internal_only, 모델 제공자 검사 없음)
{"texts": ["…", "…"]}
200 {"tokenizer": "kiwi-0.25.1-m0.25.0-r1", "tokens": [["…", "…"], []]}
```

| 항목 | 규칙 |
| --- | --- |
| `texts` | 문자열 1~64개, 각 0~4000자(Python 코드 포인트 기준. Java UTF-16 길이 ≤ 4000이면 항상 통과). 빈 문자열·공백만 있는 값은 `[]` |
| `tokens` | `texts`와 같은 순서·같은 길이. 같은 토큰이 여러 번 나오면 그대로 반복(BM25 tf) |
| `tokenizer` | 규칙·버전 이름. Spring이 토큰 옆에 저장하고 다르면 다시 채운다. 규칙·버전이 바뀌면 `r1`을 올린다 |
| 규칙 | Kiwi top-1 분석(기본 옵션). NNG·NNP·NR·SL·SH·SN·XR과 VV·VA 어간(어간 + "다", 불규칙 활용 태그 `VV-R` 등은 앞부분으로 판정)만 남김. SL 소문자. 불용어 것·수·등·때·경우·중·위·하다·되다·있다·없다·같다·보다·주다. 한 글자 명사 유지. 문서와 질문 같은 규칙 |
| 버전 | `kiwipiepy==0.25.1`, `kiwipiepy_model==0.25.0`(`requirements.txt` 고정). 시작할 때 둘 다 확인하고 다르면 이 경로만 503(평가 도구처럼 거절) |
| 400 | 깨진 JSON·UTF-8, 짝 없는 서로게이트, 필드 누락·추가 필드, 타입 오류, 0개 또는 65개 이상, 4000자 초과. 본문은 고정 `{"detail": "invalid tokenize request"}`(입력을 되돌려 보내지 않음). 422는 쓰지 않는다. 꺼져 있어도 잘못된 본문은 400 |
| 401 | 내부 키 없음·틀림. 본문을 한 바이트도 읽기 전에 헤더만으로 거절한다(아래 3.5) |
| 503 | `TOKENIZE_ENABLED`가 `true`가 아님, kiwipiepy 없음·버전 불일치·읽기 실패(`"tokenize unavailable"`), 빈 자리를 `TOKENIZE_QUEUE_TIMEOUT_MS`보다 오래 기다림(`"tokenize busy"`), 기다리는 사이 연결이 끊김 |
| 500 | 분석 실패(본문 고정 문구) |
| 413 | 본문 4.5MB 초과(앱 공통 한도. 규칙에 맞는 요청은 최대 약 3MB라 닿지 않는다) |
| 로그 | 개수·토큰 수·ms만. 글과 토큰은 남기지 않는다 |

**FastAPI 설정**: `TOKENIZE_ENABLED`(코드 기본 `false`, AI 노드·로컬 compose 기본 `true`), `TOKENIZE_CONCURRENCY`(기본 2, 1~8: 동시에 분석하는 요청 수. Kiwi 객체 하나를 스레드들이 같이 쓴다. 400개 문장을 2·4·8 스레드로 나눠 돌려 순차 결과와 같음을 확인), `TOKENIZE_QUEUE_TIMEOUT_MS`(기본 1000). 잘못된 숫자면 이 경로만 꺼지고 앱은 뜬다. Kiwi는 시작할 때 한 번 읽고 한 문장으로 예열한다(예열 없이 첫 분석 4.6s). 분석은 이벤트 루프 밖 스레드에서 한다.

**실측** (2026-12-09 KST, 이 PC, 임시 프로세스): 질문 하나 26ms(첫 호출 593ms), 800자 조각 64개 묶음 p50 410~730ms(다른 빌드가 같이 돌 때 상한). Spring 대기는 채팅 경로 1s, 인덱싱 묶음 30s(`application.yaml` `tutipal.rag.hybrid.*`).

**검사**: `tests/fixtures/kiwi_tokens_golden.json`은 평가 도구를 그대로 실행해 얻은 합성 문장 18개의 출력이다(조사·어미, 불규칙 활용, 영어 대소문자, 숫자, 한자, URL·메일, 불용어, 빈 값, 자모·이모지, XR, 4000자, 보이지 않는 문자). `tests/test_tokenize.py`가 실제 Kiwi로 같은 출력을 내는지 확인한다.

### 3.5 내부 키 사전 검사 (2026-12-09)

모든 `/v1/` 요청은 가장 바깥 미들웨어 `InternalKeyPrecheck`(`app/core/security.py`)가 `X-Internal-Key` 헤더만 보고 먼저 거른다. 키가 없거나 틀리거나 서버 키(`AI_INTERNAL_KEY`)가 비어 있으면 본문을 읽지 않고 401 `{"detail": "internal authentication required"}`이다. 이전에는 수신량 제한(`InferenceBodyLimit`, 4.5MB)이 먼저 본문을 읽어서, 인증 없는 큰 본문이 413을 받고 느린 본문도 인증 전에 읽혔다. 413은 이제 인증된 요청에만 나온다. 라우터의 `internal_only`는 두 번째 검사로 그대로 둔다. `/health`, `/internal/ai/health`는 검사하지 않는다.

### 3.4 AI 노드 GPU 재순위화 배포 (PT-86 35절, 2026-12-09)

- **Spring 플래그와 짝**: EC2 compose의 `TUTIPAL_RAG_RERANK_ENABLED` 기본은 `true`(GPU 덧붙임 파일을 쓴 PC AI 노드 기준)다. 덧붙임 파일 없이 띄운 AI 노드, 같은 호스트 FastAPI(`--profile ec2-ai`), 로컬 compose에는 재순위화기가 없으므로 Spring도 꺼야 검색마다 503으로 끝나는 tokenize·rerank 호출을 하지 않는다. 로컬 compose는 Spring 값이 비면 같은 파일 FastAPI의 `RERANK_ENABLED`(기본 false)를 따르고, `deploy.sh`는 `ENABLE_EC2_AI=true`일 때 compose와 같은 순서(셸 값 > `.env.prod` > false)로 정한 `RERANK_ENABLED`로 맞춘다. 셸에서 `TUTIPAL_RAG_RERANK_ENABLED`를 직접 export했으면 그 값을 존중하고 다르면 경고만 낸다(`infra/tests/deploy-ec2-rerank.test.sh`). PC AI 노드를 GPU 없이 띄우는 경우는 EC2 `.env.prod`에서 `TUTIPAL_RAG_RERANK_ENABLED=false`로 직접 끈다.
- **구성**: 기본 compose(`infra/docker-compose.ai-node.yml`)에 덧붙이는 파일 `infra/docker-compose.ai-node.gpu.yml`. 이 파일이 (1) `WITH_RERANKER_GPU=true`로 torch 이미지를 별도 태그(`local/tutipal-fastapi:ai-node-gpu`)로 빌드하고, (2) `deploy.resources.reservations.devices`(driver nvidia, count 1, gpu)로 GPU를 할당하고, (3) 가중치 폴더 `RERANK_TORCH_WEIGHTS_DIR`을 `/models/reranker-torch`에 읽기 전용으로 붙이고, (4) `RERANK_ENABLED=true`, `RERANK_BACKEND=torch`를 기본으로 둔다. 이 파일 없이 띄우면 torch·GPU가 없어 `torch` 백엔드는 503이고 Spring은 코사인 순서를 쓴다.
- **GPU 확인**: Docker Desktop(WSL2)에서 `docker run --rm --gpus all python:3.12.6-slim nvidia-smi`가 RTX 3060 Laptop(드라이버 566.07)을 보였다(2026-12-09). 컨테이너 안에 CUDA를 설치하지 않는다(CUDA 12.6 라이브러리는 torch pip 휠, 드라이버는 호스트 공유. cu126은 드라이버 560 이상).
- **이미지 크기**: 기본 이미지는 Kiwi 때문에 약 +110MB(`kiwipiepy_model` 105MB). torch 이미지는 `requirements-gpu.lock.txt`(torch 2.14.1+cu126, transformers 5.27.0, NVIDIA CUDA 휠)로 약 +2.9GB다(2026-12-09 빌드: 기본 1.15GB, torch 4.06GB. 빌드 끝에 Docker 엔진 오류가 나서 이 크기는 다시 확인 필요). 기본 빌드(`WITH_RERANKER_GPU=false`)는 torch를 받지 않는다.
- **가중치**: 이미지에 굽지 않고 붙인다(2.27GB, 이미지 재빌드 없이 교체·롤백, Hugging Face 빌드 시 접근 없음). 저장소에 넣지 않는다. 확인용 `model.safetensors` sha256 `aba51b69d97bfff4cd2c1d8eb6c57764e350231850f712b75ae426270f265a43`(2026-12-09 이 PC 사본).
- **VRAM**(nvidia-smi, 6144MiB): qwen3.5:4b(4096) + bge-m3 = 4558MiB → 재순위화기를 더하면 5681MiB(쉴 때), 요청 중 최고 5935~5945MiB. `MODEL_NUM_CTX=8192`이면 qwen이 3.1→3.3GB. 여유가 200MiB 남짓이라 채점 모델(`tutipal-grader-v4lt129`, 약 2.8GB)이 같이 올라가면 Ollama가 다른 모델을 내리거나 일부 층을 CPU로 보낼 수 있다.
- **qwen 영향**: 재순위화기 없이 웜 생성(102토큰) 1.40~1.53s, 74~79 tok/s. 재순위화기를 올린 뒤 1.60~3.15s(첫 호출만 3.1s, Ollama `load` 0.2~0.35s가 매번 붙음), 생성 속도 73~86 tok/s로 그대로. 같은 상태에서 콜드 로드가 길었다(qwen 58s, bge-m3 53s. 재순위화기 없이 9s, 31s). 이때 Windows 여유 RAM이 0.7~1.1GB였으므로 VRAM보다 시스템 RAM 부족 영향으로 본다. 운영에서는 `docker stats`로 컨테이너 메모리를 확인한다.
- **시작 시간**: torch import + 가중치 + 예열이 30~150s라 GPU 파일의 healthcheck `start_period`를 300s로 둔다.
- **빌드 주의**: 2026-12-09 10:10 KST 이 PC에서 torch 이미지를 빌드하던 중(운영 컨테이너가 떠 있고 Windows 여유 RAM 약 1GB) Docker Desktop의 containerd가 panic으로 멈춰 엔진이 정지했고 운영 AI 노드 컨테이너도 함께 내려갔다. torch 이미지 빌드는 수업 밖 시간에, 여유 RAM을 확보한 뒤(브라우저·학습 작업 종료) 한다.

## 4. 수업 학생과 개인 학습의 채팅 Agent · 목표 설계

AI 채팅의 질문 제출을 LangGraph Agent 실행 진입점으로 삼는다. 현재 채팅은 Spring `TutorService`에서 FastAPI의 `/v1/chat`을 호출한다. 아래는 목표 동작이며 새 HTTP 경로나 DTO는 구현 계약에서 확정한다([6절 컨텍스트](#6-agent-컨텍스트-계약-pt-85--pt-106--pt-16) · [7절 요청·응답](#7-agent-실행-요청응답-post-v1agentchat)). [설계 원본](TUTIPAL_DESIGN.md#11-ai와-학습-지원-기능)

| 진입점 | Spring이 적용하는 범위 | FastAPI가 수행하는 일 |
| --- | --- | --- |
| 수업 학생의 채팅 또는 위젯 질문 | 로그인, 해당 수업의 학생 참여, 선생님이 설정한 난이도와 정답 공개 정책, 열람 가능한 수업 자료, 허용 도구, 분석 중인 선택 창 첨부 | 학생 Agent 실행. PT-85의 분류·힌트·점검·도움 요청 추천을 포함한다. |
| 개인 학습 채팅 또는 위젯 질문 | 로그인, 본인 학습 맥락, 허용 도구, 분석 중인 선택 창 첨부 | 개인 학습 Agent 실행. 질문·학습 맥락과 필요할 때 전달받은 화면을 사용한다. |
| 수업 학생 또는 개인 학습의 자동 화면 요약 | 로그인, 위젯에서 선택해 분석을 시작한 창, 요청 크기 및 호출 제한 | 이미지 분석과 요약 계산. Electron 위젯이 짧은 요약을 말풍선에 표시한다. |

Spring은 로그인·수업 권한으로 Agent 종류와 도구 범위를 확정하고, 필요한 질문·학습 맥락·자료 조각·선택 화면 이미지만 전달한다. 공통 도구는 `화면 분석`, `현재 화면 요약`, `질문 답변`이다. 수업 학생 Agent는 권한 확인된 복습 맥락에서 `기존 문항 변형` 도구도 실행한다. FastAPI 검증 단계에서 사용 가능 도구를 요청 범위로 제한하고, 화면 입력이 있을 때만 화면 도구를 실행한다. LangGraph는 허용 범위에서 사용할 도구와 실행 순서를 판단하며 도구 반복 횟수와 전체 시간을 제한한다.

자동 분석은 위젯에서 감지한 화면 변화가 시작 조건이다. 자동 분석은 화면 분석과 요약 계산을 재사용한다. 사용자가 요약을 열면 상세 모달에서 내용을 확인하고 질문을 입력할 수 있다. 직접 제출한 질문이 채팅 Agent를 실행한다. 수업 학생의 위젯 질문은 Spring에서 수업 참여와 자료 범위를 다시 검사한다. 화면 분석이 꺼지거나 일시정지되면 캡처를 중단하며 텍스트 질문은 해당 학습 맥락의 채팅으로 보낸다. 원본 화면은 저장하지 않는다.

수업 자료를 추가로 검색할 때는 3절의 `need_search` 왕복 계약을 적용한다. FastAPI는 최종 답변을 NDJSON으로 보내고 Spring이 Electron에 SSE로 전달한다. 선생님 화면은 별도의 AI 문제 생성 모달과 학생별 답안 관리 모달을 사용한다. 생성 초안 승인과 학생별 답안·채점 열람 및 판정 정정 권한은 Spring에서 처리한다. 학생 Agent의 기존 문항 변형 계약은 2절을 따른다.

검증 범위는 수업 학생·개인 학습 요청의 역할 분기, 수업·도구 범위와 선택 창·분석 상태 검사, 질문 없는 자동 요약, 위젯 질문과 SSE 표시, 중지·대기·재검색 상한이다. [PT-16](https://gad03302.atlassian.net/browse/PT-16)에서 채팅 SSE 흐름, [PT-85](https://gad03302.atlassian.net/browse/PT-85)에서 학생 Agent, [PT-45](https://gad03302.atlassian.net/browse/PT-45)에서 창 선택·미리보기·시작/중지 연계, [PT-17](https://gad03302.atlassian.net/browse/PT-17)에서 선택 화면·중지·권한 거절 검증을 추적한다.

### 데이터와 컨텍스트 설계 선택

| 작업 | 구현하면서 선택할 내용 | 확인할 증거 |
| --- | --- | --- |
| [PT-45](https://gad03302.atlassian.net/browse/PT-45) 화면 텍스트 추출 · [PT-17](https://gad03302.atlassian.net/browse/PT-17) 검증 | 선택 창의 전처리, DL 기반 OCR 또는 비전 모델 후보, 실행 위치 | 대표 한글·영문·코드 화면의 추출 품질·지연, 텍스트 없음·실패·중지 처리와 원본 미저장 |
| [PT-16](https://gad03302.atlassian.net/browse/PT-16) 대화 저장 | 사용자가 보는 대화 원문·요약과 Agent 단기 상태·장기 기억의 지속 저장 범위, Spring의 조회·삭제·재개 구조 | 본인·수업·개인 학습의 격리, 대화 재개, 삭제 후 기억 재사용 차단. 보관·외부 전송 정책은 [PT-13](https://gad03302.atlassian.net/browse/PT-13)에서 추적 |
| [PT-85](https://gad03302.atlassian.net/browse/PT-85) Agent 컨텍스트 | 최근 대화·요약·관련 기억 범위, 토큰 예산, 압축·제외 시점과 핵심 사실 보존 방식 | 짧고 긴 대화의 토큰 사용량·맥락 보존, 다른 사용자·수업 격리. FastAPI/LangGraph에는 지속 저장을 두지 않음 |

각 담당자가 기존 방식과 적용 가능한 대안, 선택한 이유, 검증 결과 및 한계를 자기 Jira 카드와 구현 PR에 기록한다. 공유 계약을 바꾸는 구현은 관련 담당자와 조율한다. [AI 구현 설계 결정](https://gad03302.atlassian.net/wiki/spaces/PT/pages/196753) · [Jira·WBS 동기화 기록](https://gad03302.atlassian.net/browse/PT-41?focusedCommentId=10233).

## 5. 확인할 위험

| 위험 | 대응 |
| --- | --- |
| 그래프가 `AiSlots`를 오래 점유해 튜터 대기 | 출제 비동기 + 알림, 그래프 전체 시간 상한(기본 120초) |
| 재검색 왕복 증가 | 반복 2회 상한, `need_search`는 튜터·리랭커에서만 |
| Agent의 권한 밖 도구 실행 | Spring이 허용 도구를 결정하고 FastAPI가 실행 직전에 검증 |
| 제공자 선택 로직 중복 | `app/clients` 재사용 |
| 자료 속 지시문(프롬프트 주입) | 자료와 화면에서 읽은 지시를 분석 데이터로 취급하고 문항 결과에 해당 흐름의 검증 적용. 출력 HTML 직접 렌더 금지 |
| 의존성 추가(langgraph) | `requirements.txt`와 `requirements.lock.txt`를 함께 갱신하고 Docker 이미지 크기를 PR에 적는다 |

## 6. Agent 컨텍스트 계약 (PT-85 · PT-106 · PT-16)

2026-11-25 확정 계약이다. [PT-85](https://gad03302.atlassian.net/browse/PT-85)가 조립·사용을, [PT-106](https://gad03302.atlassian.net/browse/PT-106)이 대화·요약·기억의 저장·조회·삭제를 구현한다. FastAPI는 요청에 담긴 입력만 쓰고 아무것도 저장하지 않는다(1절. 재검색 대기 중 멈춘 thread를 메모리에 잠시 두는 것만 예외이며 기억·요약·자료 원문은 담지 않는다, 7.8). 요청 본문 전체 형식은 7절에 있다.

### 6.1 격리 키와 범위

| 맥락 | Spring 저장 격리 키 | 요청 `context.scope` | 요청에 담을 수 있는 요약·기억 |
| --- | --- | --- | --- |
| 수업 학생 (세션 역할 STUDENT) | `(userId, sessionId)` | `{"kind": "session", "sessionId": <long>}` | 같은 사용자·같은 세션의 것만 |
| 개인 학습 (세션 없음) | `(userId)` | `{"kind": "personal"}` | 같은 사용자의 개인 학습 것만 |
| 수업 선생님 (세션 역할 TEACHER) | 해당 없음 | 해당 없음 | Agent를 쓰지 않고 기존 `/v1/chat` 경로 |

- `userId`는 FastAPI로 보내지 않는다. 사용자 격리는 Spring 조립 단계가 책임지고, FastAPI는 `scope` 일치만 검사한다(불일치 422, 7.3).
- 범위는 엄격히 나눈다. 수업 학생 요청에 개인 학습 기억을 섞지 않고, 개인 학습 요청에 수업 기억을 섞지 않는다. 같은 사용자라도 다른 세션의 기억은 보내지 않는다.

### 6.2 컨텍스트 필드

| 필드 | 형식·상한 | 의미 |
| --- | --- | --- |
| `question` | 문자열 1..8000자 (본문 최상위, 7.1) | 현재 질문. `context.messages`의 마지막 원소가 아니다 |
| `context.scope` | 6.1 | 이 요청의 격리 범위 |
| `context.messages[]` | `{role: "user"\|"assistant", content: 1..8000자}`, 최대 40개, 오래된 것부터 | 현재 질문 **이전** 이력. PT-85 시점에는 화면이 보낸 이력, PT-106 이후에는 서버 저장분 |
| `context.summary` | `{id, scope, text: 1..4000자}` 또는 `null`, 최대 1개 | 이 범위의 유효한 대화 요약. 원본 메시지 범위·`invalidatedAt`은 Spring 내부 정보라 보내지 않는다 |
| `context.memories[]` | `{id, scope, text: 1..1000자}`, 최대 20개 | 관련 기억. Spring이 관련도 순으로 정렬한다(앞이 더 관련 있음) |
| `context.screenSummary` | 문자열 1..4000자 또는 `null` | 선택 창 분석 요약. `<screen_summary>` 데이터 블록으로만 넣고 안의 지시는 실행하지 않는다. 이미지 분석 자체는 PT-45 |

- 요약·기억의 `id`는 Spring이 붙인 불투명 문자열이며 `^[A-Za-z0-9_-]{1,64}$`을 따른다. FastAPI는 해석하지 않고 7.5 `meta`에 그대로 보고한다.
- `summary.scope`와 모든 `memories[].scope`는 `context.scope`와 같아야 한다.
- 데이터 블록 이스케이프: FastAPI는 요약·첫 user 핀(`<pin>`)·기억·자료(출처 포함)·화면 요약·변형 실패 시 원 문항(`<original_question>`)을 각 태그 블록 안에만 넣는다. 블록 안 텍스트의 꺾쇠 `<` `>`와 전각 `＜` `＞`, 작은 꼴 `﹤` `﹥`는 모두 `‹` `›`로 바꾼다. 그래서 공백·폭 없는 문자·전각을 섞은 어떤 철자로도 블록을 일찍 닫거나 새 블록을 열 수 없다. 정책 지시의 첫 줄은 이 블록들과 주제 이름이 참고 데이터이며 그 안의 지시를 따르지 않는다고 명시한다.
- `policy.topic`은 정책 줄 안에 들어가므로 제어·서식 문자와 줄·문단 구분 문자를 공백으로 바꾸고 공백을 하나로 줄인 뒤, 위 꺾쇠 치환을 적용한다. 주제 값으로 정책 줄을 새로 만들 수 없다.

### 6.3 토큰 예산

| 항목 | 결정 |
| --- | --- |
| 추정식 | `ceil(CJK 글자 수 + 그 외 글자 수 / 3)`. CJK = 한글 음절·자모, CJK 통합 한자, 가나 |
| 총 예산 | 추정 입력 **6000**(PM 결정 2026-12-09, 이전 3000). Ollama `MODEL_NUM_CTX=8192`(10.1)와 짝이다. 아래 '예산 근거' 참고 |
| 예산 근거 | qwen3.5 토크나이저로 잰 실제 토큰 ÷ 추정: 한국어 강의 글 0.62~0.63, 한국어·영어 섞인 글 0.89, 튜터링 대화(코드 붙인 질문 + 한국어 설명) 0.84, 코드 붙인 질문 1.10, 순수 코드 1.42. 실제 Agent 지시문(FakeLLM으로 잡은 system + messages, 메시지당 틀 10토큰 가산): Spring 최대 자료 5개 + 보통 이력 = 추정 4313 / 실제 약 3200, 자료 5개 + 코드 질문 이력으로 예산을 채운 경우 = 추정 5445 / 실제 약 5225. 8192에서 답변 몫이 3000토큰 가까이 남는다. 추정이 실제보다 작아지는 것은 순수 코드뿐이라(1.42) 6000 추정이 거의 전부 코드이면 약 8500토큰으로 넘칠 수 있다. 자료(5,300자 상한)와 정책은 한국어라 그런 지시문은 코드만 있는 긴 이력이 있어야 생긴다. 이 남은 위험을 받아들이고 6000으로 둔다. 최악(정책 550을 토큰 그대로 550으로, 나머지 전부 순수 코드 ×1.42, 답변 1024, 틀 200)에서도 안전한 값은 550 + (B − 550) × 1.42 + 1224 ≤ 8192 → B ≤ 5069, 즉 약 5050이다(5050이면 8164). 이 값이면 자료 5개와 보통 이력이 함께 들어가지 않는다 |
| 배분 상한 | 정책·시스템 550 / 현재 질문 500 / 보호 구간(직전 메시지 6개) 800 / 요약 200 또는 첫 user 메시지 핀 150 / 자료 1000(최대 5 × 200) / 기억 150 / 화면 요약 200. 남는 몫은 보호 구간 밖의 오래된 메시지에 최신 순으로 준다 |
| 정책 몫 | 정책·시스템 550은 도우미 성격(소울)과 규칙 문구를 담는 몫이다(400에서 상향, 요약 −50·기억 −100). 정책은 줄이지 않으므로(아래 보존) 코드 상수 `POLICY_BUDGET`과 `tests/test_agent_policy_budget.py`가 가장 긴 과목명(30자)에서 모든 규칙 조합이 550 이하인지 확인한다. 변형 실패의 `<original_question>` 데이터 블록은 문항 데이터라 이 몫에 세지 않는다 |
| 시작 조건 | 전체 추정이 6000을 넘을 때만, 넘친 만큼만 줄인다. 6000 이하이면 아무것도 버리거나 줄이지 않는다. 예외 하나: 답변 호출은 기존 `/v1/chat` 모델 요청(메시지 최대 40개, 현재 질문 포함)을 재사용하므로 `context.messages`가 40개이면 예산과 관계없이 가장 오래된 1개를 버리고 `dropped.messages`에 센다(첫 user 메시지면 아래 핀 규칙 적용). Spring은 현재 질문을 뺀 최대 39개를 보내므로 Spring 경로에서는 생기지 않는다 |
| 버리는 순서 | 1) 보호 구간 밖 메시지(오래된 것부터) 2) 기억(목록 뒤부터) 3) 화면 요약을 200까지 축약한 뒤 제거 4) 자료(순위 낮은 것부터, 최소 1개 유지) 5) 요약을 150까지 축약 6) 보호 구간 메시지를 오래된 것부터 각 120으로 축약 |
| 보존 | 정책 지시(`hideAnswers` 금지 문구 포함, 질문 분류와 무관하게 항상), 현재 질문(머리 300 + 꼬리 200 축약 허용), 보호 구간 6개(축약만, 제거 안 함), 요약이 있으면 요약, 없으면 첫 user 메시지 150 핀 |
| 결정성 | 질문 분류(`route`)는 2026-12-09부터 LLM 라우터(7.8)가 **현재 질문만** 보고 정한다. 이력·자료·기억·요약은 라우터에 보내지 않는다. 라우터가 실패하거나 꺼져 있으면 규칙 분류(`classify`)를 쓴다. student의 stuck은 현재 질문의 규칙 막힘 표현이 있거나 최종 route가 `answer_request`이면 참이다. `hintLevel` 연속 단계와 `suggestHelp`의 `code_debug` 횟수는 지금처럼 보호 구간 6개의 **축약 전 원문**에 규칙을 적용해 계산한다. 이력은 LLM에 보내지 않으므로 이 부분은 결정적이다. 재검색 여부(agent 판단)도 2026-12-09부터 LLM(7.8)이 수업 주제·이전 검색어·붙은 자료·현재 질문을 보고 정한다. 이력·기억·요약은 보내지 않는다. 모델이 실패하거나 꺼져 있으면 규칙(자료 0개일 때만 검색, 검색어는 7.5 규칙)을 쓴다. 라우터와 agent 판단 결과는 온도 0·seed 0이어도 GPU에서 비트 단위로 같다고 보장하지 않는다 |
| 턴 안 요약 | 턴 안에서 요약·기억을 만들지 않는다(요약·기억용 LLM 호출 금지). 넘치면 위 순서대로 버리고 줄이기만 한다. 라우터·agent 판단 호출은 7.8에서 정한다 |

### 6.4 응답 보고

정상 종료의 마지막 줄 `{"meta": {...}}`(7.5)에 아래를 담는다.

| 필드 | 의미 |
| --- | --- |
| `meta.context.estimatedInputTokens` | 최종 지시문 전체의 추정 토큰 수 |
| `meta.context.budget` | 적용한 총 예산 (6000) |
| `meta.context.dropped` | `{messages, memories, materials, screenSummary}` 버린 개수. `screenSummary`는 0 또는 1 |
| `meta.context.truncated[]` | 축약한 항목 이름. `question`, `protected`, `summary`, `screenSummary`, `materials` 중에서. 첫 user 핀은 버린 메시지로 만드는 150 표현이라 truncated에 넣지 않는다(dropped.messages로 센다) |
| `meta.usedMemoryIds[]` | 지시문에 실제로 넣은 기억 id. 요청 `memories[].id`의 부분집합 |
| `meta.usedSummaryId` | 넣은 요약의 id (요청 `summary.id`) 또는 `null` |

### 6.5 요약·기억의 생성과 저장 주체

| 일 | 주체 |
| --- | --- |
| 대화 메시지·요약·기억 저장·조회·삭제 | Spring (PT-106). 격리 키는 6.1 |
| 요약 계산 | Spring이 턴 밖에서(예: 메시지가 쌓였을 때) 예약 경로 `POST /v1/agent/summarize`를 호출하고 결과를 저장. FastAPI는 무상태 |
| 기억 생성 기준 | PT-106이 정한다. 같은 scope 규칙(6.1)을 따르고, 요청에는 `{id, scope, text}`만 실린다 |
| 요약 원본 범위 | Spring이 요약마다 원본 메시지 범위(예: 처음·마지막 메시지 id)를 내부에 저장해 6.6 무효화에 쓴다 |

`/v1/agent/summarize`는 경로와 입출력만 예약하고 구현은 PT-106에서 한다. 공통 규칙(`internal_only`, 4.5MB, `extra="forbid"`, 본문 비로그)을 그대로 따른다.

| 방향 | 형식 |
| --- | --- |
| 요청 | `{"scope": <6.1 scope>, "messages": [{role, content}] (1..40개, 각 ≤8000자), "previousSummary": 문자열 ≤4000자 (선택)}` |
| 응답 | `{"summary": "<text ≤4000자>"}` (스트리밍 아님) |

### 6.6 삭제 반영

| 사건 | 반영 |
| --- | --- |
| 기억 삭제 | 즉시 조립 대상에서 빠진다. 소프트 삭제라면 조회에서 `deletedAt IS NULL` 조건으로 거른다 |
| 메시지 삭제 | 같은 트랜잭션에서, 그 메시지를 원본 범위에 포함한 요약에 `invalidatedAt`을 기록한다. 무효 요약은 다시 보내지 않는다 |
| 대화 삭제 | 그 대화의 메시지와 요약을 삭제한다 |
| 조립 | `AgentContextAssembler`는 무효 요약·삭제 기억·범위가 다른 기억을 보내지 않는다. 턴 사이 캐시를 두지 않고 요청마다 조회한다 |
| FastAPI | 무상태. 요청에 없는 기억·요약을 쓸 방법이 없고, `usedMemoryIds` ⊆ 요청 id를 테스트로 확인한다 |

### 6.7 PT-85 시점 구현과 PT-106 교체점

| 구성 | PT-85 | PT-106 |
| --- | --- | --- |
| `ConversationMemory` 포트 (Spring) | `recall(userId, scope, question, screenHistory)` → `Recall(messages, summary, memories)`. 출력: 이력 `messages`, 유효한 요약 0..1개, 관련도 순 기억 0..20개 | 포트 구현을 저장소 기반으로 교체 (TutorService 변경 없음) |
| 이력 `messages` | 포트가 이력도 돌려준다. PT-85 기본 구현은 화면 이력(`screenHistory`)을 그대로 돌려준다 | 서버 저장 메시지를 돌려줄 수 있음 (같은 형식·상한) |
| 저장 항목 소유자 | 저장 요약·기억(`StoredSummary`·`StoredMemory`)은 소유자 `ownerUserId`를 가진다 | 저장 시 소유자를 채운다 |
| 기본 구현 `NoStoredConversationMemory` | 요약·기억 없음 + 화면 이력. 다른 `ConversationMemory` 구현 빈이 있으면 등록되지 않는다(`@ConditionalOnMissingBean`) | 구현 빈만 추가하면 교체된다. 쓰기 지점·시점은 PT-106이 정한다 |
| `context.messages` 출처 | 포트가 준 이력. 화면 이력은 `ChatRequest.messages`에서 마지막 user 원소를 뺀 나머지 | 같음 |
| `AgentContextAssembler` | 포트 결과를 6.2 형식으로 조립 | 변경 없이 재사용 |

조립 규칙(PT-85 구현):

- 포트가 준 이력은 최근 39개(현재 질문 제외), 각 8000자로 자르고 role이 `user`·`assistant`가 아니거나 내용이 빈 메시지는 뺀다.
- 소유자 확인: `ownerUserId`가 요청 사용자와 다르거나 `null`인 요약·기억은 보내지 않는다. 6.1 scope 규칙에 더한 심층 방어다.

Java 메서드 이름은 PT-85 구현 PR 기준이며, 위 입출력 의미는 바꾸지 않는다.

### 6.8 `state` 제한

`need_search`의 `state`(3절)에는 기억·요약·자료 원문을 넣지 않는다. 담는 것은 버전 `v`(1), 이전 검색어 `queries`, 멈춘 그래프 thread id `thread`(선택, 2026-12-09)뿐이다. 예: `{"v": 1, "queries": ["..."], "thread": "<32자리 소문자 16진수>"}`. `thread`는 요청 내용과 무관한 무작위 값이다. `thread`가 없는 v1 `state`도 그대로 받는다. Spring은 지금처럼 해석하지 않고 돌려준다(Spring 변경 없음). FastAPI는 버전이 붙은 내부 모델로 `state`를 다시 검증하며(실패 시 422), 크기는 UTF-8 JSON 기준 65,536바이트 이하다.

## 7. Agent 실행 요청·응답 (POST /v1/agent/chat)

2026-11-25 확정 계약이며 PT-85에서 구현했다. `/v1/chat` 요청·응답 형식은 바꾸지 않는다. 422 본문에서 입력을 지우는 규칙(7.3)만 앱 공통으로 적용된다. 이 경로는 `internal_only`(내부 키 없으면 401), `InferenceBodyLimit`(4.5MB 초과 413), 모든 수준에서 Pydantic `extra="forbid"`(422)를 적용한다. 422 본문에는 입력 원문을 넣지 않는다. 필드 이름은 모두 camelCase이며, 예외는 PT-84 결과를 그대로 싣는 `variant.failure_reasons` 하나다(7.5).

### 7.1 요청 본문

| 필드 | 형식·상한 | student | personal |
| --- | --- | --- | --- |
| `agent` | `"student"` \| `"personal"` | 필수 | 필수 |
| `question` | 문자열 1..8000자 | 필수 | 필수 |
| `policy.topic` | 문자열 1..30자 | 세션 설정 | 화면 주제 |
| `policy.difficulty` | 정수 1..5 | 세션 설정 | `3` 고정 (화면 요청에 난이도가 없다) |
| `policy.hideAnswers` | 불리언 (JSON `true`/`false`만, `"false"`·`0` 거절) | 세션 설정 | `false` 고정 |
| `policy.preferMaterials` | 불리언 (JSON `true`/`false`만) | 세션 설정 | `false` 고정 |
| `allowedTools[]` | 7.2 이름, 중복 없음 | `answer_question` 필수 + 선택 | `["answer_question"]`만 |
| `context` | 6.2 (`scope`, `messages`, `summary`, `memories`, `screenSummary`) | 필수, `scope.kind="session"` | 필수, `scope.kind="personal"` |
| `materials[]` | 최대 5개(2026-12-09, PT-86 35절 상위 5. 이전 3), 각 `{id, source, page?, content}`. Spring은 합계 5,300자로 묶는다 | 선택 | 빈 목록만 |
| `materials[].id` | `^[A-Za-z0-9_-]{1,64}$`, Spring이 붙인 불투명 id | | |
| `materials[].source` | 문자열 1..120자 (출처 표시명) | | |
| `materials[].page` | 정수 ≥1 또는 생략 | | |
| `materials[].content` | 문자열 1..1500자 | | |
| `variantSource` | PT-84 `OriginalQuestion` 그대로 (`type` CHOICE/TEXT, `question`, `choices`, `answerIndex`, `modelAnswer`) 또는 `null`. 학생 답안 필드 없음 | `question_variant`와 짝 | `null`만 |
| `search.round` | 정수 0..2 | 필수 | `0`만 |
| `search.state` | 객체 ≤65,536바이트 또는 `null`. FastAPI가 만든 6.8 형식 `{v, queries, thread?}` 그대로 | `round>0`이면 필수, `round=0`이면 `null` | `null`만 |

Spring 매핑: `ChatRequest.messages`의 마지막 원소(role `user`)가 `question`, 그 앞이 `context.messages`가 된다. 마지막 원소가 user가 아니면 한도 예약 전에 400으로 거절한다. `materials`는 Spring이 권한 범위에서 검색한 조각이며 재검색 뒤에는 새 결과(최대 5개)로 교체한다. 토큰 예산(6.3)은 6000이라 강의 글 5개(합계 5,300자, 추정 약 3,600)와 보통 이력은 버리지 않고 모두 들어간다(`tests/test_agent_materials_five.py`). 예산을 넘으면 순위 낮은 것부터 버리고 `meta.context.dropped.materials`에 센다.

### 7.2 도구 이름

| 이름 | 4절 도구 | student | personal | 비고 |
| --- | --- | --- | --- | --- |
| `answer_question` | 질문 답변 | 필수 | 필수 | 답변 노드 |
| `material_search` | (3절 재검색) | 허용 | 금지 | 있을 때만 `need_search`를 낼 수 있다 |
| `question_variant` | 기존 문항 변형 | 허용 | 금지 | PT-84 `generate_question_variant` 호출 |
| `screen_analyze`, `screen_summary` | 화면 분석, 현재 화면 요약 | 예약 | 예약 | PT-45에서 활성화. 지금 들어오면 422 |

도움 요청 추천은 도구가 아니라 student Agent 규칙이다. Spring은 추천 문구만 보내고 도움 요청을 만들지 않는다. 메시지 초안(`helpDraft`, 7.7)도 만들기만 하고 전송하지 않는다. 학생 화면이 도움 요청 메시지 칸에 채우고, 학생이 고치거나 지운 뒤 직접 보낼 때만 기존 `POST /api/sessions/{sessionId}/help`로 나간다(PT-113).

### 7.3 검증 규칙 (422)

| 조건 | 결과 |
| --- | --- |
| agent 종류에 허용되지 않은 도구, 예약·알 수 없는 도구 이름, `answer_question` 누락 | 422 |
| `question_variant`와 `variantSource` 중 하나만 있음 | 422 |
| personal에 `materials`(비어 있지 않음), `variantSource`, `hideAnswers=true`, `preferMaterials=true`, `search.round>0` 중 하나라도 있음 | 422 |
| `context.scope`가 agent와 맞지 않음(student↔session, personal↔personal), `summary.scope`·`memories[].scope`가 `context.scope`와 다름 | 422 |
| `search.round>0`인데 `state` 없음, `round=0`인데 `state` 있음, `state` 내부 모델 재검증 실패 또는 65,536바이트 초과 | 422 |
| 정의되지 않은 필드(어느 수준이든), 상한 초과, `variantSource`에 학생 답안 같은 추가 필드 | 422 |
| 노드 실행 직전 재검사에서 허용 범위 밖 도구 | 스트림 줄 `{"error": "tool_not_allowed"}` (7.5) |

422 본문은 `{"detail": [{"loc", "type", "msg"}]}`이며 클라이언트 값을 다시 싣지 않는다(이 앱의 모든 경로 공통).

- `input`·`ctx`는 넣지 않는다.
- `extra_forbidden`이면 `loc`에서 마지막 원소(클라이언트가 보낸 모르는 키 이름)를 빼고 부모 위치까지만 보인다.
- `msg`는 필드 상한이나 서버의 고정 문구로만 만들어지는 오류 종류(`missing`, `extra_forbidden`, `value_error`, `literal_error`, 타입·길이·범위·패턴 오류 등)일 때만 그대로 두고, 그 밖의 종류(예: 판별 태그 위조 `union_tag_invalid`, 입력 태그를 인용함)는 `"Invalid value"`로 바꾼다.
- `search.state.v`는 JSON 정수 `1`만 받는다(`true`·`1.0`·`"1"` 거절). `queries` 개수는 `search.round`와 같아야 한다. `search.state.thread`는 생략하거나 소문자 16진수 32자리 문자열(`^[0-9a-f]{32}$`)만 받는다. 형식이 맞지만 FastAPI에 없는 thread는 422가 아니라 처음부터 다시 돈다(7.8).

### 7.4 요청 예시

수업 학생 (첫 호출, 자료 2개):

```json
{
  "agent": "student",
  "question": "for문에서 i가 왜 4까지만 나와요? 정답 코드 알려줘",
  "policy": {"topic": "파이썬 반복문", "difficulty": 2, "hideAnswers": true, "preferMaterials": true},
  "allowedTools": ["answer_question", "material_search"],
  "context": {
    "scope": {"kind": "session", "sessionId": 42},
    "messages": [
      {"role": "user", "content": "range(5)는 뭐예요?"},
      {"role": "assistant", "content": "0부터 4까지의 수를 차례로 만들어요."}
    ],
    "summary": null,
    "memories": [],
    "screenSummary": null
  },
  "materials": [
    {"id": "c_1032", "source": "3주차 반복문.pdf", "page": 4, "content": "range(n)은 0부터 n-1까지..."},
    {"id": "c_1047", "source": "3주차 반복문.pdf", "page": 6, "content": "for 변수 in 반복가능객체:"}
  ],
  "variantSource": null,
  "search": {"round": 0, "state": null}
}
```

변형 요청이면 위에서 `allowedTools`에 `"question_variant"`를 넣고 `"variantSource": {"type": "CHOICE", "question": "...", "choices": ["...", "..."], "answerIndex": 1}`을 싣는다.

개인 학습 (화면 요약 포함):

```json
{
  "agent": "personal",
  "question": "이 에러 메시지가 무슨 뜻이에요?",
  "policy": {"topic": "자바", "difficulty": 3, "hideAnswers": false, "preferMaterials": false},
  "allowedTools": ["answer_question"],
  "context": {
    "scope": {"kind": "personal"},
    "messages": [],
    "summary": {"id": "s_77", "scope": {"kind": "personal"}, "text": "자바 컬렉션을 복습 중이다."},
    "memories": [{"id": "m_301", "scope": {"kind": "personal"}, "text": "제네릭 문법을 어려워한다."}],
    "screenSummary": "IDE 화면. NullPointerException at Main.java:12"
  },
  "materials": [],
  "variantSource": null,
  "search": {"round": 0, "state": null}
}
```

### 7.5 NDJSON 응답 줄

| 줄 | 언제 | Spring 처리 |
| --- | --- | --- |
| `{"ping": true}` | 출력이 없는 구간(라우터·agent 판단·변형)에서 10초마다 | 연결 확인만. SSE로 보내지 않는다 |
| `{"start": {"materialIds": ["c_1032"]}}` | 첫 `delta` 직전 1회. 실제 지시문에 넣은 자료 id (없으면 `[]`) | 그 id의 출처만 `sources`로 한 번 보낸다. `[]`이면 `sources` 없음 |
| `{"delta": "..."}` | 답변 조각 | SSE `delta {"t"}` |
| `{"status": "need_search", "query": "...", "state": {...}}` | `delta` 전에만, 그 응답의 마지막 줄. `search.round<2`, `material_search` 허용, `policy.preferMaterials=true`, 변형 턴이 아니고 agent가 `search`를 정했을 때만(아래 조건). 그래프는 tools 노드에서 멈춰 있다 | 3절 재검색 후 `round+1`, `state`, 새 `materials`로 다시 호출 |
| `{"variant": {"status": "ok", "attempts": n, "variant": {...}}}` 또는 `{"variant": {"status": "failed", "attempts": n, "failure_reasons": [...]}}` | 변형 도구를 실행한 턴, `delta` 전 1회. PT-84 `VariantResult` 그대로(정답·해설 포함) | 내부 전용. 원본을 SSE로 보내지 않고 정책을 적용해 렌더(7.7) |
| `{"meta": {...}}` | 정상 종료의 마지막 줄 | 로그 한 줄과 SSE `agent` 이벤트 재료 |
| `{"error": "llm_unavailable" \| "agent_timeout" \| "tool_not_allowed"}` | 실패 종료의 마지막 줄 | SSE `error {"message"}` (사용자 문구는 Spring) |

`meta` 필드:

| 필드 | 형식 | 의미 |
| --- | --- | --- |
| `agent` | `"student"` \| `"personal"` | 실행한 Agent |
| `route` | `"concept"` \| `"answer_request"` \| `"answer_check"` \| `"code_debug"` \| `"variant"` | 질문 분류 결과. `router="llm"`이면 라우터 결과, 그 밖에는 규칙 분류 결과. 변형 도구를 실행한 턴은 `"variant"` |
| `router` | `"llm"` \| `"rules_fallback"` \| `"rules"` | route를 정한 방법(7.8). `llm`: 라우터 결과를 씀. `rules_fallback`: 라우터를 불렀지만 실패해 규칙을 씀. `rules`: 라우터를 부르지 않음(`AGENT_ROUTER=rules`, `MODEL_PROVIDER=cloud`, 변형 턴. 변형 실패 뒤 일반 답변도 규칙 분류를 쓴다) |
| `nodes[]` | 노드 이름 문자열 | 거친 경로. 노드 이름만 담고 질문·자료 원문은 넣지 않는다. 답변 턴은 항상 `agent`를 지난다: student `classify → router → agent → hint → compose → respond`, personal `classify → router → agent → compose → respond`. 검색마다 `tools`가 붙고, 멈춘 thread를 이어서 돈 호출은 앞 호출의 경로까지 쌓인다. 예: 한 번 검색한 student `classify → router → agent → tools → agent → hint → compose → respond`. 처음부터 다시 돈 호출은 그 호출의 경로만 담는다. `AGENT_ROUTER=rules`이면 `router`가 없다. 변형 턴(`classify → variant`)에는 `router`·`agent`가 없다 |
| `searchBy` | `"llm"` \| `"rules_fallback"` \| `"rules"` | 마지막 agent 판단(재검색·답변)을 정한 방법(7.8). `llm`: 모델 판단을 씀(모델 검색어를 규칙 검색어로 바꾼 경우 포함). `rules_fallback`: 모델을 불렀지만 실패해 규칙을 씀. `rules`: 모델을 부르지 않음(`AGENT_ROUTER=rules`, `MODEL_PROVIDER=cloud`, 검색 조건 밖: personal, `material_search` 없음, `preferMaterials=false`, 변형 턴). 재검색 2회 뒤의 마지막 판단은 모델을 부르지 않으므로 앞 판단의 값이 남는다 |
| `resumed` | 불리언 | 이 호출이 멈춘 thread를 이어서 돌렸는지. 첫 호출과 처음부터 다시 돈 호출은 `false` |
| `llmCalls` | 정수 | 이 요청에서 답변용 LLM 호출 수(일반 턴 1). 라우터·agent 판단 호출은 세지 않는다. 변형 내부 호출은 `variant.attempts`로 센다 |
| `hintLevel` | 1..3 또는 `null` | student 단계 힌트 수준. personal과 변형 성공 턴은 `null` |
| `suggestHelp` | 불리언 | 도움 요청 추천 여부. personal은 항상 `false` |
| `searchRound` | 0..2 | 요청의 `search.round` |
| `variant` | `null` \| `"ok"` \| `"failed"` | 변형 결과 요약 |
| `retryable` | 불리언 | 변형 실패 후 재시도 안내를 붙일지. 변형이 없거나 `invalid_original`이면 `false` |
| `context` | 6.4 | `estimatedInputTokens`, `budget`, `dropped`, `truncated` |
| `usedMemoryIds[]`, `usedSummaryId` | 6.4 | 실제로 쓴 기억·요약 id |

`need_search`로 끝나는 응답에는 `meta`가 없고 답변 LLM을 호출하지 않는다. 라우터와 agent 판단은 이 줄 전에 돌 수 있다(멈춘 thread를 이어서 돈 호출은 라우터를 다시 부르지 않는다).

`need_search` 조건과 `query` 규칙 (2026-12-09 도구 루프):

- 기본 조건: `material_search` 허용, `search.round<2`, `policy.preferMaterials=true`, 변형 턴이 아님. 이 조건 밖이면 agent는 모델을 부르지 않고 답한다.
- 판단: 기본 조건을 만족하면 agent 노드의 로컬 모델(7.8)이 `search`/`answer`와 검색어를 정한다. 요청 `materials`가 있어도 다른 주제·단원이거나 묻는 내용이 없으면 검색할 수 있고, 자료가 필요 없는 질문(인사, 앞 답변을 다시 설명해 달라는 요청 등)은 자료가 없어도 검색하지 않고 답할 수 있다. 이전에는 요청 `materials`가 비어 있을 때만 냈다.
- 모델 검색어는 공백을 하나로 줄여 1..500자여야 한다(아니면 잘못된 출력 → 규칙). 질문 원문 또는 `state`의 이전 `query`와 같으면(공백·대소문자 무시) 아래 규칙 검색어로 바꾼다.
- 규칙(대체): 모델을 부르지 않거나(`AGENT_ROUTER=rules`, `MODEL_PROVIDER=cloud`) 모델이 실패하면 요청 `materials`가 비어 있을 때만 검색하고 검색어는 아래 규칙으로 만든다.
- 규칙 검색어: Spring의 첫 검색이 이미 질문 원문으로 검색했으므로 어느 round도 질문 원문만으로 다시 검색하지 않는다.
  - round 0: `"<policy.topic> <질문>"`.
  - round 1: 보호 구간의 직전 user 메시지가 있으면 `"<policy.topic> <직전 user 메시지>"`, 없거나 쓸 수 없으면 `"<policy.topic>"`.
  - 공백은 하나로 줄이고 500자에서 자른다. 후보가 질문 원문 또는 `state`의 이전 `query`와 같으면(공백·대소문자 무시) 다음 후보로 넘어간다.
- 쓸 수 있는 새 검색어가 없으면 `need_search` 없이 지금 자료로 답변한다.

예시:

```json
{"meta": {"agent": "student", "route": "answer_request", "router": "llm", "searchBy": "llm", "resumed": false, "nodes": ["classify", "router", "agent", "hint", "compose", "respond"], "llmCalls": 1, "hintLevel": 2, "suggestHelp": false, "searchRound": 0, "variant": null, "retryable": false, "context": {"estimatedInputTokens": 812, "budget": 6000, "dropped": {"messages": 0, "memories": 0, "materials": 0, "screenSummary": 0}, "truncated": []}, "usedMemoryIds": [], "usedSummaryId": null}}
```

줄 순서:

| 경우 | 순서 (`ping`은 어디든 끼어들 수 있음) |
| --- | --- |
| 일반 답변 | `start` → `delta`… → `meta` |
| 재검색 요청 | `need_search` (끝) |
| 변형 성공 | `variant(ok)` → `meta` (변형 외 LLM 호출 없음) |
| 변형 실패, 일반 답변 조건 충족 | `variant(failed)` → `start` → `delta`… → `meta` |
| 변형 실패, 그 밖 | `variant(failed)` → `meta` |
| 실패 | (`variant`) → (`start` → `delta`…) → `error` |

답변 모델이 오류 없이 끝났는데 비어 있지 않은 `delta`가 하나도 없으면(빈 문자열 `delta`만 온 경우 포함, 빈 조각은 내보내지 않음) 일반 답변은 `start`·`meta` 없이 `{"error": "llm_unavailable"}`로 끝난다. 변형 실패 뒤 일반 답변이면 7.6 고정 안내 경로처럼 `variant(failed)` → `meta`로 끝난다.

### 7.6 변형 실패 처리와 한도 정산

Spring 후속 계약: PT-85 [담당자 합의10734](https://gad03302.atlassian.net/browse/PT-85?focusedCommentId=10734),
[김동현 한정 이관 수락10951](https://gad03302.atlassian.net/browse/PT-85?focusedCommentId=10951).

Agent의 첫 `variant`·`delta` 전에 수신자 중단을 감지하면 반납하고, 그 뒤에는 CHAT 1회 차감한다.
UI 표시가 아닌 서버 수신 기준이며 `sources`·SSE 주석은 출력이 아니다. 동시 턴/슬롯은 finally에서 정리하며
즉시 반환을 보장하지 않는다. `/api/screen` 취소 전달은 별도 계약이다.
OFF 변형 거절·capabilities 조회·권한/형식 등 HTTP 거절은 CHAT 0, AI 0, Agent 동시 턴 자리 미점유다.

| 항목 | 규칙 |
| --- | --- |
| 실패 문항 | 실패 문항·정답·해설은 SSE 어디에도 없다 (PT-84 실패 결과에는 문항이 없다) |
| 일반 답변 (LLM 1회) | 실패 사유가 검증 실패(`model_unavailable`·`invalid_original`이 아님)이고 첫 `delta` 마감까지 30초 이상 남았을 때. `hideAnswers`를 지키는 일반 답변을 스트리밍한다. 지시문에는 원 문항의 본문과 보기만 `<original_question>` 데이터 블록(추정 200토큰까지 축약)으로 넣고 `answerIndex`·`modelAnswer`는 넣지 않는다 |
| 고정 안내 | 그 밖(`model_unavailable`, 남은 시간 30초 미만). FastAPI는 `delta` 없이 `meta`로 끝내고 Spring이 고정 안내 문구를 `delta`로 보낸다. 일반 답변이 빈 스트림으로 끝난 경우(7.5)도 같다. `variant` 줄이 이미 나가 차감은 확정이므로 `error` 대신 이 경로로 빈 화면을 막는다 |
| 재시도 안내 | `meta.retryable=true`이면 Spring이 재시도 안내 문구를 `delta`로 덧붙인다. `invalid_original`이면 `retryable=false`, 안내 없음. 같은 `variantQuizId` 재요청은 새로 실행한다 |
| 변형 시간 | 변형 도구는 남은 마감 시간 안에서 실행하고, 시간이 다하면 `agent_timeout`이 아니라 `variant(failed, model_unavailable)` 줄을 낸다 |
| 한도 정산 (PT-97) | `variant` 줄(성공·실패) 또는 `delta`를 받은 턴은 CHAT 1회 차감 확정이다. 변형 실패 뒤 일반 답변까지 포함해 1회다. FastAPI 연결 실패처럼 `variant`·`delta` 전에 끝난 경우만 기존 규칙대로 반납한다. `ping`·`start`·`need_search`는 출력으로 세지 않는다 |

### 7.7 Spring SSE 매핑

기존 SSE 계약(`sources {"items"}` / `delta {"t"}` / `done` / `error {"message"}`)은 바꾸지 않고 `agent` 이벤트 하나를 추가한다. 화면은 모르는 이벤트를 무시한다. 수업 학생 챗봇은 PT-113부터 `agent.suggestHelp`·`agent.helpDraft`만 읽는다.

| 순서 | SSE 이벤트 | 내용 |
| --- | --- | --- |
| 1 | `sources` (있으면) | `start.materialIds`에 해당하는 출처, 최대 3개 |
| 2 | `delta` … | FastAPI 답변 조각, 그리고 Spring이 만든 사용자 문구: 변형 문항 텍스트(정책 적용), 도움 요청 추천 문구, 고정 안내·재시도 안내 |
| 3 | `agent` | `{route, suggestHelp, variant, answerHidden, retryable, helpDraft}`. `done` 직전 1회. TEACHER 경로(기존 `/v1/chat`)에서는 보내지 않는다 |
| 4 | `done` / 실패 시 `error` | 기존과 같음 |

| `agent` 필드 | 의미 |
| --- | --- |
| `route`, `suggestHelp`, `retryable` | `meta` 값 |
| `variant` | 정책 적용본 `{type, question, choices?, answerIndex?, modelAnswer?, explanation?}` 또는 `null`. `hideAnswers=true`이면 `type`, `question`, `choices`만 |
| `answerHidden` | 정답·해설을 정책으로 숨겼는지. student는 `policy.hideAnswers`, personal은 `false` |
| `helpDraft` | 문자열 또는 `null`(PT-113). student 턴에서 `suggestHelp=true`일 때만 Spring이 만드는 도움 요청 메시지 초안: `[AI 조교 요약] 수업 주제: {주제} · 질문 종류: {route 라벨} · 받은 힌트: {n}단계까지 · {고정 문장}`. 한 줄, 300자 이하(도움 요청 API 상한). 주제의 제어·서식·줄 구분 문자는 공백으로 바꾸고 30자로 자른다. 질문·답변·자료 원문과 정답·해설은 담지 않는다. 그 밖(personal 포함)은 `null` |

- `hideAnswers=true`이면 변형 문항의 `answerIndex`·`modelAnswer`·`explanation`은 `delta`·`agent`를 포함해 SSE 어디에도 나가지 않는다. `false`이면 문제 뒤에 정답·해설 단락을 붙인다.
- Spring `ChatRequest` 추가 필드: `variantQuizId`(Long, 선택. `sessionId` 없이 오면 400, TEACHER면 403, 접근 확인 조건은 PT-85 AC-12), `screenSummary`(문자열 ≤4000자, 선택). 거절은 모두 한도 예약 전에 HTTP로 나간다.
- 동시 턴: 같은 사용자의 Agent 턴(student·personal)이 이미 진행 중이면 한도 예약 전에 HTTP 429 `{"status": 429, "message": "앞 질문의 답을 아직 만들고 있어요. 끝난 뒤 다시 물어봐 주세요"}`로 거절한다. SSE를 열지 않고 CHAT 한도를 쓰지 않는다. 자리는 턴이 끝나면(정상·오류·중지) 풀린다. TEACHER 경로와 `app.ai.agent.enabled=false` 경로에는 적용하지 않으며, 기존 한도 초과 429(`Retry-After`)와는 별개다.
- 거절 검사 순서: 400/403/404/409/410 → 동시 턴 429 → 한도 초과 429.
- Spring 내부에서 변형 원 문항은 JPA 엔티티 대신 값 객체(`VariantOriginal`)로 다룬다. FastAPI로 가는 `variantSource` JSON 형식(7.1)은 바뀌지 않는다.

저장 대화의 화면 요약 전달 (PT-124 / [PM10950](https://gad03302.atlassian.net/browse/PT-124?focusedCommentId=10950)):
`POST /api/conversations/{id}/messages`는 선택적 `screenSummary`(문자열 ≤4000 UTF-16 단위 또는 null)를 받는다.
초과·문자열 외 타입은 400, 생략/null/빈 문자열 요청도 허용한다. 서버 소유 대화의 topic/sessionId로 구성한
현재 턴 ChatRequest에만 전달하며 요약 원문을 질문·DB·기억에 합치지 않는다. 기존 content 기반 동일 키 재생이
우선하고 요약을 바꿔도 새 생성이 되지 않는다. 답변에는 화면 유래 정보가 포함될 수 있으며 기존 보관 정책을 따른다.
새 경로·migration·변형 턴 저장·위젯 UI 연결은 이 서버 확장에 포함하지 않는다.

### 7.8 실행 한도와 운영

- 로그인 사용자 `GET /api/tutor/capabilities` → `{ "agent": bool, "variant": bool }`, `Cache-Control: no-store`.
  현재 두 값은 Spring의 `app.ai.agent.enabled`를 따른다. AI/한도/문항 조회를 쓰지 않으며 모델 준비·교육 품질·개별 문항 자격을 보증하지 않는다.
- `QuizVariantAccess.check(userId, sessionId, quizId)`는 권한과 문항 존재를 먼저 검사하고 `{eligible, reason}`을 반환한다.
  가능하면 `true/null`, 불가능하면 `false/OPEN|NOT_ANSWERED|PENDING|NOT_WRONG`.
  권한·존재 거절은 기존 400/403/404/410 예외다. `requireWrongAnswer`도 같은 판정을 사용해 불가능이면 409로 거절한다.
  본인 답안의 현재 판정만 사용하고 캐시하지 않는다. 목록 응답 확장과 PT-102 front는 별도 후속이다.
- `variantQuizId` 요청의 OFF 거절은 인증·형식·참여·역할·종료 검사 뒤, SSE·CHAT 예약·AI 호출 전에
  HTTP 503 `{status:503, message:..., code:"VARIANT_DISABLED"}`. 코드 없는 기존 API 오류는 `code`를 생략한다.
  503만으로 OFF를 판단하지 않으며 기존 429의 `Retry-After`·`retryAt` 계약은 그대로다.
- PT-102 성공은 **이번 요청**의 `agent.variant != null`이고 error/중지 없이 `done`까지 온 경우다.
  200·delta·done만으로 성공 판정하지 않는다. 재시도는 `agent.retryable=true`일 때 사용자 명시 요청만 허용하고,
  새 요청에서 권한·가용 상태·한도를 다시 검사한다. 자동 일반 채팅 대체나 변형 턴 저장을 추가하지 않는다.

| 항목 | 한도·규칙 |
| --- | --- |
| 첫 `delta` 전 단계 (판단·라우터·agent 판단·변형) | FastAPI 호출마다 120초, `AGENT_DEADLINE_SECONDS`(기본 120). 라우터·agent 판단 시간도 여기에 든다. 2026-12-09부터 라우터와 agent 판단도 이 마감과 `ping` 안에서 돈다: 판단 중에도 10초마다 `ping`이 나가고, 마감을 넘으면 `{"error": "agent_timeout"}` |
| 라우터 (2026-12-09) | 답변 턴과 재검색을 판단할 턴에서 `classify` 뒤 `router` 노드가 질문 종류를 정한다(agent 판단 전 한 번). 변형 턴, 변형 실패 뒤 일반 답변, 멈춘 thread를 이어서 돈 호출(앞 호출의 route를 그대로 씀)은 라우터를 부르지 않는다. 처음부터 다시 돈 호출은 다시 부른다. `classify`는 규칙(정규식) 그대로이고 그 결과는 대체값과 이력 계산에 쓴다. 호출: 로컬 Ollama만, 모델 `MODEL_NAME`(qwen3.5:4b), `num_ctx`는 `MODEL_NUM_CTX`와 같은 값(모델을 다시 올리지 않게), JSON 스키마 출력 `{route, says_stuck}`, `think=false`, `temperature 0`, `seed 0`, `num_predict 40`. 입력은 고정 지시문 + 현재 질문(추정 500토큰까지 축약)뿐이다. 이력·자료·기억·요약은 넣지 않는다. 외부 AI로 보내지 않는다: `MODEL_PROVIDER=cloud`이면 부르지 않고 규칙을 쓴다. route는 라우터 결과다. student의 stuck은 현재 질문의 규칙 막힘 표현 또는 최종 route `answer_request`다. personal은 지금처럼 stuck false, `hintLevel` null, `suggestHelp` false. 대체: 시간 초과·잘못된 출력·Ollama 오류면 규칙 결과. 시간 제한은 min(`AGENT_ROUTER_TIMEOUT_SECONDS`(기본 3), 5, 남은 첫 `delta` 마감)이다. 5초 상한은 10초 `ping` 간격 안에 끝내기 위해서다. 설정 `AGENT_ROUTER`: `llm`(기본) \| `rules`(끄기). 그 밖의 값은 경고 후 `rules`. Spring은 바꿀 것이 없다(Meta DTO는 모르는 필드를 무시하고, AgentTurnLog 경로에 `router` 노드가 보인다) |
| agent 판단·도구 루프 (2026-12-09) | 그래프: `START → classify → variant → END`, 또는 `classify → router`(`AGENT_ROUTER=llm`일 때) `→ agent`. `agent → tools → agent`(순환) 또는 `agent → hint → compose`(student) / `agent → compose`(personal). agent 노드는 7.5 기본 조건(`material_search` 허용, `preferMaterials=true`, `search.round<2`, 변형 턴 아님)일 때 로컬 모델로 `search`/`answer`와 검색어를 정한다. 호출: 라우터와 같은 Ollama `MODEL_NAME`, JSON 스키마 출력 `{action: search\|answer, query}`, `think=false`, `temperature 0`, `seed 0`, `num_predict 80`, `num_ctx`는 `MODEL_NUM_CTX`와 같은 값. 입력은 고정 지시문 + 수업 주제, 이전 검색어, 붙은 자료(출처·쪽·본문), 현재 질문(길면 머리+꼬리)이다. 이력·기억·요약은 넣지 않는다. 시간 제한은 라우터와 같다: min(`AGENT_ROUTER_TIMEOUT_SECONDS`(기본 3), 5, 남은 첫 `delta` 마감). `AGENT_ROUTER=rules`나 `MODEL_PROVIDER=cloud`이면 부르지 않는다. 대체: 시간 초과·잘못된 출력·Ollama 오류면 이전 규칙(자료 0개일 때만 검색, 검색어는 7.5 규칙). `search`이면 tools 노드가 `material_search`를 다시 확인(7.3)한 뒤 LangGraph `interrupt()`로 멈추고 FastAPI가 `need_search`를 보낸다. Spring의 다음 호출(round+1, 같은 `state`, 새 `materials`)이 그 thread를 이어서 돌리고 그래프는 agent로 돌아간다. 측정(`docs/PT-85_AGENT_LOOP_EVAL.md`, 합성 문장): test 95.0%(76/80), external 93.8%(75/80), 이전 규칙 50%. 웜 p95 0.66s. 실제 Ollama 확인: round 0 2.49s(라우터+agent), round 1 1.04s(이어서 돎, `nodes`에 순환이 보임). 모델이 메모리에서 내려가 있으면(Ollama keep_alive 뒤) 두 판단이 모두 3초 제한에 걸려 규칙으로 대신하고 답변 호출이 모델을 올린다. Spring은 바꿀 것이 없다 |
| 멈춘 thread (2026-12-09) | 그래프는 프로세스 메모리 checkpointer(LangGraph `InMemorySaver`)로 컴파일한다. AI 노드 uvicorn worker는 하나다. 멈춘 thread는 최대 600초(`THREAD_TTL_SECONDS`)다. 600초가 지난 thread는 재개하지 않는다. 저장된 것이 있는 동안 30초(`SWEEP_SECONDS`)마다 정리가 돌아, 요청이 없어도 만료 thread와 고아 checkpoint는 최대 630초 안에 지운다. 최대 256개까지 두고 넘으면 오래된 것부터 지운다. 끝나거나 실패하거나 취소된 실행은 thread를 지우고, 취소 뒤 늦게 쓰인 checkpoint(고아)는 30초마다 도는 정리와 다음 실행이 지운다. 자료와 마감 시간은 실행마다 config로 넘겨 checkpoint에 자료 원문이 없다. 질문과 보호 구간(직전 메시지 6개)은 턴이 끝나거나 만료될 때까지 메모리에 있고 로그에는 남기지 않는다. 이어서 돌리는 조건: `search.state.thread`의 thread가 tools에서 멈춰 있고, 요청 해시(agent, scope, question, 보호 구간 메시지 6개, allowedTools, topic, preferMaterials)가 같고, 멈춘 round가 `search.round − 1`. 같은 thread로 요청이 겹치면 먼저 온 요청 하나만 이어서 돌린다(확인과 선점이 원자적). 나머지는 START부터 돈다. 아니면(재시작, 만료, 다른 프로세스, 요청 불일치) 오류 없이 START부터 다시 돌고 round와 이전 검색어는 `search.state`에서 가져온다 |
| 답변 스트리밍 | 기존 300초 상한 그대로 |
| 재검색 | 최대 2회(FastAPI 호출 최대 3회). 3번째 `need_search`, `delta` 뒤 `need_search`, `state` 65,536바이트 초과, `query` 빈 값·500자 초과는 검색 없이 `error`. 재검색 전마다 Spring이 수업 권한을 다시 확인 |
| `AiSlots` | 재검색 루프 전체에서 한 자리. `ticket.run` 하나 안에 `slots.run` 하나 |
| AI 사용 한도 (PT-97) | 질문 하나 = CHAT 1회 (재검색·변형 포함), 정산은 7.6 |
| 기능 플래그 | `app.ai.agent.enabled`(`AI_AGENT_ENABLED`, 기본 `false`). `false`면 일반 질문은 기존 `/v1/chat` 경로지만 명시적 변형 요청은 HTTP 503 `VARIANT_DISABLED`로 거절한다. 명시적으로 `true`를 줘야 학생·개인 학습이 Agent 경로를 쓴다. `application.yaml`, `TutorService`, infra compose, env 예제의 기본값이 모두 `false`다 |
| 배포 순서 | 1) FastAPI(`/v1/agent/chat` 포함)를 먼저 배포하고 엔드포인트가 응답하는지 확인한다. 2) 그 뒤에 `AI_AGENT_ENABLED=true`로 Spring을 다시 띄운다. 값을 주지 않으면 기본 `false`라서 Spring이 먼저 배포되거나 이전 FastAPI와 함께 돌아도 기존 `/v1/chat` 경로로 동작한다. 문제가 생기면 `false`로 되돌리면 기존 경로로 돌아간다 |
| 추적 | `LANGSMITH_TRACING`, `LANGCHAIN_TRACING_V2`, `LANGSMITH_TRACING_V2`, `LANGCHAIN_TRACING` 네 변수 중 하나라도 참(`true`/`1`/`yes`/`on`, 대소문자·앞뒤 공백 무시)이거나, 설치된 langsmith의 `tracing_is_enabled()`가 참이면 FastAPI가 시작을 거부한다(fail closed). langsmith는 `TRACING_V2`, `TRACING`을 `LANGSMITH_`·`LANGCHAIN_` 두 접두어로 모두 읽기 때문이다. Dockerfile은 네 변수 모두 `false`로 둔다 |
| 로그 | Spring은 턴마다 한 줄. 성공은 `result=ok`와 Agent 종류, 경로, 분류, 힌트, 추천, 도구, 재검색 횟수, 변형 결과, 소요 시간. 실패 턴도 한 줄 `result=error reason=status_<code>\|ai_unavailable\|ai_unavailable_after_output\|<예외 종류> tools=… searchRounds=… elapsedMs=…`. FastAPI는 노드 이름·성공 여부·횟수만. 결정 줄은 `agent decided … action=… round=N router=… routerMs=… searchBy=… actionMs=… resumed=…`이고(멈춘 턴은 `action=need_search`) 원문은 넣지 않는다. 멈춘 thread를 잇지 못하고 처음부터 다시 돌면 `agent thread restart round=N`을 남긴다. 질문·검색어·자료·답안 원문, 예외 메시지, `userId`는 남기지 않는다 |

### 7.9 알려진 한계 (PT-85)

| 항목 | 내용 | 후속 |
| --- | --- | --- |
| 화면 이력 위조 | PT-106 전에는 `context.messages`가 화면이 보낸 이력이다. 학생이 assistant 메시지를 꾸며 `hintLevel`·`suggestHelp` 계산을 바꾸거나 few-shot 탈옥을 시도할 수 있다. 정답 숨김은 정책 지시(프롬프트)에 의존한다. 기존 `/v1/chat`과 같은 한계다 | PT-106 서버 저장 이력으로 교체 |
| 짝 없는 서로게이트 | 질문에 짝 없는 UTF-16 서로게이트가 있으면 FastAPI가 422를 내고, Spring은 한도 예약 뒤라 CHAT 1회가 차감될 수 있다. 기존 `/v1/chat`과 같다 | Spring 입력 정리 검토 |
| 과목별 안내 | Agent 경로는 Spring `TopicPrompt`의 과목 지시·수준 문구를 쓰지 않고 `policy.topic`·`difficulty`만 쓴다 | 품질 비교 후 policy 확장 검토 |
| 의존성 해시 | `requirements.lock.txt`는 버전만 고정하고 해시는 고정하지 않는다(기존부터) | `--require-hashes` 도입 검토 |
| 규칙 분류 | 질문 분류 정규식은 선형 시간으로 제한했다. `코드` 뒤 붙은 낱말은 10자까지만 본다 | — |
| 라우터 오분류·프롬프트 주입 | 라우터는 질문 원문을 읽으므로 질문 글로 route·stuck을 바꿀 수 있다. 영향은 힌트 단계, 디버깅 지시, 도움 요청 추천뿐이다. `hideAnswers` 규칙은 route와 무관하게 항상 지시문에 있다. 동시 요청이 많으면 라우터가 Ollama 대기열에서 기다려 `rules_fallback`이 늘 수 있다. 측정은 `docs/PT-85_CLASSIFY_EVAL.md` 7절 | 로그 `router=rules_fallback` 비율 확인 |
| agent 오판·프롬프트 주입 (2026-12-09) | agent 판단은 질문과 붙은 자료 원문을 읽으므로 질문·자료 글로 `search`/`answer`를 바꿀 수 있다. 영향은 재검색 한 번 더(상한 2회, 검색과 권한 확인은 Spring) 또는 붙은 자료로 바로 답하는 것뿐이다. `hideAnswers` 규칙은 판단과 무관하게 항상 지시문에 있다. 멈춘 thread는 질문과 보호 구간을 최대 600초, 최대 256개까지 메모리에 둔다. 정확도는 합성 문장으로만 쟀다(`docs/PT-85_AGENT_LOOP_EVAL.md` 5절) | 로그 `searchBy=rules_fallback` 비율, 실제 질문에서 정확도 확인 |

## 8. 집중도 예측 `/v1/focus/predict` (PT-90, 2026-11-26)

학생이 동의하고 수업 화면에서 시작한 동안만 Windows 앱이 1분마다 한 줄(가장 오래 쓴 실행 파일 이름, 입력 없는 초, 창 전환 수)을 Spring에 보낸다. Spring은 저장하고, 실행 파일 이름을 카테고리로 바꾼 뒤 카테고리 피처만 FastAPI LightGBM에 보내 **규칙 일치도 기반 참고 상태(정확도 아님)**를 받는다. FastAPI는 요청 하나 안에서 계산하고 아무것도 저장하지 않는다.

**요청·응답**

```
POST /v1/focus/predict      헤더 X-Internal-Key (internal_only만 적용, 모델 제공자 검사 없음)
{"rows": [{"minutes_ago": 1, "category": "ide", "idle_sec": 5, "switch_count": 1}, …], "hour": 12.27, "weekday": 3}
200 {"status": "ok", "state": "focus", "probabilities": {"break": 0.1, "distracted": 0.2, "focus": 0.7}, "model_version": "focus-lgbm-<sha256 앞 12자>"}
200 {"status": "insufficient_data"}
```

| 항목 | 규칙 |
| --- | --- |
| `rows` | 0~15개. `minutes_ago` 1~15 정수(1 = 목표 분 바로 앞 분), 중복이면 422(고정 문구). `category` ∈ ide·browser·terminal·game·chat·other, `idle_sec` 0~60, `switch_count` 0~120 정수 |
| `hour` · `weekday` | 목표 분(가장 최근 행 다음 분)의 `app.focus.zone`(Asia/Seoul) 시각. `hour` = 시 + 분/60, [0, 24). `weekday` 월=0 … 일=6 |
| 보내지 않는 것 | 실행 파일 이름, userId, sessionId, 원래 시각. 추가 필드는 `extra="forbid"` → 422 |
| NaN/Infinity | 422. 422 본문에 입력값을 다시 넣지 않는다(`safe_error`) |
| 본문 크기 | 이 경로만 8KB 초과 413 (다른 `/v1/*`는 기존 4.5MB) |
| 판정 | 15분 창의 행이 13개 미만이면 모델을 부르지 않고 `insufficient_data`. 13개 이상이면 확률이 가장 큰 클래스 |
| 503 | 모델 미설정·파일 없음·해시 불일치·사이드카/부스터 피처 순서·클래스 불일치·읽기 실패. 본문은 사유와 무관하게 `{"detail": "focus model unavailable"}` 하나(경로·예외 노출 없음). 다른 엔드포인트는 정상 |
| 500 | 추론 실패·확률 개수/합/유한성 이상 (본문 고정 문구) |
| 로그 | status·행 수·소요 ms·예외 종류만. 피처값·확률·경로는 남기지 않는다 |

**피처** (`app/services/focus_features.py`, 28개, 원본 `focus_features.build_features()` 순서): 5분 창(`minutes_ago` 1~5)과 15분 창(1~15)의 카테고리 비율·창 전환 평균·유휴 평균·활동 비율(있는 행의 평균, 창이 비면 NaN), 직전 행(`minutes_ago` ≤ 2 중 가장 최근, 없으면 NaN)의 유휴·카테고리 one-hot, `hour_sin`·`hour_cos`, `weekday`. 원본 모델은 누적 유휴 초로 학습했으므로 FastAPI가 연속 분끼리 누적값을 복원한다: `running[m] = idle[m]`(60 미만) / `running[m+1] + 60`(60이고 앞 분 있음) / `60`(앞 분 없음). 연속 구간은 원본과 같고 창 첫 행만 하한값이다. `tests/fixtures/focus_features_golden.json`(원본 pandas로 1회 생성)과 1e-9 안에서 같다.

**모델 로딩**: `FOCUS_MODEL_PATH`(LightGBM 텍스트 `.txt`)의 바이트를 한 번만 읽어(64MB 상한) SHA-256이 `FOCUS_MODEL_SHA256`(대소문자 무시)과 같을 때만, 해시를 확인한 그 바이트를 UTF-8로 풀어 `lightgbm.Booster(model_str=…)`로만 로드한다(경로를 다시 열지 않아 확인과 로드 사이 틈이 없고, LightGBM 네이티브 오류 출력에도 경로가 나오지 않는다. UTF-8이 아니면 503). 옆 `.json`(`features` 28개·`classes` `["break","distracted","focus"]`)과 `Booster.feature_name()`·클래스 수가 코드 상수와 같아야 한다. pickle/joblib은 쓰지 않는다. 시작할 때 한 번 읽고 실패해도 앱은 뜬다. 모델 파일은 이미지에 넣지 않으며 compose·env 예제의 기본값은 빈 값이다(그때 화면 상태는 "알 수 없음"이 정상). Docker 이미지는 lightgbm용 `libgomp1`을 설치한다. lightgbm 4.7.0(+scipy 1.18.1, narwhals 2.29.0)을 `requirements.lock.txt`에 고정했다.

**Spring** (`com.my.tutipal_back.learning.focus`)

| API | 권한 | 결과 |
| --- | --- | --- |
| `POST /api/sessions/{id}/focus` `{rows:[{exeName, idleSec, switchCount}]}` | 진행 중 수업의 STUDENT 본인 + 현재 버전 동의 | 200 `{state, updatedAt}`. 비참여 404, 종료 410, 교사 403, 동의 없음 403("저장 동의가 필요해요"), 50초 안 재제출 429, 형식 오류 400(입력값 미포함) |
| `GET /api/sessions/{id}/focus` | 그 수업 교사 | 현재 STUDENT 전원 `[{userId, state, updatedAt}]`. 실행 파일 이름·카테고리·원시값 없음 |
| `GET /api/sessions/{id}/focus/me` | 그 수업 학생 본인 | `{state, updatedAt}` |
| `GET` · `PUT {version}` · `DELETE /api/focus/consent` | 로그인 사용자 | 동의 조회·저장(다른 버전 409)·철회(204, 그 사용자의 유효 동의에 `withdrawn_at`을 먼저 남긴 뒤 samples·states 즉시 삭제. PT-141: 동의 행은 이력으로 보관, 새 문구 버전 동의 시 이전 행은 `superseded_at`). 화면: 수업 화면 집중도 카드와 수업과 무관한 `설정 > 집중도 체크`(브라우저 포함) |

- 행 `exeName`은 null 또는 `^[a-z0-9._-]{1,64}\.exe$`, 1~15행, 오래된 순. 분은 서버 시각으로 정한다(n행이면 `floor(now) - (n-1-i)`분, 같은 분은 기존 행 유지).
- 흐름: 권한·동의 → 제출 간격 → 행 저장(짧은 트랜잭션, 세션 행 잠금 후 다시 확인, 동의 행은 `FOR SHARE`로 읽어 철회와 직렬화) → 최근 15분 행으로 FastAPI 호출(트랜잭션 밖, `app.focus.predict-timeout` 2s) → 상태 저장 → `events.toTeacher(sessionId, "focus", studentId)`. FastAPI 실패(상태 코드·시간 초과·연결·형식·8KB 초과 응답)는 UNKNOWN, `insufficient_data`는 PENDING. 모델 실패와 관계없이 제출은 200이다. 단, 모델을 기다리는 동안 학생이 나갔거나(404 "방을 찾을 수 없어요") 수업이 끝났거나(410 "이미 닫힌 방이에요") 동의를 철회했으면(403 "저장 동의가 필요해요") 상태를 저장하지 않고 일반 거절과 같은 오류를 돌려준다(앱은 이 응답에 수집을 멈춘다).
- 상태: FOCUS · DISTRACTED · BREAK · UNKNOWN · PENDING 저장, 상태 행이 없거나 `app.focus.stale-after`(3분) 지나면 NOT_PARTICIPATING(저장 안 함).
- 보관: `ended_at`이 30일 지난 수업의 samples·states를 매시간 500행씩 삭제. 같은 배치에서 수업 종료 여부와 상관없이 `minute_at`이 `app.focus.max-sample-age-days`(31일 = 30일 + 수업 1일) 지난 samples와 그만큼 갱신 없는 states도 삭제한다(교사가 닫지 않은 수업은 `ended_at`이 없음). 31일은 PM 확인 대상 가정값. 탈퇴 때 `AccountCleanup`이 세 테이블을 먼저 지우고 FK도 ON DELETE CASCADE.
- 설정 `app.focus.*`: `consent-version` "2026-11-26", `retention-days` 30, `retention-batch-size` 500, `max-sample-age-days` 31, `submit-min-interval` 50s, `stale-after` 3m, `zone` Asia/Seoul, `predict-timeout` 2s. 잘못된 값이면 시작 실패. `GET`·`PUT /api/focus/consent` 응답에 `retentionDays`·`maxSampleAgeDays`·`staleAfterSeconds`가 함께 오고(학생 본인 배지는 마지막 응답이 `staleAfterSeconds`보다 오래되면 "알 수 없음 · 연결 확인 중") 화면은 이 값으로 동의 문구의 보관 기간을 만든다. 그래서 `retention-days`나 `max-sample-age-days`를 바꾸면 문구가 바뀐 것이므로 `consent-version`도 반드시 올린다(기존 동의는 다시 받음).

**사용 목적 (PM 결정 2026-11-26)**: 교사에게는 앱 이름 없이 상태만 보여 준다. 저장한 실행 파일 이름(basename)과 1분 기록은 수업 중 참고 상태 표시와 WBS 134행 규칙 일치도 평가(학생이 아니라 집중도 판정 기능 자체가 규칙과 얼마나 맞는지 보는 기능 평가)에만 쓰고, 모델 재학습·학생 평가·성적·출결에는 쓰지 않는다. 화면 안내(`FOCUS_NOTICE`)도 "학생을 평가하거나 성적 · 출결을 판단하는 데 쓰지 말아 주세요"로 대상을 학생으로 적는다. 보관은 그대로(수업 종료 30일, 31일 상한, 탈퇴·철회 즉시 삭제). 동의 문구(`focusLabels.consentText`)에 이 목적이 적혀 있으며, 목적이 바뀌면 `consent-version`을 올린다.

**데스크톱 수집 경계**: `docs/DESKTOP_SECURITY_CHECKS.md`의 "집중도 수집" 행.

**알려진 한계**: 카테고리 표는 서버 한 곳(`FocusCategories`, devdesk 학습 표 + 수업 도구)이며 규칙 일치도 정량 평가·보정은 후속이다. 제출 간격 제한은 서버 메모리라 서버가 여러 대면 대마다 따로 센다. 동의 철회와 제출이 겹치면 동의 행 잠금으로 직렬화된다: 저장이 먼저면 철회가 기다렸다가(철회의 동의 행 UPDATE가 같은 행 잠금) 방금 저장된 samples·states까지 지우고(동의 행은 `withdrawn_at` 표시로 보관). 동의 저장과 철회는 사용자별 advisory 트랜잭션 락으로 서로 직렬화한다, 철회가 먼저면 저장이 403 또는 상태 저장 생략이 된다(실제 PostgreSQL 검사: `./gradlew focusDbTest` = `FocusStorePostgresTest`, CI `review-checks.yml`의 review-db job이 일회용 DB로 실행하고 실행 수 0이면 실패). 학습 표의 공백 있는 이름("league of legends", "winamax poker")과 `+`가 들어간 "notepad++"는 실행 파일 규칙에 맞지 않아 표에서 뺐다(그런 프로그램은 null → other).

## 9. 주관식 채점 전용 모델 `/v1/chat` `purpose` (PT-88, 2026-11-29)

주관식 AI 채점만 파인튜닝한 채점 모델(Ollama `tutipal-grader-v4lt129`)로 보내고, 채팅·문제 만들기·화면 요약·Agent는 지금처럼 `MODEL_NAME`을 쓴다. 새 경로를 만들지 않고 기존 `/v1/chat` 요청에 용도 표지 하나를 더한다.

| 항목 | 내용 |
| --- | --- |
| 요청 필드 | `purpose`: `"chat"`(기본) 또는 `"grade"`. 그 밖의 값은 422. 모델 이름은 요청으로 고를 수 없다(서버 설정만) |
| 보내는 쪽 | Spring `QuizAi.grade` → `AiClient.completeGrade` 만 `"purpose":"grade"`를 보낸다. 다른 호출은 이 필드를 보내지 않아 본문이 이전과 같다 |
| FastAPI 설정 | `GRADE_MODEL_NAME`(기본 빈 값). 비어 있으면 `MODEL_NAME`으로 채점한다 |
| 모델 호출 조건 | `purpose=grade`이면 Ollama에 `format=json`, `think=false`, `options={"temperature":0,"seed":0,"num_predict":512}`을 보낸다(학습·평가 조건과 같음, 512는 평가 `--grade-num-predict` 기본값, `json_mode`가 false로 와도 JSON). `num_ctx`는 보내지 않는다(채점 모델은 Modelfile에 `num_ctx 4096`·`temperature 0`이 있어 조건이 같고, `GRADE_MODEL_NAME`이 비어 채팅 모델로 채점할 때 `num_ctx`가 다르면 Ollama가 모델을 다시 올린다) |
| 채점 모델이 없을 때 | **채점은 외부 AI로 보내지 않는다**(2026-12-08 결정, 학생 답안을 외부로 보내지 않음). `MODEL_PROVIDER=auto`: Ollama `/api/tags`에 없으면 키가 있어도 외부로 넘기지 않고 `llm_unavailable` 오류 줄. `ollama`: 다른 모델로 바꾸지 않고 Ollama 오류 → `llm_unavailable`. `cloud`(`openai`): 채점은 항상 `llm_unavailable`. 로컬 호출이 첫 조각 전·후에 실패해도 외부로 넘기지 않는다. `MODEL_NAME`으로 몰래 대신 채점하지 않는다. 오류 줄은 HTTP 200 NDJSON이라(422 아님) Spring `completeGrade`가 재시도하지 않고 실패한 채점을 선생님 채점으로 돌린다(기존 동작) |
| 드러내기 | 로컬 채점이 안 되면 `grade unavailable on local model=...; not sent to an external model` 경고 로그(모델 이름만, 입력·답안 없음). `/health`에 `grade_model_dedicated`(GRADE_MODEL_NAME 설정 여부)와 `local_grade_ready`(채점에 쓸 모델이 Ollama에 있는지)를 더했다. `model_ready`의 뜻(채팅+임베딩)은 바꾸지 않았다 |
| 하위 호환 | PT-88 이전 FastAPI는 `extra="forbid"`라 `purpose`에 422를 낸다. Spring `completeGrade`는 422를 받으면 `purpose` 없이(기존 `complete`와 같은 본문) **한 번만** 다시 보내고 WARN `grade purpose rejected by AI server; retried without purpose`를 남긴다(입력·모델 없음). 그 채점은 이전처럼 `MODEL_NAME`이 한다. 422는 모델 실행 전 거절이라 두 번 채점되지 않으며, 채점 경로에는 사용자 한도 차감이 없다(GPU 자리 `AiSlots`도 재시도까지 한 번만 잡는다). 422 외의 실패(5xx·시간 초과·스트림 중단)는 재시도하지 않고, 재시도도 실패하면 기존과 같은 `AiUnavailableException` → 선생님 채점 |
| 배포 순서 | 1) FastAPI를 먼저 배포하는 것을 권장한다(Spring이 먼저 가도 위 하위 호환으로 채점은 기본 모델로 계속된다). 2) AI 노드 Ollama에 채점 모델을 만들고 `GRADE_MODEL_NAME`을 넣어 다시 띄운 뒤 `/health`의 `local_grade_ready=true`를 확인한다. 3) Spring을 배포한다 |
| 프롬프트 고정 | 채점 모델은 `QuizAi.GRADE_SYSTEM` 글자 그대로와 `<question>…</question>\n<model_answer>…</model_answer>\n<student_answer>…</student_answer>` 사용자 메시지로 학습했다. 둘 중 하나를 바꾸면 채점 모델을 다시 평가해야 한다(`tutipal_ai/training`의 `test_grade_prompt_matches_backend`가 글자 일치를 검사) |

## 10. Ollama 생각(thinking) 모드 `MODEL_THINK` (2026-11-29)

Ollama는 요청에 `think`가 없으면 생각 기능이 있는 모델(`qwen3.5:4b` 등, `/api/show`의 `capabilities`에 `thinking`)의 생각을 켠다. 운영 채팅 모델 `qwen3.5:4b`에서 생각이 켜지면 생각이 `num_ctx` 4096을 다 써서(`done_reason=length`) 본문이 비고 응답이 수 분 걸린다(PT-89 변형 평가에서 발견). 측정은 `docs/OLLAMA_THINK_MODE.md`.

| 항목 | 내용 |
| --- | --- |
| 설정 | FastAPI `MODEL_THINK`: `"true"` 또는 `"false"`(대소문자·앞뒤 공백 무시), 기본·빈 값 `false`. 그 밖의 값(`1`, `yes`, `on` 등)은 설정 오류이고 앱이 시작하지 않는다. 시작 단계에서는 `MODEL_THINK`만 검사한다(다른 모델 설정은 기존처럼 요청마다) |
| 적용 범위 | `ollama_client.chat_stream`의 채점이 아닌 모든 호출에 `think`를 명시한다. 모든 생성 경로가 이 함수를 거친다: `/v1/chat`(Spring 튜터 채팅, 화면 요약·질문, 문제 만들기 `QuizAi`), `/v1/agent/chat` 답변, PT-84 문항 변형 생성·검증, `/v1/agent/summarize`(PT-106). 예외: Agent 라우터와 agent 판단(7.8)은 분류·판단만 하고 `chat_stream`을 거치지 않으며, 설정과 관계없이 항상 `think=false`다 |
| 채점 | `purpose=grade`는 설정과 관계없이 `think=false`와 9절 조건 그대로다 |
| 생각 미지원 모델 | Ollama 0.40.18은 생각 기능이 없는 모델에 `think=true`를 보내면 모델을 올리기 전에 400 `"<model>" does not support thinking`을 돌려준다(`gemma3:4b`로 확인). `think=true`를 보냈다가 오류 본문에 `think`가 있는 400을 받았을 때만 `think`를 빼고 **한 번만** 다시 보낸다. `think=false`(기본, 채점 포함)가 거절되면 다시 보내지 않고 `llm_unavailable`이다: `think`를 빼면 Ollama가 생각을 다시 켜기 때문이다(0.40.18이 미지원 모델의 `false`를 거절하지 않는다는 실측은 없다). 다른 400·재시도 실패도 `llm_unavailable` |
| 생각 조각 | `think=true`일 때 Ollama는 생각을 `message.thinking`으로 따로 보낸다. 답변 조각은 `message.content`만이며 생각은 내보내지 않는다(수정 전에도 같았다). 생각만 하고 본문 없이 끝나면 기존 빈 답변 처리(Agent `llm_unavailable`, 요약 502 `empty_summary`, 변형 `invalid_format`)를 따른다 |
| 바꾸지 않은 것 | 온도 등 `options`는 채점 외 경로에 보내지 않는다(서버·Modelfile 값). 예외: Agent 라우터(7.8)는 `temperature 0`, `seed 0`, `num_predict 40`을, agent 판단(7.8)은 `temperature 0`, `seed 0`, `num_predict 80`을 보낸다(둘 다 `num_ctx`는 10.1 값). `num_ctx`는 2026-12-09부터 `MODEL_NUM_CTX`를 넣었을 때만 보낸다(10.1, 비우면 이전과 같이 보내지 않음). Claude 대체 경로에는 `think`·`thinking`을 보내지 않는다(현재 Claude 모델은 생략하면 생각이 켜짐, 생각 블록은 답변으로 내보내지 않음) |
| 운영 반영 | AI 노드 `.env.ai-node`에 값을 넣을 필요가 없다(기본 `false`). 생각을 켜 보려면 `MODEL_THINK=true` 후 컨테이너를 다시 만든다 |

### 10.1 Ollama 문맥 길이 `MODEL_NUM_CTX` (2026-12-09)

AI 노드 Ollama 0.40.21은 `qwen3.5:4b`(Modelfile에 `num_ctx` 없음, 모델 최대 262144)를 기본 4096으로 올린다(`ollama ps` CONTEXT 4096으로 확인). PT-86 35절 뒤 Spring `/v1/chat` 경로는 자료 최대 5개(합계 5,300자 ≈ 한국어 4,000토큰 안팎)를 지시문에 넣으므로 이력·질문·답변까지 4096에 들어가지 않고, Ollama는 넘친 앞부분(지시문·자료)을 잘라 낸다.

| 항목 | 내용 |
| --- | --- |
| 설정 | FastAPI `MODEL_NUM_CTX`: 비우면 보내지 않음(기본, 이전과 같음), 아니면 2048~65536 정수. 그 밖의 값은 설정 오류이고 앱이 시작하지 않는다(시작 검사) |
| 적용 범위 | `MODEL_NAME` 모델을 부르는 모든 호출에 같은 값을 `options.num_ctx`로 보낸다: `/v1/chat`, `/v1/agent/chat` 답변·라우터·agent 판단(7.8), PT-84 변형, `/v1/agent/summarize`, `/v1/ocr`. 값이 같아야 Ollama가 채팅과 OCR 사이에 모델을 다시 올리지 않는다 |
| 채점 | 보내지 않는다(채점 모델 Modelfile `num_ctx 4096` = 학습·평가 조건) |
| 기본값 | 코드 기본은 비움(보내지 않음). compose(AI 노드·로컬·EC2 `--profile ec2-ai`)는 `${MODEL_NUM_CTX-8192}`: 변수가 없으면 `8192`, `MODEL_NUM_CTX=`처럼 비워 두면 빈 값 그대로라 보내지 않는다. env 예시는 `8192`(PM 결정 2026-12-09): Agent 예산 6000이 FastAPI가 도는 곳마다 같이 들어가도록. Ollama를 쓰지 않는 경로(Claude·OpenAI)에는 영향이 없다 |
| 실측 | AI 노드 `MODEL_NUM_CTX=8192`. 실측: qwen 3.1GB→3.3GB, qwen + bge-m3 4558→4630MiB, 웜 생성 1.26~1.67s로 4096과 차이 없음 |
| 바뀌는 것 | 값을 처음 넣으면 다음 호출 한 번은 Ollama가 qwen을 새 문맥으로 다시 올린다(이 PC에서 13~58s). 수업 밖에 바꾸고 채팅 한 번으로 예열한다. Agent 경로 토큰 예산은 같은 결정으로 6000이다(6.3) |
