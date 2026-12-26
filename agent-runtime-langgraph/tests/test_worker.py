import threading
import time
from contextlib import contextmanager

import pytest
from fake_gateway import LedgerGateway
from langgraph.checkpoint.sqlite import SqliteSaver

from workflow_agent_runtime.contracts import (
    Deferred,
    ResumeSignal,
    RuntimeContractError,
    SliceBudget,
)
from workflow_agent_runtime.worker import (
    BoundedGraphWorker,
    GraphClaim,
    _FencedGateway,
    renew_claims,
)


class Dispatch:
    def __init__(self, claim):
        self.ready = claim
        self.calls = 0
        self.renewals = 0
        self.deferred = []
        self.completed = []
        self.connection_open = False
        self.renew_ok = True
        self.renewed = threading.Event()
        self.drop_defer = False

    def claim_next(self):
        self.calls += 1
        claim, self.ready = self.ready, None
        return claim

    def renew(self, claim):
        self.renewals += 1
        self.renewed.set()
        return self.renew_ok

    def defer(self, claim, view):
        assert not self.connection_open
        self.deferred.append(view)
        self.ready = claim.model_copy(
            update={
                "resume": ResumeSignal(checkpoint_id=view.checkpoint_id, wait_id=view.wait.wait_id)
            }
        )
        if self.drop_defer:
            self.drop_defer = False
            self.ready = claim  # simulate expired old delivery after a lost defer
            raise OSError("lost ACK")
        return True

    def acknowledge(self, claim, view):
        assert not self.connection_open
        self.completed.append(view)
        return True


def make_worker(tmp_path, binding, session, gateway, *, budget=1):
    dispatch = Dispatch(GraphClaim(command_id="command-one", binding=binding, session=session))

    @contextmanager
    def checkpoint(_binding):
        dispatch.connection_open = True
        try:
            with SqliteSaver.from_conn_string(str(tmp_path / "checkpoints.db")) as saver:
                yield saver
        finally:
            dispatch.connection_open = False

    worker = BoundedGraphWorker(
        slots=1,
        dispatch=dispatch,
        gateway=gateway,
        checkpoint=checkpoint,
        artifact_digest="a" * 64,
        slice_budget=SliceBudget(max_invocations=budget),
        clock_ms=lambda: 1000,
        renew_interval_seconds=0.001,
    )
    return worker, dispatch


def drive(worker, done):
    outcomes = []
    stop = time.monotonic() + 5
    while not done() and time.monotonic() < stop:
        outcomes.extend(worker.poll())
        time.sleep(0.002)
    assert done()
    return outcomes


def test_worker_releases_connection_before_handoff_and_resumes_slices(tmp_path, binding, session):
    gateway = LedgerGateway(tmp_path / "ledger.db")
    worker, dispatch = make_worker(tmp_path, binding, session, gateway)
    try:
        drive(worker, lambda: bool(dispatch.completed))
        assert len(dispatch.deferred) == 4
        assert gateway.count(binding) == 5
        assert dispatch.completed[0].status == "CANDIDATE_READY"
    finally:
        worker.close()


def test_worker_recovers_latest_wait_after_lost_defer_ack(tmp_path, binding, session):
    gateway = LedgerGateway(tmp_path / "ledger.db")
    worker, dispatch = make_worker(tmp_path, binding, session, gateway)
    dispatch.drop_defer = True
    try:
        outcomes = drive(worker, lambda: bool(dispatch.completed))
        assert "RECOVERY_REQUIRED" in outcomes
        assert gateway.count(binding) == 5
        assert len(dispatch.deferred) == 4
    finally:
        worker.close()


def test_child_wait_recovers_crash_before_interrupt_and_replays_same_intent(
    tmp_path, binding, session, monkeypatch
):
    binding = binding.model_copy(update={"state_schema_version": 2})
    attempts = []

    class ChildGateway(LedgerGateway):
        def invoke(self, binding, session, request):
            if request.kind == "TOOL" and request.tool.tool_code == "delegate_agent":
                attempts.append(request)
                if len(attempts) == 1:
                    return Deferred(wait_id="child:one", reason="RETRY", not_before_epoch_ms=999)
            receipt = super().invoke(binding, session, request)
            if receipt.decision and receipt.decision.tools:
                tool = receipt.decision.tools[0].model_copy(update={"tool_code": "delegate_agent"})
                decision = receipt.decision.model_copy(update={"tools": (tool,)})
                return receipt.model_copy(update={"decision": decision})
            return receipt

    def crash_before_interrupt(_wait):
        raise OSError("crash before interrupt")

    gateway = ChildGateway(tmp_path / "ledger.db")
    worker, dispatch = make_worker(tmp_path, binding, session, gateway, budget=16)
    claim = dispatch.claim_next()
    try:
        with monkeypatch.context() as patch:
            patch.setattr("workflow_agent_runtime.graph.interrupt", crash_before_interrupt)
            with pytest.raises(OSError, match="crash before interrupt"):
                worker._execute(claim, threading.Event())
        assert not dispatch.deferred
        assert gateway.count(binding) == 1
        assert worker._execute(claim, threading.Event()) == "WAITING"
        assert dispatch.deferred[0].wait.wait_id == "child:one"
        assert len(attempts) == 1
        assert worker._execute(dispatch.claim_next(), threading.Event()) == "CANDIDATE_READY"
        assert len(attempts) == 2 and attempts[0] == attempts[1]
        assert gateway.count(binding) == 4
    finally:
        worker.close()


