"""PT-88 QLoRA 스크립트(qlora/)의 순수 로직 테스트. torch·transformers 없이 돈다(torch 가 필요한 것만 skip).

GPU·모델·Ollama 를 쓰지 않는다. 출력 경로는 저장소 안의 존재하지 않는 하위 폴더만 쓰고, 만들어지지 않았는지 본다.
"""

import json
import re
import subprocess
import sys
import uuid
from pathlib import Path

import pytest

from qlora import check_data, core, infer_samples, merge_adapter, modelfile, qlora_train

TRAINING = Path(__file__).resolve().parents[1]
REPO = Path(__file__).resolve().parents[3]
QUIZAI = REPO / "tutipal_back/src/main/java/com/my/tutipal_back/learning/quiz/service/QuizAi.java"


def _inside_repo_missing() -> Path:
    return TRAINING / f"_qlora_should_not_exist_{uuid.uuid4().hex[:8]}"


def _java_text_block(path: Path, name: str) -> str:
    """Java 텍스트 블록 상수를 꺼내 들여쓰기를 걷어 낸다(test_report_and_run 과 같은 방식)."""
    src = path.read_text(encoding="utf-8")
    m = re.search(rf'{name}\s*=\s*"""\n(.*?)""";', src, re.DOTALL)
    assert m, f"{name} 상수를 찾지 못함"
    lines = m.group(1).split("\n")
    indent = min(len(l) - len(l.lstrip()) for l in lines if l.strip())
    return "\n".join(l[indent:] for l in lines).rstrip("\n")


def _row(label=True, system=None, reply=None):
    item = {"question": "스택이란?", "model_answer": "LIFO 구조다.", "student_answer": "나중에 넣은 것이 먼저 나와요."}
    content = reply if reply is not None else json.dumps(
        {"reason": "핵심이 같다.", "correct": label, "feedback": "좋아요."}, ensure_ascii=False)
    return {**item, "label": label, "kind": "paraphrase", "source": "Synthetic",
            "messages": [{"role": "system", "content": system if system is not None else core.GRADE_SYSTEM},
                         {"role": "user", "content": core.grade_user_message(item)},
                         {"role": "assistant", "content": content}]}


# ---------- 학습 프롬프트 = 백엔드 프롬프트 ----------


def test_training_system_prompt_matches_backend_quizai():
    assert core.GRADE_SYSTEM == _java_text_block(QUIZAI, "GRADE_SYSTEM")


def test_training_user_layout_matches_backend_quizai_grade():
    src = QUIZAI.read_text(encoding="utf-8")
    assert '"<question>" + question + "</question>\\n<model_answer>" + modelAnswer' in src
    assert '"</model_answer>\\n<student_answer>" + studentAnswer + "</student_answer>"' in src
    msgs = infer_samples.sample_messages("Q", "M", "S")
    assert msgs == [{"role": "system", "content": core.GRADE_SYSTEM},
                    {"role": "user", "content": "<question>Q</question>\n<model_answer>M</model_answer>\n"
                                                "<student_answer>S</student_answer>"}]


def test_check_rows_passes_matching_rows():
    s = check_data.check_rows([_row(True), _row(False)])
    assert check_data.problems(s) == 0
    assert s["rows"] == 2 and s["label"] == {"True": 1, "False": 1}


def test_check_rows_counts_each_mismatch():
    rows = [_row(system=core.GRADE_SYSTEM + " "),
            _row(reply=json.dumps({"correct": True, "reason": "r", "feedback": "f"})),  # 키 순서
            _row(label=False, reply=json.dumps({"reason": "r", "correct": True, "feedback": "f"})),  # 라벨 다름
            {**_row(), "student_answer": "다른 답"}]
    s = check_data.check_rows(rows)
    assert (s["bad_system"], s["bad_reply"], s["bad_user"]) == (1, 2, 1)
    two_turn = {**_row(), "messages": _row()["messages"][1:]}
    assert check_data.check_rows([two_turn])["bad_roles"] == 1


@pytest.mark.parametrize("messages", [
    ["문자열 항목", *_row()["messages"]],                      # 객체가 아닌 항목이 섞임
    [*_row()["messages"][:2], {"role": "assistant", "content": 1}],  # content 가 문자열이 아님
    [{"content": "x"}, *_row()["messages"][1:]],               # role 없음
    "messages 가 문자열",
    None,
])
def test_check_rows_counts_malformed_messages_without_crashing(messages):
    s = check_data.check_rows([{**_row(), "messages": messages}, _row()])
    assert s["bad_messages"] == 1 and check_data.problems(s) == 1


def test_check_data_cli_malformed_messages_exit_1(tmp_path):
    f = tmp_path / "bad.jsonl"
    f.write_text(json.dumps({**_row(), "messages": [1, 2, 3]}) + "\n", encoding="utf-8")
    with pytest.raises(SystemExit) as exc:
        check_data.main(["--data", str(f), "--quizai", str(QUIZAI)])
    assert exc.value.code == 1


