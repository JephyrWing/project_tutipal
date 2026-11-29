from pydantic import BaseModel


class HealthView(BaseModel):
    status: str
    model_ready: bool
    local_chat_ready: bool = False
    local_embedding_ready: bool = False
    fallback_configured: bool = False
    grade_model_dedicated: bool = False
    local_grade_ready: bool = False
