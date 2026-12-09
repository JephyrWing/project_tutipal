import logging
import os
from dataclasses import dataclass, field

_log = logging.getLogger(__name__)


@dataclass(frozen=True)
class ModelSettings:
    provider: str = "auto"
    name: str = "qwen3.5:4b"
    # PT-88: Ollama model used only for subjective-answer grading (/v1/chat purpose="grade"). Empty = name.
    grade_name: str = ""
    base_url: str = "http://host.docker.internal:11434"
    embedding_model: str = "bge-m3"
    embedding_dimensions: int = 1024
    # OpenAI is used only for embeddings (Claude has no embeddings API).
    openai_embedding_model: str = "text-embedding-3-small"
    openai_base_url: str = "https://api.openai.com/v1"
    # Claude is the chat fallback (never grading). Current Claude models think adaptively by default; thinking counts toward max_tokens.
    anthropic_model: str = "claude-haiku-5-5"
    anthropic_max_tokens: int = 16000
    # Ollama `think` for every non-grading call (chat, agent answer, variants, summaries). Grading always sends false.
    think: bool = False
    # Ollama num_ctx for every call on MODEL_NAME (chat, agent, variants, summaries, OCR). None = not sent (Ollama
    # default, 4096 on the AI node). All of them send the same value so Ollama never reloads the shared model for a
    # different context size. Grading never sends it (its Modelfile fixes num_ctx 4096, the training condition).
    num_ctx: int | None = None
    api_key: str = field(default="", repr=False)
    openai_api_key: str = field(default="", repr=False)
    anthropic_api_key: str = field(default="", repr=False)
    internal_key: str = field(default="", repr=False)

    @property
    def grade_model(self) -> str:
        """Model for grading requests. Server setting only; a request can never pick a model."""
        return self.grade_name or self.name


def _setting(*names: str, default: str = "") -> str:
    for name in names:
        value = os.getenv(name, "").strip()
        if value:
            return value
    return default


def parse_think(raw: str) -> bool:
    """MODEL_THINK: only "true" or "false" (letter case ignored); anything else is a configuration error."""
    value = raw.strip().lower()
    if value not in {"true", "false"}:
        raise ValueError('MODEL_THINK must be "true" or "false"')
    return value == "true"


NUM_CTX_RANGE = (2048, 65536)


def parse_num_ctx(raw: str) -> int | None:
    """MODEL_NUM_CTX: empty = not sent; otherwise an integer in NUM_CTX_RANGE (a configuration error otherwise)."""
    value = raw.strip()
    if not value:
        return None
    low, high = NUM_CTX_RANGE
    try:
        number = int(value)
    except ValueError:
        raise ValueError(f"MODEL_NUM_CTX must be an integer between {low} and {high}") from None
    if not low <= number <= high:
        raise ValueError(f"MODEL_NUM_CTX must be an integer between {low} and {high}")
    return number


def validate_think_setting() -> None:
    """Startup check of MODEL_THINK and MODEL_NUM_CTX; the other model settings stay checked per request."""
    parse_think(_setting("MODEL_THINK", default="false"))
    parse_num_ctx(_setting("MODEL_NUM_CTX"))


def load_model_settings() -> ModelSettings:
    dimensions = int(_setting("EMBEDDING_DIMENSIONS", default="1024"))
    if dimensions != 1024:
        raise ValueError("EMBEDDING_DIMENSIONS must match the Spring vector(1024) schema")
    output_limit = int(_setting("ANTHROPIC_MAX_TOKENS", default="16000"))
    if not 1024 <= output_limit <= 128000:
        raise ValueError("ANTHROPIC_MAX_TOKENS must be between 1024 and 128000")
    provider = _setting("MODEL_PROVIDER", "LLM_PROVIDER", default="auto").lower()
    return ModelSettings(
        # "openai" is the old name of "cloud" (chat -> Claude, embeddings -> OpenAI); existing deployments keep working.
        provider="cloud" if provider == "openai" else provider,
        name=_setting("MODEL_NAME", "OLLAMA_MODEL", default="qwen3.5:4b"),
        grade_name=_setting("GRADE_MODEL_NAME"),
        base_url=_setting("MODEL_BASE_URL", "OLLAMA_BASE_URL", default="http://host.docker.internal:11434").rstrip("/"),
        embedding_model=_setting("EMBEDDING_MODEL", default="bge-m3"),
        embedding_dimensions=dimensions,
        openai_embedding_model=_setting("OPENAI_EMBEDDING_MODEL", default="text-embedding-3-small"),
        openai_base_url=_setting("OPENAI_BASE_URL", default="https://api.openai.com/v1").rstrip("/"),
        anthropic_model=_setting("ANTHROPIC_MODEL", default="claude-haiku-5-5"),
        anthropic_max_tokens=output_limit,
        think=parse_think(_setting("MODEL_THINK", default="false")),
        num_ctx=parse_num_ctx(_setting("MODEL_NUM_CTX")),
        api_key=_setting("MODEL_API_KEY"),
        openai_api_key=_setting("OPENAI_API_KEY"),
        anthropic_api_key=_setting("ANTHROPIC_API_KEY"),
        internal_key=_setting("AI_INTERNAL_KEY"),
    )