def test_check_data_cli_exit_codes(tmp_path):
    good = tmp_path / "good.jsonl"
    good.write_text(json.dumps(_row(), ensure_ascii=False) + "\n", encoding="utf-8")
    bad = tmp_path / "bad.jsonl"
    bad.write_text(json.dumps(_row(system="다른 프롬프트"), ensure_ascii=False) + "\n", encoding="utf-8")
    for path, code in ((good, 0), (bad, 1)):
        with pytest.raises(SystemExit) as exc:
            check_data.main(["--data", str(path), "--quizai", str(QUIZAI)])
        assert exc.value.code == code
    with pytest.raises(SystemExit) as exc:
        check_data.main(["--data", str(tmp_path / "none.jsonl"), "--quizai", str(QUIZAI)])
    assert exc.value.code == 2


# ---------- 채팅 템플릿: enable_thinking=False ----------

# Qwen3.5-4B(rev 851bf6e8) chat_template.jinja 끝부분의 생성 시작 조건과 같은 문자열. 앞부분은 단순화했다.
QWEN35_TEMPLATE_TAIL = r"""{%- for m in messages %}{{- '<|im_start|>' + m.role + '\n' + m.content + '<|im_end|>\n' }}{%- endfor %}
{%- if add_generation_prompt %}
    {{- '<|im_start|>assistant\n' }}
    {%- if enable_thinking is defined and enable_thinking is false %}
        {{- '<think>\n\n</think>\n\n' }}
    {%- else %}
        {{- '<think>\n' }}
    {%- endif %}
{%- endif %}"""


class RecordingTok:
    def __init__(self, result=None, template=None, drop_kwargs=()):
        self.calls, self.result, self.template, self.drop = [], result, template, set(drop_kwargs)

    def apply_chat_template(self, conversation, **kwargs):
        self.calls.append((conversation, kwargs))
        if self.template is None:
            return self.result
        jinja2 = pytest.importorskip("jinja2")
        variables = {k: v for k, v in kwargs.items() if k != "tokenize" and k not in self.drop}
        return jinja2.Environment().from_string(self.template).render(messages=conversation, **variables)


def test_chat_template_kwargs_are_inference_format():
    assert core.CHAT_TEMPLATE_KWARGS == {"tokenize": False, "add_generation_prompt": True, "enable_thinking": False}
    assert core.NO_THINK_GENERATION_SUFFIX == "<|im_start|>assistant\n<think>\n\n</think>\n\n"


def test_render_prompt_drops_assistant_turn_and_passes_no_think():
    msgs = _row()["messages"]
    tok = RecordingTok(result="x" + core.NO_THINK_GENERATION_SUFFIX)
    assert core.render_prompt(tok, msgs).endswith(core.NO_THINK_GENERATION_SUFFIX)
    conversation, kwargs = tok.calls[0]
    assert conversation == msgs[:-1]
    assert kwargs == {"tokenize": False, "add_generation_prompt": True, "enable_thinking": False}


def test_render_prompt_with_qwen35_condition_string():
    msgs = _row()["messages"]
    prompt = core.render_prompt(RecordingTok(template=QWEN35_TEMPLATE_TAIL), msgs)
    assert prompt.startswith("<|im_start|>system\n" + core.GRADE_SYSTEM + "<|im_end|>\n")
    assert prompt.endswith("<|im_end|>\n<|im_start|>assistant\n<think>\n\n</think>\n\n")
    assert msgs[-1]["content"] not in prompt


def test_render_prompt_refuses_template_that_ignores_enable_thinking():
    tok = RecordingTok(template=QWEN35_TEMPLATE_TAIL, drop_kwargs={"enable_thinking"})
    with pytest.raises(ValueError, match="enable_thinking"):
        core.render_prompt(tok, _row()["messages"])


def test_reply_text_appends_im_end():
    assert core.reply_text('{"a": 1}') == '{"a": 1}<|im_end|>'


# ---------- loss 마스킹·패딩 ----------


def test_build_example_masks_prompt_and_trains_reply():
    ex = core.build_example([1, 2, 3], [7, 8], seq_len=5)
    assert ex == {"input_ids": [1, 2, 3, 7, 8], "labels": [-100, -100, -100, 7, 8]}


def test_build_example_drops_too_long_rows_instead_of_cutting():
    assert core.build_example([1, 2, 3], [7, 8], seq_len=4) is None
    with pytest.raises(ValueError):
        core.build_example([1], [], seq_len=4)


def test_pad_batch_right_pads_with_ignored_labels():
    a = core.build_example([1, 2], [9], 10)
    b = core.build_example([1], [9, 8, 7], 10)
    out = core.pad_batch([a, b], pad_id=0)
    assert out["input_ids"] == [[1, 2, 9, 0], [1, 9, 8, 7]]
    assert out["labels"] == [[-100, -100, 9, -100], [-100, 9, 8, 7]]
    assert out["attention_mask"] == [[1, 1, 1, 0], [1, 1, 1, 1]]


