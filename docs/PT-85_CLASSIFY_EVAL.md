# PT-85 질문 분류 평가와 보완

학습 도우미 Agent의 규칙 분류(`tutipal_ai/app/services/agent/classify.py`)를 평가 세트로 재고 보완한 기록이다. 수치는 모두 아래 명령으로 실제로 잰 값이다. 2026-12-09, 브랜치 `feature/agent-classify-eval`.

```sh
cd tutipal_ai
python tests/data/agent_classify/eval_classify.py dev    # 또는 test
```

## 1. 평가 세트 구성

| 항목 | 내용 |
| --- | --- |
| 위치 | `tutipal_ai/tests/data/agent_classify/classify_{dev,test}.jsonl` (JSONL 정본, 한 줄에 `{"id","text","route","stuck","note"}`) |
| 출처 | 학생 말투를 직접 지은 문장. 실제 학생 대화는 쓰지 않았다 |
| 크기 | 200문장, route마다 50 (concept / answer_request / answer_check / code_debug) |
| 분할 | 규칙을 고치기 전에 고정. route마다 dev 30 / test 20 (문장 해시 순으로 test 20개). 외부 리뷰가 든 예문 7개는 dev에 둔다 |
| stuck 라벨 | 막힘·혼란·포기 표현이 있거나 정답을 달라고 하면 `true` (answer_request는 전부 `true`). dev 43개, test 27개 |
| 어려운 음성 | concept 안에 다른 route와 낱말이 겹치는 문장 12개 (`에러 처리`, `정답률`, `답안 형식`, `코드 리뷰가 뭐예요` 등). `note`에 "오탐 주의" |
| 측정 항목 | route 정확도, route별 정밀도·재현율, stuck 정확도, 혼동 행렬, concept 오탐 수 |
| 규칙 | 규칙은 dev만 보고 고쳤다. test는 고치기 전 1회, 다 고친 뒤 1회만 쟀고 test 오답 목록은 보지 않았다(스크립트도 `test --misses`를 거부한다). 그 뒤 Codex 리뷰로 규칙 3개를 좁혔는데, test는 두 번만 잰다는 원칙대로 다시 재지 않았다(2절 주의) |

## 2. 기준선 → 보완 후

| 지표 | dev 기준선 | dev 보완 후 | test 기준선 | test 보완 후 |
| --- | --- | --- | --- | --- |
| route 정확도 | 43.3% (52/120) | **95.8%** (115/120) | 48.8% (39/80) | **96.2%** (77/80) |
| stuck 정확도 | 78.3% | 97.5% | 83.8% | 98.8% |
| concept 오탐 (concept → 다른 route) | 2 | 0 | 1 | 1 |
| concept으로 떨어진 다른 route | 66 | 5 | 40 | 2 |

주의: test 보완 후 수치는 Codex 리뷰 반영(3절 마지막 줄) **전** 규칙으로 잰 값이다. 리뷰 반영은 규칙을 좁히기만 해서(잡던 문장을 덜 잡음) dev 수치는 그대로였고, test는 같거나 조금 낮을 수 있다. test 재측정은 측정 안 함.

route별 재현율 (정밀도):

| route | dev 기준선 | dev 보완 후 | test 기준선 | test 보완 후 |
| --- | --- | --- | --- | --- |
| concept | 93.3% (29.8%) | 100% (85.7%) | 95.0% (32.2%) | 95.0% (90.5%) |
| answer_request | 23.3% (100%) | 93.3% (100%) | 40.0% (100%) | 100% (100%) |
| answer_check | 23.3% (100%) | 100% (100%) | 30.0% (100%) | 100% (100%) |
| code_debug | 33.3% (83.3%) | 90.0% (100%) | 30.0% (85.7%) | 90.0% (94.7%) |

test 보완 후 혼동 행렬 (행 = 정답, 열 = 예측):

| | concept | ans_req | ans_chk | code_dbg |
| --- | --- | --- | --- | --- |
| concept | 19 | 0 | 0 | 1 |
| answer_request | 0 | 20 | 0 | 0 |
| answer_check | 0 | 0 | 20 | 0 |
| code_debug | 2 | 0 | 0 | 18 |

