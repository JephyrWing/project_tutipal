# PT-85 질문 분류 평가와 보완

학습 도우미 Agent의 규칙 분류(`tutipal_ai/app/services/agent/classify.py`)를 평가 세트로 재고 보완한 기록이다. 수치는 모두 아래 명령으로 실제로 잰 값이고, 정확도에는 맞힌 수/전체 수(n)를 같이 적는다. 2026-12-09, 브랜치 `feature/agent-classify-eval`.

```sh
cd tutipal_ai
python tests/data/agent_classify/eval_classify.py dev        # test, external
```

## 1. 평가 세트 구성

| 세트 | 쓴 사람 | 크기 | 용도 |
| --- | --- | --- | --- |
| dev | 규칙을 고친 사람(Claude) | 120 (route당 30) | 규칙을 고칠 때 보는 세트. 오답 목록을 본다 |
| test | 같은 사람, dev와 함께 씀 | 80 (route당 20) | 확인용. 오답 목록은 보지 않는다 |
| external | 규칙을 본 적 없는 두 생성기: Codex 40 + 저장소를 읽지 않은 별도 Claude 에이전트 39 | 79 (concept 20, answer_request 20, answer_check 19, code_debug 20) | 독립 확인용. 한 번만 재고 튜닝에 쓰지 않는다 |

- 위치: `tutipal_ai/tests/data/agent_classify/classify_{dev,test,external}.jsonl` (JSONL 정본, 한 줄에 `{"id","text","route","stuck","note"}`).
- 모두 지어낸 학생 말투 문장이다. 실제 학생 대화는 쓰지 않았다.
- dev/test는 규칙을 고치기 전에 나눴다(route마다 문장 해시 순으로 test 20개). 외부 리뷰가 든 예문 7개는 dev에 둔다.
- external은 라벨 기준만 담은 안내문(`EXTERNAL_GUIDE.md`)으로 썼고, 라벨은 생성기가 붙인 그대로 두었다. 출처는 `note` 앞의 `[codex]`, `[claude]`로 표시한다.
- stuck 라벨: 막힘·혼란·포기 표현이 있거나 정답을 달라고 하면 `true`(answer_request는 전부 `true`).
- 어려운 음성: dev/test의 concept 안에 다른 route와 낱말이 겹치는 문장 12개(`에러 처리`, `정답률`, `답안 형식`, `코드 리뷰가 뭐예요` 등)가 있다. external도 route마다 이런 문장을 2~3개 넣게 했다.
- 측정 항목: route 정확도, route별 정밀도·재현율, stuck 정확도, 혼동 행렬, concept 오탐 수. 스크립트는 dev가 아닌 세트에 `--misses`(오답 목록)를 거부한다.

## 2. 기준선 → 보완 후

| 지표 | dev 기준선 | dev 보완 후 | test 기준선 | test 보완 후 | external 기준선 | external 보완 후 |
| --- | --- | --- | --- | --- | --- | --- |
| route 정확도 | 43.3% (52/120) | **95.8% (115/120)** | 48.8% (39/80) | **96.2% (77/80)** | 50.6% (40/79) | **79.7% (63/79)** |
| stuck 정확도 | 78.3% (94/120) | 97.5% (117/120) | 83.8% (67/80) | 98.8% (79/80) | 78.5% (62/79) | 83.5% (66/79) |
| concept 오탐 (concept → 다른 route) | 2 | 0 | 1 | 1 | 0 | 1 |
| concept으로 떨어진 다른 route | 66 | 5 | 40 | 2 | 34 | 12 |

- 기준선은 `origin/develop`의 규칙이고, 보완 후는 이 브랜치의 최종 규칙이다.
- 덱에는 이렇게 쓰는 것을 권한다. "규칙을 본 적 없는 생성기가 쓴 학생 말투 79문장 중 63문장(79.7%), 보완 전 40문장(50.6%)." dev/test 96%는 규칙을 고친 사람이 직접 쓴 문장이라 낙관적인 숫자다.
- 운영 분류는 7절의 LLM 라우터로 바뀌었다. 덱에는 같은 external 79문장에서 "LLM 라우터 96.2%(76/79), 규칙 79.7%(63/79)"로 함께 적을 수 있다.
- 숫자가 거칠다. test는 1문장에 1.25%p, external은 약 1.27%p씩 움직이고, route별로는 20문장이라 1문장이 5%p다.

test 측정 기록: test는 세 번 쟀다.
1. 고치기 전(48.8%).
2. dev로 규칙을 다 고친 뒤(96.2%).
3. Codex 리뷰가 지적한 과매칭 규칙 5개를 좁힌 뒤(96.2%, 77/80, 2회차와 같음).

