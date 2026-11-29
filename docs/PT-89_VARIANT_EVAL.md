# PT-89 ① 출제 검증: PT-84 변형 문항 전/후 평가

> **판정 방식: Codex CLI 자동 판정(읽기 전용, 블라인드). 사람 판정이 아니다.** 원래 계획(맹동영 사람 판정 30문항)은 2026-11-29 PM 결정으로 Codex 자동 판정으로 바뀌었다.

- 측정일: 2026-11-29 (KST). 기준 `develop`: `aa797fd`.
- 대상: [PT-84](https://gad03302.atlassian.net/browse/PT-84) `generate_question_variant` ([서비스](../tutipal_ai/app/services/question_variant_service.py), [인계](PT-84_HANDOFF.md)).
- 도구: [`eval/variant_generate.py`](../tutipal_ai/training/eval/variant_generate.py)(생성), [`eval/variant_eval.py`](../tutipal_ai/training/eval/variant_eval.py)(블라인드 목록·Codex 판정·집계), 테스트 [`tests/test_variant_eval.py`](../tutipal_ai/training/tests/test_variant_eval.py).
- 원자료(생성 결과 JSONL, Codex 원문, 결과 CSV)는 저장소 밖 `C:\Users\junse\tutipal_datasets\derived\variant_eval_20261129\`에 있다. 이 문서에는 요약만 둔다.

## 1. 결론

**운영 기본 생성 모델 `qwen3.5:4b`로는 전·후 모두 판정 통과 0/30이다.** 전/후 비교로 검증 파이프라인의 효과를 말할 수 있는 상태가 아니다. 먼저 생성 단계가 문항을 만들어 내지 못한다.

- 생각 모드를 끄면(think=false) 모델이 생성 지시 대신 입력 JSON(`{"original": ..., "retry_feedback": []}`)을 거의 그대로 되돌려 형식 오류가 난다. 후(검증 파이프라인)는 30문항 모두 3회 시도 후 `failed`다.
- 측정 당시 운영 경로 그대로(think 미지정 = 이 모델의 기본값 켜짐)는 생각이 길어져 컨텍스트 4096 토큰을 다 써 버리고 본문이 비어 형식 오류·시간 초과가 난다(3절).
- 전(검증 없이 1회 생성)에서 형식을 통과한 12문항도 Codex가 모두 실패로 판정했다. 주된 사유는 원본을 표현만 바꾼 `NO_REAL_CHANGE`(10/12)다.
- 검증 파이프라인 자체는 이 불량 문항들을 내보내지 않았다(후 생성 성공 0건). 즉 "잘못된 변형을 학생에게 보이지 않는다"는 면에서는 동작했지만, 쓸 만한 변형을 만들지 못한다.

다음 행동(제안, 결정은 PM): PT-84 생성 프롬프트·모델 옵션을 `qwen3.5:4b`에 맞게 손보거나(예: 생각 모드 끄고 입력 데이터와 출력 형식을 더 분명히 구분) 다른 생성 모델로 같은 평가를 다시 돌린다. 도구는 `--model`만 바꿔 그대로 다시 쓸 수 있다.

## 2. 방법

### 원본 30문항

[`eval/variant_originals.jsonl`](../tutipal_ai/training/eval/variant_originals.jsonl)에 고정했다. sha256 `068b65cf5bc5d21c6054fce2976160ecaf41c7645ac4617e876abc4f573864df`. 봉인 세트(`tutipal_sealed`, `sealed_*`)는 쓰지도 열지도 않았다.

| 유형 | 수 | 출처 | 과목 |
| --- | --- | --- | --- |
| 객관식(CHOICE) | 2 | 저장소 테스트 `tests/test_question_variant.py`의 예시 문항 | 수학 1, 코딩 1 |
| 객관식(CHOICE) | 8 | **작성**(이 평가를 위해 직접 작성, `source: 작성`) | 코딩 6, 과학 1, 한국사 1 |
| 주관식(TEXT) | 20 | 개발 채점 세트 `eval/grading_set.jsonl`의 문제 20개(question·model_answer) | 코딩 6, 수학 4, 과학 3, 영어 3, 한국사 2, 사회 2 |

코딩 13/30으로 가장 많다.

### 전/후 정의

| 구분 | 정의 |
| --- | --- |
| 전 | 서비스와 같은 생성 프롬프트(`GENERATE_SYSTEM`, `retry_feedback` 없음)로 **1회** 생성하고 응답 스키마(`VariantQuestion`) 파싱만 한다. 형식·중복 검사와 모델 검증은 하지 않는다. 파싱 실패는 생성 실패 |
| 후 | `generate_question_variant` 그대로(형식 → 중복·원문 복사 → 독립 모델 검증, 최대 3회, 120초). `failed`는 생성 실패로 기록 |

판정 통과율의 분모는 둘 다 30문항이다(생성 실패는 통과 아님). 생성된 문항만 놓고 본 통과율도 따로 적었다.

### 모델·설정

- 생성: 로컬 Ollama 0.40.18, `qwen3.5:4b`(Q4_K_M, 사용자 결정상 채팅 모델). 저장소 예시 설정의 기본값은 `gemma4-ally:latest`·`gemma3:4b`로 다르다.
- `MODEL_PROVIDER=ollama`, `127.0.0.1:11434`, OpenAI 대체 없음. 다른 Ollama 모델은 올리지 않았고 끝나면 `ollama stop`.
- 고정 옵션: `temperature=1.0`(이 모델 Modelfile 기본값을 명시), `seed=0`. 제품 코드는 바꾸지 않고 평가 프로세스에서만 Ollama 요청 본문에 덧붙였다(`eval/variant_request.py`의 `patch_chat_body`).
- 본 측정은 `think=false`(평가 프로세스에서만 지정). 측정 당시 운영 경로(think 미지정)는 3절 참고 측정.
- **현재 운영 경로(2026-11-30 기준)**: PR #110 병합 뒤 `ollama_client`는 채점이 아닌 호출(변형 생성 포함)에 `think=settings.think`(`MODEL_THINK`, 기본 false)를 항상 명시해 보낸다. 그래서 지금 운영 기본값은 본 측정과 같은 think=false이고, 아래 "think 미지정" 참고 측정은 측정 당시(develop `aa797fd`) 운영 경로의 기록이다.
- 판정: Codex CLI 0.167.0-alpha.3.2, 기본 모델 설정, `exec -s read-only --ephemeral`, 빈 임시 폴더에서 문항마다 1회.

### Codex 판정

- 전·후 생성 성공 결과를 (원본, 변형) 내용 단위로 모아 고정 시드(20261129)로 섞고 `J001`…로 다시 이름 붙였다. 판정 프롬프트에는 원본과 변형 문항만 들어가며 전/후, 원본 id, 시도 횟수는 넣지 않는다(블라인드). 글자까지 같은 변형은 한 번만 판정한다.
- 기준: 정답 정확성(`WRONG_ANSWER`), 같은 개념 유지(`CONCEPT_CHANGED`), 원본과 실질적 차이(`NO_REAL_CHANGE`, 숫자만 바꾼 수준은 경고 `NUMBERS_ONLY`), 명확성·풀이 가능성(`UNCLEAR`), 객관식 정답 하나(`MULTIPLE_CORRECT`), 해설 정확성(`BAD_EXPLANATION`).
- 출력 한 줄 `RESULT: PASS|FAIL | ...`를 파싱해 CSV로 저장했다. 형식이 맞지 않으면 한 번 다시 판정한다(이번에는 0건). 그래도 남으면 미판정이며 집계를 거부한다(5절).

## 3. 결과

### 본 측정: think=false, 30문항 × 2

| 지표 | 전(검증 없이 1회 생성) | 후(검증 파이프라인) |
| --- | --- | --- |
| 판정 통과율(30문항, 생성 실패 포함) | 0/30 = 0.0% (95% CI 0.0–11.4%) | 0/30 = 0.0% (95% CI 0.0–11.4%) |
| 생성된 문항 중 통과율 | 0/12 = 0.0% (CI 0.0–24.3%) | 0/0 (생성 성공 없음) |
| 객관식 통과율 | 0/10 (CI 0.0–27.8%) | 0/10 (CI 0.0–27.8%) |
| 주관식 통과율 | 0/20 (CI 0.0–16.1%) | 0/20 (CI 0.0–16.1%) |
| 생성 실패율 | 18/30 = 60.0% (CI 42.3–75.4%) | **30/30 = 100.0% (CI 88.6–100.0%)** |
| 평균 생성 시도 | 1.00 | 3.00 |
| 평균 모델 호출(생성+검증) | 1.00 | 3.60 |
| 지연 평균 / 중앙값(초) | 3.8 / 2.1 | 8.9 / 7.1 |

CI는 윌슨 95% 구간이다. 짝 비교(같은 원본)는 30쌍 모두 둘 다 실패라 McNemar 검정을 할 수 없다.

#### 실패 사유

| 구분 | 전 | 후 |
| --- | --- | --- |
| 생성 실패 코드(마지막 시도 기준) | `invalid_format` 18 | `invalid_format` 23, `no_material_difference` 3, `same_question` 2, `answer_explanation_mismatch` 2, `concept_mismatch` 2 (한 문항에 둘 이상 가능) |
| Codex 실패 사유(12문항, 문항당 복수) | `NO_REAL_CHANGE` 10, `BAD_EXPLANATION` 4, `WRONG_ANSWER` 2, `CONCEPT_CHANGED` 1, `MULTIPLE_CORRECT` 1 | 판정 대상 없음 |
| 경고 `NUMBERS_ONLY` | 0 | 0 |

전의 형식 실패 18건을 원문으로 나누면 입력 봉투(`original`, `retry_feedback`)를 그대로 되돌린 응답 13, 필드가 틀리거나 남는 응답(객관식에 `modelAnswer`, 문자열 `answerIndex`, `explanation` 누락 등) 4, 끝이 잘린 JSON 1이다.

Codex 판정 예(요약): 원본 질문을 표현만 바꾼 문항, 원본과 문항·보기가 같은 문항, "훈민정음 창제 왕" 문항을 "태조의 왕릉" 문항으로 바꾸고 보기에 정답이 없는 문항, 해설에 오기·잘못된 용어가 든 문항.

### 참고: 측정 당시 운영 경로 그대로(think 미지정)

> 측정 시점(2026-11-29, develop `aa797fd`)의 운영 경로는 think를 보내지 않았다. PR #110 병합 뒤 운영 경로는 `think=MODEL_THINK`(기본 false)를 명시해 보내므로 이 절은 지금의 운영 기본값이 아니다. 지금은 `MODEL_THINK=true`로 켰을 때에 해당한다.

제품 요청 본문을 그대로 두고(think를 보내지 않음, 이 모델 기본값은 생각 켜짐) 원본 6개(c01·c02·c03·t01·t02·t03)만 측정했다. 같은 고정 옵션(`temperature=1.0`, `seed=0`)이다. 한 문항에 약 3분이 걸려 30문항 전체는 돌리지 않았다.

| 지표 | 전 | 후 |
| --- | --- | --- |
| 판정 통과율 | 0/6 (95% CI 0.0–39.0%) | 0/6 (95% CI 0.0–39.0%) |
| 생성 실패 | 5/6 `invalid_format`(본문이 빔) | **6/6 `model_unavailable`**(120초 한도) |
| Codex 판정 | 생성된 1문항(t02) `NO_REAL_CHANGE` | 판정 대상 없음 |
| 지연 평균(초) | 52.5 | 120.0 |

원인 확인(c01, 같은 프롬프트를 Ollama에 직접 보냄): 프롬프트 329토큰 + 생각 3,767토큰으로 컨텍스트 4,096을 다 써 `done_reason=length`, 본문(content)이 비었다. 한 번 생성에 약 46–60초라 후의 120초 한도 안에 생성+검증을 끝내지 못한다. 측정 당시 운영 경로로 이 모델을 쓰면 변형 요청은 대부분 `model_unavailable`로 끝날 것으로 봤다(6/6, 표본 작음). 지금은 `MODEL_THINK=true`일 때 같은 위험이 있다.

## 4. 한계

- **Codex 자동 판정이며 사람 판정이 아니다.** 판정 기준을 프롬프트로 주었지만 사람 검수와 결과가 다를 수 있다.
- 판정 모델과 검증 모델이 둘 다 LLM이라 비슷한 편향(같은 계열 모델 편향)이 있을 수 있다.
- 30문항은 작다. 0/30이어도 95% 상한이 11.4%다. 이번 결론(생성 단계가 먼저 막힘)은 실패 원인이 한쪽으로 몰려 있어 표본 크기와 무관하게 분명하지만, 개선 후 비교에서는 CI를 같이 봐야 한다.
- 원본 일부(객관식 8)는 이 평가를 위해 작성했다(`source: 작성`). 주관식 20은 개발 채점 세트에서 가져와 다른 평가에도 쓰인 문항이다.
- `seed`를 고정했지만 전과 후의 첫 시도가 같지 않았다. 예: c03·t13·t16은 전에서 형식을 통과했지만 후에서는 세 번 모두 형식 오류였다(모델 호출 3회 = 검증까지 가지 못함). 같은 요청이라도 Ollama GPU 실행이 완전히 결정적이지 않은 것으로 보며, 같은 명령을 다시 돌려도 결과가 조금 다를 수 있다.
- 본 측정은 생각 모드를 끈 설정이라 운영 기본(생각 켜짐)과 다르다. 운영 그대로는 일부 문항만 참고로 측정했다.

## 5. 다시 돌리는 법

```powershell
cd tutipal_ai/training
# 생성(추론 서버 의존성이 있는 tutipal_ai/.venv). 시작 전 여유 RAM 3GB 이상 확인
../.venv/Scripts/python.exe -m eval.variant_generate --out-dir <저장소 밖 폴더> --model qwen3.5:4b --think false --temperature 1.0 --seed 0
# 블라인드 목록 → Codex 판정 → 집계(평가 도구 .venv)
.venv/Scripts/python.exe -m eval.variant_eval prep   --out-dir <폴더>
.venv/Scripts/python.exe -m eval.variant_eval judge  --out-dir <폴더> --codex <codex.exe>
.venv/Scripts/python.exe -m eval.variant_eval report --out-dir <폴더>
ollama stop qwen3.5:4b
```

`--out-dir`가 git 작업 트리 안이면 아무것도 쓰지 않고 종료 코드 2로 끝난다. 중단돼도 같은 폴더로 다시 실행하면 끝난 문항은 건너뛴다.

### 결과가 섞이지 않게 하는 장치

종료 코드는 0 정상, 1 판정이 덜 끝남(`judge`), 2 입력·상태 오류다.

- **생성 실행 지문**: `variant_generate`는 첫 실행 때 출력 폴더에 `run.json`(모델, Ollama 주소 `--base-url`, `temperature`·`seed`, `--think` 값과 요청에 실제로 실리는 think (`default`면 서비스 설정 `MODEL_THINK`), 원본 파일 sha256, 생성·검증 프롬프트 해시, 생성 경로 코드 해시)을 남긴다. 코드 해시에는 요청 본문을 바꾸는 `eval/variant_request.py`가 들어가고, 집계·판정 코드 `eval/variant_eval.py`는 빠진다. 그래서 집계 코드만 고쳐서는 생성 재개가 막히지 않는다. 같은 폴더로 다시 실행할 때 하나라도 다르면 모델을 부르지 않고 종료 2다. 다른 조건은 새 `--out-dir`에 돌린다. `--ids`·`--limit`는 지문에 넣지 않아 부분 실행을 이어 붙일 수 있다.
- **단일 실행 잠금**: 같은 출력 폴더를 쓰는 모든 단계(`variant_generate`, `prep`, `judge`, `report`)는 잠금 파일 `variant_eval.lock`(원자적 생성, 명령·PID·시작 시각 기록) 안에서 실행한다. `variant_generate`는 지문 확인·기록과 결과 추가를 모두 잠금 안에서 한다. 이미 잠금이 있으면 종료 2다. 정상 종료와 예외 모두 잠금을 지운다. 프로세스가 강제 종료돼 잠금이 남았으면, 적힌 PID가 더 이상 없는지 확인하고 파일을 지운 뒤 다시 실행한다. 결과를 쓸 때 같은 `(id, arm)`이 이미 있으면 덧붙이지 않는다.
- **판정 묶음**: `judge`는 `codex_raw/<blind_id>.txt` 옆에 그 문항(원본+변형) 내용의 sha256을 `<blind_id>.sha256`으로 쓴다. 다시 실행하면 해시가 지금 목록과 같은 판정만 재사용하고, 해시가 맞지 않거나 해시 기록이 없는 원문이 있으면 종료 2다. `prep`·`judge`는 새 형식 표지 `judge_format.json`을 남긴다. 새 형식 흔적(`run.json`, `judge_format.json`, `.sha256`)이 있는 폴더에서 해시 없는(또는 다른) 원문은 해시 유실로 보고 `report`도 `--allow-missing`과 상관없이 종료 2다. `prep`은 판정이 이미 있는 폴더에서 목록(`blind_id`→내용 해시)이 바뀌면(생성 결과 변경, `--shuffle-seed` 변경 등) 덮어쓰지 않고 종료 2다.
- **판정 누락**: `judge`는 판정이 없거나 형식이 맞지 않는 문항이 재시도 뒤에도 남으면 그 목록을 출력하고 종료 1이다. `report`는 미판정이 하나라도 있으면 집계하지 않고 종료 2다. `--allow-missing`을 주면 미판정을 `unjudged`로 따로 적고 통과율 분모(전체·생성된 문항 중·유형별·짝 비교)에서 뺀다. 생성 실패율의 분모는 판정과 무관해 그대로 전체다. `report`는 판정 목록이 생성 결과·원본과 맞지 않으면(`prep` 뒤에 바뀜) `--allow-missing`과 상관없이 종료 2다.

**옛 폴더 호환(2026-11-29 측정분)**: 위 장치 전에 만든 폴더에는 `run.json`과 `.sha256`이 없다. `report`는 새 형식 흔적(`run.json`, `judge_format.json`, `.sha256`)이 하나도 없을 때만 옛 방식대로 `blind_id`로 판정을 묶어 집계하고, 경고를 출력하며 `summary.json`에 `judge_binding: legacy_blind_id`를 남긴다(새 폴더는 `content_sha256`). 이때도 판정 목록·정답 키·생성 결과·원본이 서로 맞는지는 검사한다. `judge`와 `variant_generate`는 옛 폴더에 이어 쓰지 않는다(종료 2). 옛 폴더에서 같은 목록으로 `prep`을 다시 해도 표지를 남기지 않아 옛 방식 집계가 유지된다. 다시 판정하려면 새 폴더에 `generations.jsonl`만 복사해 `prep`부터 돌린다. 2026-11-30에 위 두 폴더를 복사해 새 규칙으로 `report`만 다시 돌린 결과, 3절의 숫자와 `results.csv`가 그대로였다(원본 폴더는 바꾸지 않음).
