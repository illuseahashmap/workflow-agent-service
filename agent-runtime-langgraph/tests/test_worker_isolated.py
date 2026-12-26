"""Real spawn supervision tests; no provider credentials or network needed."""

import multiprocessing as mp
import os
import threading
import time
from pathlib import Path

import pytest
from fake_gateway import LedgerGateway
from langgraph.checkpoint.sqlite import SqliteSaver

from workflow_agent_runtime.contracts import RuntimeView
from workflow_agent_runtime.isolated import IsolatedGraphWorker
from workflow_agent_runtime.worker import GraphClaim, _FencedGateway, advance_claim


class Dispatch:
    def __init__(self, claim):
        self.pending = claim
        self.polls = 0
        self.renewals = 0
        self.accept = True
        self.completed = []
        self.deferred = []

    def claim_next(self):
        self.polls += 1
        result, self.pending = self.pending, None
        return result

    def renew(self, _claim):
        self.renewals += 1
        return self.accept

    def acknowledge(self, _claim, view):
        self.completed.append(view)
        return True

    def defer(self, _claim, view):
        self.deferred.append(view)
        return True


def _stuck(settings, _claim, progress):
    Path(settings.endpoint).touch()
    progress()
    time.sleep(60)


def _slice(settings, claim, progress):
    assert "GRAPH_WORKER_TOKEN" not in os.environ
    assert "GRAPH_HISTORY_TOKEN" not in os.environ
    return advance_claim(
        claim,
        gateway=LedgerGateway(Path(settings.endpoint)),
        checkpoint=lambda _: SqliteSaver.from_conn_string(settings.checkpoint_dsn),
        artifact_digest=settings.artifact_digest,
        slice_budget=settings.slice_budget,
        clock_ms=lambda: 1000,
        lost=threading.Event(),
        progress=progress,
    )


def _live(settings, claim, progress):
    progress()
    Path(settings.endpoint).touch()
    while not Path(settings.checkpoint_dsn).exists():
        time.sleep(0.05)
        progress()
    return RuntimeView(
        status="CANDIDATE_READY",
        thread_id=claim.binding.thread_id,
        checkpoint_id="checkpoint:ok",
        candidate_ref="candidate:ok",
        validation_ref="validation:ok",
    )


def _broken(_settings, _claim, _progress):
    raise RuntimeError("never-log-child-exception")


def _worker(tmp_path, binding, session, runner, **options):
    dispatch = Dispatch(GraphClaim(command_id="command-one", binding=binding, session=session))
    worker = IsolatedGraphWorker(
        slots=options.pop("slots", 1),
        dispatch=dispatch,
        endpoint=str(tmp_path / "ledger.db"),
        checkpoint_dsn=str(tmp_path / "checkpoint.db"),
        artifact_digest=binding.graph_artifact_digest,
        _runner=runner,
        **options,
    )
    return worker, dispatch


def _drive(worker, done):
    timeout = time.monotonic() + 15
    outcomes = []
    while not done() and time.monotonic() < timeout:
        outcomes.extend(worker.poll())
        time.sleep(0.01)
    assert done()
    return outcomes


def _active(worker):
    assert worker.poll() == []
    pid = worker.jobs[0].process.pid
    start = worker.jobs[0].progress_at
    _drive(worker, lambda: worker.jobs and worker.jobs[0].progress_at > start)
    return pid


def _gone(pid):
    return all(child.pid != pid for child in mp.active_children())


def test_refill_then_wake_on_process_exit_before_reusing_slot(
    tmp_path, binding, session, monkeypatch
):
    worker, dispatch = _worker(tmp_path, binding, session, _live, slots=2)
    stop = threading.Event()
    monkeypatch.setattr("workflow_agent_runtime.worker.POLL_INTERVAL", 15)
    try:
        worker.poll()
        with monkeypatch.context() as patch:
            patch.setattr(
                "workflow_agent_runtime.isolated.wait_for_activity",
                lambda *_: pytest.fail("free slot must be scanned immediately"),
            )
            worker.wait_for_poll(stop)
        assert dispatch.polls == 1
        worker.poll()  # The second claim found nothing. Now wait for actual exit.
        assert dispatch.polls == 2
        process = worker.jobs[0].process
        Path(worker.settings.checkpoint_dsn).touch()
        waiter = threading.Thread(target=worker.wait_for_poll, args=(stop,))
        waiter.start()
        waiter.join(timeout=10)
        assert not waiter.is_alive()
        assert process.exitcode == 0 and len(worker.jobs) == 1
        assert dispatch.polls == 2 and not dispatch.completed
        assert worker.poll() == ["CANDIDATE_READY"]
        assert dispatch.renewals == 1 and len(dispatch.completed) == 1
        assert not worker.jobs
    finally:
        stop.set()
        worker.close()


