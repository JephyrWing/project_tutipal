"""PT-88 주관식 채점: 4bit QLoRA 파인튜닝.

채팅 행({"messages": [system, user, assistant]})으로 LoRA 어댑터를 학습한다.
loss 는 assistant 응답(+ <|im_end|>)에만 건다. 프롬프트 부분은 추론 때와 똑같이 모델의 채팅 템플릿으로
만든다(add_generation_prompt=True, enable_thinking=False). Ollama 에 think=false 로 보내는 형식과 같다.

사용 (tutipal_ai/training 에서, 학습용 venv 의 python):
  python -m qlora.qlora_train --data <train_aug.jsonl> --out <저장소 밖 run 폴더> [--max-steps 30]
  python -m qlora.qlora_train --data ... --out <run 폴더> --resume      # 마지막 체크포인트에서 이어서
  python -m qlora.qlora_train --data ... --stats-only                  # 토큰 길이 분포만
--data 를 안 주면 환경 변수 TUTIPAL_GRADING_TRAIN 을 쓴다(eval.trainmix 와 같은 이름).
베이스 모델을 HF 캐시에 받은 뒤에는 HF_HUB_OFFLINE=1 을 켠다(고정 리비전을 쓴다).

--out 은 git 작업 트리 밖이어야 한다(data_tools 와 같은 검사, 어기면 종료 코드 2).
--resume 은 run_meta.json 의 fingerprint(데이터 sha256·베이스·주요 설정)가 지금과 같을 때만 이어 간다(다르면 종료 2).
--resume 없이 체크포인트가 이미 있는 --out 으로 시작하면 종료 2.
학습 전 검수 시트 check·봉인 누수 검사는 README 절차로 따로 확인한다(여기서 강제하지 않는다).
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import platform
import subprocess
import sys
import threading
import time
from pathlib import Path

from data_tools.common import exit_error, load_jsonl, require_outside_repo, utf8_stdout
from qlora import core

DATA_ENV = "TUTIPAL_GRADING_TRAIN"


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


class GpuSampler(threading.Thread):
    """nvidia-smi 의 GPU 전체 사용 메모리(MiB)를 every 초마다 재서 최댓값을 남긴다."""

    def __init__(self, every: float = 1.0):
        super().__init__(daemon=True)
        self.every, self.peak, self._halt = every, 0, threading.Event()

    def run(self) -> None:
        while not self._halt.is_set():
            try:
                out = subprocess.run(["nvidia-smi", "--query-gpu=memory.used", "--format=csv,noheader,nounits"],
                                     capture_output=True, text=True, timeout=10, check=False).stdout
                self.peak = max(self.peak, int(out.strip().splitlines()[0]))
            except (OSError, ValueError, IndexError, subprocess.SubprocessError):
                pass  # 측정 실패는 학습을 멈출 이유가 아니다
            self._halt.wait(self.every)

    def stop(self) -> None:
        self._halt.set()


def checkpoints(out: Path) -> list[Path]:
    """--out 의 checkpoint-<step> 폴더(step 오름차순)."""
    found = [p for p in out.glob("checkpoint-*") if p.is_dir() and p.name.split("-", 1)[1].isdigit()]
    return sorted(found, key=lambda p: int(p.name.split("-", 1)[1]))


def check_out_state(out: Path, fingerprint: dict, *, resume: bool) -> list[str]:
    """학습을 시작하기 전 --out 상태 확인(읽기만 한다). 막을 이유 목록, 없으면 빈 목록.

    - --resume: run_meta.json 의 fingerprint 가 지금 데이터·베이스·설정과 같아야 하고 체크포인트가 있어야 한다.
    - 새로 시작: 체크포인트가 이미 있으면 거부한다. 나중에 --resume 하면 Trainer 가 step 이 가장 큰
      체크포인트를 고르므로, 남아 있던 다른 run 의 체크포인트를 새 run 의 것으로 이어 쓰게 된다.
    """
    found = checkpoints(out) if out.is_dir() else []
    if not resume:
        if found:
            return [f"체크포인트가 이미 있다({found[-1].name} 등 {len(found)}개). 다른 --out 을 쓰거나 --resume 으로 이어서 한다"]
        return []
    meta_path = out / core.RUN_META
    saved = None
    if meta_path.is_file():
        try:
            saved = json.loads(meta_path.read_text(encoding="utf-8"))
        except (OSError, ValueError):
            return [f"{core.RUN_META} 를 읽을 수 없다(JSON 형식 아님)"]
        if not isinstance(saved, dict):
            return [f"{core.RUN_META} 가 JSON 객체가 아니다"]
    problems = core.resume_problems(saved, fingerprint)
    if not problems and not found:
        problems.append("이어서 할 체크포인트(checkpoint-*)가 없다")
    return problems


def response_only_loss(hidden, labels, lm_head, num_items_in_batch=None):
    """응답 토큰 위치에서만 lm_head 를 돌려 다음 토큰 cross entropy 를 구한다(torch 텐서).

    hidden[:, t] 가 labels[:, t+1] 을 예측한다. 라벨이 IGNORE_INDEX 인 위치는 logits 를 만들지 않는다
    (248k 어휘 x 전체 길이 logits 는 6GB 에 안 들어간다). 합을 num_items_in_batch(누적 배치 전체의 라벨 수,
    Trainer 가 넘김) 또는 이 배치의 라벨 수로 나눈다.
    """
    import torch
    h = hidden[:, :-1, :]
    tgt = labels[:, 1:]
    keep = tgt != core.IGNORE_INDEX
    logits = lm_head(h[keep]).float()
    loss = torch.nn.functional.cross_entropy(logits, tgt[keep], reduction="sum")
    n = num_items_in_batch if num_items_in_batch is not None else keep.sum()
    return loss / n


def peak_rss_mb() -> float:
    import psutil
    mi = psutil.Process().memory_info()
    return round(getattr(mi, "peak_wset", mi.rss) / 2**20, 1)


def build_parser() -> argparse.ArgumentParser:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--data", type=Path, default=os.environ.get(DATA_ENV) or None,
                    help=f"학습 JSONL (기본: 환경 변수 {DATA_ENV})")
    ap.add_argument("--out", help="run 폴더(git 작업 트리 밖). --stats-only 가 아니면 필수")
    ap.add_argument("--model", default=core.DEFAULT_MODEL)
    ap.add_argument("--revision", default=None, help=f"HF 리비전 (기본: {core.DEFAULT_MODEL} 은 고정 리비전)")
    ap.add_argument("--max-steps", type=int, default=-1, help="optimizer step N 번 뒤 멈춤(스모크)")
    ap.add_argument("--epochs", type=float, default=2.0)
    ap.add_argument("--lr", type=float, default=2e-4)
    ap.add_argument("--lora-r", type=int, default=16)
    ap.add_argument("--lora-alpha", type=int, default=None, help="기본 2*r")
    ap.add_argument("--lora-dropout", type=float, default=0.05)
    ap.add_argument("--seq-len", type=int, default=0, help="행당 최대 토큰. 0 = 데이터 분포로 자동(p99 기준)")
    ap.add_argument("--batch", type=int, default=1,
                    help="장치당 마이크로 배치(2 는 약 20%% 빠르지만 6GB VRAM 을 넘어 공유 메모리로 샌다)")
    ap.add_argument("--grad-accum", type=int, default=16, help="유효 배치 = batch x grad-accum (16)")
    ap.add_argument("--warmup-ratio", type=float, default=0.05)
    ap.add_argument("--save-steps", type=int, default=46, help="1,468행 기준 약 반 epoch")
    ap.add_argument("--seed", type=int, default=42)
    ap.add_argument("--resume", action="store_true", help="--out 의 마지막 체크포인트에서 이어서")
    ap.add_argument("--stats-only", action="store_true", help="토큰 길이 분포만 출력하고 끝")
    return ap


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    """인자 검사(무거운 import 전에 끝낸다): --data 필수, --out 은 저장소 밖, 숫자 범위."""
    ap = build_parser()
    args = ap.parse_args(argv)
    if args.data is None:
        ap.error(f"--data 또는 환경 변수 {DATA_ENV} 가 필요하다")
    if not args.stats_only and args.out is None:
        ap.error("--out 이 필요하다(--stats-only 가 아니면)")
    require_outside_repo(ap, args, "--out")
    if args.batch < 1 or args.grad_accum < 1 or args.lora_r < 1 or args.seq_len < 0:
        ap.error("--batch·--grad-accum·--lora-r 은 1 이상, --seq-len 은 0 이상")
    if args.out is not None:
        args.out = Path(args.out)
    return args


def main(argv: list[str] | None = None) -> None:
    args = parse_args(argv)
    utf8_stdout()  # python -I 는 PYTHONIOENCODING 을 무시하고 Windows 기본은 cp949
    t_start = time.time()
    try:
        rows = load_jsonl(args.data)
        core.validate_chat_rows(rows, args.data.name)
    except (OSError, ValueError) as e:
        sys.exit(f"오류: {e}")

    import torch
    import transformers
    from transformers import AutoTokenizer

    revision = args.revision or (core.DEFAULT_REVISION if args.model == core.DEFAULT_MODEL else None)
    data_sha = sha256_file(args.data)
    tok = AutoTokenizer.from_pretrained(args.model, revision=revision)

    def encode(msgs: list[dict]) -> tuple[list[int], list[int]]:
        p_ids = tok(core.render_prompt(tok, msgs), add_special_tokens=False)["input_ids"]
        r_ids = tok(core.reply_text(msgs[-1]["content"]), add_special_tokens=False)["input_ids"]
        return p_ids, r_ids

    enc = [encode(r["messages"]) for r in rows]
    lens = [len(p) + len(r) for p, r in enc]
    stats = {"total": core.percentiles(lens), "reply": core.percentiles([len(r) for _, r in enc])}
    if args.seq_len <= 0:
        args.seq_len = core.auto_seq_len(stats["total"])
    n_trunc = sum(1 for x in lens if x > args.seq_len)
    print(json.dumps({"token_stats": stats, "seq_len": args.seq_len, "dropped_rows": n_trunc}, ensure_ascii=False))
    if args.stats_only:
        return
    fingerprint = core.run_fingerprint(
        data_sha256=data_sha, model=args.model, revision=revision, epochs=args.epochs, lr=args.lr,
        lora_r=args.lora_r, lora_alpha=args.lora_alpha or 2 * args.lora_r, lora_dropout=args.lora_dropout,
        seq_len=args.seq_len, batch=args.batch, grad_accum=args.grad_accum, warmup_ratio=args.warmup_ratio,
        max_steps=args.max_steps, seed=args.seed)
    problems = check_out_state(args.out, fingerprint, resume=args.resume)
    if problems:  # 아무것도 쓰기 전(체크포인트·run_meta 그대로)에 멈춘다
        exit_error("이 --out 으로 학습할 수 없다:\n  " + "\n  ".join(problems))
    args.out.mkdir(parents=True, exist_ok=True)

    examples = [ex for p, r in enc if (ex := core.build_example(p, r, args.seq_len)) is not None]

    from peft import LoraConfig, get_peft_model
    from transformers import (
        BitsAndBytesConfig,
        Trainer,
        TrainerCallback,
        TrainingArguments,
        set_seed,
    )
    set_seed(args.seed)

    bf16 = torch.cuda.is_available() and torch.cuda.is_bf16_supported()
    dtype = torch.bfloat16 if bf16 else torch.float16
    bnb = BitsAndBytesConfig(load_in_4bit=True, bnb_4bit_quant_type="nf4", bnb_4bit_use_double_quant=True,
                             bnb_4bit_compute_dtype=dtype, llm_int8_skip_modules=["lm_head"])

    gpu = GpuSampler()
    gpu.start()
    t_load = time.time()
    model = load_text_model(args.model, revision, bnb, dtype)
    load_sec = round(time.time() - t_load, 1)
    print(f"model loaded in {load_sec}s, cuda alloc {torch.cuda.memory_allocated() / 2**30:.2f} GiB, "
          f"peak RSS {peak_rss_mb()} MB", flush=True)

    model.config.use_cache = False
    model.gradient_checkpointing_enable(gradient_checkpointing_kwargs={"use_reentrant": False})
    model.enable_input_require_grads()
    lcfg = LoraConfig(r=args.lora_r, lora_alpha=args.lora_alpha or 2 * args.lora_r, lora_dropout=args.lora_dropout,
                      bias="none", task_type="CAUSAL_LM", target_modules=core.LORA_TARGET_MODULES)
    model = get_peft_model(model, lcfg)
    model.print_trainable_parameters()

    pad_id = tok.pad_token_id if tok.pad_token_id is not None else tok.eos_token_id

    def collate(batch: list[dict]) -> dict:
        return {k: torch.tensor(v, dtype=torch.long) for k, v in core.pad_batch(batch, pad_id).items()}

    log_path = args.out / "train_log.jsonl"

    class JsonlLog(TrainerCallback):
        def __init__(self) -> None:
            self.t0 = time.time()

        def on_train_begin(self, a, state, control, **kw):
            self.t0 = time.time()

        def on_log(self, a, state, control, logs=None, **kw):
            rec = {"step": state.global_step, "epoch": state.epoch, **(logs or {}),
                   "elapsed_s": round(time.time() - self.t0, 1),
                   "cuda_max_alloc_gib": round(torch.cuda.max_memory_allocated() / 2**30, 3),
                   "nvsmi_peak_mib": gpu.peak, "peak_rss_mb": peak_rss_mb()}
            with open(log_path, "a", encoding="utf-8") as f:
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")

    targs = TrainingArguments(
        output_dir=str(args.out), per_device_train_batch_size=args.batch, gradient_accumulation_steps=args.grad_accum,
        num_train_epochs=args.epochs, max_steps=args.max_steps, learning_rate=args.lr, lr_scheduler_type="cosine",
        warmup_steps=args.warmup_ratio,  # transformers 5: [0,1) 실수는 전체 step 대비 비율
        weight_decay=0.0, max_grad_norm=1.0, optim="paged_adamw_8bit",
        bf16=bf16, fp16=not bf16, logging_steps=1, save_strategy="steps", save_steps=args.save_steps,
        save_total_limit=3, report_to="none", seed=args.seed, data_seed=args.seed, dataloader_num_workers=0,
        remove_unused_columns=False, gradient_checkpointing=False,
    )

    class SliceLossTrainer(Trainer):
        """라벨이 있는 위치에서만 lm_head 를 돌린다. 248k 어휘 x 전체 길이 logits 는 6GB 에 안 들어가고,
        프롬프트 위치는 어차피 마스킹된다."""

        def compute_loss(self, model, inputs, return_outputs=False, num_items_in_batch=None):
            labels = inputs.pop("labels")
            inner = model.get_base_model()
            out = inner.model(input_ids=inputs["input_ids"], attention_mask=inputs["attention_mask"], use_cache=False)
            loss = response_only_loss(out.last_hidden_state, labels, inner.lm_head, num_items_in_batch)
            return (loss, None) if return_outputs else loss

    trainer = SliceLossTrainer(model=model, args=targs, train_dataset=examples, data_collator=collate,
                               callbacks=[JsonlLog()])

    meta_path = args.out / core.RUN_META
    if meta_path.exists():  # 같은 폴더로 이어서·다시 돌릴 때 이전 기록을 남긴다
        meta_path.rename(args.out / f"run_meta.{time.strftime('%Y%m%d-%H%M%S')}.json")
    import accelerate
    import bitsandbytes
    import datasets
    import peft
    meta = {
        "task": "PT-88 grading QLoRA", "started": time.strftime("%Y-%m-%dT%H:%M:%S"),
        "argv": sys.argv, "args": {k: str(v) if isinstance(v, Path) else v for k, v in vars(args).items()},
        "model": args.model, "revision": revision,
        "data": str(args.data), "data_sha256": data_sha, "rows": len(rows), "rows_used": len(examples),
        "rows_dropped_too_long": len(rows) - len(examples), "token_stats": stats, "seed": args.seed,
        "precision": "bf16" if bf16 else "fp16", "quant": "nf4 + double quant, compute " + str(dtype),
        "lora": {"r": lcfg.r, "alpha": lcfg.lora_alpha, "dropout": lcfg.lora_dropout,
                 "target_modules": lcfg.target_modules},
        "versions": {"python": platform.python_version(), "torch": torch.__version__,
                     "cuda": torch.version.cuda, "transformers": transformers.__version__,
                     "peft": peft.__version__, "accelerate": accelerate.__version__,
                     "bitsandbytes": bitsandbytes.__version__, "datasets": datasets.__version__},
        "gpu": torch.cuda.get_device_name(0) if torch.cuda.is_available() else None,
        "load_sec": load_sec, "fingerprint": fingerprint,
    }
    meta_path.write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8")

    resume = None
    if args.resume:
        ckpts = checkpoints(args.out)
        resume = str(ckpts[-1]) if ckpts else None
        print("resume from", resume)
    torch.cuda.reset_peak_memory_stats()
    t_train = time.time()
    result = trainer.train(resume_from_checkpoint=resume)
    train_sec = time.time() - t_train
    trainer.save_model(str(args.out / "adapter"))
    tok.save_pretrained(str(args.out / "adapter"))
    # adapter_config.json 의 revision 은 비어 있으므로 병합(merge_adapter)이 대조할 베이스 식별을 따로 남긴다
    (args.out / "adapter" / core.BASE_RECORD).write_text(
        json.dumps({"model": args.model, "revision": revision}, ensure_ascii=False, indent=2), encoding="utf-8")
    gpu.stop()

    hist = [h for h in trainer.state.log_history if "loss" in h]
    steps_run = trainer.state.global_step - (int(Path(resume).name.split("-")[1]) if resume else 0)
    meta.update({
        "finished": time.strftime("%Y-%m-%dT%H:%M:%S"), "global_step": trainer.state.global_step,
        "train_sec": round(train_sec, 1), "sec_per_step": round(train_sec / max(1, steps_run), 2),
        "rows_per_step": args.batch * args.grad_accum,
        "loss_first": hist[0]["loss"] if hist else None, "loss_last": hist[-1]["loss"] if hist else None,
        "loss_first5_mean": round(sum(h["loss"] for h in hist[:5]) / max(1, len(hist[:5])), 4),
        "loss_last5_mean": round(sum(h["loss"] for h in hist[-5:]) / max(1, len(hist[-5:])), 4),
        "cuda_max_alloc_gib": round(torch.cuda.max_memory_allocated() / 2**30, 3),
        "cuda_max_reserved_gib": round(torch.cuda.max_memory_reserved() / 2**30, 3),
        "nvsmi_peak_mib": gpu.peak, "peak_rss_mb": peak_rss_mb(),
        "total_wall_sec": round(time.time() - t_start, 1), "train_metrics": result.metrics,
    })
    meta_path.write_text(json.dumps(meta, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps({k: meta[k] for k in ["global_step", "train_sec", "sec_per_step", "loss_first5_mean",
                                           "loss_last5_mean", "cuda_max_alloc_gib", "nvsmi_peak_mib", "peak_rss_mb"]}))


def load_text_model(name, revision, bnb, dtype):
    """Qwen3.5 의 언어 모델만 불러온다(HF 저장소는 이미지-텍스트 모델).

    비전 타워·MTP 헤드 가중치는 건너뛰어(unexpected keys) VRAM·RAM 을 아낀다.
    max_memory 는 6GB 노트북 GPU(RTX 3060 Laptop) 기준이다.
    """
    from transformers import AutoConfig, AutoModelForCausalLM
    cfg = AutoConfig.from_pretrained(name, revision=revision)
    kw = {"revision": revision, "quantization_config": bnb, "dtype": dtype, "device_map": {"": 0},
          "low_cpu_mem_usage": True, "max_memory": {0: "5.5GiB", "cpu": "3GiB"}}
    if getattr(cfg, "text_config", None) is not None and cfg.model_type.startswith("qwen3_5"):
        from transformers import Qwen3_5ForCausalLM
        return Qwen3_5ForCausalLM.from_pretrained(name, config=cfg.text_config,
                                                  key_mapping={r"^model\.language_model\.": "model."}, **kw)
    return AutoModelForCausalLM.from_pretrained(name, **kw)


if __name__ == "__main__":
    main()
