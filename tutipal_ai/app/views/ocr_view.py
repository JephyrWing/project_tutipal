from pydantic import BaseModel


class OcrView(BaseModel):
    # "ollama:<model>": which model read the page (kept with the material for re-indexing decisions).
    model: str
    text: str
    # True when the text was capped (model output limit or MAX_TEXT_CHARS): the page may have more text.
    truncated: bool
