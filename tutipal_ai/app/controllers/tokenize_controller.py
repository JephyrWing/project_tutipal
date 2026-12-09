from fastapi import APIRouter, Depends, Request

from app.core.security import internal_only
from app.services import tokenize_service
from app.views.tokenize_view import TokenizeView

# Local Kiwi analysis, independent of the model provider (no require_supported_provider), like /v1/rerank.
router = APIRouter(prefix="/v1", dependencies=[Depends(internal_only)])


@router.post("/tokenize", response_model=TokenizeView)
async def tokenize(http: Request) -> TokenizeView:
    # The body is parsed here, not by FastAPI, so a bad body is 400 (the frozen contract) instead of 422.
    # InternalKeyPrecheck (middleware) and internal_only both run before this, so an unauthenticated request is 401
    # before any body byte is read.
    request = tokenize_service.parse_request(await http.body())
    return await tokenize_service.tokenize(request, http.is_disconnected)
