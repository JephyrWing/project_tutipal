-- PT-81 (원본 PR #16 리뷰 반영): V10 이 예전 GENERAL 주제를 '자유' 로 바꿨지만 화면 · 챗봇 지시문은 '자유 주제' 를 쓴다 → 맞춤.
-- V10 은 이미 적용돼 있어 새 파일. 다시 돌려도 바뀌는 행이 없다.
UPDATE study_sessions SET topic = '자유 주제' WHERE topic = '자유';