## 3. 고친 규칙

우선순위(code_debug > answer_check > answer_request > concept)와 결정성(같은 창이면 같은 결과)은 그대로다.

| route | 더한 표현 (예) |
| --- | --- |
| code_debug | `실행/컴파일/빌드/작동/출력/import` + `안 돼·안 됨·실패`, `돌리면/실행하면/제출하니까` + 실패어, `안 끝나/안 먹혀/안 돌아가`, `빨간 줄·글씨`, `무한 루프`, `시간·메모리 초과`, `범위 벗어`, `튕겨`, 영문 `Exception in thread`·`syntax error`·`segmentation fault`·`cannot find symbol`·`expected ';'` |
| code_debug 제외 | `에러 처리`, `오류 핸들링`은 개념 질문이라 code_debug로 보내지 않는다 |
| answer_check | `맞아/맞음/맞죠/맞지/맞나/맞을까/맞게`, `틀렸/틀린 부분·이유/오답`, `정답인가요/정답 아닌가요`, `제·내 풀이`, `이렇게 풀면/썼는데`, `검토·채점·확인·리뷰 해 줘`, `답 12 나왔는데` |
| answer_request | 답 명사 + 요청: `정답 좀`, `답 뭐야`, `풀이 보여주세요`, `답지 보여줘`, `정답!!`, `힌트 말고 답`, `알려줘 답`; 코드 요청: `그냥 코드 줘`, `코드 다 짜줘`, `쿼리 완성해서 줘`, `풀어줄 수 있어?` |
| stuck | `멘붕`, `이해가 하나도·전혀 안` |
| Codex 리뷰로 좁힘 | `실행하면/돌리면`은 바로 뒤에 실패어(`멈춰`, `터져`, `Killed`, `안 돼` 등)가 있을 때만, 요청 동사(`보여`, `알려` 등)는 `줘/주세요/줄래/줄 수` 같은 요청 어미가 붙을 때만, `이렇게 풀면/하면`은 `돼/맞/정답`이 이어질 때만. "코드를 실행하면 변수 값이 어떻게 변해요?", "정답을 보여주는 것보다 힌트가 왜 좋아요?", "이렇게 풀면 어떤 시간 복잡도가 되나요?"는 concept으로 남는다. 2차: 영문 `Error`·`Exception`은 접두어가 붙은 이름(`NameError`)이나 출력 형태(`Exception in thread`, `syntax error`, `error:`)만, `맞게`는 `한/했/짠/푼/쓴`이 이어질 때만, `하면/풀면` 뒤는 `돼/되나/될까/맞/정답`만 |

선형 패턴 원칙을 지켰다: 자유 낱말은 `\S{0,N}` (N ≤ 10), 공백은 possessive `\s*+`, lookaround는 고정 폭, 반복되는 채움말 묶음은 possessive `*+`. 맨 `답`은 낱말 시작에서만 본다(`정답률`, `답답`, `대답`은 제외). 8000자 적대 입력 25종(새 패턴용 15종 + 기존 10종)에서 네 패턴 전체 실행이 최악 5.5 ms였고, 테스트(`test_agent_classify_phrasing.py`)가 100 ms 상한을 건다.

## 4. hint 노드

- `classify_node`는 route와 stuck만, `hint_node`가 `hint_level`·`suggest_help`를 계산한다(`classify.route_and_stuck`, `classify.hint`). `decide()`는 두 단계를 합친 함수로 남겼다.
- 그래프 입력 기본값을 `hint_level=None`, `suggest_help=False`로 두어 hint를 거치지 않는 personal·재검색·변형 경로의 meta는 이전과 같다. student 변형 실패 후 일반 답변(hint를 거치지 않음)은 계약 7.5대로 `hintLevel` 1..3을 계속 보낸다.
- 계약(`AI_WORKFLOW_CONTRACT.md` 6.3 결정성, 7.5 `hintLevel`·`suggestHelp`)은 바꾸지 않았다. 평가 세트 200문장 × 창 5종 × student·personal에서 그래프 결과가 이전 `decide()`와 같고 nodes가 `classify → hint → compose`(personal은 `classify → compose`)인지 테스트로 확인한다(`test_agent_hint_node.py`).

