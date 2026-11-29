"""qlora_train 이 만든 LoRA 어댑터를 bf16 베이스 가중치에 텐서 하나씩 병합한다.

RAM 절약: 출력 샤드 하나(~--shard-mb)와 텐서 하나만 메모리에 둔다.
결과는 베이스 HF 저장소와 같은 모양(비전 타워·MTP 헤드 포함 같은 텐서 이름, 같은 config·토크나이저·채팅 템플릿)이라
llama.cpp convert_hf_to_gguf.py 가 그대로 읽는다.

사용 (tutipal_ai/training 에서, 학습용 venv 의 python):
  python -m qlora.merge_adapter --adapter <run>/adapter --out <저장소 밖 폴더> [--base <스냅샷 폴더>]
--base 를 안 주면 환경 변수 TUTIPAL_QLORA_BASE, 그것도 없으면 HF 캐시(HF_HUB_CACHE·HF_HOME 반영)의
--model/--revision 스냅샷을 쓴다.
어댑터의 베이스 기록(어댑터 폴더의 base_model.json, <run>/run_meta.json, adapter_config.json)을 모두 모아
서로 모순이면, 또는 --base 의 모델 이름·리비전과 다르면 아무것도 쓰기 전에 종료 코드 2로 끝난다. --base 는 HF 캐시 스냅샷 폴더
(.../models--<org>--<name>/snapshots/<리비전>)여야 이름·리비전을 확인할 수 있다.
어댑터 키 ↔ 베이스 인덱스 대조도 쓰기 전에 끝낸다. 결과는 같은 부모의 <out>.partial 에 쓰고 성공하면 <out> 으로
이름을 바꾼다. 실패하면 임시 폴더를 지우므로 <out> 은 완성됐을 때만 생긴다. <out> 이 이미 있으면 거부한다.

주의: 어댑터는 nf4 로 양자화한 베이스에서 학습했다. bf16 에 병합하는 것은 QLoRA 의 일반적인 방법이지만
"4bit 베이스 + 어댑터" 와 비트 단위로 같지 않다. 평가는 병합·양자화한 모델(Ollama GGUF)로 한다.
학습과 동시에 돌리지 않는다(RAM 부족으로 둘 다 종료된 적 있음).
"""

from __future__ import annotations

import argparse
import json
import os
import shutil
import sys
from pathlib import Path
from typing import Any

from data_tools.common import exit_error, require_outside_repo, utf8_stdout
from qlora import core

BASE_ENV = "TUTIPAL_QLORA_BASE"


def load_base_records(adapter: Path) -> list[tuple[str, dict]]:
    """학습이 남긴 베이스 기록 전부: [(출처, {"model", "revision"})]. 있는 것만 담는다.

    어댑터 폴더의 base_model.json, 그리고 표준 run 구조(<run>/adapter)면 <run>/run_meta.json.
    adapter_config.json 과 함께 core.expected_base 가 서로 맞는지 대조한다. 형식이 깨졌으면 ValueError.
    """
    candidates = [adapter / core.BASE_RECORD]
    if adapter.name == "adapter":
        candidates.append(adapter.parent / core.RUN_META)
    records = []
    for path in candidates:
        if path.is_file():
            obj = json.loads(path.read_text(encoding="utf-8"))
            if not isinstance(obj, dict):
                raise ValueError(f"{path.name} 가 JSON 객체가 아니다")
            records.append((path.name, {"model": obj.get("model"), "revision": obj.get("revision")}))
    return records


def build_parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--adapter", required=True, type=Path, help="adapter_config.json·adapter_model.safetensors 폴더")
    ap.add_argument("--out", required=True, help="병합 결과 폴더(git 작업 트리 밖)")
    ap.add_argument("--base", type=Path, default=os.environ.get(BASE_ENV) or None,
                    help=f"베이스 스냅샷 폴더 (기본: 환경 변수 {BASE_ENV} → HF 캐시)")
    ap.add_argument("--model", default=core.DEFAULT_MODEL)
    ap.add_argument("--revision", default=core.DEFAULT_REVISION)
    ap.add_argument("--shard-mb", type=int, default=1000)
    return ap


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    ap = build_parser()
    args = ap.parse_args(argv)
    require_outside_repo(ap, args, "--out")
    if args.shard_mb < 1:
        ap.error("--shard-mb 는 1 이상")
    if args.base is None:
        try:
            args.base = core.hf_snapshot_dir(args.model, args.revision)
        except ValueError as e:
            ap.error(str(e))
    args.out = Path(args.out)
    return args


