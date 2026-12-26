"""Offline HTTP contract and failure tests for check-delegation.py. No network or provider calls."""

import importlib.util
import json
import os
import subprocess
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from unittest.mock import patch

import httpx

spec = importlib.util.spec_from_file_location(
    "delegation_acceptance", Path(__file__).with_name("check-delegation.py")
)
check = importlib.util.module_from_spec(spec)
spec.loader.exec_module(check)


def detail(child=False, *, bound=False):
    run_id, code = (102, check.CHILD) if child else (101, check.PARENT)
    if bound:
        code = check.CHILD_V2 if child else check.PARENT_V2
    models = [
        {"generation": g, "physicalCalls": 1, "status": "RETURNED"}
        for g in ([1] if child else [1, 2])
    ]
    return {
        "run": {
            "id": run_id,
            "agentCode": code,
            "status": "SUCCEEDED",
            "resultStatus": "SUCCESS",
            "triggerType": "DELEGATED" if child else "MANUAL_TEST",
            "parentRunId": 101 if child else None,
            "delegationExpert": "service_area" if child else None,
            **(
                {
                    "executionBackend": "LANGGRAPH",
                    "delegationOutcome": "SUCCEEDED" if child else None,
                    "delegationReceived": child,
                }
                if bound
                else {}
            ),
        },
        "children": [] if child else [{"id": 102}],
        "payload": {
            "inputSnapshotJson": json.dumps({"input": json.dumps(check.CASE)}),
            "outputSnapshotJson": json.dumps({"content": json.dumps(check.EXPECTED)}),
        },
        "graphTrace": {
            "source": "LANGGRAPH_GOVERNED_LEDGER",
            "models": models,
            "steps": []
            if child
            else [{"type": "TOOL_RECEIPT", "tool": "delegate_agent"}],
            "checkpointSummaries": [
                {"generation": len(models), "completionStatus": "COMMITTED"}
            ],
        },
    }


class Api:
    def __init__(self):
        self.definitions = {}
        self.versions = {}
        self.runtime = {}
        self.starts = 0
        self.fail_start = False
        self.tenant = "demo"
        self.parent = detail()
        self.child = detail(True)
        self.client = self
        self.resource_status = 200
        self.resources = {
            "resources": [{"key": "account:demo", "maxCalls": 1}],
            "bindings": [
                {
                    "tenant": "demo",
                    "kind": "PROVIDER",
                    "target": "7",
                    "resource": "account:demo",
                }
            ],
        }

    def get(self, path):
        if path != "/agent-runtime/resources":
            raise AssertionError(f"Unexpected management path {path}")
        return httpx.Response(self.resource_status, json=self.resources)

    def call(self, method, path, body=None):
        if path == "/auth/login":
            return None
        if path == "/auth/me":
            return {"tenantCode": self.tenant}
        if path == "/agent-providers/enabled":
            return [{"id": 7}]
        if path.startswith("/agents?keyword="):
            return {"records": list(self.definitions.values())}
        if path == "/agents" and method == "POST":
            key = len(self.definitions) + 1
            self.definitions[key] = dict(body, id=key)
            self.versions[key] = {"status": "DRAFT", "id": key + 10}
            return self.definitions[key]
        if path.startswith("/agents/versions/") and path.endswith("/runtime"):
            version = int(path.split("/")[3])
            if method == "PUT":
                self.runtime[version] = body
            return self.runtime[version]
        if path.startswith("/agents/") and "/versions" in path:
            segments = path.split("/")
            version = self.versions[int(segments[2])]
            if method == "GET":
                return [version]
            if segments[-1] == "publish":
                version["status"] = "PUBLISHED"
            else:
                version.update(body)
            return version
        if method == "POST" and path == "/agent-runs/manual-tests":
            self.starts += 1
            self.input = body
            if self.fail_start:
                raise TimeoutError("uncertain")
            return {"runId": 101, "status": "QUEUED"}
        if method == "GET" and path in ("/agent-runs/101", "/agent-runs/102"):
            return self.parent if path.endswith("101") else self.child
        raise AssertionError(f"Unexpected API call {method} {path}")

    def close(self):
        pass


