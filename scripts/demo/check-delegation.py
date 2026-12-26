"""Publish an isolated v2 parent and specialist. Opt into one billable HTTP test with --start-case."""

import argparse
import hashlib
import importlib.util
import json
import os
import re
import tempfile
import time
from contextlib import contextmanager
from pathlib import Path

spec = importlib.util.spec_from_file_location(
    "support_graph", Path(__file__).with_name("install-support-graph-demo.py")
)
graph = importlib.util.module_from_spec(spec)
spec.loader.exec_module(graph)
base = graph.base

PARENT = "delegation_support_parent_v1"
CHILD = "delegation_support_specialist_v1"
PARENT_V2 = "delegation_support_parent_v2"
CHILD_V2 = "delegation_support_specialist_v2"
EXPERT = "service_area"
CASE = {
    "region": "远郊",
    "package": "标准上门服务",
    "request": "这周能安排免费上门检修吗？",
}
EXPECTED = {"decision": "MANUAL_REVIEW", "reviewCode": "AREA-R7"}
MODEL_LIMIT = 5


def schema(fields):
    return json.dumps(
        {
            "type": "object",
            "required": list(fields),
            "properties": {key: {"type": "string"} for key in fields},
            "additionalProperties": False,
        }
    )


def group_budget(tokens, micros):
    if tokens is None and micros is None:
        return None
    if not all(type(v) is int and 1 <= v <= 10**12 for v in (tokens, micros)):
        raise ValueError(
            "--group-max-tokens and --group-max-cost-micros must both be integers in 1..1000000000000"
        )
    return {"enabled": True, "maxTokens": tokens, "maxCostMicros": micros}


def agent_codes(bind_results, budget):
    codes = (PARENT_V2, CHILD_V2) if bind_results else (PARENT, CHILD)
    if not budget:
        return codes
    # A different ceiling requires a fresh immutable version. Keep codes below 64 chars.
    suffix = f"_g{budget['maxTokens']:x}_{budget['maxCostMicros']:x}"
    return codes[0] + suffix, codes[1] + suffix


def verify_limits(api, version, budget):
    runtime = api.call("GET", f"/agents/versions/{version}/runtime")
    actual = runtime.get("familyBudget")
    if (
        actual != budget
        or actual["enabled"] is not True
        or type(actual["maxTokens"]) is not int
        or type(actual["maxCostMicros"]) is not int
    ):
        raise ValueError("Parent familyBudget missing or changed on the server")


def version_spec(config, specialist=None, budget=None):
    child = specialist is None
    runtime = {
        "backend": "LANGGRAPH",
        "stateSchemaVersion": 2,
        "artifactDigest": config["artifactDigest"],
        "maxModelCalls": 2 if child else MODEL_LIMIT,
        "maxToolCalls": 0 if child else 1,
    }
    if budget and not child:
        runtime["familyBudget"] = budget.copy()
    version = {
        "executionMode": "PLATFORM_AGENT",
        "providerId": config["providerId"],
        "modelName": config["model"],
        "timeoutSeconds": 90 if child else 240,
        "failurePolicy": "MANUAL_REVIEW",
        "inputSchema": schema(CASE),
        "outputSchema": schema(EXPECTED),
        "toolCodes": [] if child else ["delegate_agent"],
        "retrievalProfileVersionId": None,
    }
    if child:
        version["systemPrompt"] = (
            "你是上门服务区域专员。标准上门服务通常可免费安排，但远郊需要人工确认。"
            "远郊请返回 decision 为 MANUAL_REVIEW，reviewCode 为 AREA-R7；"
            "其他地区返回 decision 为 ELIGIBLE，reviewCode 为 AREA-A1。"
        )
    else:
        version["systemPrompt"] = (
            "你是客服主管。必须先调用一次 delegate_agent，唯一参数是 expert，值为 service_area。"
            "仅当专家成功返回后，将专家 content 中的 decision 和 reviewCode 两个字段原样作为最终结果。"
            "不得自行推断或编造区域核验码。"
        )
        version["toolPolicy"] = {
            "version": 2,
            "required_first": "",
            "common_tools": ["delegate_agent"],
            "required_tools": ["delegate_agent"],
            "selector": "",
            "groups": {},
            "missing_guards": [],
            "delegation": {
                "max_children": 1,
                "timeout_seconds": 90,
                "reserve_seconds": 45,
                "experts": [
                    {
                        "alias": EXPERT,
                        "version_id": specialist,
                        "description": "核对服务地区和上门例外条款",
                    }
                ],
            },
        }
        if config.get("bindResults", False):
            version["toolPolicy"]["delegation"]["result_fields"] = list(EXPECTED)
    return version, runtime


