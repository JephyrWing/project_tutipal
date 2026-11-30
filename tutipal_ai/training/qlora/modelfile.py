"""GGUF 옆에 Ollama Modelfile 을 만든다(RENDERER/PARSER qwen3.5, 온도 0, num_ctx 4096).

사용 (tutipal_ai/training 에서, 표준 라이브러리만):
  python -m qlora.modelfile --gguf <폴더>/v4lt129-Q4_K_M.gguf
  ollama create tutipal-grader-v4lt129 -f <폴더>/Modelfile
폴더는 git 작업 트리 밖이어야 한다. 이미 Modelfile 이 있으면 --force 없이는 덮어쓰지 않는다.
"""

from __future__ import annotations

import argparse
from pathlib import Path

from data_tools.common import exit_error, require_outside_repo, utf8_stdout
from qlora import core


def main(argv: list[str] | None = None) -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--gguf", required=True, help="양자화한 GGUF 파일 경로(Modelfile 은 같은 폴더에 만든다)")
    ap.add_argument("--num-ctx", type=int, default=4096)
    ap.add_argument("--force", action="store_true", help="기존 Modelfile 덮어쓰기")
    args = ap.parse_args(argv)
    require_outside_repo(ap, args, "--gguf")
    utf8_stdout()
    gguf = Path(args.gguf)
    if not gguf.is_file():
        exit_error(f"GGUF 파일이 없다: {gguf}")
    try:
        text = core.modelfile_text(gguf.name, num_ctx=args.num_ctx)
    except ValueError as e:
        exit_error(str(e))
    out = gguf.parent / "Modelfile"
    if out.exists() and not args.force:
        exit_error(f"이미 있다(덮어쓰려면 --force): {out}")
    out.write_text(text, encoding="utf-8", newline="\n")
    print(out)


if __name__ == "__main__":
    main()
