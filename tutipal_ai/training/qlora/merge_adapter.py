"""qlora_train 이 만든 LoRA 어댑터를 bf16 베이스 가중치에 텐서 하나씩 병합한다.

RAM 절약: 출력 샤드 하나(~--shard-mb)와 텐서 하나만 메모리에 둔다.
결과는 베이스 HF 저장소와 같은 모양(비전 타워·MTP 헤드 포함 같은 텐서 이름, 같은 config·토크나이저·채팅 템플릿)이라
llama.cpp convert_hf_to_gguf.py 가 그대로 읽는다.

사용 (tutipal_ai/training 에서, 학습용 venv 의 python):
  python -m qlora.merge_adapter --adapter <run>/adapter --out <저장소 밖 폴더> [--base <스냅샷 폴더>]
--base 를 안 주면 환경 변수 TUTIPAL_QLORA_BASE, 그것도 없으면 HF 캐시(HF_HUB_CACHE·HF_HOME 반영)의
--model/--revision 스냅샷을 쓴다.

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

from data_tools.common import require_outside_repo, utf8_stdout
from qlora import core

BASE_ENV = "TUTIPAL_QLORA_BASE"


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
    if not (args.base / "model.safetensors.index.json").is_file():
        sys.exit(f"오류: 베이스 스냅샷에 model.safetensors.index.json 이 없다: {args.base}")

    from safetensors import safe_open
    from safetensors.torch import load_file, save_file

    cfg = json.loads((args.adapter / "adapter_config.json").read_text(encoding="utf-8"))
    scale = core.lora_scale(cfg)
    ad = load_file(str(args.adapter / "adapter_model.safetensors"))
    pairs: dict[str, dict] = {}
    for k, v in ad.items():
        try:
            name, side = core.adapter_key_to_base(k)
        except ValueError as e:
            sys.exit(f"오류: {e}")
        pairs.setdefault(name, {})[side] = v
    broken = [n for n, p in pairs.items() if set(p) != {"A", "B"}]
    if broken:
        sys.exit(f"오류: lora_A·lora_B 짝이 안 맞는 가중치: {broken[:5]}")
    print(f"adapter: {len(pairs)} target weights, r={cfg['r']} alpha={cfg['lora_alpha']} scale={scale}")

    args.out.mkdir(parents=True, exist_ok=True)
    for f in args.base.iterdir():
        if not f.name.endswith(".safetensors") and f.name != "model.safetensors.index.json":
            shutil.copyfile(f, args.out / f.name)  # HF 캐시의 심볼릭 링크를 실제 파일로 복사

    idx = json.loads((args.base / "model.safetensors.index.json").read_text(encoding="utf-8"))
    names = sorted(idx["weight_map"])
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
        save_file(shard, str(args.out / fn), metadata={"format": "pt"})
        shards.append(fn)
        for k in shard:
            weight_map[k] = fn
        shard, shard_bytes = {}, 0

    handles = {}
    for name in names:
        src = idx["weight_map"][name]
        if src not in handles:
            handles[src] = safe_open(str(args.base / src), framework="pt")
        t = handles[src].get_tensor(name)
        if name in pairs:
            p = pairs.pop(name)
            delta = (p["B"].float() @ p["A"].float()) * scale  # [out, r] @ [r, in]
            if delta.shape != t.shape:
                sys.exit(f"오류: shape 불일치 {name}: {tuple(delta.shape)} vs {tuple(t.shape)}")
            t = (t.float() + delta).to(t.dtype)
            merged += 1
        shard[name] = t
        shard_bytes += t.numel() * t.element_size()
        if shard_bytes >= args.shard_mb * 2**20:
            flush()
    flush()
    total = sum((args.out / s).stat().st_size for s in shards)
    (args.out / "model.safetensors.index.json").write_text(
        json.dumps({"metadata": {"total_size": total}, "weight_map": weight_map}, indent=2), encoding="utf-8")
    if pairs:
        sys.exit(f"오류: 베이스에 없는 어댑터 가중치: {list(pairs)[:5]}")
    print(f"merged {merged} weights into {len(shards)} shards -> {args.out}")


if __name__ == "__main__":
    main()
