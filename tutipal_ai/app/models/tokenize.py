from typing import Annotated

from pydantic import BaseModel, ConfigDict, Field, StrictStr, StringConstraints

MAX_TEXTS = 64
MAX_TEXT_CHARS = 4000

# Empty or blank texts are allowed and come back as []: a chunk or query without content words has no tokens.
Text = Annotated[StrictStr, StringConstraints(max_length=MAX_TEXT_CHARS)]


class TokenizeRequest(BaseModel):
    """POST /v1/tokenize (docs/AI_WORKFLOW_CONTRACT.md 3.3). Any violation is 400, never 422."""

    model_config = ConfigDict(extra="forbid")

    texts: list[Text] = Field(min_length=1, max_length=MAX_TEXTS)
