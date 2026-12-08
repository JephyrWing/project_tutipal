import asyncio
import json
import os
import unittest
from unittest.mock import patch

import httpx

from app.clients import anthropic_client, ollama_client
from app.clients.ollama_client import ModelUnavailable
from app.main import app
from app.services import inference_service, question_variant_service
from app.services.question_variant_service import generate_question_variant

CHOICE = {
    "type": "CHOICE",
    "question": "시속 60 km로 2시간 동안 달렸을 때 이동 거리는 얼마인가요?",
    "choices": ["30 km", "60 km", "120 km", "180 km"],
    "answerIndex": 2,
}
CHOICE_VARIANT = {
    "type": "CHOICE",
    "question": "시속 24 km로 30분 동안 달리는 자전거는 몇 km를 이동하나요?",
    "choices": ["8 km", "12 km", "24 km", "48 km"],
    "answerIndex": 1,
    "explanation": "30분은 0.5시간이며 거리 = 속력 × 시간이므로 24 × 0.5 = 12 km입니다.",
}
TEXT = {
    "type": "TEXT",
    "question": "어떤 수의 25%가 15입니다. 그 수를 구하고 풀이를 설명하세요.",
    "modelAnswer": "15를 0.25로 나누면 60입니다.",
}
TEXT_VARIANT = {
    "type": "TEXT",
    "question": "작년보다 20% 늘어난 도서관 방문자가 144명입니다. 작년 방문자 수를 구하세요.",
    "modelAnswer": "120명",
    "explanation": "작년 방문자의 120%가 144명이므로 144 ÷ 1.2 = 120명입니다.",
}
VERIFIED = {"answer_explanation_consistent": True}
REJECTED = {"answer_explanation_consistent": False}


