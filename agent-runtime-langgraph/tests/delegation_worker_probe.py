"""Offline, single-slot Java/Worker handoff fixture with real PostgreSQL checkpoints."""

import os
import threading
import time

from workflow_agent_runtime.http_dispatch import HttpDispatchClient
from workflow_agent_runtime.http_gateway import HttpGovernedGateway
from workflow_agent_runtime.postgres import (
    exclusive_postgres_checkpoint,
    initialize_checkpoint_store,
)
from workflow_agent_runtime.worker import BoundedGraphWorker

url = os.environ["DELEGATION_URL"]
dsn = os.environ["WORKFLOW_LANGGRAPH_CHECKPOINT_DSN"]
root = int(os.environ["DELEGATION_ROOT"])
count = int(os.environ["DELEGATION_COUNT"])
artifact = "b" * 64
initialize_checkpoint_store(dsn)
dispatch = HttpDispatchClient(
    url,
    worker_token=os.environ["DELEGATION_TOKEN"],
    worker_id="delegation-worker",
    artifact_digest=artifact,
    allow_loopback_http=True,
)
worker = BoundedGraphWorker(
    slots=1,
    dispatch=dispatch,
    gateway=HttpGovernedGateway(url, allow_loopback_http=True),
    checkpoint=lambda binding: exclusive_postgres_checkpoint(dsn, binding.thread_id),
    artifact_digest=artifact,
)


def claim_run(run_id, generation):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        claim = dispatch.claim_next()
        if claim is not None:
            assert claim.binding.run_id == run_id
            assert claim.session.generation == generation
            assert (claim.resume is not None) == (generation > 1)
            if claim.resume:
                assert claim.resume.wait_id.startswith("child:")
            assert dispatch.claim_next() is None
            return claim
        time.sleep(0.1)
    raise AssertionError(f"Run {run_id} did not acquire the single slot")


try:
    for index in range(1, count + 1):
        parent = claim_run(root, index)
        assert worker._execute(parent, threading.Event()) == "WAITING"
        child = claim_run(root + index, 1)
        assert child.binding.agent_version_id == index + 11
        assert child.binding.thread_id != parent.binding.thread_id
        # A waiting parent holds neither a graph lease nor a checkpoint connection.
        with exclusive_postgres_checkpoint(dsn, parent.binding.thread_id):
            assert worker._execute(child, threading.Event()) == "CANDIDATE_READY"
    resumed = claim_run(root, count + 1)
    assert worker._execute(resumed, threading.Event()) == "CANDIDATE_READY"
    assert dispatch.claim_next() is None
finally:
    worker.close()
