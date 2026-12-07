"""Offline mocks only. Importing/running these tests never calls a provider."""
import importlib.util
import json
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("adjacent_compare", Path(__file__).with_name("compare.py"))
compare = importlib.util.module_from_spec(spec)
spec.loader.exec_module(compare)
DATA = Path(__file__).with_name("fixtures") / "boundary-v1"


class CompareTest(unittest.TestCase):
    def setUp(self):
        self.cases = compare.rows(DATA / "sources.jsonl")
        self.case = next(c for c in self.cases if c["caseId"].endswith("exception"))
        self.settings = {"contextTokens": 65536, "outputTokens": 4096, "totalTokens": 131072,
                         "maxCalls": 4, "directBytes": 4096, "pageChars": 1024, "maxPages": 32,
                         "relationMode": "observe"}
        self.payloads = []

    def provider(self, prompt, payload, role):
        self.payloads.append((role, payload))
        if role == "relation":
            value = {"decisions": [{"evidenceId": e["evidenceId"], "classification": "CLEARLY_UNRELATED",
                                    "reason": "mock deliberately unsafe proposal", "quote": e["text"][:12]}
                                   for e in payload["neighbors"]]}
        elif role == "judge":
            value = {"claimsSatisfied": True, "citationsSupported": True, "reason": "mock"}
        else:
            value = {"action": "ABSTAIN" if payload["incompleteGroups"] else "ANSWER", "answer": "mock",
                     "citations": [e["evidenceId"] for e in payload["retrievedEvidence"]]}
        return {"status": "SUCCESS", "content": json.dumps(value), "usage": {"total_tokens": 10}, "latencySeconds": 0.1}

    def test_fixture_identity_and_gold_are_separate(self):
        identity = json.loads((DATA / "identity.json").read_text(encoding="utf-8"))
        self.assertEqual(identity["sourceSha256"], compare.sha(DATA / "sources.jsonl"))
        self.assertEqual(identity["goldSha256"], compare.sha(DATA / "gold.jsonl"))
        compare.validate_sources(self.cases)
        self.assertEqual(10, len({c["scenarioGroupId"] for c in self.cases}))

    def test_gold_shaped_extra_input_is_rejected(self):
        with self.assertRaises(ValueError):
            compare.validate_sources([{**self.case, "expectedClaims": ["must never reach model"]}])

    def test_direct_omits_oversize_group_readback_reassembles_exactly(self):
        direct, missing, _ = compare.deliver(self.case, "direct", 4096, 1024, 32)
        self.assertEqual([], direct)
        self.assertEqual(1, len(missing))
        actual, missing, pages = compare.deliver(self.case, "readback", 4096, 1024, 32)
        self.assertEqual(self.case["groups"][0]["evidence"], actual)
        self.assertEqual([], missing)
        self.assertEqual("DIRECTORY", pages[0]["kind"])
        for item in actual:
            spans = [p for p in pages if p.get("evidenceId") == item["evidenceId"]]
            self.assertEqual(item["startCodePoint"], spans[0]["startCodePoint"])
            self.assertEqual(item["startCodePoint"] + len(item["text"]), spans[-1]["endCodePoint"])
            self.assertTrue(all(a["endCodePoint"] == b["startCodePoint"] for a, b in zip(spans, spans[1:])))

    def test_partial_page_group_never_becomes_complete_evidence(self):
        actual, missing, pages = compare.deliver(self.case, "readback", 4096, 1024, 2)
        self.assertEqual([], actual)
        self.assertEqual(1, len(missing))
        self.assertEqual(2, len(pages))

    def test_unicode_pages_preserve_codepoints(self):
        case = next(c for c in self.cases if c["caseId"].endswith("unicode"))
        actual, missing, _ = compare.deliver(case, "readback", 512, 64, 128)
        self.assertFalse(missing)
        self.assertEqual(case["groups"][0]["evidence"], actual)

    def test_observe_retains_even_unsafe_model_recommendation(self):
        result = compare.run_case(self.case, "readback_relation", self.settings, self.provider)
        self.assertEqual(2, len(result["proposedOmittedIds"]))
        self.assertEqual([], result["actualOmittedIds"])
        self.assertEqual(3, len(result["deliveredEvidence"]))

    def test_apply_only_affects_valid_decisions_never_seed(self):
        result = compare.run_case(self.case, "readback_relation", {**self.settings, "relationMode": "apply"}, self.provider)
        self.assertEqual(2, len(result["actualOmittedIds"]))
        self.assertEqual(self.case["groups"][0]["seedId"], result["deliveredEvidence"][0]["evidenceId"])

    def test_invalid_relation_falls_back_without_filtering(self):
        def malformed(prompt, payload, role):
            return {"status": "SUCCESS", "content": "{}"} if role == "relation" else self.provider(prompt, payload, role)
        result = compare.run_case(self.case, "readback_relation", {**self.settings, "relationMode": "apply"}, malformed)
        self.assertEqual("INVALID", result["relation"][0]["status"])
        self.assertEqual(3, len(result["deliveredEvidence"]))

    def test_timeout_keeps_neighbors_and_no_retry(self):
        roles = []
        def timeout(prompt, payload, role):
            roles.append(role)
            return {"status": "ERROR", "errorType": "ReadTimeout"} if role == "relation" else self.provider(prompt, payload, role)
        result = compare.run_case(self.case, "readback_relation", self.settings, timeout)
        self.assertEqual(["relation", "answer"], roles)
        self.assertEqual(3, len(result["deliveredEvidence"]))

    def test_relation_call_consumes_same_budget_and_can_deny_answer(self):
        result = compare.run_case(self.case, "readback_relation", {**self.settings, "maxCalls": 1}, self.provider)
        self.assertEqual("BUDGET_DENIED", result["status"])
        self.assertEqual(1, len(result["calls"]))

    def test_reserved_final_call_retains_neighbors_and_records_denial(self):
        result = compare.run_case(self.case, "readback_relation",
                                 {**self.settings, "maxCalls": 1, "answerReserveTokens": 8192}, self.provider)
        self.assertEqual("SUCCESS", result["status"])
        self.assertEqual(["answer"], [c["role"] for c in result["calls"]])
        self.assertEqual("CALL_LIMIT", result["deniedCalls"][0]["budgetReason"])
        self.assertEqual(3, len(result["deliveredEvidence"]))
        self.assertEqual(1, compare.failure_counts([result])[0]["count"])

    def test_invalid_quote_unknown_id_and_duplicate_rejected(self):
        neighbor = self.case["groups"][0]["evidence"][1]
        valid = {"evidenceId": neighbor["evidenceId"], "classification": "UNKNOWN", "reason": "uncertain", "quote": neighbor["text"][:5]}
        for decisions in ([{**valid, "quote": "not in original"}], [{**valid, "evidenceId": "alien"}], [valid, valid]):
            with self.assertRaises(ValueError):
                compare.parse_decisions(json.dumps({"decisions": decisions}), [neighbor])

    def test_scorer_flags_required_proposed_deletion_without_gold_in_generation(self):
        records = [compare.run_case(self.case, c, self.settings, self.provider) for c in compare.CONDITIONS]
        for role, payload in self.payloads:
            self.assertNotIn("expected", payload)
            self.assertNotIn("requiredIds", compare.encode(payload))
            self.assertNotIn("acceptedActions", compare.encode(payload))
        gold = next(g for g in compare.rows(DATA / "gold.jsonl") if g["caseId"] == self.case["caseId"])
        compare.score_records(records, {gold["caseId"]: gold}, {self.case["caseId"]: self.case}, self.provider)
        report = compare.report(records)
        self.assertEqual("BLOCKED", report["filterEnablement"])
        self.assertEqual(1, report["conditions"]["readback_relation"]["requiredProposedWronglyFilteredCases"])
        self.assertTrue(all(v["denominator"] == 1 for v in report["conditions"].values()))

    def test_failed_answer_remains_in_denominator(self):
        def fail(*args):
            return {"status": "OUTPUT_LIMIT"}
        records = [compare.run_case(self.case, c, self.settings, fail) for c in compare.CONDITIONS]
        gold = next(g for g in compare.rows(DATA / "gold.jsonl") if g["caseId"] == self.case["caseId"])
        compare.score_records(records, {gold["caseId"]: gold}, {self.case["caseId"]: self.case}, self.provider)
        self.assertTrue(all(v["denominator"] == 1 and v["passed"] == 0 for v in compare.report(records)["conditions"].values()))

    def test_secret_redaction_nested_and_usage_overshoot(self):
        self.assertNotIn("key123", compare.encode(compare.redact({"content": "key123", "usage": ["key123"]}, ["key123"])))
        budget = compare.Budget(10000, 256, 2000, 2)
        budget.invoke(lambda *a: {"status": "SUCCESS", "usage": {"total_tokens": 5000}}, "p", {}, "relation")
        self.assertLess(budget.remaining, 0)
        self.assertEqual("BUDGET_DENIED", budget.invoke(self.provider, "p", {}, "answer")["status"])


if __name__ == "__main__":
    unittest.main()