def test_pad_batch_to_torch_when_available():
    torch = pytest.importorskip("torch")
    out = core.pad_batch([core.build_example([1], [2], 4)], pad_id=0)
    t = {k: torch.tensor(v, dtype=torch.long) for k, v in out.items()}
    assert t["labels"].tolist() == [[-100, 2]]


@pytest.mark.parametrize(("p99", "mx", "want"), [
    (940, 1129, 1152),   # v3 데이터: 최댓값까지 담는다
    (905, 1050, 1088),   # v4 데이터(2026-11-29 학습)
    (500, 2000, 512),    # 이상치가 크면 p99 로 자른다
    (3000, 3100, 2048),  # 상한
])
def test_auto_seq_len(p99, mx, want):
    assert core.auto_seq_len({"p99": p99, "max": mx}) == want


def test_percentiles():
    s = core.percentiles(list(range(1, 101)))
    assert (s["min"], s["p50"], s["p90"], s["p99"], s["max"], s["mean"]) == (1, 50, 90, 99, 100, 50.5)
    with pytest.raises(ValueError):
        core.percentiles([])


def test_validate_chat_rows():
    core.validate_chat_rows([_row()])
    with pytest.raises(ValueError, match="x.jsonl:2"):
        core.validate_chat_rows([_row(), {"messages": _row()["messages"][:2]}], "x.jsonl")
    with pytest.raises(ValueError):
        core.validate_chat_rows([])


def test_parse_grade_reply():
    assert core.parse_grade_reply('{"reason": "r", "correct": false, "feedback": "f"}')[1] is True
    assert core.parse_grade_reply('{"reason": "r", "correct": "false", "feedback": "f"}')[1] is False
    assert core.parse_grade_reply("not json") == (None, False)
    assert core.parse_grade_reply("[1]") == (None, False)


# ---------- Modelfile ----------


def test_modelfile_text():
    assert core.modelfile_text("v4lt129-Q4_K_M.gguf") == (
        "FROM ./v4lt129-Q4_K_M.gguf\n"
        "TEMPLATE {{ .Prompt }}\n"
        "RENDERER qwen3.5\n"
        "PARSER qwen3.5\n"
        "PARAMETER temperature 0\n"
        "PARAMETER num_ctx 4096\n")


@pytest.mark.parametrize("name", ["../x.gguf", "dir/x.gguf", "x.bin", "x.gguf\nPARAMETER num_ctx 1", "", ".gguf"])
def test_modelfile_text_rejects_paths_and_injection(name):
    with pytest.raises(ValueError):
        core.modelfile_text(name)


def test_modelfile_cli_writes_next_to_gguf_and_keeps_existing(tmp_path, capsys):
    gguf = tmp_path / "m-Q4_K_M.gguf"
    gguf.write_bytes(b"GGUF")
    modelfile.main(["--gguf", str(gguf)])
    assert (tmp_path / "Modelfile").read_text(encoding="utf-8") == core.modelfile_text(gguf.name)
    capsys.readouterr()
    with pytest.raises(SystemExit) as exc:
        modelfile.main(["--gguf", str(gguf)])
    assert exc.value.code == 2
    modelfile.main(["--gguf", str(gguf), "--force"])


# ---------- 출력 경로 가드(git 작업 트리 밖) ----------


def test_train_out_inside_repo_is_refused_before_heavy_imports(tmp_path):
    target = _inside_repo_missing()
    with pytest.raises(SystemExit) as exc:
        qlora_train.parse_args(["--data", str(tmp_path / "d.jsonl"), "--out", str(target)])
    assert exc.value.code == 2
    assert not target.exists()


def test_train_out_outside_repo_is_allowed(tmp_path):
    args = qlora_train.parse_args(["--data", str(tmp_path / "d.jsonl"), "--out", str(tmp_path / "run")])
    assert args.out == tmp_path / "run" and args.epochs == 2.0 and args.lr == 2e-4
    assert (args.lora_r, args.seed, args.batch, args.grad_accum) == (16, 42, 1, 16)


def test_train_requires_out_unless_stats_only_and_reads_data_env(tmp_path, monkeypatch):
    with pytest.raises(SystemExit) as exc:
        qlora_train.parse_args(["--data", str(tmp_path / "d.jsonl")])
    assert exc.value.code == 2
    monkeypatch.setenv(qlora_train.DATA_ENV, str(tmp_path / "env.jsonl"))
    args = qlora_train.parse_args(["--stats-only"])
    assert args.data == tmp_path / "env.jsonl" and args.out is None
    monkeypatch.delenv(qlora_train.DATA_ENV)
    with pytest.raises(SystemExit) as exc:
        qlora_train.parse_args(["--stats-only"])
    assert exc.value.code == 2


