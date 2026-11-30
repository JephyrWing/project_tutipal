"""Default chat model when MODEL_NAME/OLLAMA_MODEL are unset: the production chat model qwen3.5:4b (PM decision 2026-11-30).

The env examples and compose files carry the same value; changing the default means changing all of them together.
"""
from app.core.settings import ModelSettings, load_model_settings

PRODUCTION_CHAT_MODEL = "qwen3.5:4b"


def test_chat_model_defaults_to_production_model():
    settings = load_model_settings()
    assert settings.name == PRODUCTION_CHAT_MODEL
    assert ModelSettings().name == PRODUCTION_CHAT_MODEL


def test_grading_and_embedding_defaults_are_unchanged():
    settings = load_model_settings()
    assert settings.grade_model == PRODUCTION_CHAT_MODEL  # GRADE_MODEL_NAME empty = MODEL_NAME
    assert settings.embedding_model == "bge-m3"
    assert settings.think is False


def test_blank_model_name_falls_back_to_default(monkeypatch):
    monkeypatch.setenv("MODEL_NAME", "   ")
    assert load_model_settings().name == PRODUCTION_CHAT_MODEL
    monkeypatch.setenv("OLLAMA_MODEL", "custom:1b")
    assert load_model_settings().name == "custom:1b"