class QuestionVariantTest(unittest.IsolatedAsyncioTestCase):
    def setUp(self):
        settings = patch.dict(os.environ, {"MODEL_PROVIDER": "ollama"})
        settings.start()
        self.addCleanup(settings.stop)
        self.calls = []
        self.systems = []

    async def run_with_provider(self, original, *responses):
        pending = iter(responses)

        async def chat_stream(settings, messages, json_mode):
            self.assertTrue(json_mode)
            self.assertEqual(messages[0]["role"], "system")
            self.systems.append(messages[0]["content"])
            self.assertTrue(all(message["role"] == "user" for message in messages[1:]))
            payload = json.loads("".join(message["content"] for message in messages[1:]))
            self.calls.append(payload)
            response = next(pending)
            if isinstance(response, Exception):
                raise response
            raw = response if isinstance(response, str) else json.dumps(response, ensure_ascii=False)
            yield raw[:10]
            yield raw[10:]

        with patch.object(ollama_client, "chat_stream", chat_stream):
            result = await generate_question_variant(original)
        self.assertEqual(len(self.calls), len(responses))
        return result.model_dump(exclude_none=True)

    def assert_failed(self, result, attempts, *reasons):
        self.assertEqual(result, {"status": "failed", "attempts": attempts, "failure_reasons": list(reasons)})

    async def test_choice_success(self):
        result = await self.run_with_provider(CHOICE, CHOICE_VARIANT, VERIFIED)
        self.assertEqual(result, {"status": "ok", "attempts": 1, "variant": CHOICE_VARIANT})
        self.assertEqual(self.calls[0], {"original": CHOICE, "retry_feedback": []})
        # The verifier only solves the variant; the original is not sent (PM decision 2026-12-01).
        self.assertEqual(self.calls[1], {"variant": CHOICE_VARIANT})

    async def test_text_success(self):
        result = await self.run_with_provider(TEXT, TEXT_VARIANT, VERIFIED)
        self.assertEqual(result, {"status": "ok", "attempts": 1, "variant": TEXT_VARIANT})

    async def test_spring_choice_count_boundary_and_unused_null(self):
        original = {**CHOICE, "choices": ["30 km", "120 km"], "answerIndex": 1, "modelAnswer": None}
        variant = {**CHOICE_VARIANT, "choices": [*CHOICE_VARIANT["choices"], "96 km"]}
        result = await self.run_with_provider(original, variant, VERIFIED)
        self.assertEqual(result["variant"], variant)
        self.assertNotIn("modelAnswer", self.calls[0]["original"])

    async def test_student_answer_is_rejected_before_any_model_call(self):
        result = await self.run_with_provider({**TEXT, "studentAnswer": "비공개 학생 답안"})
        self.assert_failed(result, 0, "invalid_original")

    async def test_model_no_longer_judges_concept_or_difference(self):
        # PM decision 2026-12-01: concept/difference judgements by the 4B verifier rejected correct variants,
        # so a variant with a consistent answer passes even if its concept differs.
        other_concept = {
            **TEXT_VARIANT,
            "question": "가로 12 m, 세로 10 m인 직사각형의 넓이를 구하세요.",
            "modelAnswer": "120 m²",
            "explanation": "직사각형 넓이는 가로 × 세로이므로 120 m²입니다.",
        }
        result = await self.run_with_provider(TEXT, other_concept, VERIFIED)
        self.assertEqual(result, {"status": "ok", "attempts": 1, "variant": other_concept})

    async def test_duplicate_choices_are_rejected_without_model_verification(self):
        duplicate = {**CHOICE_VARIANT, "choices": ["12 km", "  12 km  ", "24 km", "48 km"]}
        result = await self.run_with_provider(CHOICE, duplicate, duplicate, duplicate)
        self.assert_failed(result, 3, "duplicate_choices")
        self.assertTrue(all("variant" not in payload for payload in self.calls))
        self.assertIn("중복", self.calls[1]["retry_feedback"][0])

    async def test_case_sensitive_code_choices_remain_distinct(self):
        original = {
            "type": "CHOICE",
            "question": "파이썬에서 참을 나타내는 불리언 리터럴은 무엇인가요?",
            "choices": ["True", "true"],
            "answerIndex": 0,
        }
        candidate = {
            "type": "CHOICE",
            "question": "파이썬에서 거짓을 나타내는 불리언 리터럴을 고르세요.",
            "choices": ["false", "False"],
            "answerIndex": 1,
            "explanation": "파이썬은 대소문자를 구분하고 거짓 리터럴은 False입니다.",
        }
        result = await self.run_with_provider(original, candidate, VERIFIED)
        self.assertEqual(result["variant"], candidate)

    async def test_normalized_copy_is_rejected_without_model_verification(self):
        copy = {**CHOICE_VARIANT, "question": CHOICE["question"].rstrip("?").replace("60 km", "60  km") + "？"}
        result = await self.run_with_provider(CHOICE, copy, copy, copy)
        self.assert_failed(result, 3, "same_question")
        self.assertTrue(all("variant" not in payload for payload in self.calls))

    async def test_paraphrase_with_new_wording_is_accepted_when_answer_is_consistent(self):
        # Only exact (normalized) copies are rejected by code; a reworded question is the accepted trade-off.
        paraphrase = {
            **CHOICE,
            "question": "두 시간 동안 60 km/h로 이동했다면 총 주행 거리는 얼마인가요?",
            "explanation": "거리 = 속력 × 시간이므로 60 × 2 = 120 km입니다.",
        }
        result = await self.run_with_provider(CHOICE, paraphrase, VERIFIED)
        self.assertEqual(result["status"], "ok")

    async def test_incorrect_answer_and_explanation_are_rejected_by_the_verifier(self):
        # Passes the code checks; only the model can tell the answer is wrong.
        result = await self.run_with_provider(TEXT, TEXT_VARIANT, REJECTED, TEXT_VARIANT, REJECTED, TEXT_VARIANT, REJECTED)
        self.assert_failed(result, 3, "answer_explanation_mismatch")

    async def test_wrong_numeric_answer_index_is_rejected_by_code(self):
        wrong_answer = {**CHOICE_VARIANT, "answerIndex": 0}  # explanation concludes 12 km, index points at 8 km
        result = await self.run_with_provider(CHOICE, wrong_answer, wrong_answer, wrong_answer)
        self.assert_failed(result, 3, "answer_explanation_mismatch")

    async def test_retries_use_format_and_verifier_feedback_then_return_success(self):
        result = await self.run_with_provider(CHOICE, "not JSON", CHOICE_VARIANT, REJECTED, CHOICE_VARIANT, VERIFIED)
        self.assertEqual(result, {"status": "ok", "attempts": 3, "variant": CHOICE_VARIANT})
        self.assertIn("JSON 필드", self.calls[1]["retry_feedback"][0])
        self.assertIn("정답과 일치", self.calls[3]["retry_feedback"][0])

    async def test_attempt_limit_returns_the_final_reason_without_a_variant(self):
        result = await self.run_with_provider(CHOICE, CHOICE_VARIANT, REJECTED, CHOICE_VARIANT, REJECTED, CHOICE_VARIANT, REJECTED)
        self.assert_failed(result, 3, "answer_explanation_mismatch")
        self.assertEqual(len(self.calls[4]["retry_feedback"]), 1)

    async def test_numeric_answer_index_must_match_the_explanation_before_model_verification(self):
        # PT-89 probe 2026-12-01: explanation concluded 2 while answerIndex pointed at 1, and the 4B verifier passed it.
        wrong_index = {
            "type": "CHOICE",
            "question": "파이썬에서 b = [5, 15, 25]일 때 b[-2]의 값은 무엇인가요?",
            "choices": ["15", "25", "5", "35"],
            "answerIndex": 1,
            "explanation": "-1은 마지막 원소이고 -2는 그 앞 원소입니다. 따라서 값은 15입니다.",
        }
        result = await self.run_with_provider(CHOICE, wrong_index, wrong_index, wrong_index)
        self.assert_failed(result, 3, "answer_explanation_mismatch")
        self.assertTrue(all("variant" not in payload for payload in self.calls))
        self.assertIn("정답과 일치", self.calls[1]["retry_feedback"][0])

        self.calls.clear()
        result = await self.run_with_provider(CHOICE, {**wrong_index, "answerIndex": 0}, VERIFIED)
        self.assertEqual(result["status"], "ok")  # "5" inside "15"/"25" does not count as a mention of 5

        self.calls.clear()
        text_choice = {**wrong_index, "choices": ["15", "25", "5", "오류"]}
        self.assertIsNone(question_variant_service._choice_number("오류"))
        result = await self.run_with_provider(CHOICE, text_choice, VERIFIED)
        self.assertEqual(result["status"], "ok")  # a non-numeric choice leaves the decision to the model

    async def test_ambiguous_numeric_conclusions_are_left_to_the_model(self):
        # Codex review: only reject when the conclusion clearly differs; otherwise the verifier decides.
        base = {
            "type": "CHOICE",
            "question": "가로 12 m, 세로 10 m인 직사각형의 넓이는?",
            "choices": ["22", "120", "240", "44"],
            "answerIndex": 1,
        }
        for explanation in (
            "가로 × 세로이므로 넓이는 120 m2입니다.",  # unit exponent is not a value
            "넓이는 가로 × 세로이므로 120입니다. 정답은 2번입니다.",  # choice number is not a value
            "넓이는 120이며, 이는 가로 12와 세로 10을 곱한 값입니다.",  # answer present but not last
            "정답은 120입니다. 240은 오답입니다.",  # a distractor mentioned after the answer
            "1단계 결과: 120. 최종 답은 240입니다.",  # answer value present: the model decides, not code
        ):
            with self.subTest(explanation=explanation):
                self.calls.clear()
                result = await self.run_with_provider(CHOICE, {**base, "explanation": explanation}, VERIFIED)
                self.assertEqual(result["status"], "ok")
                self.assertIn("variant", self.calls[1])  # reached the model verifier

    def test_number_extraction(self):
        numbers = question_variant_service._numbers
        self.assertEqual(numbers("값은 15."), [15])  # sentence-ending period
        self.assertEqual(numbers("2.5 km와 1,620 m"), [2.5, 1620])
        self.assertEqual(numbers("x^2와 120 m2, 정답은 3번"), [120])  # exponents and choice numbers skipped
        self.assertEqual(numbers("[5, 15, 25]"), [5, 15, 25])

    async def test_han_characters_not_in_the_original_are_rejected(self):
        mixed = {**TEXT_VARIANT, "explanation": "작년 방문자의 120%가 144명이므로 144 ÷ 1.2 = 120명으로 沸腾합니다."}
        result = await self.run_with_provider(TEXT, mixed, mixed, mixed)
        self.assert_failed(result, 3, "invalid_format")
        self.assertTrue(all("variant" not in payload for payload in self.calls))

        self.calls.clear()
        original = {**TEXT, "question": "訓民正音을 만든 왕은 누구인가요?", "modelAnswer": "세종"}
        allowed = {**TEXT_VARIANT, "question": "訓民正音 반포 연도를 쓰세요.", "modelAnswer": "1446년"}
        result = await self.run_with_provider(original, allowed, VERIFIED)
        self.assertEqual(result["status"], "ok")  # Han already used by the original is fine

        self.calls.clear()
        new_han = {**allowed, "explanation": "訓民正音은 1446년에 沸腾했습니다."}  # 沸腾 is not in the original
        result = await self.run_with_provider(original, new_han, new_han, new_han)
        self.assert_failed(result, 3, "invalid_format")

    async def test_units_and_decimals_in_numeric_choices(self):
        variant = {
            "type": "CHOICE",
            "question": "시속 75 km로 3시간 달리면 몇 km를 가나요?",
            "choices": ["150 km", "225 km", "300 km", "2.5 km"],
            "answerIndex": 1,
            "explanation": "거리 = 속력 × 시간이므로 75 × 3 = 225 km입니다.",
        }
        result = await self.run_with_provider(CHOICE, variant, VERIFIED)
        self.assertEqual(result["status"], "ok")
        self.calls.clear()
        result = await self.run_with_provider(CHOICE, {**variant, "answerIndex": 2}, {**variant, "answerIndex": 2},
                                              {**variant, "answerIndex": 2})
        self.assert_failed(result, 3, "answer_explanation_mismatch")

    async def test_explanation_concluding_a_value_not_in_the_choices_is_rejected(self):
        # PT-89 probe 2026-12-01: explanation ended at 8,100 m while answerIndex pointed at "1,620 m".
        broken = {
            "type": "CHOICE",
            "question": "속도 45 m/s로 3분 동안 이동한 거리는 얼마인가요?",
            "choices": ["90 m", "135 m", "135 m/s", "1,620 m"],
            "answerIndex": 3,
            "explanation": "3분은 180초이므로 거리는 45 m/s × 180 s = 8,100 m입니다.",
        }
        self.assertEqual(question_variant_service._choice_number("1,620 m"), 1620)
        result = await self.run_with_provider(CHOICE, broken, broken, broken)
        self.assert_failed(result, 3, "answer_explanation_mismatch")

        self.calls.clear()
        fixed = {**broken, "choices": ["90 m", "135 m", "540 m", "8,100 m"]}
        result = await self.run_with_provider(CHOICE, fixed, VERIFIED)
        self.assertEqual(result["status"], "ok")

    async def test_extra_verdict_fields_are_ignored(self):
        result = await self.run_with_provider(CHOICE, CHOICE_VARIANT, {**VERIFIED, "same_concept": False})
        self.assertEqual(result["status"], "ok")

    async def test_invalid_generation_fields_do_not_reach_verifier(self):
        for candidate in (
            TEXT_VARIANT,
            {**CHOICE_VARIANT, "answerIndex": 4},
            {**CHOICE_VARIANT, "answerIndex": True},
            {**CHOICE_VARIANT, "explanation": "  "},
            {**CHOICE_VARIANT, "choices": ["12 km", "   "]},
        ):
            with self.subTest(candidate=candidate):
                self.calls.clear()
                result = await self.run_with_provider(CHOICE, candidate, candidate, candidate)
                self.assert_failed(result, 3, "invalid_format")

    async def test_generation_prompt_shows_only_the_original_type(self):
        # A TEXT original must not see the CHOICE example, or small models rewrite it as multiple choice.
        await self.run_with_provider(TEXT, TEXT_VARIANT, VERIFIED)
        generate, verify = self.systems
        self.assertIn(question_variant_service.EXAMPLES["TEXT"], generate)
        self.assertNotIn(question_variant_service.EXAMPLES["CHOICE"], generate)
        self.assertIn("객관식으로 바꾸지 않는다", generate)

        self.systems.clear()
        self.calls.clear()
        await self.run_with_provider(CHOICE, CHOICE_VARIANT, VERIFIED)
        self.assertIn(question_variant_service.EXAMPLES["CHOICE"], self.systems[0])
        self.assertNotIn(question_variant_service.EXAMPLES["TEXT"], self.systems[0])

    async def test_verification_prompt_shows_the_verdict_shape(self):
        # Without an output example the verifier echoed {"original":…,"variant":…} back (PT-89, 2026-12-01).
        await self.run_with_provider(CHOICE, CHOICE_VARIANT, VERIFIED)
        verify = self.systems[1]
        example = verify.split("출력 예시 형태:", 1)[1].strip()
        self.assertEqual(set(json.loads(example)), set(VERIFIED))
        self.assertIn("다시 출력하지 않는다", verify)

    async def test_echoed_input_as_verdict_is_rejected(self):
        echoed = {"variant": CHOICE_VARIANT}
        result = await self.run_with_provider(CHOICE, CHOICE_VARIANT, echoed, CHOICE_VARIANT, echoed, CHOICE_VARIANT, echoed)
        self.assert_failed(result, 3, "invalid_verification")

    async def test_malformed_verdict_cannot_pass(self):
        bad_verdict = {"answer_explanation_consistent": "true"}
        result = await self.run_with_provider(TEXT, TEXT_VARIANT, bad_verdict, TEXT_VARIANT, bad_verdict, TEXT_VARIANT, bad_verdict)
        self.assert_failed(result, 3, "invalid_verification")

    async def test_long_json_fits_existing_chat_request_limits(self):
        punctuation = "\\\""
        original = {**TEXT, "modelAnswer": punctuation * 1000}
        candidate = {**TEXT_VARIANT, "modelAnswer": punctuation * 1000, "explanation": '"' * 1000}
        result = await self.run_with_provider(original, candidate, VERIFIED)
        self.assertEqual(result["variant"], candidate)
        self.assertEqual(self.calls[0]["original"], original)
        self.assertEqual(self.calls[1]["variant"], candidate)

    async def test_provider_failure_during_verification_returns_no_candidate(self):
        result = await self.run_with_provider(TEXT, TEXT_VARIANT, ModelUnavailable("provider error"))
        self.assert_failed(result, 1, "model_unavailable")

    async def test_workflow_timeout_returns_failure(self):
        async def stall(settings, messages, json_mode):
            await asyncio.sleep(1)
            yield "{}"

        with (
            patch.object(ollama_client, "chat_stream", stall),
            patch.object(question_variant_service, "WORKFLOW_TIMEOUT_SECONDS", 0.01),
        ):
            result = await generate_question_variant(TEXT)
        self.assert_failed(result.model_dump(), 1, "model_unavailable")