class DelegationAcceptance(unittest.TestCase):
    def setUp(self):
        tmp = TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.state = Path(tmp.name) / "state.json"
        self.api = Api()
        self.config = {
            "baseUrl": "http://localhost:8080/api",
            "providerId": 7,
            "model": "example-model",
            "username": "operator",
            "artifactDigest": "a" * 64,
            "passwordEnv": "DEMO_TEST_SECRET",
        }
        self.patch(patch.object(check.base, "Api", return_value=self.api))
        self.patch(patch.dict(os.environ, {"DEMO_TEST_SECRET": "private-value"}))

    def patch(self, target):
        target.start()
        self.addCleanup(target.stop)

    def execute(self, start=True):
        return check.run(self.config, self.state, start)

    def budget_case(self, tokens=500_000, cost=2_000_000, start=True):
        return check.run(
            self.config,
            self.state,
            start,
            group_max_tokens=tokens,
            group_max_cost_micros=cost,
        )

    def test_budget_cli_and_strict_limits(self):
        args = ["--config", "demo", "--state", "state"]
        tokens, micros = "--group-max-tokens", "--group-max-cost-micros"
        self.assertIsNone(check.parse_args(args).group_max_tokens)
        valid = check.parse_args(args + [tokens, "1", micros, "1000000000000"])
        self.assertEqual(
            (1, 10**12), (valid.group_max_tokens, valid.group_max_cost_micros)
        )
        for extra in (
            [tokens, "1"],
            [micros, "2"],
            [tokens, "1", micros, "2", micros, "100"],
            *[
                [tokens, "2", micros, value]
                for value in ("0", "-1", "1.0", "1e2", "1_000", "1000000000001")
            ],
        ):
            with (
                self.subTest(extra=extra),
                patch("sys.stderr"),
                self.assertRaises(SystemExit),
            ):
                check.parse_args(args + extra)
        for invalid in (0, True, None, 1.0, "2", 10**12 + 1):
            with self.subTest(invalid=invalid), self.assertRaises(ValueError):
                self.budget_case(tokens=invalid)
        self.assertFalse(self.api.definitions)

    def test_budget_isolated_from_unbounded_deployment_and_checked_before_start(self):
        self.config["bindResults"] = True
        self.execute(False)
        with self.assertRaisesRegex(ValueError, "Installation changed"):
            self.budget_case()
        self.state = self.state.with_name("budget.json")
        published = self.budget_case(start=False)
        child = self.api.runtime[published["childVersionId"]]
        parent = self.api.runtime[published["parentVersionId"]]
        self.assertNotIn("familyBudget", child)
        self.assertEqual(
            {"enabled": True, "maxTokens": 500000, "maxCostMicros": 2000000},
            parent["familyBudget"],
        )
        self.assertEqual(parent["familyBudget"], published["familyBudget"])
        self.assertNotEqual(check.PARENT_V2, self.api.definitions[4]["code"])
        with self.assertRaisesRegex(ValueError, "Installation changed"):
            self.budget_case(tokens=10)
        with self.assertRaisesRegex(ValueError, "Installation changed"):
            self.execute()
        parent.pop("familyBudget")
        with self.assertRaisesRegex(ValueError, "runtime"):
            self.budget_case()
        self.assertEqual(0, self.api.starts)

    def test_older_host_dropping_budget_cannot_publish_parent_or_start(self):
        send = self.api.call

        def legacy(method, path, body=None):
            if method == "PUT":
                body = {k: v for k, v in body.items() if k != "familyBudget"}
            return send(method, path, body)

        with (
            patch.object(self.api, "call", side_effect=legacy),
            self.assertRaisesRegex(ValueError, "familyBudget"),
        ):
            self.budget_case()
        self.assertEqual("DRAFT", self.api.versions[2]["status"])
        self.assertEqual(0, self.api.starts)

    def test_budget_success_requires_shared_settled_ledger_and_can_resume(self):
        self.config["bindResults"] = True
        self.budget_case(start=False)
        ledger = {
            "rootRunId": "101",
            "priceVersion": "v1",
            "currency": "CNY",
            "blocked": False,
            "maxTokens": 500000,
            "maxCostMicros": 2000000,
            "usedTokens": 120,
            "usedCostMicros": 7,
            "heldTokens": 0,
            "heldCostMicros": 0,
            "remainingTokens": 499880,
            "remainingCostMicros": 1999993,
            "pendingCalls": 0,
        }
        for key, is_child in ((1, True), (2, False)):
            row = detail(is_child, bound=True)
            row["run"]["agentCode"] = self.api.definitions[key]["code"]
            row["graphTrace"]["familyBudget"] = {**ledger, "private": "must not export"}
            if is_child:
                self.api.child = row
            else:
                self.api.parent = row
        child_trace = self.api.child["graphTrace"]
        for change in (
            None,
            {"priceVersion": "other"},
            {"blocked": True},
            {"rootRunId": "102"},
            {"maxTokens": 1},
            {"pendingCalls": 1},
            {"heldCostMicros": 1},
            {"remainingTokens": 0},
            {"heldTokens": False},
            {"usedCostMicros": 7.0},
        ):
            with (
                self.subTest(change=change),
                self.assertRaisesRegex(ValueError, "familyBudget"),
            ):
                child_trace["familyBudget"] = {**ledger, **change} if change else None
                self.budget_case()
        child_trace["familyBudget"] = ledger
        report = self.budget_case()
        self.assertEqual("PASSED", report["status"])
        self.assertEqual(ledger, report["familyBudget"])
        self.assertEqual(report, self.budget_case())
        self.assertEqual(1, self.api.starts)

    def test_concurrent_state_is_excluded_across_processes(self):
        command = [
            sys.executable,
            "-c",
            """
import runpy, sys
from pathlib import Path
lock = runpy.run_path(sys.argv[1])["exclusive_state"]
try:
    with lock(Path(sys.argv[2])):
        pass
except RuntimeError as exc:
    assert "state lock" in str(exc)
    sys.exit(42)
""",
            check.__file__,
            str(self.state),
        ]
        with check.exclusive_state(self.state):
            result = subprocess.run(
                command, capture_output=True, timeout=15, check=False
            )
            self.assertEqual(42, result.returncode, result.stderr)
            with self.assertRaisesRegex(RuntimeError, "state lock"):
                self.execute()
        self.assertEqual(0, self.api.starts)
        self.assertEqual("PASSED", self.execute()["status"])

    def test_provider_binding_must_be_authorized_and_complete_before_writes(self):
        self.api.resource_status = 403
        with self.assertRaisesRegex(PermissionError, "platform administrator"):
            self.execute()
        self.api.resource_status = 404
        with self.assertRaisesRegex(RuntimeError, "graph host"):
            self.execute()
        self.api.resource_status = 200
        original = self.api.resources
        for altered in [
            {"data": original},
            {**original, "bindings": []},
            {**original, "resources": [{"key": "account:demo", "maxCalls": 0}]},
            *[
                {**original, "bindings": [{**original["bindings"][0], field: value}]}
                for field, value in [
                    ("tenant", "other"),
                    ("kind", "BUILTIN"),
                    ("target", "8"),
                    ("resource", "missing"),
                ]
            ],
        ]:
            with (
                self.subTest(config=altered),
                self.assertRaisesRegex(ValueError, "PROVIDER"),
            ):
                self.api.resources = altered
                self.execute()
        self.assertFalse(self.api.definitions)
        self.assertFalse(self.state.exists())
        self.assertEqual(0, self.api.starts)

    def test_publication_then_recover_existing_run(self):
        self.assertEqual("PUBLISHED", self.execute(False)["status"])
        self.assertEqual(0, self.api.starts)
        child, parent = self.api.versions.values()
        self.assertEqual([], child["toolCodes"])
        self.assertEqual(["delegate_agent"], parent["toolCodes"])
        delegation = parent["toolPolicy"]["delegation"]
        self.assertEqual(
            {"max_children": 1, "reserve_seconds": 45, "timeout_seconds": 90},
            {k: v for k, v in delegation.items() if k != "experts"},
        )
        self.assertEqual(child["id"], delegation["experts"][0]["version_id"])
        self.assertNotIn(check.EXPECTED["reviewCode"], parent["systemPrompt"])
        self.assertEqual(child["inputSchema"], parent["inputSchema"])
        for version in (child, parent):
            self.assertEqual(7, version["providerId"])
            self.assertEqual("example-model", version["modelName"])
            self.assertEqual("LANGGRAPH", self.api.runtime[version["id"]]["backend"])
            self.assertEqual(
                "a" * 64, self.api.runtime[version["id"]]["artifactDigest"]
            )
        first = self.execute()
        self.assertEqual("PASSED", first["status"])
        self.assertEqual(first, self.execute())
        self.assertEqual(1, self.api.starts)
        self.assertEqual(check.CASE, json.loads(self.api.input["input"]))
        self.assertNotIn("private-value", self.state.read_text())

    def test_bound_publication_is_isolated_and_legacy_state_identity_is_unchanged(self):
        self.execute(False)
        original_state = self.state
        legacy = json.loads(original_state.read_text())
        self.assertEqual(
            "4cb9570a9f5aa08084cc514b60f6382d0db58839f634990fbd6eb48e235a0e87",
            legacy["identity"],
        )
        self.config["bindResults"] = False
        self.assertEqual("PUBLISHED", self.execute(False)["status"])
        self.config["bindResults"] = True
        with self.assertRaisesRegex(ValueError, "Installation changed"):
            self.execute()
        self.assertEqual(0, self.api.starts)
        self.state = self.state.with_name("bound.json")
        self.api.parent = detail(bound=True)
        self.api.child = detail(True, bound=True)
        report = self.execute()
        self.assertEqual("PASSED", report["status"])
        self.assertEqual(report, self.execute())
        self.assertEqual(1, self.api.starts)
        self.assertEqual(4, self.api.input["definitionId"])
        self.assertEqual(check.CHILD_V2, self.api.definitions[3]["code"])
        self.assertEqual(check.PARENT_V2, self.api.definitions[4]["code"])
        policy = self.api.versions[4]["toolPolicy"]["delegation"]
        self.assertEqual(["decision", "reviewCode"], policy["result_fields"])
        self.assertEqual(self.api.versions[3]["id"], policy["experts"][0]["version_id"])
        self.assertNotIn(
            "result_fields", self.api.versions[2]["toolPolicy"]["delegation"]
        )
        self.assertEqual(legacy, json.loads(original_state.read_text()))
        self.assertNotEqual(
            legacy["identity"], json.loads(self.state.read_text())["identity"]
        )

    def test_bound_publication_rejects_contract_drift_before_start(self):
        self.config["bindResults"] = True
        self.execute(False)
        policy = self.api.versions[2]["toolPolicy"]["delegation"]
        for fields in (None, [], ["decision"], ["reviewCode", "decision"], ["wrong"]):
            with self.subTest(fields=fields):
                policy["result_fields"] = fields
                with self.assertRaisesRegex(ValueError, "toolPolicy"):
                    self.execute()
        del policy["result_fields"]
        with self.assertRaisesRegex(ValueError, "toolPolicy"):
            self.execute()
        self.assertEqual(0, self.api.starts)

    def test_bound_run_needs_explicit_backend_and_receipt_evidence(self):
        self.config["bindResults"] = True
        for child, field, invalid in (
            (False, "executionBackend", "NATIVE"),
            (True, "executionBackend", None),
            (True, "delegationReceived", False),
            (True, "delegationReceived", 1),
            (True, "delegationOutcome", "NOT_APPLICABLE"),
            (True, "delegationOutcome", None),
        ):
            with self.subTest(child=child, field=field, invalid=invalid):
                self.api.parent = detail(bound=True)
                self.api.child = detail(True, bound=True)
                run = (self.api.child if child else self.api.parent)["run"]
                if invalid is None:
                    del run[field]
                else:
                    run[field] = invalid
                with self.assertRaisesRegex(
                    ValueError, "LangGraph execution|specialist receipt"
                ):
                    self.execute()
        self.assertEqual(1, self.api.starts)

    def test_rejects_non_boolean_binding_option(self):
        for invalid in ("false", "true", 0, 1, None):
            self.config["bindResults"] = invalid
            with self.assertRaisesRegex(ValueError, "bindResults"):
                self.execute()
        self.assertFalse(self.api.definitions)

    def test_lost_start_response_is_not_replayed(self):
        self.api.fail_start = True
        with self.assertRaises(TimeoutError):
            self.execute()
        with self.assertRaisesRegex(ValueError, "uncertain"):
            self.execute()
        self.assertEqual(1, self.api.starts)

    def test_resume_after_poll_timeout(self):
        self.api.parent["run"]["status"] = "RUNNING"
        with (
            patch.object(check.time, "monotonic", side_effect=[0, 301]),
            self.assertRaises(TimeoutError),
        ):
            self.execute()
        self.api.parent = detail()
        self.assertEqual("PASSED", self.execute()["status"])
        self.assertEqual(1, self.api.starts)

    def test_refuse_drift_and_overwrite(self):
        self.execute(False)
        self.api.tenant = "other"
        with self.assertRaisesRegex(ValueError, "Tenant"):
            self.execute()
        self.api.tenant = "demo"
        self.api.versions[2]["toolPolicy"] = None
        with self.assertRaisesRegex(ValueError, "toolPolicy"):
            self.execute()
        with self.assertRaisesRegex(ValueError, "without matching state"):
            check.run(self.config, self.state.with_name("new.json"), True)
        self.assertEqual(0, self.api.starts)

    def test_incomplete_proof_or_over_budget_fails(self):
        for problem in (
            "wrong_parent",
            "wrong_result",
            "missing_receipt",
            "no_handoff",
            "too_many_calls",
        ):
            with self.subTest(problem=problem):
                parent = self.api.parent = detail()
                child = self.api.child = detail(True)
                if problem == "wrong_parent":
                    child["run"]["parentRunId"] = 99
                elif problem == "wrong_result":
                    child["payload"]["outputSnapshotJson"] = (
                        '{"content": {"decision": "ELIGIBLE"}}'
                    )
                elif problem == "missing_receipt":
                    parent["graphTrace"]["steps"].clear()
                elif problem == "no_handoff":
                    parent["graphTrace"]["checkpointSummaries"][0]["generation"] = 1
                else:
                    parent["graphTrace"]["models"][0]["physicalCalls"] = (
                        check.MODEL_LIMIT
                    )
                with self.assertRaises(ValueError):
                    self.execute()
        self.assertEqual(1, self.api.starts)


if __name__ == "__main__":
    unittest.main()
