"""POST /v1/ocr: one rendered material page in, the text the vision model reads out (docs/AI_WORKFLOW_CONTRACT.md 3.2)."""
import base64
import binascii

from pydantic import BaseModel, ConfigDict, Field, field_validator

# Base64 PNG/JPEG. Spring renders pages 1400 px wide (about 0.3-1 MB); the cap leaves room below the 4.5 MB body limit.
MAX_IMAGE_BASE64 = 3_000_000


class OcrRequest(BaseModel):
    model_config = ConfigDict(extra="forbid")

    image: str = Field(min_length=1, max_length=MAX_IMAGE_BASE64)

    @field_validator("image")
    @classmethod
    def validate_image(cls, image: str) -> str:
        try:
            raw = base64.b64decode(image, validate=True)
        except (ValueError, binascii.Error) as error:
            raise ValueError("image must be base64 JPEG or PNG") from error
        if not (raw.startswith(b"\xff\xd8\xff") or raw.startswith(b"\x89PNG\r\n\x1a\n")):
            raise ValueError("image must be JPEG or PNG")
        return image
