-- Manual conversation deletion removes linked copies. Automatic expiry leaves them on the question retention clock.
ALTER TABLE chat_questions
    ADD COLUMN conversation_id BIGINT REFERENCES ai_conversations(id) ON DELETE SET NULL;

CREATE INDEX idx_chat_questions_conversation
    ON chat_questions (conversation_id)
    WHERE conversation_id IS NOT NULL;