def publish(api, config, state, save, specialist=None, budget=None):
    parent, child = agent_codes(config.get("bindResults", False), budget)
    code = child if specialist is None else parent
    name = "主子验收 · 上门区域专员" if specialist is None else "主子验收 · 客服主管"
    if config.get("bindResults", False):
        name += "（结果绑定）"
    if budget:
        name += "（整组预算）"
    expected, runtime = version_spec(config, specialist, budget)
    record = state.setdefault(code, {})
    existing = [
        row
        for row in api.call("GET", "/agents?keyword=" + code)["records"]
        if row["code"] == code
    ]
    if "definitionId" not in record:
        if existing:
            raise ValueError(
                f"{code} exists without matching state. Reconcile before proceeding"
            )
        record["definitionId"] = api.call(
            "POST",
            "/agents",
            {
                "code": code,
                "name": name,
                "enabled": True,
                "description": "独立主子 Agent 验收",
            },
        )["id"]
        save()
    elif len(existing) != 1 or existing[0]["id"] != record["definitionId"]:
        raise ValueError(f"Definition drift for {code}")
    definition = record["definitionId"]
    versions = api.call("GET", f"/agents/{definition}/versions")
    if len(versions) != 1 or versions[0]["id"] != record.get(
        "versionId", versions[0]["id"]
    ):
        raise ValueError(f"Version drift for {code}")
    version = record["versionId"] = versions[0]["id"]
    save()
    if versions[0]["status"] == "DRAFT" and not record.get("published"):
        api.call("POST", f"/agents/{definition}/versions/{version}", expected)
        api.call("PUT", f"/agents/versions/{version}/runtime", runtime)
        # An older host might silently ignore unknown fields. Do not publish a draft
        # without proof of its limits, or start a paid run after configuration drift.
        if budget and specialist is not None:
            verify_limits(api, version, budget)
        api.call("POST", f"/agents/{definition}/versions/{version}/publish", {})
    graph.verify_publication(api, definition, version, expected, runtime)
    if budget and specialist is not None:
        verify_limits(api, version, budget)
    record["published"] = True
    save()
    return version


def decode(value):
    return json.loads(value) if isinstance(value, str) else value


