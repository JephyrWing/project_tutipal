# Agent action eval set: label guide

Synthetic text only. Never copy real student chats or teammates' messages.

## The decision being tested

A student asks the class learning helper a question. Before the helper answers, the class
server (Spring) has already searched the class materials **with the question itself** and
attached up to 5 hits (`materials`, possibly none). The helper now decides one action:

- `search`: ask the server to search the class materials again with a new query, because the
  attached materials are missing, off-topic, or lack what the question needs, **and** the
  question is about the class content (a concept, code, an exercise, what was taught).
- `answer`: answer now, because the attached materials already cover the question, **or** the
  question does not need class materials at all (thanks, greetings, "can you explain more
  simply?" about the previous answer, study-plan or motivation talk, how to use the helper).

`round` is how many extra searches already happened (0 or 1). On round 1 the materials are the
result of the previous extra search; `previous_queries` lists the queries used. The label rules
do not change with the round.

## Row format (JSONL, one object per line, UTF-8)

```json
{"id": "...", "topic": "자바 기초 - 반복문", "question": "...", "round": 0, "previous_queries": [],
 "materials": [{"source": "3주차_반복문.pdf", "page": 4, "content": "..."}],
 "action": "search", "category": "off_topic", "note": "short reason in Korean"}
```

- `topic`: the class session topic, Korean, like a course syllabus line.
- `question`: one student message in Korean, 5 to 200 characters, natural student tone (typos,
  casual endings, code snippets and English error names are fine).
- `materials`: 0 to 5 items; `content` 80 to 400 characters, written like lecture slides or a
  textbook excerpt (Korean, may include short code). `page` an integer or null.
- `round` 0 or 1; when 1, `previous_queries` has exactly one query string, otherwise `[]`.
- `category`, one of:
  - `none_needed`: no materials attached, the question is class content → `search`
  - `none_chat`: no materials attached, the question needs no class material → `answer`
  - `covered`: materials directly answer the question → `answer`
  - `off_topic`: materials are about a different subject or section → `search`
  - `partial`: materials touch the topic but miss the specific thing asked → `search`
  - `covered_chat`: materials attached (any), the question needs no class material → `answer`

## Balance

Per 40 rows: about 7 of each category (any split within 6–8), about a quarter of rows with
round 1. Spread subjects: Java, Python, C, data structures, algorithms, databases/SQL, web
(HTML/JS), operating systems, networks. Vary question kinds: concept, "why does my code fail",
"is my answer right", "give me the answer", follow-ups.

Make the hard cases honest: `partial` materials should share keywords with the question;
`covered` materials should not repeat the question word for word.
