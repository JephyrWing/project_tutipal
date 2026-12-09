-- RAG hybrid search (docs/PT-86_RAG_EVAL.md 34-35절 채택): 조각마다 BM25 용 Kiwi 형태소 토큰과 토크나이저 버전.
-- 토큰은 AI 노드 POST /v1/tokenize 가 이미 정규화해서 준다 (Spring 은 다시 정규화하지 않는다). 문서 순서·중복 그대로 (BM25 tf).
-- 둘 다 NULL 이면 아직 토큰이 없는 조각이다: 코사인 검색으로만 나오고, 백필 작업(ChunkTokenIndexer)이 채운다.
-- bm25_tokenizer 가 AI 노드가 지금 돌려주는 버전과 다르면 BM25 에서 빼고 백필이 다시 만든다. 절차: docs/RAG_REINDEX.md 6절.
ALTER TABLE material_chunks ADD COLUMN bm25_tokens TEXT[];
ALTER TABLE material_chunks ADD COLUMN bm25_tokenizer VARCHAR(100);
ALTER TABLE material_chunks ADD CONSTRAINT ck_material_chunks_bm25_pair
    CHECK ((bm25_tokens IS NULL) = (bm25_tokenizer IS NULL));
-- 백필이 토큰 없는 조각을 찾을 때 (대부분의 조각은 토큰이 생기면 이 색인에서 빠진다).
CREATE INDEX idx_chunks_bm25_missing ON material_chunks (id) WHERE bm25_tokenizer IS NULL;
