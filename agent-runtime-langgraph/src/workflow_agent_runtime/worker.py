"""Bounded whole-graph worker, with no node queue and no implicit retry loop.

Deployment supplies an authenticated dispatch client with bounded RPC deadlines.
An in-flight synchronous call occupies one slot and one checkpoint connection;
threads are deliberately bounded rather than described as asynchronous I/O.
"""

import threading
import time
from collections.abc import Callable, Iterator
from concurrent.futures import FIRST_COMPLETED, Future, ThreadPoolExecutor, wait
from contextlib import AbstractContextManager
from typing import Protocol

from langgraph.checkpoint.base import BaseCheckpointSaver
from pydantic import Field

from .contracts import (
    Contract,
    ExecutionSession,
    GovernedGateway,
    ResumeSignal,
    RunBinding,
    RuntimeContractError,
    RuntimeView,
    SliceBudget,
)
from .graph import GovernedAgentGraph

POLL_INTERVAL = 0.5


def wait_for_activity(stop: threading.Event, completed: Callable[[float], bool] | None) -> None:
    """Sleep until a slot finishes or the next dispatch scan. Never poll Java here."""
    if completed is None:
        stop.wait(POLL_INTERVAL)
        return
    # Futures and process sentinels cannot wait on a threading.Event at the same time.
    # Bound shutdown latency without adding a supervisor thread or extra claim RPCs.
    deadline = time.monotonic() + POLL_INTERVAL
    while not stop.is_set():
        remaining = deadline - time.monotonic()
        if remaining <= 0 or completed(min(remaining, 0.05)):
            return


class GraphClaim(Contract):
    command_id: str
    binding: RunBinding
    session: ExecutionSession = Field(repr=False)
    resume: ResumeSignal | None = None
    lease_expires_epoch_ms: int = Field(default=0, ge=0)


class DispatchClient(Protocol):
    """Trusted whole-graph protocol. Implementations must bound every RPC duration."""

    def claim_next(self) -> GraphClaim | None: ...
    def renew(self, claim: GraphClaim) -> bool: ...
    def defer(self, claim: GraphClaim, view: RuntimeView) -> bool: ...
    def acknowledge(self, claim: GraphClaim, view: RuntimeView) -> bool: ...


class _FencedGateway:
    def __init__(
        self,
        delegate: GovernedGateway,
        lost: threading.Event,
        progress: Callable[[], None] | None = None,
    ):
        self.progress = progress
        self.delegate, self.lost = delegate, lost

    def authorize(self, binding, session):
        if self.lost.is_set():
            raise RuntimeContractError("GRAPH_LEASE_LOST")
        self.delegate.authorize(binding, session)
        if self.lost.is_set():  # loss while the authorization RPC was in flight
            raise RuntimeContractError("GRAPH_LEASE_LOST")

    def invoke(self, binding, session, request):
        self.authorize(binding, session)
        result = self.delegate.invoke(binding, session, request)
        self.authorize(binding, session)
        if self.progress:
            self.progress()
        return result


def renew_claims(dispatch: DispatchClient, claims: list[GraphClaim]) -> Iterator[bool]:
    """Fail closed on malformed or unavailable renewals. Never retry an ambiguous batch."""
    if not claims:
        return
    if hasattr(dispatch, "renew_batch"):
        try:
            accepted = list(dispatch.renew_batch(claims))
            if len(accepted) != len(claims) or any(type(ok) is not bool for ok in accepted):
                raise RuntimeContractError("INVALID_RENEWAL_BATCH")
        except Exception:
            accepted = [False] * len(claims)
        yield from accepted
        return
    for claim in claims:
        try:
            ok = dispatch.renew(claim) is True
        except Exception:
            ok = False
        # Fence a rejected claim before blocking on the next independent RPC.
        yield ok


