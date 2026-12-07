from fastapi import APIRouter, Depends

from app.core.security import internal_only
from app.models.ocr import OcrRequest
from app.services import ocr_service
from app.views.ocr_view import OcrView

router = APIRouter(prefix="/v1", dependencies=[Depends(internal_only)])


@router.post("/ocr", response_model=OcrView)
async def ocr(request: OcrRequest) -> OcrView:
    return OcrView(**await ocr_service.ocr(request))
