"""Production dispatch pacing without a network, provider or database."""

import threading
from concurrent.futures import Future
from unittest.mock import Mock

import pytest

from workflow_agent_runtime import worker as runtime
from workflow_agent_runtime.__main__ import _serve
from workflow_agent_runtime.isolated import IsolatedGraphWorker
from workflow_agent_runtime.worker import BoundedGraphWorker, GraphClaim


class StopOnBackoff(threading.Event):
    """End at the first idle/error delay, without actually sleeping."""

    def __init__(self):
        super().__init__()
        self.delays = []

    def wait(self, timeout=None):
        self.delays.append(timeout)
        self.set()
        return True


def _threads(slots=1):
    return BoundedGraphWorker(
        slots=slots, dispatch=Mock(), artifact_digest="a" * 64, gateway=Mock(), checkpoint=Mock()
    )


@pytest.fixture(params=["thread", "process"])
def worker(request):
    if request.param == "thread":
        instance = _threads(4)
    else:
        instance = IsolatedGraphWorker(
            slots=4,
            dispatch=Mock(),
            artifact_digest="a" * 64,
            endpoint="unused",
            checkpoint_dsn="unused",
        )
    try:
        yield instance
    finally:
        instance.close()


@pytest.mark.parametrize("reply", [None, OSError("do not log this")])
def test_empty_or_failed_dispatch_backs_off_once(worker, reply, caplog):
    worker.dispatch.claim_next.side_effect = [reply]
    stop = StopOnBackoff()
    _serve(worker, stop)
    assert stop.delays == [0.5]
    worker.dispatch.claim_next.assert_called_once()
    assert "do not log this" not in caplog.text


def test_shutdown_during_claim_does_not_start_new_work(worker, binding, session):
    stop = threading.Event()

    def shutdown():
        stop.set()
        return GraphClaim(command_id="late", binding=binding, session=session)

    worker.dispatch.claim_next.side_effect = shutdown
    _serve(worker, stop)
    assert not worker.jobs
    worker.dispatch.claim_next.assert_called_once()


def test_refill_checks_renewals_between_claims_then_backs_off_on_empty(binding, session):
    events = []
    stop = StopOnBackoff()
    worker = _threads(4)

    def claim_next():
        events.append("claim")
        if events.count("claim") == 4:
            return None
        return GraphClaim(command_id=str(len(events)), binding=binding, session=session)

    def renew(claims):
        events.append("renew")
        return [True] * len(claims)

    worker.dispatch.claim_next.side_effect = claim_next
    worker.dispatch.renew_batch.side_effect = renew
    worker.executor.submit = Mock(side_effect=lambda *_: Future())
    try:
        for expected in range(1, 4):
            worker.poll()
            assert worker.dispatch.claim_next.call_count == len(worker.jobs) == expected
            worker.wait_for_poll(stop)
            assert not stop.delays
            # Simulate a slow claim which made an existing renewal due.
            future = next(iter(worker.jobs))
            claim, lost, at = worker.jobs[future]
            worker.jobs[future] = (claim, lost, at - 30)
        assert events == ["claim", "renew", "claim", "renew", "claim"]
        for future in worker.jobs:
            future.set_result("CANDIDATE_READY")
        _serve(worker, stop)
        assert not worker.jobs and worker.dispatch.claim_next.call_count == 4
        assert stop.delays == [0.5]
    finally:
        worker.close()


def test_single_slot_reaps_each_fast_completion_and_observes_shutdown(binding, session):
    stop = StopOnBackoff()
    worker = _threads()

    def next_claim():
        assert not worker.jobs
        return GraphClaim(
            command_id=str(worker.dispatch.claim_next.call_count), binding=binding, session=session
        )

    def immediate(*_):
        if worker.dispatch.claim_next.call_count == 32:
            stop.set()
        future = Future()
        future.set_result("CANDIDATE_READY")
        return future

    worker.dispatch.claim_next.side_effect = next_claim
    worker.executor.submit = Mock(side_effect=immediate)
    try:
        _serve(worker, stop)
        assert worker.dispatch.claim_next.call_count == 32
        assert not stop.delays
    finally:
        worker.close()


def test_completed_thread_wakes_waiter_without_polling_java(binding, session, monkeypatch):
    monkeypatch.setattr(runtime, "POLL_INTERVAL", 10)
    worker = _threads()
    worker.dispatch.claim_next.return_value = GraphClaim(
        command_id="one", binding=binding, session=session
    )
    stop, waiting, release = threading.Event(), threading.Event(), threading.Event()
    original_wait = runtime.wait

    def observe(*args, **kwargs):
        waiting.set()
        return original_wait(*args, **kwargs)

    monkeypatch.setattr(runtime, "wait", observe)
    worker._execute = lambda *_: release.wait(10) and "CANDIDATE_READY"
    waiter = threading.Thread(target=worker.wait_for_poll, args=(stop,))
    try:
        worker.poll()
        waiter.start()
        assert waiting.wait(2)
        assert waiter.is_alive()
        release.set()
        waiter.join(timeout=2)
        assert not waiter.is_alive()
        worker.dispatch.claim_next.assert_called_once()
    finally:
        release.set()
        stop.set()
        worker.close()