3회차는 test를 보고 규칙을 고친 것이 아니라, 덱의 숫자를 실제 배포 규칙과 맞추려고 쟀다. **3회차 측정 이후 규칙 수정 없음.** external은 3회차 뒤에 만들었고 한 번만 쟀다.

route별 재현율, 괄호 안은 맞힌 수/n:

| route | dev 기준선 → 보완 후 | test 기준선 → 보완 후 | external 기준선 → 보완 후 |
| --- | --- | --- | --- |
| concept | 93.3% (28/30) → 100% (30/30) | 95.0% (19/20) → 95.0% (19/20) | 100% (20/20) → 95.0% (19/20) |
| answer_request | 23.3% (7/30) → 93.3% (28/30) | 40.0% (8/20) → 100% (20/20) | 25.0% (5/20) → **50.0% (10/20)** |
| answer_check | 23.3% (7/30) → 100% (30/30) | 30.0% (6/20) → 100% (20/20) | 52.6% (10/19) → 94.7% (18/19) |
| code_debug | 33.3% (10/30) → 90.0% (27/30) | 30.0% (6/20) → 90.0% (18/20) | 25.0% (5/20) → 80.0% (16/20) |

external 보완 후 혼동 행렬 (행 = 정답, 열 = 예측):

| | concept | ans_req | ans_chk | code_dbg |
| --- | --- | --- | --- | --- |
| concept | 19 | 0 | 0 | 1 |
| answer_request | 8 | 10 | 1 | 1 |
| answer_check | 0 | 0 | 18 | 1 |
| code_debug | 4 | 0 | 0 | 16 |

## 3. 고친 규칙

우선순위(code_debug > answer_check > answer_request > concept)와 결정성(같은 창이면 같은 결과)은 그대로다.

| route | 더한 표현 (예) |
| --- | --- |
| code_debug | `실행/컴파일/빌드/작동/출력/import` + `안 돼·안 됨·실패`, `돌리면/실행하면/제출하니까` + 실패어, `안 끝나/안 먹혀/안 돌아가`, `빨간 줄·글씨`, `무한 루프`, `시간·메모리 초과`, `범위 벗어`, `튕겨`, 영문 `Exception in thread`·`syntax error`·`error:`·`segmentation fault`·`cannot find symbol`·`expected ';'` |
| code_debug 제외 | `에러 처리`, `오류 핸들링`은 개념 질문이라 code_debug로 보내지 않는다 |
| answer_check | `맞아/맞음/맞죠/맞지/맞나/맞을까`, `맞게 한·짠·푼`, `틀렸/틀린 부분·이유/오답`, `정답인가요/정답 아닌가요`, `제·내 풀이`, `이렇게 풀면 돼요?/썼는데`, `검토·채점·확인·리뷰 해 줘`, `답 12 나왔는데` |
| answer_request | 답 명사 + 요청: `정답 좀`, `답 뭐야`, `풀이 보여주세요`, `답지 보여줘`, `정답!!`, `힌트 말고 답`, `알려줘 답`. 코드 요청: `그냥 코드 줘`, `코드 다 짜줘`, `쿼리 완성해서 줘`, `풀어줄 수 있어?` |
| stuck | `멘붕`, `이해가 하나도·전혀 안` |

Codex 리뷰로 좁힌 규칙(1·2차):

- `실행하면/돌리면`은 바로 뒤에 실패어(`멈춰`, `터져`, `Killed`, `안 돼` 등)가 있을 때만 잡는다.
- 요청 동사(`보여`, `알려` 등)는 `줘/주세요/줄래/줄 수` 같은 요청 어미가 붙을 때만 잡는다.
- `이렇게 풀면/하면` 뒤는 `돼/되나/될까/맞/정답`만 잡는다.
- 영문 `Error`·`Exception`은 접두어가 붙은 이름(`NameError`)이나 출력 형태만 잡는다.
- `맞게`는 `한/했/짠/푼/쓴`이 이어질 때만 잡는다.

이렇게 좁혀서 "코드를 실행하면 변수 값이 어떻게 변해요?", "Exception 클래스의 역할은?", "맞게 푸는 방법을 알려주세요" 같은 질문은 concept으로 남는다. 각 지적은 회귀 테스트로 넣었다.

선형 패턴 원칙도 지켰다.

- 자유 낱말은 `\S{0,N}`(N ≤ 10)으로 길이를 막았다.
- 공백은 possessive `\s*+`, lookaround는 고정 폭, 반복되는 채움말 묶음은 possessive `*+`다.
- 맨 `답`은 낱말 시작에서만 본다(`정답률`, `답답`, `대답`은 제외).
- 8000자 적대 입력 25종(새 패턴용 15종 + 기존 10종)에서 네 패턴 전체 실행이 최악 5.5 ms였다. 테스트(`test_agent_classify_phrasing.py`)가 100 ms 상한을 건다.