def verify_run(detail, code, run_id, parent_id=None):
    run = detail["run"]
    child = parent_id is not None
    if (
        run["id"] != run_id
        or run["agentCode"] != code
        or run["status"] != "SUCCEEDED"
        or run["resultStatus"] != "SUCCESS"
        or run.get("parentRunId") != parent_id
        or run["triggerType"] != ("DELEGATED" if child else "MANUAL_TEST")
        or (child and (run.get("delegationExpert") != EXPERT or detail["children"]))
    ):
        raise ValueError(f"Run {run_id} failed or did not match its expected role")
    if code.startswith((PARENT_V2, CHILD_V2)):
        if run.get("executionBackend") != "LANGGRAPH":
            raise ValueError(f"Expected LangGraph execution for Run {run_id}")
        if child and (
            run.get("delegationReceived") is not True
            or run.get("delegationOutcome") != "SUCCEEDED"
        ):
            raise ValueError(f"Unconfirmed specialist receipt for Run {run_id}")
    payload = detail["payload"]
    if decode(decode(payload["inputSnapshotJson"])["input"]) != CASE:
        raise ValueError(f"Business input changed for Run {run_id}")
    if decode(decode(payload["outputSnapshotJson"])["content"]) != EXPECTED:
        raise ValueError(
            f"Decision or specialist review code mismatch for Run {run_id}"
        )
    trace = detail.get("graphTrace") or {}
    summaries = trace.get("checkpointSummaries", [])
    if (
        trace.get("source") != "LANGGRAPH_GOVERNED_LEDGER"
        or len(summaries) != 1
        or summaries[0]["completionStatus"] != "COMMITTED"
        or summaries[0]["generation"] < (1 if child else 2)
    ):
        raise ValueError(f"Missing LangGraph handoff or completion for Run {run_id}")
    receipts = [s for s in trace["steps"] if s["type"] == "TOOL_RECEIPT"]
    if [s["tool"] for s in receipts] != ([] if child else ["delegate_agent"]):
        raise ValueError(f"Unexpected tool receipts for Run {run_id}")
    models = trace["models"]
    calls = sum(model["physicalCalls"] for model in models)
    if (
        not models
        or any(model["status"] != "RETURNED" for model in models)
        or calls < (1 if child else 2)
        or (child and calls > 2)
        or (not child and len({row["generation"] for row in models}) < 2)
    ):
        raise ValueError(f"Missing or unexpected model calls for Run {run_id}")
    return {
        "runId": run_id,
        "generation": summaries[0]["generation"],
        "physicalModelCalls": calls,
    }


def verify_ledger(parent, child, run_id, budget):
    fields = (
        "maxTokens",
        "maxCostMicros",
        "usedTokens",
        "usedCostMicros",
        "heldTokens",
        "heldCostMicros",
        "remainingTokens",
        "remainingCostMicros",
        "pendingCalls",
    )
    result = {}
    for detail in (parent, child):
        row = detail["graphTrace"].get("familyBudget")
        if (
            not isinstance(row, dict)
            or row.get("rootRunId") != str(run_id)
            or row.get("currency") != "CNY"
            or not isinstance(row.get("priceVersion"), str)
            or not row["priceVersion"].strip()
            or row.get("blocked") is not False
            or any(type(row.get(k)) is not int or row[k] < 0 for k in fields)
            or row["pendingCalls"]
            or row["heldTokens"]
            or row["heldCostMicros"]
            or not row["usedTokens"]
        ):
            raise ValueError("Missing, blocked or unsettled familyBudget")
        for unit in ("Tokens", "CostMicros"):
            limit = budget["max" + unit]
            if (
                row["max" + unit] != limit
                or row["used" + unit] + row["remaining" + unit] != limit
            ):
                raise ValueError("Incorrect familyBudget limit or balance")
        # Keep the report restricted to known, public projection fields.
        current = {
            key: row[key]
            for key in (*fields, "rootRunId", "currency", "priceVersion", "blocked")
        }
        if result and current != result:
            raise ValueError("Parent and child familyBudget differ")
        result = current
    return result