class BoundedGraphWorker:
    """poll is serialized; at most slots futures, sessions, and DB connections.

    Caller must poll more frequently than lease expiry. Renewal failure fences
    new calls locally; it never cancels/reclaims an existing remote request.
    Failed handoff is recovered via the durable command and latest checkpoint.
    """

    def __init__(
        self,
        *,
        slots: int,
        dispatch: DispatchClient,
        gateway: GovernedGateway,
        checkpoint: Callable[[RunBinding], AbstractContextManager[BaseCheckpointSaver]],
        artifact_digest: str,
        slice_budget: SliceBudget | None = None,
        renew_interval_seconds: float = 10,
        clock_ms: Callable[[], int] = lambda: time.time_ns() // 1_000_000,
    ):
        if not 1 <= slots <= 32 or not 0 < renew_interval_seconds <= 30:
            raise ValueError("invalid bounded worker configuration")
        self.slots, self.dispatch, self.gateway = slots, dispatch, gateway
        self.checkpoint, self.artifact_digest = checkpoint, artifact_digest
        self.slice_budget, self.clock_ms = slice_budget or SliceBudget(), clock_ms
        self.renew_interval = renew_interval_seconds
        self.executor = ThreadPoolExecutor(max_workers=slots, thread_name_prefix="graph-slice")
        self.jobs: dict[Future, tuple[GraphClaim, threading.Event, float]] = {}
        self.lock = threading.Lock()
        self.closed = False
        self._refill = False

    def poll(self, *, stop: threading.Event | None = None) -> list[str]:
        """One bounded scan. Return sanitized outcomes, never tokens or raw exceptions."""
        outcomes = []
        with self.lock:
            self._refill = False
            if self.closed:
                return outcomes
            now = self.clock_ms()
            for claim, lost, _ in self.jobs.values():
                if now >= claim.binding.deadline_epoch_ms:
                    lost.set()
            due = [
                (f, item)
                for f, item in self.jobs.items()
                if not item[1].is_set()
                and not f.done()
                and time.monotonic() - item[2] >= self.renew_interval
            ]
            renewed = renew_claims(self.dispatch, [item[0] for _, item in due])
            for (future, (claim, lost, _)), accepted in zip(due, renewed, strict=True):
                if not accepted:
                    lost.set()
                self.jobs[future] = (claim, lost, time.monotonic())
            for future in list(self.jobs):
                if future.done():
                    del self.jobs[future]
                    try:
                        outcomes.append(future.result())
                    except Exception:
                        outcomes.append("RECOVERY_REQUIRED")
            # At most one bounded claim RPC per poll; filling a large pool cannot starve renewal.
            if len(self.jobs) < self.slots and not (stop and stop.is_set()):
                claim = self.dispatch.claim_next()
                if claim is None or (stop and stop.is_set()):
                    return outcomes
                if self.clock_ms() >= claim.binding.deadline_epoch_ms:
                    outcomes.append("RUN_DEADLINE")
                    return outcomes
                if claim.lease_expires_epoch_ms and self.clock_ms() >= claim.lease_expires_epoch_ms:
                    outcomes.append("LEASE_LOST")
                    return outcomes
                lost = threading.Event()
                future = self.executor.submit(self._execute, claim, lost)
                self.jobs[future] = (claim, lost, time.monotonic())
                self._refill = len(self.jobs) < self.slots
        return outcomes

    def wait_for_poll(self, stop: threading.Event) -> None:
        """Only skip the delay after a successful claim with room for another."""
        with self.lock:
            if self.closed or self._refill:
                return
            pending = tuple(self.jobs)

        def completed(timeout):
            return bool(wait(pending, timeout=timeout, return_when=FIRST_COMPLETED).done)

        wait_for_activity(stop, completed if pending else None)

    def _execute(self, claim: GraphClaim, lost: threading.Event) -> str:
        view = advance_claim(
            claim,
            gateway=self.gateway,
            checkpoint=self.checkpoint,
            artifact_digest=self.artifact_digest,
            slice_budget=self.slice_budget,
            clock_ms=self.clock_ms,
            lost=lost,
        )
        if self.clock_ms() >= claim.binding.deadline_epoch_ms:
            return "RUN_DEADLINE"
        if lost.is_set():
            return "LEASE_LOST"
        return handoff(self.dispatch, claim, view)

    def close(self) -> None:
        with self.lock:
            self.closed = True
            for _, lost, _ in self.jobs.values():
                lost.set()
        # No thread-kill fiction: an already in-flight RPC retains its slot until it returns.
        self.executor.shutdown(wait=True)


def advance_claim(
    claim: GraphClaim,
    *,
    gateway: GovernedGateway,
    checkpoint: Callable[[RunBinding], AbstractContextManager[BaseCheckpointSaver]],
    artifact_digest: str,
    slice_budget: SliceBudget,
    clock_ms: Callable[[], int],
    lost: threading.Event,
    progress: Callable[[], None] | None = None,
) -> RuntimeView:
    with checkpoint(claim.binding) as saver:
        graph = GovernedAgentGraph(
            binding=claim.binding,
            session=claim.session,
            gateway=_FencedGateway(gateway, lost, progress),
            checkpointer=saver,
            artifact_digest=artifact_digest,
            slice_budget=slice_budget,
            clock_ms=clock_ms,
        )
        # Lost defer ACK may leave a newer wait than the command carried.
        # Read the latest authority; never try to resume a historical checkpoint.
        snapshot = graph.graph.get_state(graph.config)
        waiting = snapshot.values.get("waiting") if snapshot.values else None
        # The gateway wait is checkpointed before the interrupt node runs. Recovering
        # between those writes must complete that node before sending a resume signal.
        if (
            waiting
            and any(task.interrupts for task in snapshot.tasks)
            and waiting["not_before_epoch_ms"] <= clock_ms()
        ):
            view = graph.advance(
                ResumeSignal(
                    checkpoint_id=snapshot.config["configurable"]["checkpoint_id"],
                    wait_id=waiting["wait_id"],
                )
            )
        else:
            view = graph.advance()
    return view


def handoff(dispatch: DispatchClient, claim: GraphClaim, view: RuntimeView) -> str:
    """Called only after closing the checkpoint session, before admitting a successor."""
    if view.status == "STOPPED":
        return "RUN_STOPPED"
    if view.thread_id != claim.binding.thread_id:
        return "RECOVERY_REQUIRED"
    if view.status == "WAITING":
        accepted = dispatch.defer(claim, view)
    else:
        accepted = dispatch.acknowledge(claim, view)
    return view.status if accepted else "RECOVERY_REQUIRED"
