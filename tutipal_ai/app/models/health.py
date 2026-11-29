from dataclasses import dataclass


@dataclass(frozen=True)
class HealthState:
    status: str = "ok"
    model_ready: bool = False
    local_chat_ready: bool = False
    local_embedding_ready: bool = False
    fallback_configured: bool = False
    # PT-88: GRADE_MODEL_NAME set, and whether that grading model is installed in the local Ollama.
    grade_model_dedicated: bool = False
    local_grade_ready: bool = False