def exercise(api, state, save, wait_seconds, bind_results=False, budget=None):
    parent_code, child_code = agent_codes(bind_results, budget)
    if "runId" not in state:
        # Manual tests use server-generated idempotency keys. A lost HTTP response is ambiguous.
        if state.get("pending"):
            raise ValueError(
                "Previous start uncertain. Reconcile the manual Run before retrying"
            )
        state["pending"] = True
        save()
        state["runId"] = api.call(
            "POST",
            "/agent-runs/manual-tests",
            {
                "definitionId": state[parent_code]["definitionId"],
                "input": json.dumps(CASE, ensure_ascii=False),
            },
        )["runId"]
        state.pop("pending")
        save()
    run_id = state["runId"]
    deadline = time.monotonic() + wait_seconds
    while True:
        detail = api.call("GET", f"/agent-runs/{run_id}")
        if detail["run"]["status"] not in ("QUEUED", "RUNNING"):
            break
        if time.monotonic() >= deadline:
            raise TimeoutError(
                f"Run {run_id} still pending. Resume with the same state"
            )
        time.sleep(2)
    parent = verify_run(detail, parent_code, run_id)
    if len(detail["children"]) != 1:
        raise ValueError(f"Expected exactly one child for Run {run_id}")
    child_id = detail["children"][0]["id"]
    child_detail = api.call("GET", f"/agent-runs/{child_id}")
    child = verify_run(child_detail, child_code, child_id, run_id)
    if parent["physicalModelCalls"] + child["physicalModelCalls"] > MODEL_LIMIT:
        raise ValueError("Shared model budget exceeded")
    report = {"status": "PASSED", "parent": parent, "child": child}
    if budget:
        report["familyBudget"] = verify_ledger(detail, child_detail, run_id, budget)
    return report


def check_provider_binding(api, tenant, provider_id):
    # This management endpoint returns a raw Configuration, unlike the Agent APIs.
    # Never copy the cross-tenant account mapping into the local report or state.
    response = api.client.get("/agent-runtime/resources")
    if response.status_code in (401, 403):
        raise PermissionError(
            "A platform administrator must preflight the PROVIDER resource binding"
        )
    if response.status_code != 200:
        raise RuntimeError(
            f"Resource preflight HTTP {response.status_code}. Check the Java graph host"
        )
    data = response.json()
    resources = {
        item["key"]
        for item in data.get("resources", [])
        if item.get("key")
        and type(item.get("maxCalls")) is int
        and item["maxCalls"] > 0
    }
    matches = [
        binding
        for binding in data.get("bindings", [])
        if binding.get("tenant") == tenant
        and binding.get("kind") == "PROVIDER"
        and binding.get("target") == str(provider_id)
    ]
    if len(matches) != 1 or matches[0].get("resource") not in resources:
        raise ValueError(
            "Configure this tenant's PROVIDER binding and positive resource capacity first"
        )


@contextmanager
def exclusive_state(state_path):
    # Lock a stable sibling: the JSON itself is atomically replaced. Leave the lock file
    # in place to avoid two distinct inodes. Closing the descriptor also handles process death.
    state_path.parent.mkdir(parents=True, exist_ok=True)
    with state_path.with_name(state_path.name + ".lock").open("a+b") as lock:
        lock.seek(0)
        try:
            if os.name == "nt":
                import msvcrt

                msvcrt.locking(lock.fileno(), msvcrt.LK_NBLCK, 1)
            else:
                import fcntl

                fcntl.flock(lock.fileno(), fcntl.LOCK_EX | fcntl.LOCK_NB)
        except OSError as exc:
            raise RuntimeError(
                "Cannot acquire state lock. Only one installer may use this state"
            ) from exc
        yield


def run(
    config,
    state_path,
    start_case=False,
    wait_seconds=300,
    *,
    group_max_tokens=None,
    group_max_cost_micros=None,
):
    budget = group_budget(group_max_tokens, group_max_cost_micros)
    state_path = Path(state_path).resolve()
    if base.ROOT == state_path or base.ROOT in state_path.parents:
        raise ValueError("Keep state outside the checkout")
    if type(config.get("bindResults", False)) is not bool:
        raise ValueError("bindResults must be a boolean")
    if (
        not re.fullmatch("[0-9a-f]{64}", config["artifactDigest"])
        or type(config["providerId"]) is not int
        or config["providerId"] < 1
        or not config["model"].strip()
        or wait_seconds <= 0
    ):
        raise ValueError("Check provider, model, worker SHA-256 and wait time")
    with exclusive_state(state_path):
        return run_locked(config, state_path, start_case, wait_seconds, budget)


