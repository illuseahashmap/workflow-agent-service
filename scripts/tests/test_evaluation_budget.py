import json
import sys
import unittest
from pathlib import Path
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from evaluation_budget import Budget, ChatProvider, output_limits, request_options, failure_counts


class BudgetTest(unittest.TestCase):
    def provider(self, response, options=None):
        config = {"baseUrl": "https://fixture.invalid", "apiKey": "test-secret", "model": "fixture",
                  "requestOptions": options or {}}
        client = ChatProvider({role: config for role in ("answer", "summary", "relation", "judge")},
                              output_limits(4096, judge=8192, summary=12288), lambda x, _: x)
        mock = unittest.mock.MagicMock()
        mock.__enter__.return_value.post.return_value = response
        return client, mock

    def test_reasoning_only_truncation_is_not_success_or_context_failure(self):
        response = unittest.mock.Mock(is_success=True, status_code=200)
        response.json.return_value = {"choices": [{"finish_reason": "length", "message": {"content": ""}}],
                                     "usage": {"completion_tokens": 4096, "completion_tokens_details": {"reasoning_tokens": 4096}}}
        provider, mock = self.provider(response)
        with patch("httpx.Client", return_value=mock):
            record = provider("p", {}, "judge")
        self.assertEqual("OUTPUT_LIMIT", record["status"])
        self.assertEqual("NO_VISIBLE_OUTPUT", record["outputLimitKind"])
        self.assertEqual(4096, record["reasoningTokens"])
        request = mock.__enter__.return_value.post.call_args.kwargs["json"]
        self.assertEqual(8192, request["max_tokens"])
        self.assertNotIn("thinking", request)
        self.assertEqual(1, mock.__enter__.return_value.post.call_count)

    def test_explicit_reasoning_control_and_summary_role_limit(self):
        response = unittest.mock.Mock(is_success=True, status_code=200)
        response.json.return_value = {"choices": [{"finish_reason": "stop", "message": {"content": "{}"}}]}
        provider, mock = self.provider(response, {"thinking": {"type": "disabled"}})
        with patch("httpx.Client", return_value=mock):
            self.assertEqual("SUCCESS", provider("p", {}, "summary")["status"])
        request = mock.__enter__.return_value.post.call_args.kwargs["json"]
        self.assertEqual(12288, request["max_tokens"])
        self.assertEqual({"type": "disabled"}, request["thinking"])

    def test_untrusted_options_cannot_override_messages_or_budget(self):
        for opts in ({"max_tokens": 999999}, {"messages": []}, {"thinking": {"type": "enabled"}},
                     {"thinking": {"type": "disabled"}, "reasoning_effort": "low"}):
            with self.assertRaises(ValueError):
                request_options({"requestOptions": opts})
        with self.assertRaises(ValueError):
            output_limits(4096, judge=0)

    def test_summary_cannot_spend_reserved_answer_or_final_call(self):
        provider = unittest.mock.Mock(return_value={"status": "SUCCESS"})
        b = Budget(20000, 1024, 5000, 4, answer_reserve=4000)
        self.assertEqual("ANSWER_RESERVE", b.invoke(provider, "p", {}, "summary")["budgetReason"])
        provider.assert_not_called()
        b = Budget(20000, 1024, 20000, 1, answer_reserve=2000)
        self.assertEqual("CALL_LIMIT", b.invoke(provider, "p", {}, "summary")["budgetReason"])
        self.assertEqual("SUCCESS", b.invoke(provider, "p", {}, "answer")["status"])

    def test_role_caps_are_used_for_admission_and_actual_overshoot_is_charged(self):
        provider = unittest.mock.Mock(return_value={"status": "SUCCESS", "usage": {"total_tokens": 19000}})
        b = Budget(9000, 1024, 20000, 4, output_limits(1024, judge=10000))
        self.assertEqual("CONTEXT_LIMIT", b.invoke(provider, "p", {}, "judge")["budgetReason"])
        provider.assert_not_called()
        b.invoke(provider, "p", {}, "answer")
        self.assertEqual(1000, b.remaining)
        self.assertEqual("TOTAL_LIMIT", b.invoke(provider, "p", {}, "answer")["budgetReason"])

    def test_http_block_stops_later_calls_and_truncated_json_not_salvaged(self):
        response = unittest.mock.Mock(is_success=False, status_code=429)
        provider, mock = self.provider(response)
        with patch("httpx.Client", return_value=mock):
            self.assertEqual("HTTP_ERROR", provider("p", {}, "summary")["status"])
            self.assertEqual("PROVIDER_BLOCKED", provider("p", {}, "answer")["status"])
        self.assertEqual(1, mock.__enter__.return_value.post.call_count)
        counts = failure_counts([{"calls": [{"role": "summary", "status": "OUTPUT_LIMIT", "outputLimitKind": "TRUNCATED_VISIBLE_OUTPUT"}]}])
        self.assertEqual(1, counts[0]["count"])


if __name__ == "__main__":
    unittest.main()
