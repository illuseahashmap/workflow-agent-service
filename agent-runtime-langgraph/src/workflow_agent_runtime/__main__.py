"""Opt-in authenticated Worker. Checkpoint schema must be migrated separately."""

import logging
import os
import signal
import threading
import uuid

from .history import start_history_server
from .http_dispatch import HttpDispatchClient
from .http_gateway import HttpGovernedGateway
from .postgres import exclusive_postgres_checkpoint
from .worker import POLL_INTERVAL, BoundedGraphWorker


def _serve(worker, stop: threading.Event) -> None:
    while not stop.is_set() and not worker.closed:
        try:
            for outcome in worker.poll(stop=stop):
                logging.info("graph slice outcome: %s", outcome)
            worker.wait_for_poll(stop)
        except Exception:
            # Do not log server payloads, credentials, DSNs or business context.
            logging.warning("graph dispatch unavailable; durable lease recovery retained")
            stop.wait(POLL_INTERVAL)


def main():
    stop = threading.Event()
    for signum in (signal.SIGINT, signal.SIGTERM):
        signal.signal(signum, lambda *_: stop.set())
    endpoint = os.environ["GRAPH_GATEWAY_URL"]
    digest = os.environ["GRAPH_ARTIFACT_DIGEST"]
    if os.environ.get("GRAPH_MEMORY_MANIFEST"):
        from pathlib import Path

        from .artifact import verify

        verify(Path(os.environ["GRAPH_MEMORY_MANIFEST"]), digest)
    dsn = os.environ["WORKFLOW_LANGGRAPH_CHECKPOINT_DSN"]
    loopback = os.environ.get("GRAPH_LOOPBACK_HTTP") == "true"
    dispatch = HttpDispatchClient(
        endpoint,
        worker_token=os.environ["GRAPH_WORKER_TOKEN"],
        worker_id=os.environ.get("GRAPH_WORKER_ID", str(uuid.uuid4())),
        artifact_digest=digest,
        allow_loopback_http=loopback,
    )
    slots = int(os.environ.get("GRAPH_WORKER_SLOTS", "4"))
    isolated = os.environ.get("GRAPH_WORKER_ISOLATED", "false").lower()
    if isolated not in {"true", "false"}:
        raise ValueError("invalid GRAPH_WORKER_ISOLATED configuration")
    if isolated == "true":
        from .isolated import IsolatedGraphWorker

        try:
            stall_seconds = float(os.environ.get("GRAPH_WORKER_STALL_SECONDS", "120"))
        except ValueError:
            raise ValueError("invalid GRAPH_WORKER_STALL_SECONDS configuration") from None
        worker = IsolatedGraphWorker(
            slots=slots,
            dispatch=dispatch,
            endpoint=endpoint,
            checkpoint_dsn=dsn,
            artifact_digest=digest,
            allow_loopback_http=loopback,
            stall_seconds=stall_seconds,
        )
    else:
        worker = BoundedGraphWorker(
            slots=slots,
            dispatch=dispatch,
            gateway=HttpGovernedGateway(endpoint, allow_loopback_http=loopback),
            checkpoint=lambda binding: exclusive_postgres_checkpoint(dsn, binding.thread_id),
            artifact_digest=digest,
        )
    history = start_history_server()
    try:
        _serve(worker, stop)
    finally:
        if history:
            history.shutdown()
            history.server_close()
        try:
            worker.close()
        except TimeoutError:
            # Avoid multiprocessing's unbounded atexit joins after a failed OS kill.
            # The isolated child also watches its parent and exits if orphaned.
            logging.error("graph worker shutdown incomplete; lease recovery retained")
            os._exit(1)


if __name__ == "__main__":
    main()
