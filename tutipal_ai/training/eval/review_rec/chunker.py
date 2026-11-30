"""char800-v1 조각 나누기의 파이썬 이식.

원본: tutipal_back/src/main/java/.../materials/service/Chunker.java ``split(String text, int size, int overlap)``
과 RagEvalMain.chunks(쪽마다 split(page.text, 800, 100)). 결과가 같은지는 ragEval 임베딩 캐시의
sha256(조각 글)과 대조해 확인한다(``verify_against_cache``).

Java 와 맞추려고 일부러 지킨 점:
- ``\\s`` 대신 Java 정규식 기본 공백 집합(ASCII)만 쓴다.
- strip 은 Java ``String.strip()``(Character.isWhitespace)과 같은 집합으로 한다.
"""

from __future__ import annotations

import hashlib
import json
import re
from dataclasses import dataclass
from pathlib import Path

SIZE = 800
OVERLAP = 100
MIN_CHARS = 20
CHUNKER_ID = "char800-v1"

_SPACES_TABS = re.compile(r"[ \t]+")
_MANY_NEWLINES = re.compile(r"\n{3,}")
# Java Character.isWhitespace: 공백 문자 중 줄바꿈 금지 공백(NBSP 등)은 제외.
_JAVA_WS = "".join(
    chr(c) for c in range(0x3000 + 1)
    if chr(c).isspace() and chr(c) not in (" ", " ", " ")
) + "\x1c\x1d\x1e\x1f"


def java_strip(text: str) -> str:
    return text.strip(_JAVA_WS)


def split(text: str, size: int = SIZE, overlap: int = OVERLAP) -> list[str]:
    """Chunker.split(text, size, overlap)와 같은 결과.

    Java 길이·자르기는 UTF-16 단위라 보조 평면 문자(이모지 등)가 있으면 경계가 달라진다. 그런 글은 같은 결과를
    보장할 수 없으므로 ValueError 로 거부한다(이번 코퍼스에는 없다).
    """
    if any(ord(ch) > 0xFFFF for ch in text):
        raise ValueError("supplementary-plane characters: Java UTF-16 chunk boundaries cannot be reproduced")
    clean =java_strip(_MANY_NEWLINES.sub("\n\n", _SPACES_TABS.sub(" ", text.replace("\r\n", "\n"))))
    out: list[str] = []
    cur = ""
    paras = clean.split("\n\n")
    while paras and paras[-1] == "":  # Java String.split 은 끝의 빈 문자열을 버린다
        paras.pop()
    for para in paras:
        for i in range(0, len(para), size):
            piece = para[i:i + size]
            if cur and len(cur) + len(piece) > size:
                out.append(java_strip(cur))
                cur = cur[max(0, len(cur) - overlap):]
            cur += piece + "\n\n"
    if java_strip(cur):
        out.append(java_strip(cur))
    return [s for s in out if len(s) >= MIN_CHARS]


@dataclass(frozen=True)
class Chunk:
    chunk_id: str
    session: str
    filename: str
    page: int | None
    content: str

    @property
    def sha256(self) -> str:
        return sha256_text(self.content)


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _pages(path: Path) -> list[tuple[int | None, str]]:
    if path.suffix.lower() != ".pdf":
        return [(None, path.read_bytes().decode("utf-8"))]
    from pypdf import PdfReader  # PDF 가 있을 때만 필요

    reader = PdfReader(str(path))
    return [(i + 1, page.extract_text() or "") for i, page in enumerate(reader.pages)]


def corpus_chunks(corpus_dir: Path, sessions: tuple[str, ...] = ("session-a", "session-b")) -> list[Chunk]:
    """RagEvalMain.corpus() + chunks(.., char800-v1): 세션 폴더의 파일을 이름순으로, 쪽마다 조각낸다."""
    out: list[Chunk] = []
    for session in sessions:
        for path in sorted((corpus_dir / session).iterdir(), key=lambda p: p.name):
            if not path.is_file():
                continue
            n = 0
            for page, text in _pages(path):
                for content in split(text):
                    n += 1
                    out.append(Chunk(f"{path.stem}#{n:02d}", session, path.name, page, content))
    return out


def cached_shas(cache_file: Path, kind: str = CHUNKER_ID) -> set[str]:
    """ragEval 임베딩 캐시(embeddings.jsonl)에서 해당 조각 방식의 sha256 집합(읽기만)."""
    shas: set[str] = set()
    with cache_file.open(encoding="utf-8") as f:
        for line in f:
            if line.strip():
                row = json.loads(line)
                if row.get("kind") == kind:
                    shas.add(row["sha"])
    return shas


def verify_against_cache(chunks: list[Chunk], shas: set[str]) -> list[Chunk]:
    """캐시에 없는(= Java 결과와 글이 다른) 조각 목록."""
    return [c for c in chunks if c.sha256 not in shas]