def test_merge_out_inside_repo_is_refused(tmp_path):
    target = _inside_repo_missing()
    with pytest.raises(SystemExit) as exc:
        merge_adapter.parse_args(["--adapter", str(tmp_path), "--out", str(target), "--base", str(tmp_path)])
    assert exc.value.code == 2
    assert not target.exists()


def test_merge_base_defaults_to_hf_cache(tmp_path, monkeypatch):
    monkeypatch.delenv(merge_adapter.BASE_ENV, raising=False)
    monkeypatch.setenv("HF_HUB_CACHE", str(tmp_path / "hub"))
    args = merge_adapter.parse_args(["--adapter", str(tmp_path), "--out", str(tmp_path / "merged")])
    assert args.base == (tmp_path / "hub" / "models--Qwen--Qwen3.5-4B" / "snapshots" / core.DEFAULT_REVISION)


def test_modelfile_gguf_inside_repo_is_refused():
    with pytest.raises(SystemExit) as exc:
        modelfile.main(["--gguf", str(_inside_repo_missing() / "x.gguf")])
    assert exc.value.code == 2


# ---------- 병합 도우미 ----------


def test_hf_snapshot_dir_env_precedence(tmp_path):
    rev = core.DEFAULT_REVISION
    tail = Path("models--Qwen--Qwen3.5-4B") / "snapshots" / rev
    assert core.hf_snapshot_dir(core.DEFAULT_MODEL, rev, {"HF_HUB_CACHE": str(tmp_path / "a"),
                                                          "HF_HOME": str(tmp_path / "b")}) == tmp_path / "a" / tail
    assert core.hf_snapshot_dir(core.DEFAULT_MODEL, rev, {"HF_HOME": str(tmp_path / "b")}) == tmp_path / "b/hub" / tail
    assert core.hf_snapshot_dir(core.DEFAULT_MODEL, rev, {}) == Path.home() / ".cache/huggingface/hub" / tail
    with pytest.raises(ValueError):
        core.hf_snapshot_dir(core.DEFAULT_MODEL, "main", {})


def test_adapter_key_to_base():
    key = "base_model.model.model.layers.3.linear_attn.in_proj_qkv.lora_A.weight"
    assert core.adapter_key_to_base(key) == ("model.language_model.layers.3.linear_attn.in_proj_qkv.weight", "A")
    assert core.adapter_key_to_base(key.replace("lora_A", "lora_B"))[1] == "B"
    with pytest.raises(ValueError):
        core.adapter_key_to_base("base_model.model.lm_head.lora_A.weight")
    assert core.lora_scale({"r": 16, "lora_alpha": 32}) == 2.0


# ---------- --resume: 체크포인트와 지금 인자 대조 ----------


def _fp(**over):
    kw = {"data_sha256": "a" * 64, "model": core.DEFAULT_MODEL, "revision": core.DEFAULT_REVISION, "epochs": 2,
          "lr": 2e-4, "lora_r": 16, "lora_alpha": 32, "lora_dropout": 0.05, "seq_len": 1088, "batch": 1,
          "grad_accum": 16, "warmup_ratio": 0.05, "max_steps": -1, "seed": 42} | over
    return core.run_fingerprint(**kw)


def _saved(fp):
    return json.loads(json.dumps({"task": "PT-88 grading QLoRA", "fingerprint": fp}))  # 파일에 쓴 뒤 읽은 모양


def test_resume_fingerprint_matches_after_json_roundtrip():
    assert core.resume_problems(_saved(_fp()), _fp()) == []
    assert core.resume_problems(_saved(_fp(epochs=2.0)), _fp(epochs=2)) == []


def test_resume_refuses_different_data():
    problems = core.resume_problems(_saved(_fp()), _fp(data_sha256="b" * 64))
    assert len(problems) == 1 and problems[0].startswith("data_sha256:")


@pytest.mark.parametrize(("key", "value"), [("lr", 1e-4), ("lora_r", 8), ("lora_alpha", 16), ("seq_len", 1152),
                                            ("grad_accum", 8), ("seed", 7), ("epochs", 3), ("revision", "c" * 40)])
def test_resume_refuses_different_setting(key, value):
    problems = core.resume_problems(_saved(_fp()), _fp(**{key: value}))
    assert [p.split(":")[0] for p in problems] == [key]


def test_resume_refuses_missing_meta_or_fingerprint():
    assert "run_meta.json" in core.resume_problems(None, _fp())[0]
    assert "fingerprint" in core.resume_problems({"task": "old run"}, _fp())[0]
    saved = _saved(_fp())
    saved["fingerprint"]["extra"] = 1  # 저장 쪽에만 있는 키도 차이로 본다
    assert core.resume_problems(saved, _fp()) == ["extra: 체크포인트 1 / 지금 None"]


def _run_dir(tmp_path, fp=None, ckpts=("checkpoint-46", "checkpoint-92")):
    out = tmp_path / "run"
    out.mkdir()
    for name in ckpts:
        (out / name).mkdir()
        (out / name / "adapter_model.safetensors").write_bytes(b"ckpt")
    if fp is not None:
        (out / core.RUN_META).write_text(json.dumps({"fingerprint": fp}), encoding="utf-8")
    return out


