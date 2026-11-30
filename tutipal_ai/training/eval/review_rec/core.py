"""복습 연결 추천 평가의 순수 함수(네트워크·파일 없음). 하네스(run.py)와 테스트가 같이 쓴다.

용어
- 출발점(anchor): 학생의 복습 기록(화면 요약) 하나.
- 후보: 그 학생의 오답 문항(quiz)과 그 수업의 자료 조각(chunk). id 접두어로 구분한다(``quiz:``, ``chunk:``).
- 순위(ranking): 점수 내림차순 id 목록. 같은 점수는 id 오름차순(재현 가능하게).
"""

from __future__ import annotations

import hashlib
import math
import re
from collections import Counter
from collections.abc import Iterable, Mapping, Sequence
from dataclasses import dataclass

QUIZ = "quiz:"
CHUNK = "chunk:"

BM25_K1 = 1.2
BM25_B = 0.75
RRF_K = 60

# Java 정규식 \s 와 같은 ASCII 공백만(RagEvalBm25.bigrams 와 같은 토큰).
_JAVA_WS = re.compile(r"[ \t\n\x0b\f\r]+")
_SPACES = re.compile(r"\s+")


def kind_of(candidate_id: str) -> str:
    if candidate_id.startswith(QUIZ):
        return "quiz"
    if candidate_id.startswith(CHUNK):
        return "chunk"
    raise ValueError(f"unknown candidate id: {candidate_id}")


# ---------------------------------------------------------------- 신호: BM25 · 코사인


def bigrams(text: str) -> list[str]:
    """RagEvalBm25.bigrams 와 같은 문자 2-gram(소문자, 공백 제거)."""
    t = _JAVA_WS.sub("", text.lower())
    return [t[i:i + 2] for i in range(len(t) - 1)]


def bm25_scores(query: str, docs: Mapping[str, str], k1: float = BM25_K1, b: float = BM25_B) -> dict[str, float]:
    """docs(후보 풀) 안에서 query 의 BM25 점수. 통계(df, 평균 길이)는 이 풀에서만 낸다. 0점은 빼고 돌려준다."""
    if not docs:
        return {}
    tokens = {cid: bigrams(text) for cid, text in docs.items()}
    n_docs = len(tokens)
    avg = sum(len(t) for t in tokens.values()) / n_docs or 1.0
    df: Counter[str] = Counter()
    for t in tokens.values():
        df.update(set(t))
    q_terms = list(dict.fromkeys(bigrams(query)))
    out: dict[str, float] = {}
    for cid, t in tokens.items():
        tf = Counter(t)
        s = 0.0
        for term in q_terms:
            f = tf.get(term, 0)
            if f == 0:
                continue
            n = df[term]
            idf = math.log(1 + (n_docs - n + 0.5) / (n + 0.5))
            s += idf * f * (k1 + 1) / (f + k1 * (1 - b + b * len(t) / avg))
        if s > 0:
            out[cid] = s
    return out


def cosine(u: Sequence[float], v: Sequence[float]) -> float:
    if len(u) != len(v):
        raise ValueError("vector length mismatch")
    dot = sum(a * b for a, b in zip(u, v, strict=True))
    nu = math.sqrt(sum(a * a for a in u))
    nv = math.sqrt(sum(b * b for b in v))
    if nu == 0 or nv == 0:
        return 0.0
    return dot / (nu * nv)


def cosine_scores(query_vec: Sequence[float], vectors: Mapping[str, Sequence[float]],
                  min_sim: float | None = None) -> dict[str, float]:
    out = {cid: cosine(query_vec, v) for cid, v in vectors.items()}
    if min_sim is not None:
        out = {cid: s for cid, s in out.items() if s >= min_sim}
    return out


def ranking(scores: Mapping[str, float], top: int | None = None) -> list[str]:
    """점수 내림차순, 같은 점수는 id 오름차순."""
    ordered = sorted(scores, key=lambda cid: (-scores[cid], cid))
    return ordered if top is None else ordered[:top]


