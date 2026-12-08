"""Offline regression checks; no provider or network access."""
import importlib.util
import json
import tempfile
import unittest
from pathlib import Path

spec = importlib.util.spec_from_file_location("paired", Path(__file__).with_name("paired.py"))
paired = importlib.util.module_from_spec(spec)
spec.loader.exec_module(paired)


class DiagnosticTest(unittest.TestCase):
    evidence = [{"evidenceId": f"E{i}", "text": f"fact{i}"} for i in (1, 2, 3)]

    def test_selection_rejects_identity_duplicates_unknown_and_wrong_split(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            queries, snapshot, selection = [root / name for name in ("queries.jsonl", "snapshot.json", "selection.json")]
            queries.write_text('{"caseId":"a","query":"q"}\n{"caseId":"b","query":"r"}\n')
            snapshot.write_text('{}')
            valid = {"version": 1, "split": "dev", "querySha256": paired.sha(queries),
                     "snapshotSha256": paired.sha(snapshot), "caseIds": ["b", "a"]}
            selection.write_text(json.dumps(valid))
            chosen = paired.select_queries(queries, snapshot, "dev", selection, limit=1)
            self.assertEqual(["b", "a"], [q["caseId"] for q in chosen])
            for change in ({"caseIds": ["a", "a"]}, {"caseIds": ["missing"]},
                           {"split": "calibration"}, {"querySha256": "old"},
                           {"snapshotSha256": "old"}, {"caseIds": []}):
                with self.subTest(change=change):
                    selection.write_text(json.dumps({**valid, **change}))
                    with self.assertRaises(ValueError):
                        paired.select_queries(queries, snapshot, "dev", selection)

    def test_checked_in_selection_has_60_distinct_scenarios_and_21_exception_tags(self):
        selection = Path(__file__).with_name("selection-dev-60-v1.json")
        public = paired.ROOT / "docs/fixtures/knowledge/rag400-v3"
        chosen = paired.select_queries(public / "dev.queries.jsonl", public / "knowledge-snapshot.json", "dev", selection)
        cases = {r["caseId"]: r for r in paired.live.rows(public / "dev.cases.jsonl")}
        selected = [cases[q["caseId"]] for q in chosen]
        self.assertEqual(60, len({r["scenarioGroupId"] for r in selected}))
        self.assertEqual(21, sum("EXCEPTION" in r["difficultyTags"] for r in selected))
        self.assertEqual(10, len({d for r in selected for d in r["domainCodes"]}))
        self.assertTrue(all("expectedClaims" not in q for q in chosen))

    def run_fake(self, refs, citations, condition="repeated"):
        payloads = []
        summaries = iter(refs)

        def call(prompt, payload, role):
            payloads.append((role, payload))
            value = ({"notes": "facts", "source_refs": next(summaries), "open_questions": []}
                     if role == "summary" else
                     {"action": "ANSWER", "answer": "facts", "citations": citations})
            return {"status": "SUCCESS", "content": json.dumps(value), "role": role}

        return paired.diagnostic("question", self.evidence, condition, call, 100000), payloads

    def test_summary_prompt_and_unicode_limit_match_without_silent_truncation(self):
        for note in (" ", "😀" * 129):
            calls = []
            def call(prompt, payload, role):
                calls.append(role)
                self.assertIn("256个UTF-16", prompt)
                return {"status": "SUCCESS", "content": json.dumps(
                    {"notes": note, "source_refs": ["E1"], "open_questions": []})}
            result = paired.diagnostic("q", self.evidence, "single", call, 100000, 256)
            self.assertEqual("SUMMARY_INVALID", result["status"])
            self.assertEqual(["summary"], calls)

    def test_truncated_summary_keeps_output_failure_and_does_not_answer(self):
        calls = []
        def call(prompt, payload, role):
            calls.append(role)
            return {"status": "OUTPUT_LIMIT", "content": "", "outputLimitKind": "NO_VISIBLE_OUTPUT"}
        result = paired.diagnostic("q", self.evidence, "single", call, 100000)
        self.assertEqual("OUTPUT_LIMIT", result["status"])
        self.assertEqual(["summary"], calls)
        self.assertEqual("NO_VISIBLE_OUTPUT", result["calls"][0]["outputLimitKind"])

    def test_cannot_cite_future_batch(self):
        result, calls = self.run_fake([["E3"]], ["E3"])
        self.assertEqual("SUMMARY_INVALID", result["status"])
        self.assertEqual(1, len(calls))

    def test_cannot_resurrect_forgotten_source(self):
        result, _ = self.run_fake([["E1"], ["E2"], ["E1", "E3"]], ["E1"])
        self.assertEqual("SUMMARY_INVALID", result["status"])

    def test_final_citation_is_limited_to_retained_notes(self):
        result, calls = self.run_fake([["E1"], ["E2"], ["E3"]], ["E1"])
        self.assertEqual("CITATION_INVALID", result["status"])
        self.assertEqual(["E3"], calls[-1][1]["availableCitationIds"])

    def test_retained_and_new_sources_pass(self):
        result, _ = self.run_fake([["E1"], ["E1", "E2"], ["E1", "E2", "E3"]], ["E1", "E3"])
        self.assertEqual("SUCCESS", result["status"])

    def test_uncompressed_keeps_all_source_ids(self):
        result, _ = self.run_fake([], ["E3"], "uncompressed")
        self.assertEqual("SUCCESS", result["status"])

    def test_budget_denial_never_calls_provider(self):
        def forbidden(*args):
            self.fail("provider called")
        result = paired.diagnostic("q", self.evidence, "single", forbidden, 1)
        self.assertEqual("CONTEXT_DENIED", result["status"])

    def test_review_is_bound_to_gold_and_snapshot(self):
        with tempfile.TemporaryDirectory() as directory:
            public = Path(directory)
            gold = public / "dev.cases.jsonl"
            gold.write_text("{}\n", encoding="utf-8")
            review = public / "gold-review.json"
            review.write_text(json.dumps({"caseHashes": {"dev": paired.sha(gold)}, "snapshotSha256": "snapshot"}))
            _, identity = paired.scoring_identity(public, "dev", "snapshot")
            self.assertEqual(paired.sha(gold), identity["goldHash"])
            self.assertEqual(paired.sha(review), identity["goldReviewHash"])
            with self.assertRaisesRegex(ValueError, "bound"):
                paired.scoring_identity(public, "dev", "other")
            gold.write_text('{"changed":true}\n', encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "bound"):
                paired.scoring_identity(public, "dev", "snapshot")

    def test_redaction_covers_nested_provider_output(self):
        value = {"content": "echo secret-key", "usage": {"detail": ["secret-key"]}}
        redacted = paired.redact(value, ["secret", "secret-key"])
        self.assertNotIn("secret", json.dumps(redacted))
        self.assertEqual("echo secret-key", value["content"])

    def test_costs_include_failed_calls_without_inventing_usage(self):
        rows = [{"condition": "single", "calls": [
            {"role": "summary", "status": "SUCCESS", "usage": {"total_tokens": 10}, "latencySeconds": 2},
            {"role": "summary", "status": "ERROR", "latencySeconds": 3},
            {"role": "judge", "status": "SUCCESS", "usage": {"total_tokens": 7}, "latencySeconds": 1}]}]
        costs = paired.cost_summary(rows)["single"]
        self.assertEqual(2, costs["summary"]["calls"])
        self.assertEqual(5, costs["summary"]["latencySeconds"])
        self.assertEqual({"reported": 10, "callsReporting": 1}, costs["summary"]["usage"]["total_tokens"])
        self.assertEqual(7, costs["judge"]["usage"]["total_tokens"]["reported"])


if __name__ == "__main__":
    unittest.main()