def main(argv: list[str] | None = None) -> None:
    args = parse_args(argv)
    utf8_stdout()
    try:
        cfg = json.loads((args.adapter / "adapter_config.json").read_text(encoding="utf-8"))
        expected = core.expected_base(cfg, *load_base_records(args.adapter))
    except (OSError, ValueError) as e:
        exit_error(f"어댑터의 베이스 기록을 확인할 수 없다(읽기 실패 또는 기록끼리 모순): {e}")
    problems = core.base_problems(expected, args.base)
    if problems:  # 출력 폴더를 만들기 전에 멈춘다
        exit_error("어댑터를 학습한 베이스와 --base 가 다르다:\n  " + "\n  ".join(problems))
    if expected[1] is None:
        print(f"주의: 어댑터에 베이스 리비전 기록이 없어 모델 이름({expected[0]})만 확인했다", file=sys.stderr)
    # 쓰기 전에 전부 검사한다: 베이스 인덱스, 어댑터 키(헤더만 읽음) ↔ 인덱스 대조, 출력 위치
    try:
        idx = json.loads((args.base / "model.safetensors.index.json").read_text(encoding="utf-8"))
        weight_map_in = idx["weight_map"]
        if not isinstance(weight_map_in, dict):
            raise ValueError("weight_map 이 객체가 아니다")  # noqa: TRY004 - 입력 형식 오류는 ValueError 로 통일
        plan = core.plan_merge(core.safetensors_keys(args.adapter / "adapter_model.safetensors"), list(weight_map_in))
        scale = core.lora_scale(cfg)
    except (OSError, ValueError, KeyError, TypeError, ZeroDivisionError) as e:
        exit_error(f"병합할 수 없다(아무것도 쓰지 않음): {e!s}")
    partial = partial_dir(args.out)
    if args.out.exists():
        exit_error(f"--out 이 이미 있다(덮어쓰지 않는다): {args.out}")
    if partial.exists():
        exit_error(f"이전 실패의 임시 폴더가 남아 있다. 확인 후 지우고 다시 실행한다: {partial}")
    print(f"adapter: {len(plan)} target weights, r={cfg['r']} alpha={cfg['lora_alpha']} scale={scale}")

    from safetensors import safe_open
    from safetensors.torch import load_file, save_file

    ad = load_file(str(args.adapter / "adapter_model.safetensors"))

    def write(dest: Path) -> int:
        for f in args.base.iterdir():
            if not f.name.endswith(".safetensors") and f.name != "model.safetensors.index.json":
                shutil.copyfile(f, dest / f.name)  # HF 캐시의 심볼릭 링크를 실제 파일로 복사
        shard: dict = {}
        shard_bytes = 0
        shards: list[str] = []
        weight_map: dict[str, str] = {}
        merged = 0

        def flush() -> None:
            nonlocal shard, shard_bytes
            if not shard:
                return
            fn = f"model-{len(shards) + 1:05d}.safetensors"
            save_file(shard, str(dest / fn), metadata={"format": "pt"})
            shards.append(fn)
            for k in shard:
                weight_map[k] = fn
            shard, shard_bytes = {}, 0

        handles = {}
        for name in sorted(weight_map_in):
            src = weight_map_in[name]
            if src not in handles:
                handles[src] = safe_open(str(args.base / src), framework="pt")
            t = handles[src].get_tensor(name)
            if name in plan:
                a, b = ad[plan[name]["A"]], ad[plan[name]["B"]]
                delta = (b.float() @ a.float()) * scale  # [out, r] @ [r, in]
                if delta.shape != t.shape:
                    exit_error(f"shape 불일치 {name}: {tuple(delta.shape)} vs {tuple(t.shape)}")
                t = (t.float() + delta).to(t.dtype)
                merged += 1
            shard[name] = t
            shard_bytes += t.numel() * t.element_size()
            if shard_bytes >= args.shard_mb * 2**20:
                flush()
        flush()
        total = sum((dest / s).stat().st_size for s in shards)
        (dest / "model.safetensors.index.json").write_text(
            json.dumps({"metadata": {"total_size": total}, "weight_map": weight_map}, indent=2), encoding="utf-8")
        if merged != len(plan):  # plan_merge 로 미리 확인했으므로 일어나면 안 된다
            raise RuntimeError(f"병합한 가중치 {merged}개 / 계획 {len(plan)}개")
        return len(shards)

    n_shards = write_atomically(args.out, write)
    print(f"merged {len(plan)} weights into {n_shards} shards -> {args.out}")


def partial_dir(out: Path) -> Path:
    """쓰는 동안 쓰는 임시 폴더: 같은 부모의 <out 이름>.partial (같은 드라이브라 rename 이 원자적이다)."""
    return out.with_name(out.name + ".partial")


def write_atomically(out: Path, write) -> Any:
    """write(임시 폴더) 를 실행한 뒤 성공하면 임시 폴더를 out 으로 rename 한다.

    실패하면(예외·종료 모두) 임시 폴더를 지우고 다시 던진다. out 은 성공했을 때만 생긴다.
    out·임시 폴더가 이미 있으면 FileExistsError(지우거나 덮어쓰지 않는다).
    """
    partial = partial_dir(out)
    if out.exists() or partial.exists():
        raise FileExistsError(f"이미 있다: {out if out.exists() else partial}")
    out.parent.mkdir(parents=True, exist_ok=True)
    partial.mkdir()
    try:
        result = write(partial)
        os.replace(partial, out)
    except BaseException:
        shutil.rmtree(partial, ignore_errors=True)
        raise
    return result


if __name__ == "__main__":
    main()
