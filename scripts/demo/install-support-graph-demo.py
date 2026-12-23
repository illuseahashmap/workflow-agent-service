"""Publish a separate LangGraph demo using the existing native demo's reviewed version.

Credentials come only from config.passwordEnv. Host/worker and resource bindings must
already be configured by the operator; this script never changes account capacity.
"""
import argparse
import hashlib
import importlib.util
import json
import os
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
    if "toolArgumentRepairVersion" in config:
        if type(config["toolArgumentRepairVersion"]) is not int or config["toolArgumentRepairVersion"] != 1:
            raise ValueError("toolArgumentRepairVersion must be 1")
        schema["x-graph-tool-argument-repair"] = {"version": 1}
    return json.dumps(schema, ensure_ascii=False)


def install(config, source_state, state_path, manifest=None, start_cases=False):
    state_path = Path(state_path).resolve()
    if base.ROOT == state_path or base.ROOT in state_path.parents:
        raise ValueError("Keep installation state outside the checkout")
    if start_cases and manifest is None:
        raise ValueError("--start-cases requires --verification-manifest")
    if manifest is not None:
        config = {**config, "verifiedManifestHash": hashlib.sha256(json.dumps(manifest, sort_keys=True).encode()).hexdigest()}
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

    def save():
        state_path.parent.mkdir(parents=True, exist_ok=True)
        temp = state_path.with_suffix(".tmp")
        temp.write_text(json.dumps(state, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        temp.replace(state_path)

    try:
        api.call("POST", "/auth/login", {"username": config["username"], "password": password})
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
        if not state.get("published"):
            keys = ("executionMode", "providerId", "modelName", "systemPrompt", "timeoutSeconds", "failurePolicy", "inputSchema", "outputSchema", "toolCodes", "retrievalProfileVersionId")
            api.call("POST", f"/agents/{definition}/versions/{version}", {k: source[k] for k in keys})
            api.call("PUT", f"/agents/versions/{version}/runtime", dict(backend="LANGGRAPH", artifactDigest=digest, stateSchemaVersion=2, maxModelCalls=8, maxToolCalls=4))
            api.call("POST", f"/agents/{definition}/versions/{version}/publish", {})
            state["published"] = True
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
