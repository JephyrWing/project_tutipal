from pydantic import BaseModel


class TokenizeView(BaseModel):
    """tokens[i] belongs to texts[i] (same order, same length). tokenizer names the exact rule set and versions."""

    tokenizer: str
    tokens: list[list[str]]
