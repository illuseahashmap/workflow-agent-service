import json
import threading
from urllib.error import HTTPError
from urllib.request import Request, urlopen

import pytest
from fake_gateway import LedgerGateway
from langgraph.checkpoint.sqlite import SqliteSaver

from workflow_agent_runtime.graph import GovernedAgentGraph
from workflow_agent_runtime.history import create_server, history_page, read_history, safe_state
from workflow_agent_runtime.postgres import exclusive_postgres_checkpoint


def assert_history(saver, binding):
    before = None
    items = []
    while True:
        page = history_page(saver, binding.tenant_code, binding.run_id, before, 2)
        items.extend(page["items"])
        before = page["nextCursor"]
        if before is None:
            break
    ids = [item["checkpointId"] for item in items]
    assert len(ids) > 5
    assert len(set(ids)) == len(ids)
    assert ids == sorted(ids, reverse=True)
    assert items[0]["status"] == "CANDIDATE_READY"
    assert items[-1]["parentCheckpointId"] is None
    assert all(
        a["parentCheckpointId"] == b["checkpointId"] for a, b in zip(items, items[1:], strict=False)
    )
    assert any("invoke_gateway" in item["nextNodes"] for item in items)
    assert all("binding" not in json.loads(item["stateJson"]) for item in items)
    assert "claim_token" not in json.dumps(items)
    assert history_page(saver, "other-tenant", binding.run_id)["items"] == []
    assert history_page(saver, binding.tenant_code, binding.run_id + 1)["items"] == []
    return items


def test_actual_graph_history_paginates_without_invocation(tmp_path, binding, session):
    gateway = LedgerGateway(tmp_path / "ledger.db")
    with SqliteSaver.from_conn_string(str(tmp_path / "graph.db")) as saver:
        graph = GovernedAgentGraph(
            binding=binding,
            session=session,
            gateway=gateway,
            checkpointer=saver,
            artifact_digest="a" * 64,
        )
        graph.advance()
        calls = gateway.count(binding)
        assert_history(saver, binding)
        assert gateway.count(binding) == calls
        with pytest.raises(ValueError):
            history_page(saver, binding.tenant_code, binding.run_id, limit=10000)
        with pytest.raises(ValueError):
            history_page(saver, binding.tenant_code, binding.run_id, before="sql'")


def test_projection_omits_nested_credentials():
    assert safe_state(
        {
            "binding": {"subject_ref": "private"},
            "pending": {
                "kind": "TOOL",
                "session": {"claim_token": "secret"},
                "tool": {"tool_code": "knowledge_search", "api_key": "secret"},
            },
            "password": "secret",
        }
    ) == {"pending": {"kind": "TOOL", "tool": {"tool_code": "knowledge_search"}}}


def test_http_auth_failure_is_not_empty_history():
    calls = []

    def reader(*args):
        calls.append(args)
        raise RuntimeError("private database password")

    server = create_server(("127.0.0.1", 0), "t" * 32, reader)
    thread = threading.Thread(target=server.serve_forever, daemon=True)
    thread.start()
    url = f"http://127.0.0.1:{server.server_port}/checkpoints?tenant=one&runId=1"
    try:
        with pytest.raises(HTTPError) as denied:
            urlopen(url)
        assert denied.value.code == 401
        assert not calls
        with pytest.raises(HTTPError) as unavailable:
            urlopen(Request(url, headers={"Authorization": "Bearer " + "t" * 32}))
        assert unavailable.value.code == 503
        assert b"password" not in unavailable.value.read()
    finally:
        server.shutdown()
        server.server_close()


@pytest.mark.postgres
def test_postgres_history_reads_during_execution_lock(postgres_dsn, binding, session, tmp_path):
    gateway = LedgerGateway(tmp_path / "pg-ledger.db")
    with exclusive_postgres_checkpoint(postgres_dsn, binding.thread_id) as saver:
        GovernedAgentGraph(
            binding=binding,
            session=session,
            gateway=gateway,
            checkpointer=saver,
            artifact_digest="a" * 64,
        ).advance()
        items = assert_history(saver, binding)
        # The reader does not contend for the execution advisory lock.
        page = read_history(postgres_dsn, binding.tenant_code, binding.run_id, None, 50)
        assert page["items"] == items
