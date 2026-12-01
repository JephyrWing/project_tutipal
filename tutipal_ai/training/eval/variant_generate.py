"""PT-89 ① 변형 문항 생성(실모델). 추론 서버 코드를 그대로 import 하므로 tutipal_ai/.venv 로 실행한다.

    cd tutipal_ai/training
    ../.venv/Scripts/python.exe -m eval.variant_generate --out-dir <저장소 밖 폴더> --model qwen3.5:4b

- 전(before): 서비스와 같은 생성 프롬프트(generate_system(원본 유형), retry_feedback 없음)로 1회 생성하고
  스키마(VariantQuestion) 파싱만 한다. 형식·중복 검사와 모델 검증은 하지 않는다.
- 후(after): generate_question_variant 그대로. failed 는 생성 실패로 기록한다.
- 제품 코드는 바꾸지 않는다. 재현을 위해 이 프로세스에서만 Ollama /api/chat 요청에 options
  (temperature, seed)를 덧붙인다. --think default 면 서비스가 보내는 값(PR #110 이후 ollama_client 가
  비채점 호출에 think=MODEL_THINK, 기본 false 를 명시)을 그대로 두어 운영 경로와 같고, false/true 면 이 평가
  프로세스에서만 think 를 덮어쓴다(eval.variant_request.patch_chat_body).
- 중단돼도 같은 --out-dir 로 다시 실행하면 끝난 (id, arm)은 건너뛴다. 단, 처음 실행할 때 run.json 에
  실행 지문(모델, Ollama 주소, temperature·seed, --think 값과 실제로 실리는 think, 원본 파일 sha256,
  생성·검증 프롬프트 해시, 생성 경로 코드 해시(요청 보정 eval/variant_request.py 포함))을 남기고, 다시 실행할 때 하나라도 다르면 아무 모델도
  부르지 않고 종료 코드 2로 끝난다(결과 섞임 방지). run.json 이 없는 옛 폴더(2026-11-29 측정분)는 이어 쓰지
  않는다(종료 2). --ids/--limit 는 지문에 넣지 않는다.
- 한 폴더에 쓰는 프로세스는 하나만: 출력 폴더에 잠금 파일(variant_eval.lock, 명령·PID·시작 시각)을 원자적으로
  만들고 끝나면(예외 포함) 지운다. prep·judge·report 와 같은 잠금이다. 이미 있으면 종료 2.
  같은 (id, arm)은 결과 파일에 두 번 쓰지 않는다.
"""

from __future__ import annotations

import argparse
import asyncio
import os
import sys
import time
import types
from pathlib import Path

TUTIPAL_AI = Path(__file__).resolve().parents[2]
if str(TUTIPAL_AI) not in sys.path:
    sys.path.insert(0, str(TUTIPAL_AI))

import httpx

from data_tools.common import output_dir_problem
from eval.variant_eval import (
    ARMS,
    GENERATIONS,
    ORIGINALS,
    EvalStateError,
    append_generation,
    fingerprint_problem,
    load_jsonl,
    load_originals,
    run_fingerprint,
    run_lock,
    write_run_fingerprint,
)
from eval.variant_request import patch_chat_body

_model_calls = 0

# 생성 결과를 바꿀 수 있는 코드. 이 중 하나라도 바뀌면 같은 폴더에 이어 쓰지 않는다.
GENERATION_CODE = (
    TUTIPAL_AI / "app" / "services" / "question_variant_service.py",
    TUTIPAL_AI / "app" / "services" / "inference_service.py",
    TUTIPAL_AI / "app" / "models" / "question_variant.py",
    TUTIPAL_AI / "app" / "clients" / "ollama_client.py",
    Path(__file__).resolve().with_name("variant_request.py"),  # 요청 본문 보정(options·think)
    Path(__file__).resolve(),
)


def effective_think(think: bool | None) -> bool:
    """Ollama 요청에 실제로 실리는 think. --think 지정값이 우선, default 면 서비스 설정 MODEL_THINK(기본 false)."""
    if think is not None:
        return think
    from app.core.settings import load_model_settings

    return load_model_settings().think


def current_fingerprint(model: str, base_url: str, options: dict, think_label: str, think: bool | None,
                        originals_path: Path) -> dict:
    from app.services import question_variant_service as svc

    return run_fingerprint(model=model, base_url=base_url, options=options, think=think_label,
                           think_effective=effective_think(think), originals_path=originals_path,
                           code_paths=list(GENERATION_CODE),
                           prompts=[svc.generate_system("CHOICE"), svc.generate_system("TEXT"), svc.VERIFY_SYSTEM])


def install_ollama_options(options: dict, think: bool | None) -> None:
    """이 프로세스의 app.clients.ollama_client 가 쓰는 httpx 에만 options/think 를 덧붙이는 클라이언트를 끼운다."""
    from app.clients import ollama_client

    class OptionsClient(httpx.AsyncClient):
        def stream(self, method, url, **kwargs):  # type: ignore[override]
            global _model_calls
            body = kwargs.get("json")
            if isinstance(body, dict) and str(url).endswith("/api/chat"):
                _model_calls += 1
                kwargs["json"] = patch_chat_body(body, options, think)
            return super().stream(method, url, **kwargs)

    proxy = types.SimpleNamespace(**{name: getattr(httpx, name) for name in dir(httpx) if not name.startswith("_")})
    proxy.AsyncClient = OptionsClient
    ollama_client.httpx = proxy


