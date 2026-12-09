import hmac
import os

from fastapi import Header, HTTPException
from starlette.responses import JSONResponse
from starlette.types import ASGIApp, Receive, Scope, Send

from app.core.settings import load_model_settings

UNAUTHORIZED_DETAIL = "internal authentication required"


def internal_only(x_internal_key: str = Header(default="")) -> None:
    """추론 API는 Spring과 같은 내부 키를 보낸 경우에만 허용한다."""
    expected = load_model_settings().internal_key
    if not expected or not hmac.compare_digest(x_internal_key.encode(), expected.encode()):
        raise HTTPException(status_code=401, detail=UNAUTHORIZED_DETAIL)


def _key_matches(sent: bytes) -> bool:
    # Same variable and comparison as internal_only, but reads only AI_INTERNAL_KEY so an unrelated bad model setting
    # cannot turn the pre-check into a 500 (internal_only still runs afterwards on the route).
    expected = os.getenv("AI_INTERNAL_KEY", "").strip()
    return bool(expected) and hmac.compare_digest(sent, expected.encode())


class InternalKeyPrecheck:
    """Header-only X-Internal-Key check for every /v1/ request, before any body byte is read.

    Outermost middleware: an unauthenticated request gets 401 without InferenceBodyLimit buffering up to 4.5 MB first
    (no 413 for unauthenticated large bodies, no slow body processed before auth). The route dependency internal_only
    stays as the second check.
    """

    def __init__(self, app: ASGIApp) -> None:
        self.app = app

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if scope["type"] != "http" or not scope["path"].startswith("/v1/"):
            await self.app(scope, receive, send)
            return
        sent = b""
        for name, value in scope.get("headers", []):
            if name.lower() == b"x-internal-key":
                sent = value
                break
        if not _key_matches(sent):
            response = JSONResponse(status_code=401, content={"detail": UNAUTHORIZED_DETAIL})
            await response(scope, receive, send)
            return
        await self.app(scope, receive, send)