def _snapshot(path):
    return sorted((str(p.relative_to(path)), p.read_bytes() if p.is_file() else None) for p in path.rglob("*"))


def test_check_out_state_resume_ok_and_mismatch_leaves_files(tmp_path):
    out = _run_dir(tmp_path, _fp())
    assert qlora_train.check_out_state(out, _fp(), resume=True) == []
    assert [p.name for p in qlora_train.checkpoints(out)] == ["checkpoint-46", "checkpoint-92"]
    before = _snapshot(out)
    problems = qlora_train.check_out_state(out, _fp(data_sha256="b" * 64, lr=1e-4), resume=True)
    assert [p.split(":")[0] for p in problems] == ["data_sha256", "lr"]
    assert _snapshot(out) == before


def test_check_out_state_resume_needs_meta_and_checkpoint(tmp_path):
    assert "run_meta.json" in qlora_train.check_out_state(_run_dir(tmp_path), _fp(), resume=True)[0]
    out = tmp_path / "run"
    (out / core.RUN_META).write_text("{not json", encoding="utf-8")
    assert "JSON" in qlora_train.check_out_state(out, _fp(), resume=True)[0]
    empty = tmp_path / "empty"
    empty.mkdir()
    (empty / core.RUN_META).write_text(json.dumps({"fingerprint": _fp()}), encoding="utf-8")
    assert "체크포인트" in qlora_train.check_out_state(empty, _fp(), resume=True)[0]


def test_check_out_state_fresh_start_refuses_leftover_checkpoints(tmp_path):
    assert qlora_train.check_out_state(tmp_path / "new", _fp(), resume=False) == []
    out = _run_dir(tmp_path, _fp())
    assert "checkpoint-92" in qlora_train.check_out_state(out, _fp(), resume=False)[0]


# ---------- 병합: 어댑터의 베이스와 --base 대조 ----------

REV_A, REV_B = "a" * 40, "b" * 40


def _snap(root, model=core.DEFAULT_MODEL, rev=REV_A):
    return Path(root) / "hub" / ("models--" + model.replace("/", "--")) / "snapshots" / rev


def test_snapshot_identity(tmp_path):
    assert core.snapshot_identity(_snap(tmp_path)) == (core.DEFAULT_MODEL, REV_A)
    assert core.snapshot_identity(str(_snap(tmp_path)) + "/") == (core.DEFAULT_MODEL, REV_A)
    assert core.snapshot_identity(tmp_path / "merged") is None
    assert core.snapshot_identity(_snap(tmp_path, rev="main")) is None


CFG = {"base_model_name_or_path": core.DEFAULT_MODEL, "revision": None}
BASE_JSON = ("base_model.json", {"model": core.DEFAULT_MODEL, "revision": REV_A})
RUN_META_REC = ("run_meta.json", {"model": core.DEFAULT_MODEL, "revision": REV_A})


def test_expected_base_all_three_records_agree():
    assert core.expected_base(CFG, BASE_JSON, RUN_META_REC) == (core.DEFAULT_MODEL, REV_A)
    assert core.expected_base(CFG) == (core.DEFAULT_MODEL, None)


def test_expected_base_refuses_base_model_json_that_disagrees():
    other_name = ("base_model.json", {"model": "Qwen/Qwen3.5-9B", "revision": REV_A})
    with pytest.raises(ValueError, match="이름.*base_model.json=Qwen/Qwen3.5-9B"):
        core.expected_base(CFG, other_name, RUN_META_REC)
    other_rev = ("base_model.json", {"model": core.DEFAULT_MODEL, "revision": REV_B})
    with pytest.raises(ValueError, match="리비전"):
        core.expected_base(CFG, other_rev, RUN_META_REC)


def test_expected_base_refuses_adapter_config_that_disagrees(tmp_path):
    with pytest.raises(ValueError, match="adapter_config.json=Qwen/Other"):
        core.expected_base({"base_model_name_or_path": "Qwen/Other"}, BASE_JSON, RUN_META_REC)
    cfg_rev = {"base_model_name_or_path": core.DEFAULT_MODEL, "revision": REV_B}
    with pytest.raises(ValueError, match="리비전"):
        core.expected_base(cfg_rev, BASE_JSON)
    cfg_snap = {"base_model_name_or_path": str(_snap(tmp_path, rev=REV_B)), "revision": None}
    with pytest.raises(ValueError, match="리비전"):
        core.expected_base(cfg_snap, BASE_JSON)


