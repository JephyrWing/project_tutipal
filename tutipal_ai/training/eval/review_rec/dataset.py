"""평가 데이터(저장소 밖 JSONL 정본)를 읽어 후보 풀을 만든다.

폴더 구성(``--data``):
  authored/concepts.jsonl, quizzes.jsonl, students.jsonl, answers.jsonl, records.jsonl, pairs.jsonl  (AI 작성 원자료)
  chunks.jsonl                 (build 가 코퍼스에서 만든 char800-v1 조각)
  anchors_{dev,sealed}.jsonl   (출발점 + 정답, Codex 초안 라벨)
  pairs_{dev,sealed}.jsonl     (PT-53 요약 쌍 + 라벨)
"""

from __future__ import annotations

import os
from dataclasses import dataclass, field
from pathlib import Path

from data_tools.common import load_jsonl

from . import core


@dataclass
class World:
    concepts: dict[str, dict]                  # concept_id -> row
    quizzes: dict[str, dict]                   # quiz_id -> row
    chunks: dict[str, dict]                    # chunk_id -> row
    student_sessions: dict[str, list[str]]
    answers: list[core.Answer]
    records: dict[str, dict]                   # record_id -> row
    _by_student: dict[str, dict[str, bool | None]] = field(default_factory=dict, repr=False)

    def __post_init__(self) -> None:
        for a in self.answers:
            self._by_student.setdefault(a.student_id, {})[a.quiz_id] = a.correct

    # --- 후보 텍스트
    def text(self, candidate_id: str) -> str:
        if core.kind_of(candidate_id) == "quiz":
            return self.quizzes[candidate_id[len(core.QUIZ):]]["question"]
        return self.chunks[candidate_id[len(core.CHUNK):]]["content"]

    def concept_names(self, session: str) -> dict[str, str]:
        return {cid: c["name"] for cid, c in self.concepts.items() if c["session"] == session}

    def quiz_concepts(self) -> dict[str, list[str]]:
        return {f"{core.QUIZ}{qid}": list(q["concept_ids"]) for qid, q in self.quizzes.items()}

    # --- 권한(운영에서 SQL WHERE 로 할 일): 본인 오답 · 참여 수업만
    def pool(self, record_id: str) -> list[str]:
        rec = self.records[record_id]
        student, session = rec["student_id"], rec["session"]
        if session not in self.student_sessions.get(student, []):
            return []
        mine = self._by_student.get(student, {})
        quizzes = [f"{core.QUIZ}{qid}" for qid, q in self.quizzes.items()
                   if q["session"] == session and mine.get(qid) is False]
        chunks = [f"{core.CHUNK}{cid}" for cid, c in self.chunks.items() if c["session"] == session]
        return sorted(quizzes) + sorted(chunks)

    def graph_input(self, record_id: str, pool: list[str]) -> core.GraphInput:
        session = self.records[record_id]["session"]
        qc = self.quiz_concepts()
        return core.GraphInput(
            wrong_quiz_concepts={c: qc[c] for c in pool if core.kind_of(c) == "quiz"},
            concept_names=self.concept_names(session),
            chunk_texts={c: self.text(c) for c in pool if core.kind_of(c) == "chunk"},
        )

    def expected_allowed(self, record_id: str) -> set[str]:
        rec = self.records[record_id]
        return core.expected_allowed(
            rec["student_id"], rec["session"], self.student_sessions, self.answers,
            {qid: q["session"] for qid, q in self.quizzes.items()},
            {cid: c["session"] for cid, c in self.chunks.items()},
        )


def load_world(data: str | os.PathLike) -> World:
    d = Path(data)
    a = d / "authored"
    concepts = {r["concept_id"]: r for r in load_jsonl(a / "concepts.jsonl", ("concept_id", "session", "name"))}
    quizzes = {r["quiz_id"]: r for r in load_jsonl(a / "quizzes.jsonl", ("quiz_id", "session", "question",
                                                                          "concept_ids"))}
    for q in quizzes.values():
        for c in q["concept_ids"]:
            if c not in concepts or concepts[c]["session"] != q["session"]:
                raise ValueError(f"{q['quiz_id']}: concept {c} is not a concept of {q['session']}")
    chunks = {r["chunk_id"]: r for r in load_jsonl(d / "chunks.jsonl", ("chunk_id", "session", "content"))}
    students = {r["student_id"]: list(r["sessions"]) for r in load_jsonl(a / "students.jsonl",
                                                                         ("student_id", "sessions"))}
    answers = [core.Answer(r["student_id"], r["quiz_id"], r["correct"])
               for r in load_jsonl(a / "answers.jsonl", ("student_id", "quiz_id", "correct"))]
    records = {r["record_id"]: r for r in load_jsonl(a / "records.jsonl", ("record_id", "student_id", "session",
                                                                           "summary"))}
    for r in records.values():
        if len(r["summary"]) > 500:
            raise ValueError(f"{r['record_id']}: summary longer than 500 (review_items.summary)")
    return World(concepts, quizzes, chunks, students, answers, records)
