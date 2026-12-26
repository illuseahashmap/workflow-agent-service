"""Opt-in isolation for a single graph slice per spawned process.

Only the supervisor holds the dispatch client. Each child owns one graph session,
sends bounded control frames and closes its checkpoint connection before exiting.
Killing a child does not prove an in-flight external operation was cancelled.
"""

import math
import multiprocessing as mp
import os
import struct
import threading
import time
from collections.abc import Callable
from dataclasses import dataclass, field
from multiprocessing.connection import Connection, wait
from multiprocessing.process import BaseProcess

from .contracts import RuntimeView, SliceBudget
from .http_gateway import HttpGovernedGateway
from .postgres import exclusive_postgres_checkpoint
from .worker import (
    DispatchClient,
    GraphClaim,
    advance_claim,
    handoff,
    renew_claims,
    wait_for_activity,
)

_MAX_FRAME = 2048


@dataclass(frozen=True)
class _Settings:
    endpoint: str
    checkpoint_dsn: str = field(repr=False)
    artifact_digest: str
    allow_loopback_http: bool
    slice_budget: SliceBudget


def _clock_ms() -> int:
    return time.time_ns() // 1_000_000


def _run_slice(settings: _Settings, claim: GraphClaim, progress: Callable[[], None]) -> RuntimeView:
    return advance_claim(
        claim,
        gateway=HttpGovernedGateway(
            settings.endpoint, allow_loopback_http=settings.allow_loopback_http
        ),
        checkpoint=lambda b: exclusive_postgres_checkpoint(settings.checkpoint_dsn, b.thread_id),
        artifact_digest=settings.artifact_digest,
        slice_budget=settings.slice_budget,
        clock_ms=_clock_ms,
        lost=threading.Event(),
        progress=progress,
    )


def _exit_with_parent():
    # A supervisor crash must not leave an orphan holding the advisory lock.
    parent = mp.parent_process()
    if parent is not None:
        parent.join()
        os._exit(1)


def _child_main(send: Connection, settings: _Settings, claim: GraphClaim, runner):
    try:
        for name in (
            "GRAPH_WORKER_TOKEN",
            "GRAPH_HISTORY_TOKEN",
            "GRAPH_HISTORY_DSN",
            "WORKFLOW_LANGGRAPH_CHECKPOINT_DSN",
        ):
            os.environ.pop(name, None)
        threading.Thread(target=_exit_with_parent, daemon=True).start()

        def progress():
            # Called only after a fenced invocation response, never by lease/authorize.
            send.send_bytes(b"P" + struct.pack("!d", time.monotonic()))

        view = runner(settings, claim, progress)
        payload = b"V" + view.model_dump_json().encode()
        if len(payload) <= _MAX_FRAME:
            send.send_bytes(payload)
    except BaseException:
        # Neither pickle arbitrary exceptions nor let multiprocessing log the payload.
        os._exit(1)
    finally:
        send.close()


@dataclass(repr=False, eq=False)
class _Job:
    process: BaseProcess
    read: Connection
    claim: GraphClaim
    progress_at: float
    renewed_at: float
    abort: str | None = None
    view: RuntimeView | None = None
    eof: bool = False

    def receive(self, stall: float):
        # The child sends at most one short frame per bounded graph invocation and
        # one reference-only result. Never unpickle anything from the subprocess.
        while not self.eof:
            try:
                if not self.read.poll():
                    return
                frame = self.read.recv_bytes(_MAX_FRAME)
            except (BrokenPipeError, EOFError):  # Win32 reports EOF as a broken pipe.
                self.eof = True
                return
            if self.view is not None:
                raise ValueError("invalid worker reply")
            if frame[:1] == b"P":
                (at,) = struct.unpack("!d", frame[1:])
                if not self.progress_at <= at <= time.monotonic():
                    raise ValueError("invalid worker progress")
                if at - self.progress_at >= stall:
                    self.abort = "STALL_TIMEOUT"
                    return
                self.progress_at = at
            elif frame[:1] == b"V":
                self.view = RuntimeView.model_validate_json(frame[1:])
            else:
                raise ValueError("invalid worker frame")

    def kill(self):
        try:
            if self.process.is_alive():
                self.process.kill()
        except OSError:
            # Remain fenced in jobs until the OS confirms exit; retry on next poll.
            pass

    def release(self):
        self.process.join(timeout=0)
        self.process.close()
        self.read.close()