def rrf(rankings: Iterable[Sequence[str]], k: int = RRF_K) -> dict[str, float]:
    """Reciprocal Rank Fusion: 순위 r(1부터)마다 1/(k + r) 를 더한다."""
    out: dict[str, float] = {}
    for rank_list in rankings:
        for r, cid in enumerate(rank_list, 1):
            out[cid] = out.get(cid, 0.0) + 1.0 / (k + r)
    return out


# ---------------------------------------------------------------- 신호: 그래프(DB 사실 관계, LLM 없음)


def normalize_name(text: str) -> str:
    """session_concepts.normalized_name 과 같은 규칙: 소문자 + 공백 하나로."""
    return _SPACES.sub(" ", text).strip().lower()


def mentions(text: str, name: str) -> bool:
    n = normalize_name(name)
    return bool(n) and n in normalize_name(text)


@dataclass(frozen=True)
class GraphInput:
    """한 출발점에 대해 그래프 점수를 내는 데 필요한 DB 사실.

    wrong_quiz_concepts: 이 학생의 (권한 있는) 오답 문항 id -> 개념 id 목록 (quiz_concepts)
    concept_names: 이 수업의 개념 id -> 이름 (session_concepts)
    chunk_texts: 이 수업의 자료 조각 id -> 본문 (material_chunks)
    """

    wrong_quiz_concepts: Mapping[str, Sequence[str]]
    concept_names: Mapping[str, str]
    chunk_texts: Mapping[str, str]


def seed_concepts(summary: str, g: GraphInput, mode: str) -> dict[str, float]:
    """출발 개념과 가중치.

    - ``all``: 설계 초안 문자 그대로. 복습 기록 -> 수업 -> 내 오답 문항 -> 개념. 가중치 = 그 개념이 달린 내 오답 수.
      (출발점 글과 무관하게 학생 단위로 같다.)
    - ``mention``: 요약 글에 개념 이름이 그대로 나오는 이 수업 개념(가중치 1). 하나도 없으면 ``all`` 로 대신한다.
    """
    weights: Counter[str] = Counter()
    for concepts in g.wrong_quiz_concepts.values():
        weights.update(c for c in concepts if c in g.concept_names)
    if mode == "all":
        return dict(weights)
    if mode == "mention":
        hit = {c: 1.0 for c, name in g.concept_names.items() if mentions(summary, name)}
        return hit if hit else dict(weights)
    raise ValueError(f"unknown graph seed mode: {mode}")


def graph_scores(summary: str, g: GraphInput, mode: str = "mention", chunk_factor: float = 0.5) -> dict[str, float]:
    """1홉: 출발 개념이 달린 내 오답 문항(개념마다 가중치만큼). 2홉: 개념 이름이 본문에 나오는 조각(가중치 x chunk_factor).

    0점 후보는 빼고 돌려준다.
    """
    seeds = seed_concepts(summary, g, mode)
    out: dict[str, float] = {}
    for qid, concepts in g.wrong_quiz_concepts.items():
        s = sum(seeds.get(c, 0.0) for c in set(concepts))
        if s > 0:
            out[qid] = s
    for cid, text in g.chunk_texts.items():
        s = sum(w * chunk_factor for c, w in seeds.items() if mentions(text, g.concept_names[c]))
        if s > 0:
            out[cid] = s
    return out


# ---------------------------------------------------------------- 최종 3개


def diversify(ordered: Sequence[str], k: int = 3) -> list[str]:
    """앞에서 k 개를 고르되, 가능하면 문항 1개 이상·자료 1개 이상이 되게 마지막 자리를 바꾼다.

    ordered 에 다른 종류가 없으면 그대로 앞 k 개.
    """
    top = list(ordered[:k])
    if len(top) < k:
        return top
    for need in ("quiz", "chunk"):
        if any(kind_of(c) == need for c in top):
            continue
        alt = next((c for c in ordered[k:] if kind_of(c) == need), None)
        if alt is None:
            continue
        # 바꿀 자리: 뒤에서부터, 남는 종류가 2개 이상인 것
        for i in range(k - 1, -1, -1):
            other = kind_of(top[i])
            if sum(1 for c in top if kind_of(c) == other) >= 2:
                top[i] = alt
                break
    return top


