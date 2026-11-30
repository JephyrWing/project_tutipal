"""PT-89 ① 생성 요청 보정(평가 프로세스 전용).

생성 결과를 바꾸는 코드라 eval.variant_generate 의 실행 지문(GENERATION_CODE)에 이 파일 해시가 들어간다.
집계·판정 코드(eval.variant_eval)와 분리해, 집계 코드만 바뀌었을 때는 생성 재개가 막히지 않게 한다.
"""

from __future__ import annotations


def patch_chat_body(body: dict, options: dict, think: bool | None) -> dict:
    """Ollama /api/chat 요청 본문에 고정 options 를 합치고, think 가 None 이 아니면 지정한 새 본문을 돌려준다.

    think 가 None 이면 서비스가 보낸 think 를 그대로 둔다(PR #110 이후 ollama_client 는 MODEL_THINK 를 명시).
    원래 본문은 바꾸지 않는다.
    """
    patched = {**body, "options": {**(body.get("options") or {}), **options}}
    if think is not None:
        patched["think"] = think
    return patched
