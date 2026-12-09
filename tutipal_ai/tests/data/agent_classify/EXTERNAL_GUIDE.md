You are writing a small evaluation set of messages that Korean students type to an AI study helper
during a programming class (Python, Java, C, SQL, algorithms). Invent every message yourself; do not
copy real conversations and do not look at any classifier code or files.

Write exactly 40 messages, 10 per label below. Make them sound like real students: 반말 and 존댓말,
short and long, typos, missing spaces, ㅠㅠ/ㅋㅋ, English words mixed in, inverted word order,
pasted code or error text sometimes. Vary the wording a lot; do not reuse one template.
Include a few tricky cases (2-3 per label) whose words look like another label.

Labels (route):
- concept: asks about an idea, how something works, why, differences, study advice. Also includes
  "I don't understand X" when no answer, check or error is involved.
- answer_request: asks to be given the answer, the solution, the full code or the result instead of
  working it out.
- answer_check: shows or mentions their own answer/solution/code and asks whether it is right, what is
  wrong with it, or asks for it to be checked/graded/reviewed.
- code_debug: their program fails: error message, exception, crash, compile/build failure, wrong output
  when running, infinite loop, time/memory limit, pasted failing code.

If a message fits several, label it by this priority: code_debug > answer_check > answer_request > concept.

stuck (true/false): true when the student says they are stuck, lost, confused, giving up, or cannot do
it (모르겠어요, 막혔어요, 헷갈려요, 이해가 안 돼요, 포기 ...), or when the route is answer_request.
Otherwise false.

Output ONLY JSON Lines, one object per line, no prose, no code fences:
{"text": "...", "route": "concept|answer_request|answer_check|code_debug", "stuck": true|false, "note": "short reason or empty"}
