"""QLoRA 학습·변환의 순수 로직(torch·transformers 없이 동작).

학습 스크립트(qlora_train)·병합(merge_adapter)·형식 점검(infer_samples)·데이터 점검(check_data)·
Modelfile 생성(modelfile)이 함께 쓰고, tests/test_qlora_core.py 가 검사한다.
"""

from __future__ import annotations

import json
import math
import os
import re
from collections.abc import Mapping, Sequence
from pathlib import Path
from typing import Any, Protocol

from eval.run_eval import GRADE_SYSTEM, grade_user_message

__all__ = ["GRADE_SYSTEM", "grade_user_message"]

DEFAULT_MODEL = "Qwen/Qwen3.5-4B"
DEFAULT_REVISION = "851bf6e806efd8d0a36b00ddf55e13ccb7b8cd0a"  # 2026-11-26 학습에 쓴 고정 리비전(Apache-2.0)

IM_END = "<|im_end|>"
IGNORE_INDEX = -100  # transformers 관례: 이 라벨 위치는 loss 에서 뺀다

# 추론(Ollama think=false)과 같은 모양으로 프롬프트를 만든다. Qwen3.5 템플릿은
# `enable_thinking is defined and enable_thinking is false` 일 때만 빈 think 블록을 붙인다.
CHAT_TEMPLATE_KWARGS: dict[str, Any] = {"tokenize": False, "add_generation_prompt": True, "enable_thinking": False}
NO_THINK_GENERATION_SUFFIX = "<|im_start|>assistant\n<think>\n\n</think>\n\n"

# attention(전체 어텐션 층) + Gated DeltaNet 투영 + MLP. 2026-11-29 학습(r16, alpha 32)과 같다.
LORA_TARGET_MODULES = (r".*layers\.\d+\.(self_attn\.(q|k|v|o)_proj|linear_attn\.(in_proj_qkv|in_proj_z|out_proj)"
                       r"|mlp\.(gate|up|down)_proj)")

GRADE_REPLY_KEYS = ("reason", "correct", "feedback")

SEQ_LEN_CAP = 2048
SEQ_LEN_STEP = 64
SEQ_LEN_MAX_OVER_P99 = 1.3


class ChatTemplateTokenizer(Protocol):
    def apply_chat_template(self, conversation: list[dict], **kwargs: Any) -> str: ...


# ---------------------------------------------------------------- 데이터 행


def validate_chat_rows(rows: Sequence[Mapping], source: str = "data") -> None:
    """학습 행이 messages(마지막이 assistant)를 갖는지 확인한다. 어기면 `source:줄` 이 든 ValueError."""
    if not rows:
        raise ValueError(f"{source}: 행이 없다")
    for no, row in enumerate(rows, 1):
        msgs = row.get("messages")
        if (not isinstance(msgs, list) or len(msgs) < 2 or not isinstance(msgs[-1], Mapping)
                or msgs[-1].get("role") != "assistant" or not isinstance(msgs[-1].get("content"), str)):
            raise ValueError(f"{source}:{no}: messages 는 assistant 응답으로 끝나야 한다")


def render_prompt(tok: ChatTemplateTokenizer, messages: Sequence[Mapping]) -> str:
    """assistant 응답 앞부분(system·user + 생성 시작 표시)을 추론 때와 같은 템플릿 인자로 만든다.

    템플릿이 enable_thinking=False 를 반영하지 않았으면(빈 think 블록이 없으면) ValueError — 추론과 다른
    형식으로 학습하지 않도록 막는다.
    """
    prompt = tok.apply_chat_template(list(messages[:-1]), **CHAT_TEMPLATE_KWARGS)
    if not prompt.endswith(NO_THINK_GENERATION_SUFFIX):
        raise ValueError("채팅 템플릿 결과가 빈 think 블록으로 끝나지 않는다(enable_thinking=False 미반영)")
    return prompt


def reply_text(content: str) -> str:
    """학습 대상 응답: 내용 + <|im_end|>(모델이 멈추는 법도 배운다)."""
    return content + IM_END


def build_example(prompt_ids: Sequence[int], reply_ids: Sequence[int], seq_len: int) -> dict[str, list[int]] | None:
    """loss 를 응답 부분에만 거는 학습 예시. seq_len 을 넘으면 None(잘라 내지 않고 버린다).

    채점 프롬프트는 앞을 자르면 문제·모범 답안이 빠져 라벨이 틀려지므로 자르지 않는다.
    """
    if not reply_ids:
        raise ValueError("응답 토큰이 비었다")
    if len(prompt_ids) + len(reply_ids) > seq_len:
        return None
    return {"input_ids": [*prompt_ids, *reply_ids], "labels": [IGNORE_INDEX] * len(prompt_ids) + list(reply_ids)}


def pad_batch(batch: Sequence[Mapping[str, Sequence[int]]], pad_id: int) -> dict[str, list[list[int]]]:
    """오른쪽 패딩. 패딩 위치는 라벨 IGNORE_INDEX, attention 0."""
    width = max(len(b["input_ids"]) for b in batch)
    out: dict[str, list[list[int]]] = {"input_ids": [], "labels": [], "attention_mask": []}
    for b in batch:
        n = len(b["input_ids"])
        pad = width - n
        out["input_ids"].append([*b["input_ids"], *([pad_id] * pad)])
        out["labels"].append([*b["labels"], *([IGNORE_INDEX] * pad)])
        out["attention_mask"].append([1] * n + [0] * pad)
    return out