DEFAULT_RERANK_MODEL = "cross-encoder/mmarco-mMiniLMv2-L12-H384-v1"
# docs/PT-86_RAG_EVAL.md 35: GPU cross-encoder adopted with the hybrid retrieval. The response model name is the HF id.
DEFAULT_TORCH_RERANK_MODEL = "dragonkue/bge-reranker-v2-m3-ko"
RERANK_BACKENDS = ("onnx", "torch")


@dataclass(frozen=True)
class RerankSettings:
    """PT-86 /v1/rerank. 모델이 없거나 꺼져 있어도 앱은 뜨고 /v1/rerank 만 503을 돌려준다.

    backend "onnx": CPU ONNX cross-encoder (RERANK_MODEL_DIR, RERANK_MODEL_NAME, RERANK_MAX_LENGTH, RERANK_THREADS).
    backend "torch": CUDA fp16 transformers cross-encoder (RERANK_TORCH_*). Separate variable names keep the ONNX
    values that the Docker image and compose already set from leaking into the GPU model.
    """

    enabled: bool = False
    backend: str = "onnx"
    model_dir: str = "/models/reranker"
    model_name: str = DEFAULT_RERANK_MODEL
    max_length: int = 256
    threads: int = 2
    # Spring 재순위화 timeout(2s)보다 짧게: 앞 요청을 기다리다 Spring이 이미 포기한 요청까지 추론하지 않는다.
    queue_timeout_ms: int = 1000
    # torch only: (query, document) pairs per forward pass
    batch_size: int = 16


def _bounded_int(name: str, default: int, low: int, high: int) -> int:
    try:
        value = int(_setting(name, default=str(default)))
    except ValueError:
        raise ValueError(f"{name} must be an integer") from None
    if not low <= value <= high:
        raise ValueError(f"{name} must be between {low} and {high}")
    return value


def _rerank_model(backend: str) -> tuple[str, str]:
    if backend == "torch":
        return (_setting("RERANK_TORCH_MODEL_DIR", default="/models/reranker-torch"),
                _setting("RERANK_TORCH_MODEL_NAME", default=DEFAULT_TORCH_RERANK_MODEL))
    return (_setting("RERANK_MODEL_DIR", default="/models/reranker"),
            _setting("RERANK_MODEL_NAME", default=DEFAULT_RERANK_MODEL))


def load_rerank_settings() -> RerankSettings:
    """재순위화 설정. 꺼져 있으면 숫자 설정을 검사하지 않고, 켜져 있는데 값이 잘못되면 재순위화만 끈다.

    어느 경우에도 예외를 올리지 않는다: 부가 기능 설정 때문에 채팅·임베딩 앱 기동이 막히지 않게 한다.
    """
    backend = _setting("RERANK_BACKEND", default="onnx").lower()
    model_dir, model_name = _rerank_model(backend)
    if _setting("RERANK_ENABLED", default="false").lower() != "true":
        return RerankSettings(enabled=False, backend=backend, model_dir=model_dir, model_name=model_name)
    try:
        if backend not in RERANK_BACKENDS:
            raise ValueError("RERANK_BACKEND must be onnx or torch")
        if backend == "torch":
            # 1024 = the eval condition of docs/PT-86_RAG_EVAL.md 35 (bge_rerank_server.py MAX_LENGTH)
            max_length = _bounded_int("RERANK_TORCH_MAX_LENGTH", 1024, 16, 8192)
            batch_size = _bounded_int("RERANK_TORCH_BATCH_SIZE", 16, 1, 64)
        else:
            max_length = _bounded_int("RERANK_MAX_LENGTH", 256, 16, 8192)
            batch_size = RerankSettings.batch_size
        return RerankSettings(
            enabled=True,
            backend=backend,
            model_dir=model_dir,
            model_name=model_name,
            max_length=max_length,
            threads=_bounded_int("RERANK_THREADS", 2, 1, 64),
            queue_timeout_ms=_bounded_int("RERANK_QUEUE_TIMEOUT_MS", 1000, 0, 60000),
            batch_size=batch_size,
        )
    except ValueError as error:
        # 값 자체는 남기지 않고 어떤 설정이 잘못됐는지만 남긴다.
        _log.warning("rerank disabled: invalid setting (%s)", str(error).split(" must ")[0])
        return RerankSettings(enabled=False, backend=backend, model_dir=model_dir, model_name=model_name)


