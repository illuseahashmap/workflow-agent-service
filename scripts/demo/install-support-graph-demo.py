"""Publish a separate LangGraph demo using the existing native demo's reviewed version.

Credentials come only from config.passwordEnv. Host/worker and resource bindings must
already be configured by the operator; this script never changes account capacity.
"""
import argparse
import hashlib
import importlib.util
import json
import os
from urllib.parse import quote
from pathlib import Path

spec = importlib.util.spec_from_file_location("support_installer", Path(__file__).with_name("install-support-demo.py"))
base = importlib.util.module_from_spec(spec)
spec.loader.exec_module(base)


def verification_schema(source, config, manifest):
    if manifest.get("artifact_digest") != config["artifactDigest"] or manifest.get("memory_policy_version") != 2:
        raise ValueError("Worker manifest mismatch")
    if source.get("failurePolicy") != "MANUAL_REVIEW" or "knowledge_search" not in source["toolCodes"]:
        raise ValueError("Expected a manual-review knowledge agent")
    model = source["modelName"]
    verifier = config.get("verificationModel", model)
    limits = manifest["models"].get(model)
    if not limits or not model or not verifier:
        raise ValueError("Explicit model and reviewed limits required")
    for name in (model, verifier):
        spec = manifest["models"].get(name, {})
        if spec.get("verified_configuration") is not True or any(
                spec.get(k) != limits.get(k) for k in ("context_tokens", "output_tokens")):
            raise ValueError("Both models need matching reviewed deployment limits")
    schema = json.loads(source["outputSchema"])
    if "citations" not in schema.get("required", []):
        raise ValueError("A citations array is required")
    schema["x-graph-memory"] = dict(version=2, inline_characters=1024, summary_characters=4096,
        limits=dict(context_tokens=limits["context_tokens"], output_tokens=limits["output_tokens"],
                    safety_tokens=1024, search_calls=4, page_calls=16, read_bytes=131072, summary_calls=4))
    schema["x-graph-verification"] = {"version": 1}
    if "verificationVersion" in config and config.get("decisionContract") is None:
        raise ValueError("verificationVersion requires a published decisionContract")
    if config.get("decisionContract") is not None:
        verification_version = config.get("verificationVersion", 2)
        if type(verification_version) is not int or verification_version not in (2, 3, 4):
            raise ValueError("decisionContract requires verificationVersion 2, 3 or 4")
        schema["x-graph-verification"] = {"version": verification_version, "decisionContract": config["decisionContract"]}
    if verifier != model:
        schema["x-graph-verification"]["model"] = verifier
    # The source may carry an opt-in from another deployment. Only this installation
    # can grant the new workflow a repair call.
    schema.pop("x-graph-tool-policy", None)
    if "toolPolicyVersion" in config:
        if type(config["toolPolicyVersion"]) is not int or config["toolPolicyVersion"] not in (1, 2):
            raise ValueError("toolPolicyVersion must be 1 or 2")
        if config["toolPolicyVersion"] == 1:
            schema["x-graph-tool-policy"] = base.read(base.PACK / "tool-policy.json")
    schema.pop("x-graph-tool-argument-repair", None)
    if "toolArgumentRepairVersion" in config:
        if type(config["toolArgumentRepairVersion"]) is not int or config["toolArgumentRepairVersion"] != 1:
            raise ValueError("toolArgumentRepairVersion must be 1")
        schema["x-graph-tool-argument-repair"] = {"version": 1}
    return json.dumps(schema, ensure_ascii=False)


def verify_publication(api, definition, version, expected, runtime):
    versions = api.call("GET", f"/agents/{definition}/versions")
    actual = next((row for row in versions if row["id"] == version), None)
    if not actual or actual.get("status") != "PUBLISHED":
        raise ValueError("Expected the published verification version")
    # A legacy draft update can retain a standalone policy even when the request omitted it.
    if actual.get("toolPolicy") != expected.get("toolPolicy"):
        raise ValueError("Published toolPolicy differs from the comparison group")
    for key, value in expected.items():
        current = actual.get(key)
        if key in ("inputSchema", "outputSchema"):
            if not current or json.loads(current) != json.loads(value):
                raise ValueError(f"Published {key} differs from the reviewed contract")
        elif current != value:
            raise ValueError(f"Published {key} differs from the source")
    active = api.call("GET", f"/agents/versions/{version}/runtime")
    if any(active.get(key) != value for key, value in runtime.items()):
        raise ValueError("Published runtime differs from the reviewed deployment")