def percentiles(xs: Sequence[int]) -> dict[str, float]:
    """토큰 길이 분포(최근접 순위 백분위)."""
    if not xs:
        raise ValueError("빈 목록")
    s = sorted(xs)

    def pick(q: float) -> int:
        return s[min(len(s) - 1, math.ceil(q * len(s)) - 1)]

    return {"n": len(s), "min": s[0], "p50": pick(.5), "p90": pick(.9), "p95": pick(.95),
            "p99": pick(.99), "max": s[-1], "mean": round(sum(s) / len(s), 1)}


def auto_seq_len(total: Mapping[str, float]) -> int:
    """seq_len 자동 결정: 최댓값이 p99 의 1.3배 이하면 전부 담고, 아니면 p99 로 소수 이상치만 버린다.

    64 단위로 올리고 2048 을 넘기지 않는다. (v3: p99 940·max 1129 → 1152, v4: max 1050 → 1088)
    """
    base = total["max"] if total["max"] <= SEQ_LEN_MAX_OVER_P99 * total["p99"] else total["p99"]
    return min(SEQ_LEN_CAP, int(math.ceil(base / SEQ_LEN_STEP) * SEQ_LEN_STEP))


def parse_grade_reply(text: str) -> tuple[dict | None, bool]:
    """채점 응답 JSON 을 읽는다. (객체, 형식 맞음) — 키가 reason·correct·feedback 이고 correct 가 bool."""
    try:
        obj = json.loads(text)
    except (ValueError, RecursionError):
        return None, False
    if not isinstance(obj, dict):
        return None, False
    return obj, set(obj) == set(GRADE_REPLY_KEYS) and isinstance(obj["correct"], bool)


# ---------------------------------------------------------------- 병합·변환


def hf_hub_cache(env: Mapping[str, str] | None = None) -> Path:
    """Hugging Face 캐시 폴더: HF_HUB_CACHE > HF_HOME/hub > ~/.cache/huggingface/hub (huggingface_hub 규칙)."""
    env = os.environ if env is None else env
    if env.get("HF_HUB_CACHE"):
        return Path(env["HF_HUB_CACHE"])
    if env.get("HF_HOME"):
        return Path(env["HF_HOME"]) / "hub"
    return Path.home() / ".cache" / "huggingface" / "hub"


def hf_snapshot_dir(model: str, revision: str, env: Mapping[str, str] | None = None) -> Path:
    """캐시에 내려받은 모델 스냅샷 폴더(models--<org>--<name>/snapshots/<revision>)."""
    if not re.fullmatch(r"[0-9a-f]{40}", revision):
        raise ValueError("revision 은 40자 커밋 해시여야 한다(브랜치 이름은 캐시 폴더와 맞지 않을 수 있다)")
    return hf_hub_cache(env) / ("models--" + model.replace("/", "--")) / "snapshots" / revision


_ADAPTER_KEY = re.compile(r"base_model\.model\.model\.(layers\..+)\.lora_([AB])\.weight")


def adapter_key_to_base(key: str) -> tuple[str, str]:
    """PEFT 어댑터 키 → (원본 HF 저장소의 가중치 이름, "A"|"B").

    학습은 언어 모델만 불러서(model.layers...) 했고, 원본 저장소는 이미지-텍스트 모델이라
    model.language_model.layers... 이름을 쓴다. 맞지 않는 키는 ValueError.
    """
    m = _ADAPTER_KEY.fullmatch(key)
    if not m:
        raise ValueError(f"예상하지 못한 어댑터 키: {key}")
    return "model.language_model." + m.group(1) + ".weight", m.group(2)


def lora_scale(adapter_config: Mapping[str, Any]) -> float:
    return float(adapter_config["lora_alpha"]) / float(adapter_config["r"])


_GGUF_NAME = re.compile(r"[A-Za-z0-9][A-Za-z0-9._-]*\.gguf")


def modelfile_text(gguf_name: str, *, temperature: float = 0, num_ctx: int = 4096) -> str:
    """Ollama Modelfile. GGUF 는 Modelfile 과 같은 폴더에 둔다(FROM ./이름).

    Qwen3.5 는 Ollama 내장 RENDERER/PARSER qwen3.5 로 채팅 형식·think 처리를 맡긴다(TEMPLATE 은 그대로 전달).
    온도 0·num_ctx 4096 은 run_eval 비교와 같은 조건이다.
    """
    if not _GGUF_NAME.fullmatch(gguf_name):
        raise ValueError("gguf 이름은 경로 없이 영문·숫자·._- 로 된 *.gguf 파일 이름이어야 한다")
    if num_ctx <= 0:
        raise ValueError("num_ctx 는 양수")
    temp = int(temperature) if float(temperature).is_integer() else temperature
    return (f"FROM ./{gguf_name}\n"
            "TEMPLATE {{ .Prompt }}\n"
            "RENDERER qwen3.5\n"
            "PARSER qwen3.5\n"
            f"PARAMETER temperature {temp}\n"
            f"PARAMETER num_ctx {num_ctx}\n")
