# 복습 연결 추천 평가 (평가 먼저 단계)

- 지시: PM 전설민, 2026-11-29. 설계 초안 "복습 연결 추천"의 **평가 먼저** 단계. 운영 코드(`tutipal_back/src/main`, `tutipal_ai/app`, `tutipal_front`)는 바꾸지 않았다.
- 코드: `tutipal_ai/training/eval/review_rec/` (하네스), 테스트 `tutipal_ai/training/tests/test_review_rec.py`.
- 데이터(저장소 밖, JSONL 정본): `C:\Users\junse\tutipal_datasets\derived\review_rec_20261129\` — `MANIFEST.json`에 파일별 sha256, `sealed.sha256`에 봉인 파일 해시.
- 이 문서의 1~6절은 **봉인 측정 전에 커밋한 사전 등록**이다. 7절 이후는 봉인 1회 측정 뒤에 덧붙인다.

## 1. 무엇을 재는가

출발점 = 학생의 복습 기록 하나(화면 요약 ≤500자, `review_items.summary`). 후보 = 그 학생의 오답 문항(`quizzes.question`, 본인 `quiz_answers.correct = false`) + 그 수업의 자료 조각(`material_chunks`, char800-v1). 출발점마다 상위 3개를 추천하고, 정답 집합(이어서 볼 만한 것 1~4개)과 비교한다.

| 신호 | 정의 |
| --- | --- |
| E 임베딩 | 요약과 후보의 bge-m3(1024) 코사인. 풀 전체 순위 |
| B BM25 | 문자 2-gram BM25(k1 1.2, b 0.75, `RagEvalBm25`와 같은 토큰). 통계는 그 출발점의 허용 후보 풀 안에서만. 0점 제외 |
| G 그래프 | DB 사실 관계만(LLM 개체 추출 없음). 출발 개념 → 1홉: 그 개념이 달린 내 오답 문항(개념마다 가중치), 2홉: 개념 이름이 본문에 나오는 조각(가중치 × 0.5). 0점 제외 |
| RRF | 고른 신호마다 상위 20개를 RRF(k=60)로 합침 |
| R 리랭커 | RRF 상위 10개를 기존 FastAPI `/v1/rerank`(모델 a `mmarco-a-1427fd6`, `RERANK_MAX_LENGTH=256`, CPU)로 다시 줄 세움. 2초 안에 못 받으면 RRF 순서 그대로 |
| 상위 3 | 앞에서 3개, 가능하면 문항 ≥1·자료 ≥1이 되게 마지막 자리를 다른 종류의 최상위 후보로 바꿈(모든 행에 같은 규칙) |
| 권한 | 본인 오답 · 참여 수업만. 채점 전(`correct = null`)·맞힌 문항·남의 오답·다른 수업 조각은 후보가 아니다 |

**그래프 출발 개념(G) 두 해석.** 설계 초안 문구 "복습 기록→수업→내 오답 문항→개념 태그"를 그대로 읽으면 출발점 글과 무관하게 학생 단위로 같은 점수가 나온다(`all`: 개념 가중치 = 그 개념이 달린 내 오답 수). 그래서 `mention`(요약에 이 수업 개념 이름이 그대로 나오면 그 개념에서 출발, 하나도 없으면 `all`)도 만들어 dev에서 비교했다(4절). 둘 다 DB 사실 + 문자열 일치만 쓴다.

**지표**

- Hit@3: 상위 3개에 정답이 하나라도 있는 출발점 비율. Precision@3: 상위 3개 중 정답 수 ÷ 3. 정답이 빈 출발점은 두 지표에서 뺀다(개수는 결과에 적음).
- 다른 개념 추천 비율: 추천 중 정답의 개념과 하나도 겹치지 않는 것의 비율. 문항의 개념 = 태그(`quiz_concepts`), 조각의 개념 = 이 수업 개념 이름이 본문에 나오는 것. 정답 개념이 비어 있는 출발점은 뺀다.
- 누출: 출발점마다 원자료(answers·students·세션)에서 **하네스 후보 풀 코드와 따로** 다시 계산한 허용 집합 밖의 후보가 신호별 목록(E·B·G 전체, RRF, 리랭커 입력, 최종 3)에 하나라도 있으면 1건. 0건이어야 한다.

## 2. 데이터 (저장소 밖, AI 작성 · Codex 라벨)

| 파일 | 내용 |
| --- | --- |
| `chunks.jsonl` | `tutipal_back/src/ragEval/resources/rag-eval/corpus` session-a(5문서)·session-b(5문서)를 char800-v1로 조각낸 95개(a 53, b 42). Java `Chunker.split(text, 800, 100)`을 파이썬으로 옮겼고(`chunker.py`, PDF는 pypdf), **95개 모두 ragEval 임베딩 캐시의 sha256(조각 글)과 일치**함을 확인했다(`build chunks --verify-cache`) |
| `authored/concepts.jsonl` | 수업당 개념 12개(24개). 이름은 코퍼스 본문에 그대로 나오는 말로 골랐고, 두 수업에 같은 이름 "교착 상태"를 다른 개념 ID로 둬서 누출 검사에 쓴다 |
| `authored/quizzes.jsonl` | 수업당 15문항(객관식 8·주관식 7 / 객관식 8·주관식 7), 문항당 개념 1~2개, 행마다 코퍼스 출처(문서·절) |
| `authored/students.jsonl`, `answers.jsonl` | 가상 학생 10명(수업별 5명). 오답 3~6개(합 46), 채점 전 답 4개, 안 낸 문항 2개 |
| `authored/records.jsonl` | 학생마다 화면 요약 6개 = 출발점 60개. 그중 10개는 **비슷하지만 다른 주제** 함정(while 반복문 이진 탐색 vs 모니터 while 재검사, 준비 큐 vs 페이지 큐, 재귀 호출 스택 vs 프로세스 스택, for/while 순차·이진 탐색, 프로토콜 스택, 소켓 while 루프 등) |
| `anchors_{dev,sealed}.jsonl` | 출발점 + 정답(그 학생 후보 풀 안에서 1~4개). 정답 개수 분포: 0개 1 · 1개 10 · 2개 23 · 3개 18 · 4개 8 |
| `authored/pairs.jsonl`, `pairs_{dev,sealed}.jsonl` | PT-53 묶음 판정용 요약 쌍 100개(같은 학습 50 / 비슷하지만 다른 학습 50) |

- **작성자 = AI(Claude).** 문항·개념·학생·화면 요약·요약 쌍 모두 AI가 썼다. 실제 학생 데이터가 아니다.
- **라벨 = Codex 초안, 사람 확인 전.** Codex CLI(`exec -s read-only`, stdin `/dev/null`)에 학생별 출발점 6개와 그 학생 후보 풀 전체를 주고, 기준(같은 개념·같은 학습 맥락, 단어 겹침만으로는 정답 아님, 다른 뜻의 같은 단어 구별, 정밀도 우선)을 프롬프트에 적어 판정시켰다. 모든 행에 `label_status: "Codex 초안, 사람 확인 전"`. 프롬프트·원답은 데이터 폴더 `labels/`.
- PT-53 쌍도 Codex가 같은 방식으로 라벨했다. Codex 라벨과 작성 의도가 100/100 일치했다(쌍을 일부러 뚜렷하게 썼다는 뜻이기도 하다 — 한계 9절).
- 빈 정답 1개: 세션 b 학생이 운영체제 식사하는 철학자 화면을 본 출발점(`R-SB3-6`). Codex가 "이 수업 후보에 이어 볼 것 없음"으로 판정. Hit/Precision 분모에서 빠진다(봉인 세트).

**분리(누수 방지, 학생 단위).** 학생 하나의 출발점 6개는 한쪽에만 들어간다. 학생 단위라 20/40으로 정확히 나눌 수 없어 **dev 18(학생 3명: SA1, SA4, SB4) / 봉인 42(학생 7명)**으로 했다(층 = 수업, seed `review-rec-20261129`, 해시 순서). 요약 쌍은 요약 문장(A든 B든)을 하나라도 같이 쓰는 쌍을 한 그룹으로 묶어 **dev 40 / 봉인 60**(dev와 봉인이 공유하는 요약 문장 0개 확인). 봉인 해시(분리 때 동결, `sealed.sha256`):

```
6bfc45b81420a87d58f5a905c37d81f1f16709ac8bddd65f341d112ac57a595c  anchors_sealed.jsonl
f29100ea44c43e31d183c1b434fcacb6ca6f39b6712e50d061d83dcc26a75dea  pairs_sealed.jsonl
```

봉인 측정이 읽는 입력 전부(원자료 6개, `chunks.jsonl`, 봉인 2개, PT-53 맞춤에 쓰는 `pairs_dev.jsonl`, 임베딩 캐시)의 해시는 사전 등록 전에 `run freeze-inputs`로 `sealed_inputs.sha256`에 동결했다. 이 파일의 sha256 = `ecfe8de6ac29933fba3ad141e434d32e700c1f7423269e8b532bcb7b9833410f`. 봉인 측정은 두 해시 파일이 모두 맞아야 돈다.

## 3. 실행

`tutipal_ai/training`에서(이 폴더의 `.venv`, `requirements.txt`; 하네스 자체는 표준 라이브러리 + pypdf만 씀):

```powershell
$D = "C:\Users\junse\tutipal_datasets\derived\review_rec_20261129"
.\.venv\Scripts\python.exe -m eval.review_rec.build chunks --data $D --corpus ..\..\tutipal_back\src\ragEval\resources\rag-eval\corpus --verify-cache <ragEval embeddings.jsonl>
.\.venv\Scripts\python.exe -m eval.review_rec.build prompts --data $D     # Codex 라벨 프롬프트 -> $D\labels
.\.venv\Scripts\python.exe -m eval.review_rec.build collect --data $D     # $D\labels\codex_*.json -> anchors_all / pairs_all
.\.venv\Scripts\python.exe -m eval.review_rec.build split   --data $D     # dev/봉인 분리, MANIFEST, sealed.sha256 (봉인이 있으면 거부)
.\.venv\Scripts\python.exe -m eval.review_rec.run embed --data $D         # 로컬 Ollama bge-m3, 캐시. 끝나면 ollama stop bge-m3
# 리랭커: 기존 FastAPI(tutipal_ai/app, PT-110 venv) RERANK_ENABLED=true RERANK_MODEL_DIR=<mmarco-a-1427fd6> RERANK_MAX_LENGTH=256
$env:AI_INTERNAL_KEY = "<로컬 키>"
.\.venv\Scripts\python.exe -m eval.review_rec.run rec  --data $D --split dev --rerank-url http://127.0.0.1:8765
.\.venv\Scripts\python.exe -m eval.review_rec.run pt53 --data $D --split dev
.\.venv\Scripts\python.exe -m eval.review_rec.run freeze-inputs --data $D   # 봉인 측정 입력 해시 동결(사전 등록 전, 1회)
.\.venv\Scripts\python.exe -m eval.review_rec.run rec  --data $D --split sealed --rerank-url http://127.0.0.1:8765 --confirm-sealed
.\.venv\Scripts\python.exe -m eval.review_rec.run pt53 --data $D --split sealed --confirm-sealed
```

- 봉인은 `sealed.sha256`·`sealed_inputs.sha256`이 맞고, 결과 파일(`results/*_sealed.json`)과 시작 표식(`results/.<task>_sealed.started`, 계산 전에 배타 생성)이 없을 때만 돈다(1회). 추천 봉인은 `--rerank-url` 없이는 돌지 않는다(R 행 누락 방지). 봉인에서는 `--graph-mode`·`--e-min-sim`·`--suffix`(dev 탐색용)를 쓸 수 없다. 표식·결과를 지우면 로컬에서는 우회할 수 있으므로, 실제 봉인 시작 시각과 결과 파일 해시를 7절에 남긴다.
- 리랭커 응답은 길이 n의 유한한 숫자 목록만 받는다(아니면 실패 = RRF 순서). 신호 하나짜리 행(E, B, G)은 자르지 않은 전체 순위를 쓰고, 둘 이상을 합칠 때만 각 상위 20개를 RRF에 넣는다. 참고 행 R은 리랭커에 넣는 풀 전체도 누출 검사한다.
- 순서: 임베딩 → `ollama stop bge-m3` → 리랭커(FastAPI). 동시에 돌리지 않는다. 끝나면 FastAPI 종료.
- 참고 행 R(풀 전체를 리랭커만으로 줄 세움, 32개씩 2회 호출)은 2초 안에 끝나지 않아 서버에 일이 밀리고 다음 호출까지 늦춘다(첫 dev 실행에서 확인: E+B+G+R 리랭커 성공 2/18). 그래서 **다른 행을 모두 잰 뒤 따로, 30초 예산으로** 돈다. 운영 예산(2초)으로 재는 것은 R이 붙은 다른 행들이다.

## 4. dev 결과 (18 출발점, 정답 있는 것 18) — 이것을 보고 5절을 정했다

최종 하네스(Codex 1차 리뷰 반영 뒤)로 다시 잰 값. 리랭커 2초 예산 72회 호출, 실패 0, p50 929ms · p95 996ms(CPU, 문서 10개). 결과 파일 `results/rec_dev_final_mention.json`, `rec_dev_final_all.json`. (리뷰 반영 전 실행 `rec_dev_rr2_*`와는 단일 신호 행·E+R의 다른 개념 비율만 조금 다르다.)

| 행 | Hit@3 (mention) | P@3 (mention) | 다른 개념 (mention) | Hit@3 (all) | P@3 (all) | 누출 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| E | 0.778 | 0.500 | 0.188 | 0.778 | 0.500 | 0 |
| E+B | 0.944 | 0.611 | 0.125 | 0.944 | 0.611 | 0 |
| E+B+G | 0.833 | 0.500 | 0.063 | 0.833 | 0.481 | 0 |
| E+B+G+R | 0.944 | 0.500 | 0.146 | 0.944 | 0.500 | 0 |
| E+G | 0.611 | 0.426 | 0.104 | 0.667 | 0.407 | 0 |
| E+R | 0.944 | 0.500 | 0.167 | 0.944 | 0.500 | 0 |
| E+B+R | 0.944 | 0.481 | 0.188 | 0.944 | 0.481 | 0 |
| E+G+R | 0.778 | 0.407 | 0.188 | 0.778 | 0.426 | 0 |
| B 단독 | 1.000 | 0.593 | 0.063 | 1.000 | 0.593 | 0 |
| G 단독 | 0.500 | 0.222 | 0.188 | 0.500 | 0.204 | 0 |
| R 단독(참고, 30초 예산) | 0.944 | 0.463 | 0.229 | 0.944 | 0.463 | 0 |

dev에서 규칙(5절)을 적용하면 B 채택, G·R 미채택. dev는 18개뿐이라 판정은 봉인으로 한다.

PT-53 dev(40쌍): 코사인 0.7 단독 정확도 0.675, dev 맞춤 코사인 임계값 0.67 → 0.700, 결합 `0.9·cos + 0.1·bm25n ≥ 0.63` → 0.700(같은 쌍을 맞힘).

## 5. 사전 등록: 고정 파라미터 (봉인 측정 전)

`run.py` 맨 위 상수와 같다. 봉인은 이 값으로 1회만 잰다.

| 항목 | 값 | 근거 |
| --- | --- | --- |
| 신호별 RRF 입력 | 상위 20 | `RagEvalBm25`와 같음(dev에서 바꾸지 않음) |
| RRF k | 60 | 설계 초안 |
| E 최소 유사도 | 없음 | dev에서 바꾸지 않음 |
| G 출발 개념 | `mention` | dev에서 `all`과 Hit 같고 E+B+G의 P@3이 0.019 높음(차이는 작다) |
| G 2홉 가중치 | 0.5 | 설계 초안 |
| 리랭커 | RRF 상위 10, 2초, 실패 시 RRF 순서 | 설계 초안 |
| 상위 3 규칙 | 문항 ≥1·자료 ≥1 가능하면 | 설계 초안 |
| PT-53 | 코사인 0.7(운영 `ReviewService.SIMILAR`) vs dev 맞춤 결합 `w·cos + (1−w)·bm25n ≥ t`(w ∈ {0.5..0.9}, t ∈ 0.40..0.90, 동점이면 w 큰 것, t 작은 것). 참고로 dev 맞춤 코사인 임계값도 같이 보고 | bm25n = 대칭 정규화 BM25 (s(a→b)/s(a→a) + s(b→a)/s(b→b)) / 2, 통계는 같은 분할의 다른 요약들 |

## 6. 사전 등록: 채택 규칙

봉인 결과에 순서대로(B → G → R) 적용한다. 출발 기준 행은 E.

1. 요소 X를 현재 기준 행에 더한 행이 기준 행보다 **Hit@3 +10%p 이상 또는 Precision@3 +0.10 이상** 좋고,
2. 그 행의 **누출이 0건**이고,
3. **다른 개념 추천 비율이 기준 행보다 나빠지지 않을 때**(같거나 낮음)만 X를 채택하고 기준 행을 바꾼다.
4. R을 더하는 판정은 그 행의 리랭커 호출이 **90% 이상 성공**(2초 안에 유효한 점수)했을 때만 유효하다. 아니면 R 미채택, "R 측정 무효"로 보고한다(대부분 RRF 대체면 R을 잰 것이 아니므로). 봉인 표식은 리랭커 예열(실제 크기 10문서, 30초 예산) 성공 뒤에 만든다.
5. 표에 없는 조합(예: B 미채택 후 G)은 같은 하네스가 함께 재는 보조 행(E+G, E+R, E+B+R, E+G+R)을 쓴다.
6. 누출이 한 행이라도 1건 이상이면 그 행은 채택하지 않고, 원인을 고칠 때까지 운영 구현으로 넘어가지 않는다.
7. PT-53: 봉인 60쌍에서 결합 규칙이 코사인 0.7 단독보다 **정확도 +10%p 이상**이고 같은 쌍을 잘못 묶는 비율(false merge)이 늘지 않을 때만 결합으로 바꾸자고 제안한다. 아니면 코사인 0.7 유지.
8. 숫자가 기준을 넘어도 9절 한계(가상 데이터, AI 작성, Codex 라벨, 표본 작음) 때문에 **운영 채택 결정이 아니라 다음 단계(실데이터·사람 라벨 재측정) 진행 여부의 근거**로만 쓴다.

**사전 등록 전 검토.** 봉인 측정 전에 Codex 읽기 전용 리뷰를 3회 돌려 반영했다: 1회차 CHANGES(봉인 입력 해시 범위, 1회 실행 가드, 단일 신호 행 잘림, R 입력 누출 검사, PT-53 그룹, 리랭커 점수 검증, 청커 UTF-16) → 2회차 CHANGES(예열 전 표식 생성, R 성공률 미확인, 누출 중복 집계) → 3회차 CHANGES(두 해시 파일 병합 시 덮어쓰기) → 모두 수정·테스트 추가. 4절 dev 표는 1회차 반영 뒤 하네스로 다시 잰 값이다(2·3회차 수정은 지표 계산을 바꾸지 않는다: 누출 0, R 성공 18/18).