class IsolatedGraphWorker:
    """One spawn per claim, one control pipe per slot. Caller polls frequently."""

    def __init__(
        self,
        *,
        slots: int,
        dispatch: DispatchClient,
        endpoint: str,
        checkpoint_dsn: str,
        artifact_digest: str,
        allow_loopback_http: bool = False,
        slice_budget: SliceBudget | None = None,
        stall_seconds: float = 120,
        renew_interval_seconds: float = 10,
        clock_ms: Callable[[], int] = _clock_ms,
        _runner=_run_slice,
    ):
        if (
            not 1 <= slots <= 32
            or not 0 < renew_interval_seconds <= 30
            or not math.isfinite(stall_seconds)
            or stall_seconds <= 0
        ):
            raise ValueError("invalid isolated worker configuration")
        self.ctx = mp.get_context("spawn")
        self.slots, self.dispatch, self.clock_ms = slots, dispatch, clock_ms
        self.settings = _Settings(
            endpoint,
            checkpoint_dsn,
            artifact_digest,
            allow_loopback_http,
            slice_budget or SliceBudget(),
        )
        self.stall = stall_seconds
        self.renew_interval = renew_interval_seconds
        self.runner = _runner
        self.jobs: list[_Job] = []
        self.lock = threading.Lock()
        self.closed = False
        self._refill = False

    def _spawn(self, claim: GraphClaim):
        read, send = self.ctx.Pipe(duplex=False)
        child = self.ctx.Process(
            target=_child_main, args=(send, self.settings, claim, self.runner), daemon=True
        )
        now = time.monotonic()
        try:
            child.start()
        except BaseException:
            read.close()
            raise
        finally:
            send.close()
        self.jobs.append(_Job(child, read, claim, now, now))

    def _inspect(self, job: _Job):
        if job.abort:
            return
        if self.clock_ms() >= job.claim.binding.deadline_epoch_ms:
            job.abort = "RUN_DEADLINE"
            return
        try:
            job.receive(self.stall)
        except Exception:
            job.abort = "RECOVERY_REQUIRED"
        if time.monotonic() - job.progress_at >= self.stall:
            job.abort = "STALL_TIMEOUT"

    def poll(self, *, stop: threading.Event | None = None) -> list[str]:
        outcomes = []
        with self.lock:
            self._refill = False
            if self.closed:
                return outcomes
            due = []
            ready = None
            for job in self.jobs:
                exited = job.process.exitcode is not None
                self._inspect(job)
                if job.abort:
                    job.kill()
                    continue
                if exited:
                    # Only read as complete after confirmed process exit. A reply
                    # alone is not sufficient, even when it passed validation.
                    if job.process.exitcode != 0 or job.view is None:
                        job.abort = "RECOVERY_REQUIRED"
                        continue
                    if job.view.status == "STOPPED":
                        job.abort = "RUN_STOPPED"
                        continue
                    if ready is None:
                        ready = job
                # Batch active renewals with the final ownership check after exit.
                # At most one handoff RPC per poll so other slots cannot be starved.
                if job is ready or time.monotonic() - job.renewed_at >= self.renew_interval:
                    due.append(job)
            accepted = renew_claims(self.dispatch, [job.claim for job in due])
            for job, ok in zip(due, accepted, strict=True):
                if ok:
                    job.renewed_at = time.monotonic()
                else:
                    job.abort = "LEASE_LOST"
                    job.kill()
            for job in list(self.jobs):
                if (not job.abort and job is not ready) or job.process.exitcode is None:
                    continue
                job.release()
                self.jobs.remove(job)
                if job.abort:
                    outcomes.append(job.abort)
                elif self.clock_ms() >= job.claim.binding.deadline_epoch_ms:
                    outcomes.append("RUN_DEADLINE")
                else:
                    try:
                        # Java still atomically checks the generation on defer/ACK.
                        outcomes.append(handoff(self.dispatch, job.claim, job.view))
                    except Exception:
                        outcomes.append("RECOVERY_REQUIRED")

            if len(self.jobs) < self.slots and not (stop and stop.is_set()):
                claim = self.dispatch.claim_next()
                if claim is not None and not (stop and stop.is_set()):
                    now = self.clock_ms()
                    if now >= claim.binding.deadline_epoch_ms:
                        outcomes.append("RUN_DEADLINE")
                    elif claim.lease_expires_epoch_ms and now >= claim.lease_expires_epoch_ms:
                        outcomes.append("LEASE_LOST")
                    else:
                        self._spawn(claim)
                        self._refill = len(self.jobs) < self.slots
        return outcomes

    def wait_for_poll(self, stop: threading.Event) -> None:
        with self.lock:
            if self.closed or self._refill:
                return
            pending = bool(self.jobs)

        def completed(timeout):
            # Progress frames are not exits. Protect OS handles against concurrent close.
            with self.lock:
                if self.closed or not self.jobs:
                    return True
                return bool(wait([job.process.sentinel for job in self.jobs], timeout))

        wait_for_activity(stop, completed if pending else None)

    def close(self, timeout_seconds: float = 5):
        with self.lock:
            self.closed = True
            deadline = time.monotonic() + timeout_seconds
            while self.jobs:
                for job in self.jobs:
                    job.kill()
                for job in list(self.jobs):
                    job.process.join(timeout=max(0, min(0.1, deadline - time.monotonic())))
                    if job.process.exitcode is not None:
                        job.release()
                        self.jobs.remove(job)
                if self.jobs and time.monotonic() >= deadline:
                    # Never release unconfirmed slots or block forever on a failed kill.
                    # Keep the handles so embedded callers can retry shutdown.
                    raise TimeoutError("GRAPH_WORKER_SHUTDOWN_INCOMPLETE")