## 5. 남은 한계

- 세트를 만든 사람과 규칙을 고친 사람이 같다. test 오답은 보지 않았지만 같은 머릿속 말투로 지은 문장이라 test 96.2%는 실제 학생 입력보다 낙관적일 수 있다. 실제 트래픽 정확도는 측정 안 함.
- 남은 오답(dev): `이거 왜 안돼`, `None만 나와요`, `결과가 0으로 나오죠`(code_debug → concept), `결과값이 뭔지만 알려줘`, `함수 하나만 만들어줘 통째로`(answer_request → concept). `왜 안 돼`처럼 개념 질문과 겹치는 표현이라 일부러 넣지 않았다.
- test concept 오탐 1건, code_debug → concept 2건이 남았다(문장은 보지 않음).
- stuck은 route 우선순위를 따른다. `오류 나는데 정답 코드 줘`는 code_debug라 정답 요청이어도 stuck이 아니다(dev 1건).
- 코드 블록 없이 붙인 코드(`def f(x): ...`)는 낱말 규칙(`실행하면`, `안 됩니다` 등)이 있을 때만 잡힌다.

## 6. 재검색 횟수 확인 (읽기만)

- 대상: 이 PC의 운영 AI 노드 컨테이너 `tutipal-ai-node-fastapi-1` (2026-12-09 05:42 UTC 시작). `docker logs`로 읽기만 했고 재시작·설정 변경·빌드는 하지 않았다.
- 결과: **측정 불가.** 로그 1,383줄이 모두 uvicorn 접근 로그다. `need_search`·`search_round` 흔적 0건이고, 이 기간에 `POST /v1/agent/chat` 호출 자체가 0건이다(`/v1/chat` 30, `/v1/ocr` 107 등).
- 원인: `service.py`는 이미 `agent decided ... action=need_search`, `agent finished ... outcome=need_search`를 INFO로 남기지만, 앱에 로깅 설정이 없어(`uvicorn app.main:app`만 실행) `app.*` 로거의 INFO가 stdout으로 나오지 않는다.
- 제안(넣지 않음, 결정 필요):
  1. `app` 로거를 INFO로 내보내는 설정 한 줄(예: `app/main.py`에서 `logging.getLogger("app").setLevel(logging.INFO)` + 핸들러, 또는 uvicorn `--log-config`).
  2. 재검색 줄에 round를 더한다: `log.info("agent need_search round=%d", request.search.round)`. 질문·검색어 원문은 넣지 않는다(계약 7.8 로그 규칙).
  - Spring은 이미 턴마다 `searchRounds=`를 로그에 남긴다(계약 7.8). 운영 Spring 로그에서 세는 방법도 있다(이 PC 밖이라 확인 안 함).

## 7. LLM 분류 단계 메모 (구현 안 함)

"규칙에 안 잡히는 것만 LLM으로 분류"하는 단계는 지금 할 가치가 낮다고 본다.

- 규칙이 놓치는 비율: test에서 route 오답 3/80 (3.8%), 그중 LLM 단계가 고칠 수 있는 "concept으로 떨어진 것"은 2/80 (2.5%). 나머지 1건은 오탐이라 LLM 단계로는 고쳐지지 않는다.
- 비용: "규칙에 안 잡힘"은 곧 concept이라, 가장 흔한 개념 질문 전부에 분류용 LLM 호출이 한 번 더 붙는다. 이 세트에서도 concept 예측이 21/80이고, 실제 트래픽에서는 개념 질문 비중이 더 클 가능성이 높다(측정 안 함). 첫 `delta` 전 지연이 늘고 계약의 "답변 LLM 1회"(`llmCalls`)도 바뀐다.
- 다시 볼 조건: 동의를 받은 실제 질문 표본을 라벨링해 규칙 재현율을 재었을 때 concept으로 떨어지는 비율이 크게(예: 10% 이상) 나오면 그때 설계를 검토한다.
