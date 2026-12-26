import json
import os
import secrets
import subprocess
import sys

import psycopg
import pytest
from fake_gateway import LedgerGateway

from workflow_agent_runtime.contracts import RuntimeBusy, fingerprint
from workflow_agent_runtime.graph import GovernedAgentGraph
from workflow_agent_runtime.postgres import exclusive_postgres_checkpoint

pytestmark = pytest.mark.postgres


@pytest.fixture
def pg_binding(binding):
    # The checkpoint database outlives tmp_path and its fake ledger. Share a Run between
    # crash and replay within one case, never across independent pytest invocations.
    return binding.model_copy(update={"run_id": secrets.randbelow(2**52) + 1})


def test_exclusive_session_and_connection_loss(postgres_dsn, pg_binding):
    binding = pg_binding
    with exclusive_postgres_checkpoint(postgres_dsn, binding.thread_id) as old:
        with pytest.raises(RuntimeBusy):
            with exclusive_postgres_checkpoint(postgres_dsn, binding.thread_id):
                pytest.fail("same thread acquired twice")
        with exclusive_postgres_checkpoint(
            postgres_dsn, fingerprint(["another-thread", binding.run_id])
        ):
            pass  # no global serialization
        pid = old.conn.info.backend_pid
        with psycopg.connect(postgres_dsn, autocommit=True) as admin:
            assert admin.execute("SELECT pg_terminate_backend(%s, 5000)", (pid,)).fetchone()[0]
        with exclusive_postgres_checkpoint(postgres_dsn, binding.thread_id) as successor:
            assert successor.conn.info.backend_pid != pid
            with pytest.raises(psycopg.Error):
                old.put_writes(
                    {
                        "configurable": {
                            "thread_id": binding.thread_id,
                            "checkpoint_ns": "",
                            "checkpoint_id": "stale",
                        }
                    },
                    [("late", "must-not-persist")],
                    "old-worker",
                )
            assert (
                successor.conn.execute(
                    "SELECT count(*) AS n FROM checkpoint_writes WHERE thread_id = %s "
                    "AND task_id = 'old-worker'",
                    (binding.thread_id,),
                ).fetchone()["n"]
                == 0
            )


def test_wait_releases_postgres_ownership(postgres_dsn, tmp_path, pg_binding, session):
    current = pg_binding
    gateway = LedgerGateway(tmp_path / "ledger.db")
    gateway.defer = 1
    with exclusive_postgres_checkpoint(postgres_dsn, current.thread_id) as saver:
        graph = GovernedAgentGraph(
            binding=current,
            session=session,
            gateway=gateway,
            checkpointer=saver,
            artifact_digest="a" * 64,
        )
        assert graph.advance().status == "WAITING"
    with exclusive_postgres_checkpoint(postgres_dsn, current.thread_id) as saver:
        assert saver.get_tuple({"configurable": {"thread_id": current.thread_id}}) is not None


WORKER = """
import os
from fake_gateway import LedgerGateway
from workflow_agent_runtime.contracts import RunBinding, ExecutionSession
from workflow_agent_runtime.graph import GovernedAgentGraph
from workflow_agent_runtime.postgres import exclusive_postgres_checkpoint
binding = RunBinding.model_validate_json(os.environ['TEST_BINDING'])
gateway = LedgerGateway(os.environ['TEST_LEDGER'],
    crash=os.environ.get('TEST_CRASH'), hard_exit=True)
with exclusive_postgres_checkpoint(os.environ['TEST_DSN'], binding.thread_id) as saver:
    result = GovernedAgentGraph(binding=binding,
        session=ExecutionSession(generation=1, claim_token='process-test'),
        gateway=gateway, checkpointer=saver, artifact_digest='a'*64).advance()
    print(result.model_dump_json())
"""


@pytest.mark.parametrize("crash", ["tool:1", "model:2", "validate:1", "none"])
def test_process_exit_and_recovery(postgres_dsn, tmp_path, pg_binding, crash):
    current = pg_binding
    ledger = tmp_path / "ledger.db"
    env = {
        **os.environ,
        "TEST_DSN": postgres_dsn,
        "TEST_BINDING": current.model_dump_json(),
        "TEST_LEDGER": str(ledger),
        "TEST_CRASH": crash,
        "PYTHONPATH": "tests",
    }
    options = {"creationflags": subprocess.CREATE_NO_WINDOW} if os.name == "nt" else {}

    def run():
        return subprocess.run(
            [sys.executable, "-c", WORKER],
            env=env,
            capture_output=True,
            text=True,
            timeout=30,
            **options,
        )

    first = run()
    assert first.returncode == (0 if crash == "none" else 91), first.stderr
    # A new OS process uses a fresh saver and gateway; no Python heap survives.
    env.pop("TEST_CRASH")
    second = run()
    assert second.returncode == 0, second.stderr
    result = json.loads(second.stdout)
    assert result["status"] == "CANDIDATE_READY"
    assert result["candidate_ref"] == f"candidate:{current.run_id}"
    assert LedgerGateway(ledger).count(current) == 5