async def generate_before(original: dict) -> dict:
    from app.clients.ollama_client import ModelUnavailable
    from app.services import question_variant_service as svc
    from fastapi import HTTPException
    from pydantic import ValidationError

    source = svc.ORIGINAL_ADAPTER.validate_python(original)
    data = source.model_dump(exclude_none=True)
    try:
        svc.require_supported_provider()
        async with asyncio.timeout(svc.WORKFLOW_TIMEOUT_SECONDS):
            raw = await svc._ask_json(svc.generate_system(source.type), {"original": data, "retry_feedback": []})
    except (ModelUnavailable, TimeoutError, HTTPException):
        return {"status": "failed", "attempts": 1, "failure_reasons": ["model_unavailable"], "variant": None}
    try:
        variant = svc.VARIANT_ADAPTER.validate_json(raw)
    except ValidationError:
        return {"status": "failed", "attempts": 1, "failure_reasons": ["invalid_format"], "variant": None,
                "raw": raw[:4000]}
    return {"status": "ok", "attempts": 1, "failure_reasons": [], "variant": variant.model_dump(exclude_none=True)}


async def generate_after(original: dict) -> dict:
    from app.services.question_variant_service import generate_question_variant

    result = await generate_question_variant(original)
    if result.status == "ok":
        return {"status": "ok", "attempts": result.attempts, "failure_reasons": [],
                "variant": result.variant.model_dump(exclude_none=True)}
    return {"status": "failed", "attempts": result.attempts, "failure_reasons": list(result.failure_reasons),
            "variant": None}


async def run(originals: list[dict], out_file: Path, model: str, options: dict, think_label: str) -> None:
    global _model_calls
    done = {(r["id"], r["arm"]) for r in load_jsonl(out_file)} if out_file.exists() else set()
    for row in originals:
        for arm in ARMS:
            if (row["id"], arm) in done:
                continue
            _model_calls = 0
            started = time.perf_counter()
            fn = generate_before if arm == "before" else generate_after
            record = await fn(row["original"])
            record = {"id": row["id"], "arm": arm, "type": row["original"]["type"], **record,
                      "latency_s": round(time.perf_counter() - started, 2), "model_calls": _model_calls,
                      "model": model, "options": options, "think": think_label}
            # 한 줄씩 바로 써서 중단돼도 끝난 결과는 남긴다. 같은 (id, arm)이 이미 있으면 쓰지 않는다.
            if not append_generation(out_file, record):
                print(f"{row['id']} {arm}: 이미 기록돼 있어 덧붙이지 않음", flush=True)
                continue
            done.add((row["id"], arm))
            print(f"{row['id']} {arm}: {record['status']} attempts={record['attempts']} "
                  f"calls={record['model_calls']} {record['latency_s']}s {','.join(record['failure_reasons'])}",
                  flush=True)


def main(argv: list[str] | None = None) -> int:
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            stream.reconfigure(encoding="utf-8")
    parser = argparse.ArgumentParser(description="PT-89 변형 문항 전/후 생성")
    parser.add_argument("--out-dir", required=True)
    parser.add_argument("--originals", default=str(ORIGINALS))
    parser.add_argument("--model", required=True)
    parser.add_argument("--base-url", default="http://127.0.0.1:11434")
    parser.add_argument("--temperature", type=float, default=1.0, help="qwen3.5:4b Modelfile 기본값을 명시해 고정")
    parser.add_argument("--seed", type=int, default=0)
    parser.add_argument("--think", choices=("default", "false", "true"), default="default",
                        help="default=서비스 설정(MODEL_THINK, 기본 false)을 그대로 보냄")
    parser.add_argument("--ids", nargs="*", default=None, help="이 원본 id 만(부분 실행)")
    parser.add_argument("--limit", type=int, default=None, help="앞에서부터 N문항만(스모크용)")
    args = parser.parse_args(argv)
    why = output_dir_problem(args.out_dir)
    if why:
        parser.error(f"--out-dir 는 git 저장소 밖 로컬 폴더여야 한다: {args.out_dir!r} — {why}")
    out = Path(args.out_dir)
    out.mkdir(parents=True, exist_ok=True)
    # 로컬 Ollama 만 쓴다(OpenAI 대체 금지).
    os.environ.update(MODEL_PROVIDER="ollama", MODEL_BASE_URL=args.base_url, MODEL_NAME=args.model)
    os.environ.pop("OPENAI_API_KEY", None)
    options = {"temperature": args.temperature, "seed": args.seed}
    think = None if args.think == "default" else args.think == "true"
    fingerprint = current_fingerprint(args.model, args.base_url, options, args.think, think, Path(args.originals))
    try:
        with run_lock(out, command="generate"):
            # 지문 확인·기록과 결과 추가를 모두 잠금 안에서 한다(동시에 두 프로세스가 같은 폴더를 쓰지 않게).
            problem = fingerprint_problem(out, fingerprint)
            if problem:
                print(problem, file=sys.stderr)
                return 2
            write_run_fingerprint(out, fingerprint)
            install_ollama_options(options, think)
            originals = load_originals(Path(args.originals))
            if args.ids:
                originals = [r for r in originals if r["id"] in set(args.ids)]
            originals = originals[: args.limit]
            asyncio.run(run(originals, out / GENERATIONS, args.model, options, args.think))
    except EvalStateError as exc:
        print(exc, file=sys.stderr)
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