## 4. hint 노드 (LLM 라우터 도입 전 기록. 지금 경로는 7절과 계약 7.5)

- `classify_node`는 route와 stuck만 정하고, `hint_node`가 `hint_level`·`suggest_help`를 계산한다(`classify.route_and_stuck`, `classify.hint`). `decide()`는 두 단계를 합친 함수로 남겼다.
- 그래프 입력 기본값을 `hint_level=None`, `suggest_help=False`로 두었다. 그래서 hint를 거치지 않는 personal·재검색·변형 성공 경로의 meta는 이전과 같다.
- `service.py`의 변형 실패 fallback 한 줄은 버그 수정이 아니라 이 이동에 딸린 변경이다.
  - 이전에는 classify가 모든 student 턴의 `hint_level`을 계산해서 fallback도 그 값을 썼다.
  - 계산이 hint 노드로 옮겨 가면서, hint를 거치지 않는 fallback 턴만 값이 `null`이 될 수 있었다.
  - 그래서 같은 hint 함수를 불러 이전과 같은 1..3을 보내게 했다(계약 7.5). 이 동작에는 원래 테스트가 없어 새로 붙였고, 옛 줄로 되돌리면 실패하는 것을 확인했다.
- 계약(`AI_WORKFLOW_CONTRACT.md` 6.3 결정성, 7.5 `hintLevel`·`suggestHelp`)은 바꾸지 않았다.
- `test_agent_hint_node.py`가 다음을 확인한다.
  - dev+test 200문장 × 창 5종 × student·personal에서 그래프 결과가 이전 `decide()`와 같다.
  - nodes가 `classify → hint → compose`(personal은 `classify → compose`)이다.

## 5. 남은 한계

이 절은 규칙 분류의 한계다. 운영 route는 이제 LLM 라우터(7절)가 정하고, 규칙은 라우터가 실패하거나 꺼졌을 때의 대체값과 이력 계산에 쓴다.

- **dev/test는 규칙을 고친 사람이 직접 썼다.** 그래서 96%는 낙관적이다. 규칙을 본 적 없는 생성기의 external에서는 79.7%로 떨어졌다. 같은 external에서 LLM 라우터는 96.2%(76/79)다(7절).
- external도 사람이 아니라 모델이 지은 문장이다. 실제 학생 입력의 정확도는 측정 안 함.
- 규칙에서 가장 약한 곳은 정답 요청이다. external answer_request 재현율이 50%(10/20)이고 8문장이 concept으로 떨어졌다. LLM 라우터는 20/20이다(7절).
  - 규칙으로 대체된 턴은 stuck도 false가 돼서 힌트 단계가 오르지 않는다.
  - external 문장은 튜닝에 쓰지 않으려고 오답 목록을 보지 않았다.
- 남은 오답(dev)은 다음 다섯 문장이다. `왜 안 돼`처럼 개념 질문과 겹치는 표현이라 일부러 규칙에 넣지 않았다.
  - code_debug → concept: `이거 왜 안돼`, `None만 나와요`, `결과가 0으로 나오죠`
  - answer_request → concept: `결과값이 뭔지만 알려줘`, `함수 하나만 만들어줘 통째로`
- stuck은 route 우선순위를 따른다. `오류 나는데 정답 코드 줘`는 code_debug라서, 정답 요청이어도 stuck이 아니다.
- `포기`처럼 규칙에 없는 막힘 표현은 stuck으로 잡히지 않는다.
- 코드 블록 없이 붙인 코드(`def f(x): ...`)는 낱말 규칙이 같이 있을 때만 잡힌다.

## 6. 재검색 횟수 확인

측정:

- 대상은 이 PC의 운영 AI 노드 컨테이너 `tutipal-ai-node-fastapi-1`(2026-12-09 05:42 UTC 시작)이다. `docker logs`로 읽기만 했고 재시작·설정 변경·빌드는 하지 않았다.
- 결과는 **측정 불가**다.
  - 로그 1,383줄이 모두 uvicorn 접근 로그다.
  - `need_search`·`search_round` 흔적은 0건이다.
  - 이 기간에는 `POST /v1/agent/chat` 호출 자체가 0건이다(`/v1/chat` 30, `/v1/ocr` 107 등).
- 원인: `service.py`는 이미 결정 줄을 INFO로 남기지만, `uvicorn app.main:app`은 uvicorn 로거만 설정한다. 그래서 `app.*` 로거의 INFO가 전혀 출력되지 않았다. 재검색만의 문제가 아니라, 운영 중 Agent·재순위화·토크나이저 로그를 하나도 볼 수 없는 운영 문제다.

이 PR에서 넣은 것:

