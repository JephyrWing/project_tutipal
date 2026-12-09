# RAG 자료 재인덱싱 절차 (PT-86 · PT-29)

- 대상: 청커(`tutipal.materials.chunker`)나 임베딩 입력 전처리를 바꾼 뒤 이미 인덱싱된 자료의 조각을 새 방식으로 다시 만드는 경우.
- 계약: `docs/AI_WORKFLOW_CONTRACT.md` 3.1. 임베딩 모델·문서 입력 전처리·벡터 호환성 기준은 [PT-29](https://gad03302.atlassian.net/browse/PT-29)를 따르고, 이 문서는 PT-86에서 추가한 청커 전환 절차만 다룬다.
- 강제 절차가 아니다. 청커를 바꾸지 않으면 할 일이 없고, 바꾼 뒤에도 기존 조각은 계속 검색된다. 새로 올리는 자료부터 새 청커가 적용된다.

## 1. 알아 둘 동작

| 항목 | 동작 |
| --- | --- |
| 청커 기록 | `material_chunks.chunker` (V20, 기존 행 기본값 `char800-v1`). 검색 필터가 아니다 |
| 출처 격리 | 검색은 계속 같은 수업(`session_id`) + 같은 `embedding_model` + `materials.indexed_at IS NOT NULL` 조건으로만 한다 |
| 다시 인덱싱 표시 | `materials.status`를 `PROCESSING`으로 바꾼다. `indexed_at`은 지우지 않으므로 교체 전까지 기존 조각이 그대로 검색된다 |
| 교체 | `MaterialIndexWorker`가 한 트랜잭션에서 자료를 `DONE`으로 바꾸고 `DELETE` → 새 조각 `INSERT`를 한다. 실패하면 롤백되어 기존 조각이 남는다 |
| 실패 | 일시 장애는 10초·30초 뒤 다시 시도한다. OCR을 쓰는 자료(5절, 켜져 있고 PDF)는 1분·5분·15분·30분 뒤 다시 시도한다. 그래도 실패하면 `FAILED`(`index_retryable=true`). 이때도 기존 조각과 `indexed_at`은 남아 검색된다 |
| 부하 | 작업자는 1초마다 최대 32개 자료를 순서대로 처리하고 임베딩은 AI 슬롯(`app.ai.max-concurrent`)을 같이 쓴다. 수업 시간에는 피한다 |

## 2. 절차

1. **청커 설정을 바꾸고 배포한다.** `TUTIPAL_MATERIALS_CHUNKER=section-v1` (또는 `application.yaml`의 `tutipal.materials.chunker`). 허용 값이 아니면 Spring이 시작하지 않는다.
2. **대상 수를 확인한다.**

   ```sql
   SELECT c.chunker, count(*) AS chunks, count(DISTINCT c.material_id) AS materials
   FROM material_chunks c GROUP BY c.chunker;
   ```

3. **자료를 다시 인덱싱 대기로 돌린다.** 둘 중 하나를 쓴다.
   - 자료별: 선생님 계정으로 `POST /api/materials/{id}/index` (기존 "다시 인덱싱" 동작, 수업 선생님 권한 확인 포함).
   - 운영 일괄 (DB 관리자, 작은 묶음으로 나눠 실행). `SET` 절은 `MaterialRepository.queueIndex`와 같아야 한다. 그 SQL이 바뀌면 여기도 함께 고친다:

     ```sql
     UPDATE materials
     SET status = 'PROCESSING', error = NULL, index_retryable = FALSE, index_retry_count = 0,
         index_retry_at = NULL, updated_at = statement_timestamp()
     WHERE status = 'DONE' AND id IN (
         SELECT m.id FROM materials m
         WHERE m.status = 'DONE' AND m.hidden_at IS NULL
           AND EXISTS (SELECT 1 FROM material_chunks c WHERE c.material_id = m.id AND c.chunker <> 'section-v1')
         ORDER BY m.id LIMIT 50);
     ```

4. **진행을 지켜본다.** `PROCESSING`이 0이 될 때까지 기다린다. `FAILED`가 생기면 `error`를 보고 3단계 자료별 방법으로 다시 시도한다.

   ```sql
   SELECT status, count(*) FROM materials GROUP BY status;
   ```

5. **완료를 확인한다.** 아래 값이 0이면 끝이다 (`'section-v1'`은 목표 청커로 바꿔 쓴다). 숨긴 자료는 작업자가 처리하지 않으므로 세지 않는다.

   ```sql
   SELECT count(*) FROM material_chunks c JOIN materials m ON m.id = c.material_id
   WHERE m.hidden_at IS NULL AND c.chunker <> 'section-v1';
   ```

## 3. 되돌리기

- 설정을 `char800-v1`로 되돌리고 같은 절차를 목표 청커만 바꿔 실행한다. 스키마 변경은 없다.
- 재순위화(`tutipal.rag.rerank.enabled`)는 청커와 독립이다. 따로 끄고 켤 수 있다.

## 4. 임베딩 모델을 바꿀 때 (PT-29)

- 모델이 바뀌면 `embedding_model` 값이 달라지고 검색은 질문을 임베딩한 모델과 같은 값의 조각만 찾는다. 교체 중에는 아직 바뀌지 않은 자료가 검색되지 않으므로 PT-29의 전환 기준(공지·시간대)을 먼저 정한다.
- 위 3~5단계를 그대로 쓰되 완료 확인은 `SELECT count(*) FROM material_chunks c JOIN materials m ON m.id = c.material_id WHERE m.hidden_at IS NULL AND c.embedding_model <> '<새 모델>'`로 한다.

## 5. PDF 그림 속 글 OCR을 켤 때

근거: `docs/RAG_LECTURE_EVAL.md` 9절. sealed에서 OCR을 켜면 수업 PDF 검색 운영 적중@3이 0.267에서 0.960으로 올랐다. 청커는 `char800-v1` 그대로 둔다.

1. **AI 노드가 OCR을 할 수 있는지 확인한다.**
   - `MODEL_NAME`(기본 `qwen3.5:4b`)이 PC Ollama에 있어야 한다. `OCR_MODEL`을 비우면 이 모델로 읽는다.
   - 새 FastAPI 이미지에 `/v1/ocr`이 있어야 한다.
   - 채점 모델과 GPU를 같이 쓰므로 채점 평가·학습 중에는 OCR이 느리거나 실패한다. Spring은 OCR을 쓰는 자료의 일시 장애(OCR·임베딩·저장소)를 1분·5분·15분·30분 뒤 다시 시도한다.
2. **EC2 `.env.prod`에 `TUTIPAL_MATERIALS_OCR_ENABLED=true`를 넣고 다시 배포한다.**
   - `docker-compose.prod.yml`이 이 값을 backend에 넘긴다.
   - 켜면 그 뒤에 인덱싱하는 PDF부터 OCR이 적용된다.
3. **기존 PDF를 다시 인덱싱한다.** 2장 3~4단계와 같다. 운영 일괄 SQL의 대상 조건만 바꾼다.
   - 대상은 "OCR을 켠 배포 시각보다 먼저 인덱싱된 PDF"예요. `:ocr_on`에 2단계 배포 시각(예: `'2026-12-08 18:00+09'`)을 넣는다.
   - 다시 인덱싱이 끝난 자료는 `indexed_at`이 새 시각이 되어 다음 묶음에서 빠진다. 같은 SQL을 대상이 0개가 될 때까지 반복한다.
   - 수업 시간과 채점 작업 시간은 피하고 작은 묶음으로 실행한다. 쪽당 약 5초가 걸리고, 글자가 거의 없는 쪽만 읽는다.

   ```sql
   UPDATE materials
   SET status = 'PROCESSING', error = NULL, index_retryable = FALSE, index_retry_count = 0,
       index_retry_at = NULL, updated_at = statement_timestamp()
   WHERE status = 'DONE' AND id IN (
       SELECT m.id FROM materials m
       WHERE m.status = 'DONE' AND m.hidden_at IS NULL AND lower(m.filename) LIKE '%.pdf' AND m.indexed_at < :ocr_on
       ORDER BY m.id LIMIT 10);
   ```

4. **완료를 확인한다.** 아래 두 값이 모두 0이면 끝이다.

   ```sql
   SELECT count(*) FROM materials                      -- 아직 OCR 전 조각인 PDF
   WHERE status = 'DONE' AND hidden_at IS NULL AND lower(filename) LIKE '%.pdf' AND indexed_at < :ocr_on;
   SELECT id, error FROM materials                     -- 다시 인덱싱에 실패한 PDF (OCR·임베딩·저장소 무엇이든)
   WHERE status = 'FAILED' AND hidden_at IS NULL AND lower(filename) LIKE '%.pdf' AND indexed_at < :ocr_on;
   ```

   - 실패한 PDF의 `error`가 "그림 속 글자를 읽지 못했어요"로 시작하면 OCR 문제다(뒤에 안내 문구가 붙는다).
   - `PROCESSING`이 남아 있으면 기다린다(OCR 재시도는 최대 약 50분).
   - 실패한 자료는 GPU가 한가할 때 자료별로 다시 시도한다(`POST /api/materials/{id}/index`).
   - 실패해도 기존 조각은 남아 검색된다.
5. **되돌리기:** `TUTIPAL_MATERIALS_OCR_ENABLED=false`로 다시 배포한다. 이미 OCR로 만든 조각은 그대로 검색된다. OCR 없는 조각으로 돌리려면 3단계를 `:ocr_on` 대신 끈 배포 시각으로 다시 실행한다.

## 6. 하이브리드 BM25 토큰 채우기 (V41, 2026-12-09)

근거: `docs/PT-86_RAG_EVAL.md` 34·35절(채택, PM 2026-12-09). 검색은 코사인 후보 C(상위 20, 유사도 0.5 이상) ∪ Kiwi 형태소 BM25 후보 B(상위 20)를 재순위화해 상위 5를 쓴다. B는 조각마다 저장한 토큰으로 계산한다. **다시 인덱싱할 필요는 없다.** 임베딩·청크는 그대로 두고 토큰 열만 채운다.

### 6.1 알아 둘 동작

| 항목 | 동작 |
| --- | --- |
| 저장 위치 | `material_chunks.bm25_tokens`(TEXT[], 문서 순서·중복 그대로)와 `bm25_tokenizer`(VARCHAR(100), 예: `kiwi-0.25.1-m0.25.0-r1`). 둘 다 NULL이거나 둘 다 값이 있다(CHECK) |
| 토큰을 만드는 곳 | AI 노드 `POST /v1/tokenize`(계약 `docs/AI_WORKFLOW_CONTRACT.md`). 토큰은 평가 규칙으로 이미 정규화돼 오고 Spring은 다시 정규화하지 않는다 |
| 새 자료 | 인덱싱 트랜잭션이 커밋된 직후(`MaterialIndexed`, AFTER_COMMIT) `ChunkTokenIndexer`가 그 자료의 조각을 64개씩 토큰화해 저장한다. 인덱싱 트랜잭션·자문 잠금 밖에서 부른다. 실패해도 인덱싱은 성공한 그대로이고 아래 백필이 채운다 |
| 백필 | `ChunkTokenIndexer`가 앱 시작 1분 뒤부터 `tutipal.rag.hybrid.backfill.interval`(기본 30s)마다, 한 번에 최대 `max-batches` × `batch-size`(기본 8 × 64 = 512) 조각을 오래된 것부터 채운다. 숨긴 자료·원본 없는 자료의 조각은 건너뛴다(검색에도 안 나온다) |
| 버전이 바뀌면 | AI 노드가 돌려주는 `tokenizer` 값이 저장된 값과 다르면 그 조각 토큰은 오래된 것으로 보고 BM25에서 뺀다. 백필이 새 버전으로 다시 만든다 |
| 재시작 직후 | 백필은 먼저 짧은 확인 문장 하나(`버전 확인`)를 토큰화해 지금 버전을 알아낸 뒤 시작한다. 실패하면 그 회차를 건너뛰고 다음 주기에 다시 묻는다. 그 뒤로는 채팅 질문·인덱싱·백필의 모든 토큰화 응답이 버전을 갱신하고, 할 일이 없는 회차는 마지막 확인이 10분보다 오래됐으면 다시 묻는다. 그래서 Spring 재시작 없이 AI 노드 토크나이저가 바뀌어도 옛 버전 토큰이 새로 채워진다 |
| 쓰기 | AI 노드 호출은 DB 트랜잭션 밖에서, 묶음마다 저장(UPDATE)만 별도 새 트랜잭션(REQUIRES_NEW)으로 한다 |
| 검색 캐시 | 수업별 BM25 색인을 (수업, 임베딩 모델, 토크나이저) 단위로 최대 32개 수업·10분 보관한다. 질문마다 지문(보이는 토큰 조각 수와 "id:버전" 목록의 md5) 한 줄만 읽고, 바뀌었으면 다시 만든다. 결과 조각은 항상 노출 조건으로 다시 읽으므로 숨긴 자료는 캐시에서도 나오지 않는다 |
| 토큰이 없는 동안 | 그 조각은 코사인 후보로만 나온다(지금까지와 같다). 오류가 아니다 |
| 실패 | AI 노드 꺼짐·시간 초과 등은 사유 코드만 로그에 남긴다(같은 사유는 10분에 한 번). 다음 주기에 다시 시도한다. 조각 원문은 로그에 남기지 않는다 |
| 부하 | Kiwi는 AI 노드 CPU에서 돈다(GPU·AI 슬롯을 쓰지 않음). 512조각 한 번은 수 초 수준이다 |

### 6.2 절차

1. **AI 노드를 먼저 올린다.** 새 FastAPI 이미지에 `/v1/tokenize`가 있어야 한다. 확인(PC에서): `/v1/tokenize`에 `{"texts":["큐와 스택"]}`을 보내 200과 `tokenizer` 값을 본다.
2. **EC2 Spring을 배포한다.** Flyway V41이 열 두 개와 CHECK·부분 색인을 추가한다(기존 행은 NULL, 테이블 재작성 없음). 설정은 기본값 그대로 두면 된다(`tutipal.rag.hybrid.enabled=true`, `backfill.enabled=true`).
3. **진행을 지켜본다.** 숨긴 자료를 빼고 센다. `:v`에는 1단계에서 본 `tokenizer` 값을 넣는다.

   ```sql
   SELECT count(*) FILTER (WHERE c.bm25_tokenizer = :v) AS current,
          count(*) FILTER (WHERE c.bm25_tokenizer IS NULL) AS missing,
          count(*) FILTER (WHERE c.bm25_tokenizer <> :v) AS stale
   FROM material_chunks c JOIN materials m ON m.id = c.material_id
   WHERE m.hidden_at IS NULL AND NOT m.original_missing AND m.indexed_at IS NOT NULL;
   ```

   Spring 로그에는 `chunk tokens backfilled: stored=<n> tokenizer=<v>`가 보인다. `missing`과 `stale`이 0이면 끝이다(조각 1만 개면 약 10분).
4. **실패가 계속되면** 로그의 `chunk tokens backfill failed: <사유>`를 본다. `connect`·`timeout`·`status`는 AI 노드 문제(꺼짐·`/v1/tokenize` 없음·503)다. AI 노드를 고치면 다음 주기에 이어서 채운다.

### 6.3 끄기와 되돌리기

- 하이브리드만 끄기: `TUTIPAL_RAG_HYBRID_ENABLED=false`. 토큰화 호출과 백필이 멈추고 검색은 코사인 후보만 재순위화한다(35절의 K1 `rerank-k5`).
- 재순위화까지 끄기: `TUTIPAL_RAG_RERANK_ENABLED=false`. 하이브리드도 쓰지 않고 예전처럼 코사인 상위 k다.
- 백필만 끄기: `TUTIPAL_RAG_HYBRID_BACKFILL_ENABLED=false`. 새 자료는 계속 인덱싱 직후 토큰화된다.
- 토큰 열은 지우지 않아도 된다. 다시 켜면 그대로 쓴다. 스키마를 되돌리는 절차는 없다(Flyway는 앞으로만 간다).