def test_expected_base_ignores_missing_fields():
    no_rev = ("run_meta.json", {"model": core.DEFAULT_MODEL.lower(), "revision": None})
    assert core.expected_base(CFG, no_rev) == (core.DEFAULT_MODEL, None)  # 리비전 기록 없음, 이름은 대소문자 무시
    assert core.expected_base(CFG, no_rev, BASE_JSON) == (core.DEFAULT_MODEL, REV_A)  # 일부만 리비전 있음
    no_name = ("base_model.json", {"model": None, "revision": REV_A})
    assert core.expected_base(CFG, no_name) == (core.DEFAULT_MODEL, REV_A)
    with pytest.raises(ValueError):
        core.expected_base({})


def test_expected_base_reads_local_snapshot_used_in_training(tmp_path):
    cfg = {"base_model_name_or_path": str(_snap(tmp_path, rev=REV_B)), "revision": None}
    assert core.expected_base(cfg) == (core.DEFAULT_MODEL, REV_B)


def test_base_problems(tmp_path):
    assert core.base_problems((core.DEFAULT_MODEL, REV_A), _snap(tmp_path)) == []
    assert core.base_problems((core.DEFAULT_MODEL.lower(), None), _snap(tmp_path)) == []  # 리비전 기록 없음: 이름만
    assert [p.split(":")[0] for p in core.base_problems((core.DEFAULT_MODEL, REV_B), _snap(tmp_path))] == ["리비전"]
    assert [p.split(":")[0] for p in core.base_problems(("Qwen/Qwen3.5-9B", REV_A), _snap(tmp_path))] == ["모델"]
    assert "알 수 없다" in core.base_problems((core.DEFAULT_MODEL, REV_A), tmp_path / "copied")[0]
    local = tmp_path / "my-base"
    assert core.base_problems((str(local), None), local) == []


def _adapter(tmp_path, record=None, run_meta=None, cfg_base=core.DEFAULT_MODEL):
    adapter = tmp_path / "run" / "adapter"
    adapter.mkdir(parents=True)
    (adapter / "adapter_config.json").write_text(
        json.dumps({"base_model_name_or_path": cfg_base, "revision": None, "r": 16, "lora_alpha": 32}),
        encoding="utf-8")
    if record is not None:
        (adapter / core.BASE_RECORD).write_text(json.dumps(record), encoding="utf-8")
    if run_meta is not None:
        (adapter.parent / core.RUN_META).write_text(json.dumps(run_meta), encoding="utf-8")
    return adapter


def test_load_base_records_collects_all(tmp_path):
    rec = {"model": core.DEFAULT_MODEL, "revision": REV_A}
    a = _adapter(tmp_path / "1", record=rec, run_meta={"model": "other/model", "revision": REV_B, "seed": 42})
    assert merge_adapter.load_base_records(a) == [
        ("base_model.json", rec), ("run_meta.json", {"model": "other/model", "revision": REV_B})]
    b = _adapter(tmp_path / "2", run_meta={"model": core.DEFAULT_MODEL, "revision": REV_B})
    assert merge_adapter.load_base_records(b) == [("run_meta.json", {"model": core.DEFAULT_MODEL, "revision": REV_B})]
    assert merge_adapter.load_base_records(_adapter(tmp_path / "3")) == []
    bad = _adapter(tmp_path / "4")
    (bad / core.BASE_RECORD).write_text("[1]", encoding="utf-8")
    with pytest.raises(ValueError):
        merge_adapter.load_base_records(bad)


def test_merge_refuses_contradicting_records_before_writing(tmp_path, capsys):
    adapter = _adapter(tmp_path, record={"model": core.DEFAULT_MODEL, "revision": REV_A},
                       run_meta={"model": core.DEFAULT_MODEL, "revision": REV_B})
    base = _snap(tmp_path, rev=REV_A)
    base.mkdir(parents=True)
    (base / "model.safetensors.index.json").write_text('{"weight_map": {}}', encoding="utf-8")
    out = tmp_path / "merged"
    with pytest.raises(SystemExit) as exc:
        merge_adapter.main(["--adapter", str(adapter), "--out", str(out), "--base", str(base)])
    assert exc.value.code == 2
    assert "모순" in capsys.readouterr().err
    assert not out.exists()


def test_merge_refuses_base_mismatch_before_writing(tmp_path, capsys):
    adapter = _adapter(tmp_path, record={"model": core.DEFAULT_MODEL, "revision": REV_A})
    base = _snap(tmp_path, rev=REV_B)
    base.mkdir(parents=True)
    (base / "model.safetensors.index.json").write_text('{"weight_map": {}}', encoding="utf-8")
    out = tmp_path / "merged"
    with pytest.raises(SystemExit) as exc:
        merge_adapter.main(["--adapter", str(adapter), "--out", str(out), "--base", str(base)])
    assert exc.value.code == 2
    assert "리비전" in capsys.readouterr().err
    assert not out.exists()


def test_merge_refuses_unidentifiable_base(tmp_path):
    adapter = _adapter(tmp_path, record={"model": core.DEFAULT_MODEL, "revision": REV_A})
    base = tmp_path / "copied-base"
    base.mkdir()
    with pytest.raises(SystemExit) as exc:
        merge_adapter.main(["--adapter", str(adapter), "--out", str(tmp_path / "merged"), "--base", str(base)])
    assert exc.value.code == 2
    assert not (tmp_path / "merged").exists()


