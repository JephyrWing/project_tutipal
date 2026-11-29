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
