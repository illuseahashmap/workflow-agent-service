"""Build and verify an operator-owned memory-v2 deployment manifest (no credentials)."""

import argparse
import hashlib
import json
from pathlib import Path


def file_hashes(root: Path) -> dict[str, str]:
    files = sorted((root / "src" / "workflow_agent_runtime").glob("*.py"))
    files += [root / "uv.lock", root / "pyproject.toml"]
    return {
        p.relative_to(root).as_posix(): hashlib.sha256(p.read_bytes()).hexdigest()
        for p in sorted(files)
    }


def artifact_digest(hashes: dict[str, str]) -> str:
    body = "".join(f"{path}:{digest}\n" for path, digest in sorted(hashes.items()))
    return hashlib.sha256(body.encode()).hexdigest()


def build(root: Path, models: dict) -> dict:
    if not models or any(not m.get("verified_configuration") for m in models.values()):
        raise ValueError("Reviewed model context/output configuration is required")
    hashes = file_hashes(root)
    return {
        "artifact_digest": artifact_digest(hashes),
        "memory_policy_version": 2,
        "local_operations": ["graph_read_result", "graph_search_history", "graph_read_page"],
        "state_schema_version": 2,
        "file_hashes": hashes,
        "models": models,
    }


def verify(path: Path, expected: str, root: Path | None = None) -> None:
    root = root or Path(__file__).resolve().parents[2]
    if path.stat().st_size > 65536:
        raise ValueError("Artifact manifest too large")
    manifest = json.loads(path.read_text(encoding="utf-8"))
    actual = file_hashes(root)
    if (
        manifest.get("memory_policy_version") != 2
        or manifest.get("file_hashes") != actual
        or manifest.get("artifact_digest") != expected
        or artifact_digest(actual) != expected
    ):
        raise ValueError("Artifact manifest does not match the installed runtime")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--models", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    root = Path(__file__).resolve().parents[2]
    result = build(root, json.loads(args.models.read_text(encoding="utf-8")))
    args.output.write_text(
        json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print(result["artifact_digest"])


if __name__ == "__main__":
    main()