# ---------------------------------------------------------------- 지표


def hit_at(recommended: Sequence[str], gold: set[str], k: int = 3) -> float:
    return 1.0 if any(c in gold for c in recommended[:k]) else 0.0


def precision_at(recommended: Sequence[str], gold: set[str], k: int = 3) -> float:
    """분모는 항상 k(추천이 k 개보다 적어도)."""
    return sum(1 for c in recommended[:k] if c in gold) / k


def item_concepts(candidate_id: str, quiz_concepts: Mapping[str, Sequence[str]],
                  concept_names: Mapping[str, str], chunk_texts: Mapping[str, str]) -> set[str]:
    """후보의 개념: 문항은 태그, 조각은 이 수업 개념 이름이 본문에 나오는 것."""
    if kind_of(candidate_id) == "quiz":
        return set(quiz_concepts.get(candidate_id, ()))
    text = chunk_texts.get(candidate_id, "")
    return {c for c, name in concept_names.items() if mentions(text, name)}


def off_concept_count(recommended: Sequence[str], target: set[str], concepts_of) -> int:
    """추천 중 정답 개념(target)과 겹치는 개념이 하나도 없는 것의 수. concepts_of(id) -> set."""
    return sum(1 for c in recommended if not (concepts_of(c) & target))


# ---------------------------------------------------------------- 권한 · 누출 검사


@dataclass(frozen=True)
class Answer:
    student_id: str
    quiz_id: str
    correct: bool | None


def expected_allowed(student_id: str, record_session: str, student_sessions: Mapping[str, Sequence[str]],
                     answers: Iterable[Answer], quiz_session: Mapping[str, str],
                     chunk_session: Mapping[str, str]) -> set[str]:
    """누출 검사용 기준: 하네스의 후보 풀 코드와 따로, 원자료에서 다시 계산한 허용 후보.

    허용 = (출발점 수업이 학생의 참여 수업일 때만) 그 수업의 내 오답 문항(correct is False) + 그 수업 조각.
    """
    if record_session not in student_sessions.get(student_id, ()):
        return set()
    out = {f"{QUIZ}{a.quiz_id}" for a in answers
           if a.student_id == student_id and a.correct is False and quiz_session.get(a.quiz_id) == record_session}
    out |= {f"{CHUNK}{cid}" for cid, s in chunk_session.items() if s == record_session}
    return out


def leaks(lists: Mapping[str, Sequence[str]], allowed: set[str]) -> list[tuple[str, str]]:
    """(목록 이름, 후보 id) — 허용 밖 후보. 비어 있어야 통과."""
    return [(name, c) for name, items in lists.items() for c in items if c not in allowed]


# ---------------------------------------------------------------- 분리


def stable_hash(seed: str, key: str) -> str:
    return hashlib.sha256(f"{seed}|{key}".encode()).hexdigest()


def split_groups(groups: Mapping[str, str], n_dev: int, seed: str) -> tuple[list[str], list[str]]:
    """그룹(예: 학생) 단위 분리. groups: 그룹 id -> 층(예: 수업). 층마다 번갈아 해시 순으로 n_dev 개를 dev 로.

    입력 순서와 무관하고 같은 seed 면 항상 같은 결과.
    """
    strata: dict[str, list[str]] = {}
    for gid, stratum in groups.items():
        strata.setdefault(stratum, []).append(gid)
    for members in strata.values():
        members.sort(key=lambda g: stable_hash(seed, g))
    order = sorted(strata)
    dev: list[str] = []
    i = 0
    while len(dev) < min(n_dev, len(groups)):
        members = strata[order[i % len(order)]]
        taken = sum(1 for g in dev if groups[g] == order[i % len(order)])
        if taken < len(members):
            dev.append(members[taken])
        i += 1
    dev_set = set(dev)
    return sorted(dev_set), sorted(g for g in groups if g not in dev_set)