@dataclass(frozen=True)
class TokenizeSettings:
    """POST /v1/tokenize (Kiwi morphemes for the Spring BM25 index). Off or broken = only that path is 503."""

    enabled: bool = False
    # Kiwi runs in worker threads; at most this many requests at once (one shared Kiwi instance).
    concurrency: int = 2
    # A request waits at most this long for a free slot before 503 "tokenize busy".
    queue_timeout_ms: int = 1000


def load_tokenize_settings() -> TokenizeSettings:
    """Never raises: an invalid number turns tokenize off (the warning names the setting, not the value)."""
    if _setting("TOKENIZE_ENABLED", default="false").lower() != "true":
        return TokenizeSettings(enabled=False)
    try:
        return TokenizeSettings(
            enabled=True,
            concurrency=_bounded_int("TOKENIZE_CONCURRENCY", 2, 1, 8),
            queue_timeout_ms=_bounded_int("TOKENIZE_QUEUE_TIMEOUT_MS", 1000, 0, 60000),
        )
    except ValueError as error:
        _log.warning("tokenize disabled: invalid setting (%s)", str(error).split(" must ")[0])
        return TokenizeSettings(enabled=False)


@dataclass(frozen=True)
class FocusSettings:
    """PT-90 /v1/focus/predict. Without a model (or with a failed check) the app starts and only this path is 503."""

    model_path: str = ""
    model_sha256: str = field(default="", repr=False)


def load_focus_settings() -> FocusSettings:
    """FOCUS_MODEL_PATH: LightGBM text file. FOCUS_MODEL_SHA256: its hex digest (letter case ignored)."""
    return FocusSettings(model_path=_setting("FOCUS_MODEL_PATH"), model_sha256=_setting("FOCUS_MODEL_SHA256"))


# langsmith.utils.tracing_is_enabled reads TRACING_V2, then TRACING, in both the LANGSMITH_ and
# LANGCHAIN_ namespaces, so all four names must be checked (PT-85 AC-25).
TRACING_FLAGS = ("LANGSMITH_TRACING", "LANGCHAIN_TRACING_V2", "LANGSMITH_TRACING_V2", "LANGCHAIN_TRACING")
_TRUE_VALUES = {"true", "1", "yes", "on"}


def _langsmith_tracing_enabled() -> bool:
    """Ask the installed langsmith itself, so a future variable name or fallback is also caught."""
    try:
        from langsmith import utils as langsmith_utils
    except ImportError:
        return False
    # get_env_var is lru_cached; clear it so the check sees the current environment.
    cache_clear = getattr(langsmith_utils.get_env_var, "cache_clear", None)
    if cache_clear is not None:
        cache_clear()
    return bool(langsmith_utils.tracing_is_enabled())


def require_tracing_disabled() -> None:
    """Fail closed: LangSmith/LangChain tracing would send request bodies off the server (PT-85 AC-25)."""
    for name in TRACING_FLAGS:
        if os.getenv(name, "").strip().lower() in _TRUE_VALUES:
            raise RuntimeError(f"{name} must be false: tracing would export request bodies")
    if _langsmith_tracing_enabled():
        raise RuntimeError("langsmith reports tracing enabled: tracing would export request bodies")


@dataclass(frozen=True)
class OcrSettings:
    """/v1/ocr (docs/AI_WORKFLOW_CONTRACT.md 3.2). Empty model = MODEL_NAME, so OCR shares the loaded chat model."""

    model: str = ""
    num_predict: int = 1200
    timeout_seconds: int = 120
    # A page waits at most this long behind another page before 503 "ocr busy" (Spring then retries the material).
    queue_timeout_seconds: int = 60


def load_ocr_settings() -> OcrSettings:
    """Never raises: an invalid number falls back to its default (with a warning naming the setting, not the value)."""
    defaults = OcrSettings()
    values = {}
    for attr, name, low, high in (("num_predict", "OCR_NUM_PREDICT", 64, 4096),
                                  ("timeout_seconds", "OCR_TIMEOUT_SECONDS", 10, 600),
                                  ("queue_timeout_seconds", "OCR_QUEUE_TIMEOUT_SECONDS", 1, 600)):
        try:
            values[attr] = _bounded_int(name, getattr(defaults, attr), low, high)
        except ValueError:
            _log.warning("ocr setting %s invalid; using default", name)
    return OcrSettings(model=_setting("OCR_MODEL"), **values)