# ---------- 병합: 쓰기 전 대조, 임시 폴더 → rename ----------

KEY_A = "base_model.model.model.layers.0.mlp.down_proj.lora_A.weight"
KEY_B = KEY_A.replace("lora_A", "lora_B")
BASE_NAME = "model.language_model.layers.0.mlp.down_proj.weight"


def _fake_safetensors(path, keys):
    header = json.dumps({k: {"dtype": "F32", "shape": [1], "data_offsets": [0, 4]} for k in keys}
                        | {"__metadata__": {"format": "pt"}}).encode()
    path.write_bytes(len(header).to_bytes(8, "little") + header + b"\0" * 4)


def test_safetensors_keys_reads_header_only(tmp_path):
    f = tmp_path / "a.safetensors"
    _fake_safetensors(f, [KEY_A, KEY_B])
    assert core.safetensors_keys(f) == [KEY_A, KEY_B]
    for raw in (b"", b"\x05\0\0\0\0\0\0\0{}", (2**40).to_bytes(8, "little"), (2).to_bytes(8, "little") + b"[]"):
        (tmp_path / "bad.safetensors").write_bytes(raw)
        with pytest.raises(ValueError):
            core.safetensors_keys(tmp_path / "bad.safetensors")


def test_plan_merge():
    assert core.plan_merge([KEY_A, KEY_B], [BASE_NAME, "lm_head.weight"]) == {BASE_NAME: {"A": KEY_A, "B": KEY_B}}
    with pytest.raises(ValueError, match="베이스 인덱스에 없는"):
        core.plan_merge([KEY_A, KEY_B], ["lm_head.weight"])
    with pytest.raises(ValueError, match="짝"):
        core.plan_merge([KEY_A], [BASE_NAME])
    with pytest.raises(ValueError):
        core.plan_merge([], [BASE_NAME])
    with pytest.raises(ValueError):
        core.plan_merge(["base_model.model.lm_head.lora_A.weight"], [BASE_NAME])


def test_write_atomically_success_leaves_only_final_folder(tmp_path):
    out = tmp_path / "merged"

    def write(dest):
        (dest / "model-00001.safetensors").write_bytes(b"x")
        return 1

    assert merge_adapter.write_atomically(out, write) == 1
    assert (out / "model-00001.safetensors").read_bytes() == b"x"
    assert not merge_adapter.partial_dir(out).exists()


@pytest.mark.parametrize("error", [RuntimeError("disk full"), SystemExit(2)])
def test_write_atomically_failure_leaves_nothing(tmp_path, error):
    out = tmp_path / "merged"

    def write(dest):
        (dest / "model-00001.safetensors").write_bytes(b"half")
        raise error

    with pytest.raises(type(error)):
        merge_adapter.write_atomically(out, write)
    assert not out.exists()
    assert not merge_adapter.partial_dir(out).exists()


def test_write_atomically_refuses_existing_folders(tmp_path):
    out = tmp_path / "merged"
    out.mkdir()
    (out / "keep.txt").write_text("keep", encoding="utf-8")
    with pytest.raises(FileExistsError):
        merge_adapter.write_atomically(out, lambda d: None)
    assert (out / "keep.txt").read_text(encoding="utf-8") == "keep"


def _merge_inputs(tmp_path, adapter_keys, base_names):
    adapter = _adapter(tmp_path, record={"model": core.DEFAULT_MODEL, "revision": REV_A})
    _fake_safetensors(adapter / "adapter_model.safetensors", adapter_keys)
    base = _snap(tmp_path, rev=REV_A)
    base.mkdir(parents=True)
    (base / "model.safetensors.index.json").write_text(
        json.dumps({"weight_map": {n: "model-00001.safetensors" for n in base_names}}), encoding="utf-8")
    return adapter, base


def test_merge_missing_base_weight_exits_2_before_writing(tmp_path, capsys):
    adapter, base = _merge_inputs(tmp_path, [KEY_A, KEY_B], ["lm_head.weight"])
    out = tmp_path / "merged"
    with pytest.raises(SystemExit) as exc:
        merge_adapter.main(["--adapter", str(adapter), "--out", str(out), "--base", str(base)])
    assert exc.value.code == 2
    assert "베이스 인덱스에 없는" in capsys.readouterr().err
    assert not out.exists()
    assert not merge_adapter.partial_dir(out).exists()


def test_merge_refuses_existing_out_or_partial(tmp_path):
    adapter, base = _merge_inputs(tmp_path, [KEY_A, KEY_B], [BASE_NAME])
    out = tmp_path / "merged"
    merge_adapter.partial_dir(out).mkdir()
    with pytest.raises(SystemExit) as exc:
        merge_adapter.main(["--adapter", str(adapter), "--out", str(out), "--base", str(base)])
    assert exc.value.code == 2
    assert not out.exists()


