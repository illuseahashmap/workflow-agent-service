import pytest

from workflow_agent_runtime.artifact import build, verify
from workflow_agent_runtime.graph import GovernedAgentGraph


@pytest.mark.parametrize("code", ["graph_read_result", "graph_search_history", "graph_read_page"])
def test_memory_actions_route_to_durable_local_read_node(code):
    state = {"pending": {"kind": "MODEL"}, "tool_queue": [{"tool_code": code}]}
    assert GovernedAgentGraph._route(state) == "prepare_read"


def test_manifest_binds_runtime_bytes_and_lock_file(tmp_path):
    import json

    package = tmp_path / "src" / "workflow_agent_runtime"
    package.mkdir(parents=True)
    (package / "graph.py").write_text("# graph", encoding="utf-8")
    (tmp_path / "uv.lock").write_text("lock", encoding="utf-8")
    (tmp_path / "pyproject.toml").write_text("project", encoding="utf-8")
    manifest = build(
        tmp_path,
        {
            "fixture": {
                "verified_configuration": True,
                "context_tokens": 4096,
                "output_tokens": 1024,
            }
        },
    )
    path = tmp_path / "manifest.json"
    path.write_text(json.dumps(manifest), encoding="utf-8")
    verify(path, manifest["artifact_digest"], tmp_path)
    (package / "graph.py").write_text("# modified", encoding="utf-8")
    with pytest.raises(ValueError, match="installed runtime"):
        verify(path, manifest["artifact_digest"], tmp_path)
