from app.models.health import HealthState
from app.clients.ollama_client import available_models, model_present
from app.core.settings import load_model_settings


async def get_health() -> HealthState:
    # HTTP 서버의 생존과 실제 모델 파일 준비를 구분한다.
    settings = load_model_settings()
    names = await available_models(settings) if settings.provider in {"auto", "ollama"} else set()
    chat = model_present(names, settings.name)
    embed = model_present(names, settings.embedding_model)
    # PT-88: model_ready keeps its meaning (chat + embedding). Grades never go to a cloud model, so a missing
    # grading model (shown only here) means grades fail to the teacher.
    grade = model_present(names, settings.grade_model)
    # Fallbacks (auto/cloud): chat -> Claude (ANTHROPIC_API_KEY), embeddings -> OpenAI (OPENAI_API_KEY).
    cloud = settings.provider in {"auto", "cloud"}
    chat_fallback = cloud and bool(settings.anthropic_api_key)
    embed_fallback = cloud and bool(settings.openai_api_key)
    return HealthState(model_ready=(chat or chat_fallback) and (embed or embed_fallback), local_chat_ready=chat,
                       local_embedding_ready=embed, fallback_configured=chat_fallback and embed_fallback,
                       grade_model_dedicated=bool(settings.grade_name), local_grade_ready=grade)