def install(config, source_state, state_path, manifest=None, start_cases=False):
    state_path = Path(state_path).resolve()
    if base.ROOT == state_path or base.ROOT in state_path.parents:
        raise ValueError("Keep installation state outside the checkout")
    if manifest is None and {"verificationModel", "verificationVersion", "decisionContract",
                             "toolArgumentRepairVersion", "toolPolicyVersion"}.intersection(config):
        raise ValueError("Verification options require --verification-manifest")
    if start_cases and manifest is None:
        raise ValueError("--start-cases requires --verification-manifest")
    if manifest is not None:
        config = {**config, "verifiedManifestHash": hashlib.sha256(json.dumps(manifest, sort_keys=True).encode()).hexdigest()}
    if "toolPolicyVersion" in config:
        policy_path = base.PACK / ("tool-policy-v2.json" if config["toolPolicyVersion"] == 2 else "tool-policy.json")
        config = {**config, "toolPolicyHash": hashlib.sha256(policy_path.read_bytes()).hexdigest()}
    digest = config["artifactDigest"]
    if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
        raise ValueError("Supply the deployed worker artifact SHA-256")
    identity = hashlib.sha256(json.dumps({"config": config, "sourceVersionId": source_state["versionId"]}, sort_keys=True).encode()).hexdigest()
    state = base.read(state_path) if state_path.exists() else {"identity": identity}
    if state.get("identity") != identity:
        raise ValueError("Installation changed; review and use a separate state file")
    password = os.environ[config.get("passwordEnv", "WORKFLOW_DEMO_ADMIN_PASSWORD")]
    api = base.Api(config)
    code = "support_escalation_graph_demo_v1"
    name = "客户故障升级预检（LangGraph 演示）"

    if manifest is not None:
        code = "support_escalation_verified_v1"
        name = "客户故障升级预检（原文核验演示）"
        if "toolPolicyVersion" in config:
            code = "support_escalation_guarded_v1"
            name = "客户故障升级预检（分层工具核验）"
            if config["toolPolicyVersion"] == 2:
                code = "support_escalation_guarded_v2"
                name = "客户故障升级预检（必查证据核验）"

    def save():
        state_path.parent.mkdir(parents=True, exist_ok=True)
        temp = state_path.with_suffix(".tmp")
        temp.write_text(json.dumps(state, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        temp.replace(state_path)

    try:
        api.call("POST", "/auth/login", {"username": config["username"], "password": password})
        tenant = api.call("GET", "/auth/me")["tenantCode"]
        if not tenant or source_state.get("tenantCode", tenant) != tenant or state.get("tenantCode", tenant) != tenant:
            raise ValueError("Tenant differs from installation state")
        bind_tenant = "tenantCode" not in state
        state["tenantCode"] = tenant
        for field in ("firstLineOwner", "secondLineOwner", "serviceOwner"):
            owner = config[field]
            users = api.call("GET", "/auth/directory/users?pageSize=100&keyword=" + quote(owner, safe=""))["records"]
            if sum(user["username"] == owner for user in users) != 1:
                raise ValueError("Fixed owner does not exist in tenant: " + field)
        versions = api.call("GET", f"/agents/{source_state['definitionId']}/versions")
        source = next(v for v in versions if v["id"] == source_state["versionId"])
        if source["status"] != "PUBLISHED":
            raise ValueError("Source demo must be published")
        if manifest is not None:
            source = {**source, "outputSchema": verification_schema(source, config, manifest)}
        if "definitionId" not in state:
            existing = api.call("GET", "/agents?keyword=" + code)["records"]
            if any(v["code"] == code for v in existing):
                raise ValueError("Graph demo exists without matching state; reconcile before continuing")
            state["definitionId"] = api.call("POST", "/agents", dict(code=code, name=name, description="并行 LangGraph 演示；原生版本保留", enabled=True))["id"]
            save()
        definition = state["definitionId"]
        if "versionId" not in state:
            state["versionId"] = api.call("GET", f"/agents/{definition}/versions")[0]["id"]
            save()
        version = state["versionId"]
        keys = ("executionMode", "providerId", "modelName", "systemPrompt", "timeoutSeconds", "failurePolicy",
                "inputSchema", "outputSchema", "toolCodes", "retrievalProfileVersionId")
        expected = {k: source[k] for k in keys}
        if config.get("toolPolicyVersion") == 2:
            expected["toolPolicy"] = base.read(policy_path)
        runtime = dict(backend="LANGGRAPH", artifactDigest=digest, stateSchemaVersion=2, maxModelCalls=8, maxToolCalls=4)
        if not state.get("published"):
            api.call("POST", f"/agents/{definition}/versions/{version}", expected)
            api.call("PUT", f"/agents/versions/{version}/runtime", runtime)
            api.call("POST", f"/agents/{definition}/versions/{version}/publish", {})
            state["published"] = True
            save()
        if manifest is not None:
            verify_publication(api, definition, version, expected, runtime)
        if bind_tenant:
            save()
        if "deployment" not in state:
            xml = base.render(version, config).replace("support_escalation_demo_v1", code).replace("客户故障升级预检（RAG 演示）", name)
            state["deployment"] = api.call("POST", "/workflow/management/process/deploy", dict(processDefinitionKey=code, processDefinitionName=name, bpmnXml=xml))
            save()
        api.call("POST", "/workflow/management/process/definition/activate", dict(processDefinitionKey=code, version=state["deployment"]["version"]))
        if start_cases:
            for case in base.read(base.PACK / "cases.json"):
                key = "case-" + case["caseId"]
                if key in state:
                    if state[key].get("pending"):
                        raise ValueError("Previous start uncertain. Reconcile business key before resuming: " + state[key]["businessKey"])
                    continue
                business_key = f"verify-{version}-{case['caseId']}"
                state[key] = {"pending": True, "businessKey": business_key}
                save()
                result = api.call("POST", "/workflow/process/start", dict(processDefinitionKey=code,
                    processDefinitionId=state["deployment"]["processDefinitionId"], businessKey=business_key,
                    variables={"ticket": case["ticket"]}))
                state[key] = {"businessKey": business_key, "processInstanceId": result["processInstanceId"]}
                save()
        return state
    finally:
        api.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--source-state", type=Path, required=True)
    parser.add_argument("--state", type=Path, required=True)
    parser.add_argument("--verification-manifest", type=Path, help="Install the separate evidence-verification workflow")
    parser.add_argument("--start-cases", action="store_true", help="Start the five real workflow cases once")
    args = parser.parse_args()
    result = install(base.read(args.config), base.read(args.source_state), args.state,
                     base.read(args.verification_manifest) if args.verification_manifest else None, args.start_cases)
    print(json.dumps({"agentVersionId": result["versionId"], "deployment": result["deployment"]}, ensure_ascii=False))
