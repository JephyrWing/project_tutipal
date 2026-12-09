# PT-85 Agent 도구 루프: 검색 판단 오프라인 실험

2026-12-09. 정석 LangGraph 루프(`agent ⇄ tools`)를 넣기 전에, 로컬 모델이 "다시 검색할지(search), 지금 답할지(answer)"를 믿고 맡길 만큼 판단하는지 쟀다. 그래프는 아직 바꾸지 않았다.

## 1. 무엇을 판단하나

- Spring은 학생 질문으로 수업 자료를 먼저 한 번 검색해 최대 5개를 붙여 FastAPI를 부른다.
- 그다음 할 행동은 둘 중 하나다.
  - `search`: Spring에 새 검색어로 다시 검색을 요청한다(기존 `need_search`, 최대 2회).
  - `answer`: 바로 답한다.
- 판단 대상이 아닌 것:
  - 변형 요청은 Spring이 정한다(`variantSource`).
  - personal 턴은 검색이 없다.
- 지금 규칙(`search_gate.need_search`)은 붙은 자료가 0개일 때만 검색한다. 자료가 다른 주제이거나 부족해도 그대로 답한다.

## 2. 평가 세트 (`tutipal_ai/tests/data/agent_action/`)

모두 지어낸 문장이고, 실제 학생 대화는 쓰지 않았다. 라벨 기준은 `GUIDE.md`에 있다.

| 범주 | 뜻 | 정답 행동 |
| --- | --- | --- |
| none_needed | 자료 없음, 수업 내용 질문 | search |
| none_chat | 자료 없음, 자료가 필요 없는 말(감사·사용법·다시 설명 요청 등) | answer |
| covered | 자료가 질문 내용을 직접 담음 | answer |
| off_topic | 자료가 다른 주제·단원 | search |
| partial | 같은 단원이지만 묻는 그 내용이 없음 | search |
| covered_chat | 자료는 있지만 자료가 필요 없는 말 | answer |

| 세트 | 행 | 작성자 | 쓰임 |
| --- | --- | --- | --- |
| dev | 120 (범주당 20) | 별도 Claude 에이전트 | 프롬프트 조정 |
| test | 80 | 같은 에이전트 | 1회 측정 |
| external | 80 | Codex 40 + 또 다른 Claude 에이전트 40. 둘 다 라벨 가이드만 봄 | 1회 측정 |

각 세트의 약 4분의 1은 이미 한 번 재검색한 상태(round 1)다.

## 3. 결과 (qwen3.5:4b, JSON 스키마, think=false, temperature 0, seed 0, num_ctx 8192)

실행: `python tests/data/agent_action/eval_action.py {dev|test|external}` (`tutipal_ai/`에서)

| 세트 | 지금 규칙 | LLM v2 | LLM 잘못 검색 / 검색 놓침 |
| --- | --- | --- | --- |
| dev | 50.0% (60/120) | 93.3% (112/120) | 4 / 4 |
| test (1회) | 50.0% (40/80) | **95.0% (76/80)** | 3 / 1 |
| external (1회) | 50.0% (40/80) | **93.8% (75/80)** | 2 / 3 |

범주별 맞힌 수 (LLM v2):

| 세트 | none_needed | none_chat | covered | off_topic | partial | covered_chat |
| --- | --- | --- | --- | --- | --- | --- |
| test | 14/14 | 12/14 | 12/13 | 13/13 | 12/13 | 13/13 |
| external | 13/14 | 12/13 | 13/14 | 14/14 | 11/13 | 12/12 |

- 무효 출력: 모든 실행에서 0건.
- 검색어: 모델이 search를 고른 경우 검색어가 질문 원문이나 이전 검색어와 같았던 건수.
  - dev 60건 중 1
  - test 42건 중 0
  - external 40건 중 2
- 지연:
  - test를 한 번에 1건씩 보냈을 때 p50 0.47초, p95 0.66초, 최대 1.16초.
  - 4건 동시 실행에서는 p50 약 1.9초(대기 포함).
- 규칙이 정확히 50%인 이유: 자료 없음 범주와 자료가 답을 담은 범주는 맞히고, off_topic·partial·none_chat은 모두 틀린다.

## 4. 프롬프트 조정 (dev만 봄)

- **v1**: dev 90.8% (109/120).
  - 틀린 11건 중 10건이 off_topic·partial을 answer로 고른 경우였다. 자료에 없는데도 모델이 자기 지식으로 답하려 했다.
- **v2**:
  - "네가 답을 알고 있는지는 상관없다. 수업 내용 질문은 자료에 근거가 직접 있을 때만 answer"를 넣었다.
  - "다른 방식(쉽게·그림·예시)으로 다시 설명해 달라는 요청은 answer"를 넣었다.
  - dev 93.3%. 잘못 검색과 검색 놓침이 4건씩으로 한쪽에 쏠리지 않아 여기서 멈췄다.
- 처음 대략 잰 값(Ollama 기본 도구 호출, 다듬지 않은 프롬프트, dev 40문장):
  - 자료가 없을 때 검색을 부른 건 12/40뿐이었다.
  - 한 단계에 약 3.8초였다.
  - 그래서 행동 결정은 기본 도구 호출이 아니라 JSON 스키마로 받는다.

## 5. 한계

- external도 모델이 쓴 문장이라, 실제 학생 질문과 실제 검색 결과에서의 정확도는 측정하지 않았다.
- 자료는 짧게 지어낸 발췌다. 실제 Spring 재정렬 결과는 더 길고, 섞여 있을 수 있다.
- 검색어가 실제로 더 나은 자료를 찾아오는지는 측정하지 않았다. Spring 검색과 이어 붙여야 잴 수 있다.

## 6. 다음 단계 (제안, 아직 구현 안 함)

```
START → classify → router → agent(LLM: search | answer)
                               ├ search → tools(material_search: Spring에 검색 요청, 결과를 받아) → agent   (최대 2회)
                               └ answer → hint → compose → END
```

- 검색은 지금처럼 Spring이 한다(`need_search` 왕복). 노트북 AI 노드와 EC2 Spring 구조는 바꾸지 않는다.
- 최대 2회, 마감 시간, 허용 도구는 코드가 강제한다. LLM이 실패하면 지금 규칙으로 돌아간다.
- 계약 3절, 7.5, 7.8을 고친다. 바뀌는 것은 need_search 조건, 검색어를 만드는 방법, meta 필드다.