class SharedChatRegressionTest(unittest.IsolatedAsyncioTestCase):
    async def test_chat_still_falls_back_only_before_the_first_delta(self):
        for emitted in (False, True):
            with self.subTest(emitted=emitted):
                fallback_calls = []

                async def local_stream(settings, messages, json_mode):
                    if emitted:
                        yield "local"
                    raise ModelUnavailable("provider error")

                async def fallback_stream(settings, messages, json_mode):
                    fallback_calls.append(messages)
                    yield "fallback"

                async def available_models(settings):
                    return {settings.name}

                with (
                    patch.dict(os.environ, {
                        "MODEL_PROVIDER": "auto",
                        "ANTHROPIC_API_KEY": "fake-key",
                        "AI_INTERNAL_KEY": "test-key",
                    }),
                    patch.object(inference_service, "available_models", available_models),
                    patch.object(ollama_client, "chat_stream", local_stream),
                    patch.object(anthropic_client, "chat_stream", fallback_stream),
                ):
                    async with httpx.AsyncClient(transport=httpx.ASGITransport(app=app), base_url="http://test") as client:
                        response = await client.post(
                            "/v1/chat",
                            headers={"X-Internal-Key": "test-key"},
                            json={"system": "system", "messages": [{"role": "user", "content": "question"}]},
                        )

                self.assertEqual(response.status_code, 200)
                events = [json.loads(line) for line in response.text.splitlines()]
                if emitted:
                    self.assertEqual(events, [{"delta": "local"}, {"error": "llm_unavailable"}])
                    self.assertEqual(fallback_calls, [])
                else:
                    self.assertEqual(events, [{"delta": "fallback"}])
                    self.assertEqual(len(fallback_calls), 1)