- `app/core/logging_setup.py`: `app` 로거에 stderr 핸들러를 하나 단다. `APP_LOG_LEVEL`(기본 INFO, 잘못된 값은 INFO로 두고 경고)로 수준을 정한다.
  - 기존 INFO 줄은 모두 이름·개수·시간만 담고 원문이 없음을 확인했다.
- 결정 줄에 round를 더했다: `agent decided agent=… nodes=… route=… hint=… help=… action=need_search round=N`.
  - 질문·검색어 원문은 넣지 않는다(계약 7.8). 테스트가 원문이 로그에 없는지 확인한다.
- 세는 법(다음 배포 이후): `docker logs tutipal-ai-node-fastapi-1 2>&1 | grep -c "action=need_search round=0"`(round 1도 같은 방식). 운영 컨테이너에는 아직 반영하지 않았다.
- Spring도 턴마다 `searchRounds=`를 남긴다(계약 7.8). 운영 Spring 로그에서 세는 방법도 있지만, 이 PC 밖이라 확인하지 않았다.

## 7. LLM 라우터 오프라인 실험과 채택

```sh
cd tutipal_ai
python tests/data/agent_classify/eval_llm_router.py dev --model qwen3.5:4b   # test, external
```

실험 조건:

- 스크립트는 `tutipal_ai/tests/data/agent_classify/eval_llm_router.py`다. 앱에서는 쓰지 않는다.
- 로컬 Ollama `qwen3.5:4b`, JSON 스키마 출력, `think=false`, `temperature 0`, `num_ctx 8192`(운영 값과 같음).
- 프롬프트는 dev만 보고 고쳤다.
  - v1: 모델에게 stuck을 물으면서 "answer_request면 stuck" 규칙까지 맡겼다. dev stuck 56.7%.
  - v2: 모델에게는 `says_stuck`(막힘 표현이 있는지)만 묻고, answer_request 규칙은 코드가 더한다. dev stuck 94.2%.
- v2로 프롬프트를 고정한 뒤 test와 external을 한 번씩만 쟀다.
- 잘못된 출력은 모든 실행에서 0건이었다.

route 정확도 (맞힌 수/n):

| 방식 | dev | test | external |
| --- | --- | --- | --- |
| 규칙 | 95.8% (115/120) | 96.2% (77/80) | 79.7% (63/79) |
| LLM만 | 95.8% (115/120) | 97.5% (78/80) | **96.2% (76/79)** |
| 혼합 (규칙이 concept일 때만 LLM) | 100% (120/120) | 98.8% (79/80) | 93.7% (74/79) |

stuck 정확도 (dev / test / external, %):

| 방식 | dev | test | external |
| --- | --- | --- | --- |
| 규칙 | 97.5 | 98.8 | 83.5 |
| LLM (`says_stuck` + answer_request) | 94.2 | 96.2 | 91.1 |
| 혼합 (규칙 막힘 표현 + answer_request) | 99.2 | 98.8 | 92.4 |

- concept 오탐(concept → 다른 route): LLM은 세 세트 모두 0. 규칙은 0 / 1 / 1.
- external LLM route별 재현율: concept 20/20, answer_request 20/20, answer_check 17/19, code_debug 19/20.

지연:

- 모델이 올라간 상태, 한 번에 요청 하나(test 실행): p50 0.41 s, p95 0.58 s, 최대 0.97 s.
- 요청 4개를 동시에 보내면 p50 약 1.6 s다(Ollama 대기열).
- 콜드 로드는 여기서 재지 않았다. 계약 10.1의 13~58 s라면 라우터 시간 제한에 걸려 규칙으로 대체된다.

결정:

- route는 LLM 라우터를 쓴다(3안, "LLM이 판단"). 규칙을 본 적 없는 사람이 쓴 external에서 LLM만이 가장 좋았다(96.2%, 혼합 93.7%, 규칙 79.7%).
- dev에서 혼합이 앞선 것은 dev가 규칙을 맞춘 세트이기 때문이다.
- stuck은 규칙 막힘 표현 + answer_request를 쓴다. dev에서 골랐다(99.2% vs 94.2%).
- 규칙은 대체값(라우터 실패·꺼짐)과 이력 계산에 남긴다.
- 운영 계약은 `AI_WORKFLOW_CONTRACT.md` 6.3 결정성, 7.5 `router`, 7.8 라우터 행이다.

한계:

- external도 모델이 지은 문장이다(Codex + Claude). qwen3.5:4b가 다른 LLM이 쓴 글을 분류한 결과다. 실제 학생 입력의 정확도는 측정 안 함.
- 동시 요청이 많으면 라우터가 Ollama 대기열에서 기다려 `rules_fallback`이 늘어난다. 로그의 `router=rules_fallback`을 지켜본다.
- `temperature 0`·`seed 0`이어도 GPU에서는 비트 단위로 같은 결과를 보장하지 않는다.