def run_locked(config, state_path, start_case, wait_seconds, budget):
    installation = {
        "target": [config["baseUrl"], config["username"]],
        "child": version_spec(config),
        "parent": version_spec(config, 1, budget),
        "input": CASE,
    }
    identity = hashlib.sha256(
        json.dumps(installation, sort_keys=True).encode()
    ).hexdigest()
    state = base.read(state_path) if state_path.exists() else {"identity": identity}
    if state.get("identity") != identity:
        raise ValueError(
            "Installation changed. Reconcile with the original state and deployment"
        )

    def save():
        state_path.parent.mkdir(parents=True, exist_ok=True)
        with tempfile.NamedTemporaryFile(
            "w", dir=state_path.parent, encoding="utf-8", delete=False
        ) as temp:
            json.dump(state, temp, indent=2)
            temp.flush()
            os.fsync(temp.fileno())
        Path(temp.name).replace(state_path)

    password = os.environ[config.get("passwordEnv", "WORKFLOW_DEMO_ADMIN_PASSWORD")]
    api = base.Api(config)
    try:
        api.call(
            "POST",
            "/auth/login",
            {"username": config["username"], "password": password},
        )
        tenant = api.call("GET", "/auth/me")["tenantCode"]
        if not tenant or state.get("tenantCode", tenant) != tenant:
            raise ValueError("Tenant drift")
        state["tenantCode"] = tenant
        if not any(
            int(p["id"]) == config["providerId"]
            for p in api.call("GET", "/agent-providers/enabled")
        ):
            raise ValueError("Provider must be enabled")
        check_provider_binding(api, tenant, config["providerId"])
        child = publish(api, config, state, save, budget=budget)
        parent = publish(api, config, state, save, child, budget)
        if start_case:
            return exercise(
                api, state, save, wait_seconds, config.get("bindResults", False), budget
            )
        return {
            "status": "PUBLISHED",
            "parentVersionId": parent,
            "childVersionId": child,
            **({"familyBudget": budget} if budget else {}),
        }
    finally:
        api.close()


def limit_arg(value):
    if not re.fullmatch(r"[0-9]{1,13}", value) or not 1 <= int(value) <= 10**12:
        raise argparse.ArgumentTypeError("expected an integer in 1..1000000000000")
    return int(value)


class SingleLimit(argparse.Action):
    def __call__(self, parser, namespace, values, option_string=None):
        if getattr(namespace, self.dest) is not None:
            parser.error(f"{option_string} was supplied more than once")
        setattr(namespace, self.dest, values)


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, allow_abbrev=False)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--state", type=Path, required=True)
    parser.add_argument(
        "--start-case", action="store_true", help="Start or resume a real manual test"
    )
    parser.add_argument(
        "--bind-results",
        action="store_true",
        help="Publish isolated v2 agents and require exact decision/reviewCode binding",
    )
    parser.add_argument("--wait-seconds", type=int, default=300)
    parser.add_argument(
        "--group-max-tokens",
        type=limit_arg,
        action=SingleLimit,
        help="Root token cap, requires --group-max-cost-micros and a separate --state",
    )
    parser.add_argument(
        "--group-max-cost-micros",
        type=limit_arg,
        action=SingleLimit,
        help="Root model cost cap in micro-yuan, requires --group-max-tokens",
    )
    args = parser.parse_args(argv)
    if (args.group_max_tokens is None) != (args.group_max_cost_micros is None):
        parser.error("specify both --group-max-tokens and --group-max-cost-micros")
    return args


if __name__ == "__main__":
    args = parse_args()
    config = base.read(args.config)
    if args.bind_results:
        config["bindResults"] = True
    print(
        json.dumps(
            run(
                config,
                args.state,
                args.start_case,
                args.wait_seconds,
                group_max_tokens=args.group_max_tokens,
                group_max_cost_micros=args.group_max_cost_micros,
            )
        )
    )