def test_merge_end_to_end_with_safetensors(tmp_path):
    torch = pytest.importorskip("torch")
    st = pytest.importorskip("safetensors.torch")
    adapter, base = _merge_inputs(tmp_path, [KEY_A, KEY_B], [BASE_NAME, "lm_head.weight"])
    a, b = torch.ones(2, 3), torch.full((4, 2), 0.5)
    st.save_file({KEY_A: a, KEY_B: b}, str(adapter / "adapter_model.safetensors"))
    w, head = torch.zeros(4, 3, dtype=torch.bfloat16), torch.ones(5, 3, dtype=torch.bfloat16)
    st.save_file({BASE_NAME: w, "lm_head.weight": head}, str(base / "model-00001.safetensors"))
    (base / "config.json").write_text("{}", encoding="utf-8")
    out = tmp_path / "merged"
    merge_adapter.main(["--adapter", str(adapter), "--out", str(out), "--base", str(base)])
    assert not merge_adapter.partial_dir(out).exists()
    assert (out / "config.json").exists()
    index = json.loads((out / "model.safetensors.index.json").read_text(encoding="utf-8"))
    merged = st.load_file(str(out / index["weight_map"][BASE_NAME]))[BASE_NAME]
    assert torch.allclose(merged.float(), (b @ a) * 2.0)  # scale = alpha 32 / r 16


# ---------- 응답 부분만 loss (torch 가 있을 때만) ----------


def test_response_only_loss_counts_only_response_tokens():
    torch = pytest.importorskip("torch")
    torch.manual_seed(0)
    vocab, dim = 11, 4
    head = torch.nn.Linear(dim, vocab, bias=False)
    hidden = torch.randn(2, 5, dim)
    labels = torch.tensor([[-100, -100, 3, 4, -100], [-100, -100, -100, 7, 8]])
    loss = qlora_train.response_only_loss(hidden, labels, head)
    full = head(hidden[:, :-1, :]).reshape(-1, vocab)
    want = torch.nn.functional.cross_entropy(full, labels[:, 1:].reshape(-1), ignore_index=-100)
    assert torch.allclose(loss, want)
    # 다음 라벨이 -100 인 위치(프롬프트·패딩)의 hidden 을 바꿔도 loss 는 같다
    changed = hidden.clone()
    changed[0, 0] += 100.0   # 다음 라벨 labels[0,1] = -100
    changed[1, 1] -= 50.0    # 다음 라벨 labels[1,2] = -100
    changed[:, -1] += 9.0    # 마지막 위치는 예측할 다음 토큰이 없다
    assert torch.allclose(qlora_train.response_only_loss(changed, labels, head), loss)
    # 응답 위치를 바꾸면 달라진다
    moved = hidden.clone()
    moved[0, 1] += 1.0       # labels[0,2] = 3 을 예측하는 위치
    assert not torch.allclose(qlora_train.response_only_loss(moved, labels, head), loss)
    # 누적 배치 라벨 수를 받으면 그 수로 나눈다(합 / n)
    assert torch.allclose(qlora_train.response_only_loss(hidden, labels, head, 8), want * 4 / 8)


def test_lora_targets_cover_attention_deltanet_and_mlp():
    pat = re.compile(core.LORA_TARGET_MODULES)
    for name in ("model.layers.3.self_attn.q_proj", "model.layers.0.linear_attn.in_proj_qkv",
                 "model.layers.0.linear_attn.out_proj", "model.layers.31.mlp.down_proj"):
        assert pat.fullmatch(name)
    assert not pat.fullmatch("lm_head")


# ---------- CLI 도움말: Windows 기본 콘솔(cp949)에서 깨지지 않음 ----------


@pytest.mark.parametrize("module", [qlora_train, merge_adapter, infer_samples, check_data, modelfile])
def test_help_text_is_cp949_safe(module, capsys):
    """--help 는 utf8_stdout() 전에 출력되므로 cp949 로 못 쓰는 글자(— 등)가 있으면 UnicodeEncodeError 가 난다."""
    with pytest.raises(SystemExit) as exc:
        module.main(["--help"])
    assert exc.value.code == 0
    capsys.readouterr().out.encode("cp949")


# ---------- 무거운 의존성 없이 import ----------


def test_scripts_import_without_torch_or_transformers():
    code = ("import sys; sys.path.insert(0, sys.argv[1]);"
            "import qlora.qlora_train, qlora.merge_adapter, qlora.infer_samples, qlora.check_data, qlora.modelfile;"
            "heavy = [m for m in ('torch', 'transformers', 'peft', 'safetensors', 'bitsandbytes') if m in sys.modules];"
            "print(heavy)")
    out = subprocess.run([sys.executable, "-I", "-B", "-c", code, str(TRAINING)], capture_output=True, text=True,
                         check=True, timeout=120).stdout.strip()
    assert out == "[]"