def test_heartbeat_cannot_fake_progress_and_slot_is_reused_only_after_exit(
    tmp_path, binding, session, monkeypatch
):
    monkeypatch.setenv("GRAPH_WORKER_TOKEN", "dispatch-only")
    monkeypatch.setenv("GRAPH_HISTORY_TOKEN", "history-only")
    worker, dispatch = _worker(tmp_path, binding, session, _stuck, renew_interval_seconds=0.02)
    try:
        pid = _active(worker)
        previous = dispatch.renewals
        worker.stall = 0.40  # don't include interpreter startup in the short test timeout
        claim = worker.jobs[0].claim
        assert _drive(worker, lambda: not worker.jobs) == ["STALL_TIMEOUT"]
        assert dispatch.renewals > previous and _gone(pid)
        assert not dispatch.completed and not dispatch.deferred
        worker.runner = _slice
        worker.stall = 30
        Path(worker.settings.endpoint).unlink()
        dispatch.pending = claim
        worker.poll()
        assert _drive(worker, lambda: not worker.jobs) == ["CANDIDATE_READY"]
        assert len(dispatch.completed) == 1
        assert os.environ["GRAPH_WORKER_TOKEN"] == "dispatch-only"
    finally:
        worker.close()


@pytest.mark.parametrize("batch", [True, False])
def test_rejected_renewal_fences_and_reaps_running_process(tmp_path, binding, session, batch):
    worker, dispatch = _worker(tmp_path, binding, session, _stuck, renew_interval_seconds=0.02)
    if batch:
        dispatch.renew_batch = lambda claims: [dispatch.renew(c) for c in claims]
    try:
        pid = _active(worker)
        assert dispatch.polls == 1
        dispatch.accept = False
        before = dispatch.renewals
        assert _drive(worker, lambda: not worker.jobs) == ["LEASE_LOST"]
        assert _gone(pid) and dispatch.renewals == before + 1
        assert not dispatch.completed and not dispatch.deferred
    finally:
        worker.close()


def test_progress_never_extends_absolute_deadline(tmp_path, binding, session):
    now = 1000
    worker, dispatch = _worker(tmp_path, binding, session, _live, clock_ms=lambda: now)
    try:
        pid = _active(worker)
        worker.stall = 0.4
        end = time.monotonic() + 0.75
        assert _drive(worker, lambda: time.monotonic() >= end) == []
        assert not _gone(pid)
        now = binding.deadline_epoch_ms
        assert _drive(worker, lambda: not worker.jobs) == ["RUN_DEADLINE"]
        assert _gone(pid)
        assert not dispatch.completed and not dispatch.deferred
    finally:
        worker.close()


def test_exit_is_not_permission_to_acknowledge(tmp_path, binding, session):
    worker, dispatch = _worker(tmp_path, binding, session, _live)
    try:
        Path(worker.settings.checkpoint_dsn).touch()
        worker.poll()
        process = worker.jobs[0].process
        process.join(timeout=15)
        assert process.exitcode == 0 and not dispatch.completed
        dispatch.accept = False
        assert worker.poll() == ["LEASE_LOST"]
        assert not dispatch.completed and not dispatch.deferred
    finally:
        worker.close()


def test_sanitized_process_failure(tmp_path, binding, session, capfd):
    worker, dispatch = _worker(tmp_path, binding, session, _broken)
    try:
        worker.poll()
        assert _drive(worker, lambda: not worker.jobs) == ["RECOVERY_REQUIRED"]
        assert "never-log-child-exception" not in "".join(capfd.readouterr())
        assert not dispatch.completed and not dispatch.deferred
    finally:
        worker.close()


def test_close_reaps_without_handoff(tmp_path, binding, session):
    worker, dispatch = _worker(tmp_path, binding, session, _stuck)
    try:
        pid = _active(worker)
    finally:
        worker.close()
    assert _gone(pid) and not worker.jobs
    assert not dispatch.completed and not dispatch.deferred
    assert worker.poll() == []


def test_authorization_checks_do_not_count_as_progress():
    class Gateway:
        def authorize(self, *_):
            pass

        def invoke(self, *_):
            return "reply"

    progress = []
    gateway = _FencedGateway(Gateway(), threading.Event(), lambda: progress.append(1))
    gateway.authorize(None, None)
    assert not progress
    assert gateway.invoke(None, None, None) == "reply"
    assert progress == [1]


@pytest.mark.parametrize("stall", [0, -1, float("nan"), float("inf")])
def test_invalid_stall_rejected(tmp_path, binding, session, stall):
    with pytest.raises(ValueError):
        _worker(tmp_path, binding, session, _slice, stall_seconds=stall)


def test_kill_denied_keeps_slot_and_close_is_bounded(tmp_path, binding, session, monkeypatch):
    def deny_kill():
        raise PermissionError("simulated denied kill")

    worker, dispatch = _worker(tmp_path, binding, session, _stuck)
    try:
        pid = _active(worker)
        with monkeypatch.context() as patch:
            patch.setattr(worker.jobs[0].process, "kill", deny_kill)
            worker.stall = 0.001
            time.sleep(0.005)
            previous = dispatch.renewals
            assert worker.poll() == []
            assert worker.jobs[0].abort == "STALL_TIMEOUT"
            assert dispatch.polls == 1 and previous == dispatch.renewals
            with pytest.raises(TimeoutError, match="GRAPH_WORKER_SHUTDOWN_INCOMPLETE"):
                worker.close(timeout_seconds=0.05)
            assert worker.jobs and not _gone(pid)
            assert not dispatch.completed and not dispatch.deferred
    finally:
        worker.close()
    assert _gone(pid)
