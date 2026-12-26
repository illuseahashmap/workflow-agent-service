"""Deploy or run paired synthetic policy cases. Only --start-cases initiates model work."""
import argparse
import csv
import importlib.util
import io
import json
import os
from pathlib import Path
import subprocess

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location("graph_demo", HERE / "install-support-graph-demo.py")
graph = importlib.util.module_from_spec(spec)
spec.loader.exec_module(graph)
base = graph.base
ARMS = ("control", "guarded")


def state_files(batch):
    batch = Path(batch).resolve()
    if batch == base.ROOT or base.ROOT in batch.parents:
        raise ValueError("Keep the comparison batch outside the checkout")
    return {arm: batch / (arm + "-state.json") for arm in ARMS}


def compare(config_dir, batch, start=False):
    config_dir = Path(config_dir)
    config = base.read(config_dir / "graph-demo.json")
    source = base.read(config_dir / "native-demo-state.json")
    manifest = base.read(config_dir / "graph-memory-manifest.json")
    if not source.get("tenantCode"):
        raise ValueError("Use the native installation state with its tenantCode")
    config.pop("toolPolicyVersion", None)
    config.pop("verificationModel", None)  # The paired run uses the same source model for both roles.
    config.update(verificationVersion=4, toolArgumentRepairVersion=1,
                  decisionContract=base.read(base.PACK / "decision-contract.json"))
    configs = {"control": config, "guarded": dict(config, toolPolicyVersion=2)}
    paths = state_files(batch)
    if start:
        for path in paths.values():
            if not path.is_file() or not base.read(path).get("deployment"):
                raise ValueError("Deploy both arms without --start-cases first")
            if any(value.get("pending") for key, value in base.read(path).items() if key.startswith("case-")):
                raise ValueError("Reconcile pending business keys before starting either arm")
    else:
        Path(batch).mkdir(mode=0o700, parents=True, exist_ok=True)
    # Re-read both publications and their runtime bindings before starting either group.
    states = {arm: graph.install(configs[arm], source, paths[arm], manifest) for arm in ARMS}
    for key in ("definitionId", "versionId"):
        if states["control"][key] == states["guarded"][key]:
            raise ValueError("Comparison requires independent publications")
    if start:
        for arm in ARMS:
            graph.install(configs[arm], source, paths[arm], manifest, True)
    return {arm: {"agentVersionId": state["versionId"], "processDefinitionId": state["deployment"]["processDefinitionId"]}
            for arm, state in states.items()}


def report(batch):
    rows = []
    for arm, path in state_files(batch).items():
        state = base.read(path)
        for case in base.read(base.PACK / "cases.json"):
            case_id = case["caseId"]
            start = state.get("case-" + case_id, {})
            instance = start.get("processInstanceId")
            row = dict(arm=arm, caseId=case_id, processInstanceId=instance, expectedVersion=state["versionId"])
            rows.append(row)
            if start.get("pending") or not instance:
                row["collection"] = "PENDING" if start.get("pending") else "NOT_STARTED"
                continue
            result = subprocess.run(
                ["psql", "-X", "-q", "-w", "--csv", "-v", "tenant=" + state["tenantCode"],
                 "-v", "instance=" + str(instance), "-f", str(HERE / "tool-policy-report.sql")],
                env={**os.environ, "PGCLIENTENCODING": "UTF8"}, check=True, stdout=subprocess.PIPE,
                encoding="utf-8")
            runs = list(csv.DictReader(io.StringIO(result.stdout)))
            row["runs"] = runs
            if len(runs) != 1:
                row["collection"] = "MISSING_OR_MULTIPLE_RUNS"
            elif runs[0]["agent_version_id"] != str(state["versionId"]):
                row["collection"] = "OTHER_VERSION"
            else:
                row["collection"] = "COLLECTED"
    return rows


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config-dir", type=Path, help="External source state, graph config and memory manifest")
    parser.add_argument("--batch", type=Path, required=True, help="Separate persistent directory for this pair")
    modes = parser.add_mutually_exclusive_group()
    modes.add_argument("--start-cases", action="store_true", help="Start up to ten paid cases after deployment")
    modes.add_argument("--report", action="store_true", help="Read run metadata using the psql connection environment")
    args = parser.parse_args()
    if not args.report and not args.config_dir:
        parser.error("--config-dir is required to deploy or start")
    data = report(args.batch) if args.report else compare(args.config_dir, args.batch, args.start_cases)
    print(json.dumps(data, indent=2))