@pytest.mark.parametrize("batch", [False, True])
def test_inflight_rpc_keeps_slot_and_lost_lease_stops_subsequent_calls(
    tmp_path, binding, session, batch
):
    entered, release = threading.Event(), threading.Event()

    class SlowGateway(LedgerGateway):
        def invoke(self, binding, session, request):
            entered.set()
            assert release.wait(5)
            return super().invoke(binding, session, request)

    gateway = SlowGateway(tmp_path / "ledger.db")
    worker, dispatch = make_worker(tmp_path, binding, session, gateway, budget=16)
    dispatch.renew_ok = False
    if batch:

        def rejected_batch(claims):
            dispatch.renewals += 1
            dispatch.renewed.set()
            return [False] * len(claims)

        dispatch.renew_batch = rejected_batch
    try:
        worker.poll()
        assert entered.wait(5)
        initial_claims = dispatch.calls
        drive(worker, lambda: dispatch.renewed.is_set())
        for _ in range(10):
            time.sleep(0.003)
            worker.poll()
        assert dispatch.renewals == 1
        assert dispatch.calls == initial_claims  # no queued claims while HTTP is blocked
        assert len(worker.jobs) == 1
        release.set()
        drive(worker, lambda: all(f.done() for f in worker.jobs))
        assert gateway.count(binding) == 1
        assert not dispatch.completed and not dispatch.deferred
    finally:
        release.set()
        worker.close()


def test_stopped_worker_releases_session_without_ack_or_defer(tmp_path, binding, session):
    from workflow_agent_runtime.contracts import RuntimeStopped

    class StopGateway:
        def authorize(self, binding, session):
            raise RuntimeStopped("RUN_STOPPED")

        def invoke(self, *args):
            raise AssertionError("stopped worker cannot call")

    binding = binding.model_copy(update={"state_schema_version": 2})
    worker, dispatch = make_worker(tmp_path, binding, session, StopGateway())
    try:
        worker.poll()
        drive(worker, lambda: not worker.jobs)
        assert not dispatch.connection_open
        assert not dispatch.completed
        assert not dispatch.deferred
    finally:
        worker.close()


def test_lease_loss_during_authorization_prevents_invoke():
    lost = threading.Event()

    class Gateway:
        def authorize(self, *_):
            lost.set()

        def invoke(self, *_):
            pytest.fail("must not invoke after losing the lease")

    with pytest.raises(RuntimeContractError, match="GRAPH_LEASE_LOST"):
        _FencedGateway(Gateway(), lost).invoke(None, None, None)


def test_single_renewal_publishes_failure_before_next_rpc_and_bad_batch_never_falls_back():
    dispatch = Dispatch(None)
    dispatch.renew_ok = False
    results = renew_claims(dispatch, [None, None])
    assert not next(results)
    assert dispatch.renewals == 1
    assert list(results) == [False]
    dispatch.renew_batch = lambda _: [True, "false"]
    assert list(renew_claims(dispatch, [None, None])) == [False, False]
    assert dispatch.renewals == 2


def test_thread_worker_never_renews_past_run_deadline(tmp_path, binding, session):
    entered, release = threading.Event(), threading.Event()

    class SlowGateway(LedgerGateway):
        def invoke(self, binding, session, request):
            entered.set()
            assert release.wait(5)
            return super().invoke(binding, session, request)

    gateway = SlowGateway(tmp_path / "ledger.db")
    worker, dispatch = make_worker(tmp_path, binding, session, gateway)
    try:
        worker.poll()
        assert entered.wait(5)
        worker.clock_ms = lambda: binding.deadline_epoch_ms
        time.sleep(0.01)
        worker.poll()
        assert dispatch.renewals == 0
        assert len(worker.jobs) == 1
        release.set()
        drive(worker, lambda: not worker.jobs)
        assert not dispatch.deferred and not dispatch.completed
    finally:
        release.set()
        worker.close()


def test_thread_worker_rejects_stale_claim_before_checkpoint(tmp_path, binding, session):
    worker, dispatch = make_worker(tmp_path, binding, session, None)
    try:
        current = dispatch.ready
        dispatch.ready = current.model_copy(update={"lease_expires_epoch_ms": 1000})
        assert worker.poll() == ["LEASE_LOST"]
        worker.clock_ms = lambda: binding.deadline_epoch_ms
        dispatch.ready = current
        assert worker.poll() == ["RUN_DEADLINE"]
        assert not worker.jobs and not dispatch.connection_open
    finally:
        worker.close()
