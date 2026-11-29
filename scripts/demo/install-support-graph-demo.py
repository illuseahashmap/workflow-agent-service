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


def install(config, source_state, state_path):
    state_path = Path(state_path).resolve()
    if base.ROOT == state_path or base.ROOT in state_path.parents:
        raise ValueError("Keep installation state outside the checkout")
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
        return state
    finally:
        api.close()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, required=True)
    parser.add_argument("--source-state", type=Path, required=True)
    parser.add_argument("--state", type=Path, required=True)
    args = parser.parse_args()
    result = install(base.read(args.config), base.read(args.source_state), args.state)
    print(json.dumps({"agentVersionId": result["versionId"], "deployment": result["deployment"]}, ensure_ascii=False))
