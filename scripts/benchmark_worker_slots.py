"""Read eight queued runs with the real thread worker, using local recorded durations.

Run with the backend's agent-runtime-langgraph environment. No remote calls.
Each configuration has its own in-memory dispatch queue. Only polling, thread
scheduling and renewal are real. Graph execution is replaced by a timer.
"""

import argparse
import sys
import threading
import time
from collections import deque
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path


def simulate(count, per_worker, samples, delay, *, request_count=8):
    from workflow_agent_runtime.__main__ import _serve
    from workflow_agent_runtime.contracts import ExecutionSession, RunBinding
    from workflow_agent_runtime.worker import BoundedGraphWorker, GraphClaim

    lock = threading.Lock()
    stop = threading.Event()
    claims = deque(
        GraphClaim(
            command_id=str(i),
            binding=RunBinding(
                tenant_code=f"tenant-{i % 2}",
                run_id=i + 1,
                agent_version_id=1,
                graph_artifact_digest="a" * 64,
                input_ref=f"input:{i}",
                subject_ref="subject:local",
                deadline_epoch_ms=int((time.time() + 150) * 1000),
            ),
            session=ExecutionSession(generation=1, claim_token="local-only"),
        )
        for i in range(request_count)
    )
    starts, finishes, renewals = {}, {}, []

    class Dispatch:
        def claim_next(self):
            if delay:
                stop.wait(delay)
            with lock:
                return claims.popleft() if claims else None

        def renew_batch(self, batch):
            with lock:
                renewals.append(len(batch))
            return [True] * len(batch)

    class TimerWorker(BoundedGraphWorker):
        def _execute(self, claim, lost):
            i = int(claim.command_id)
            with lock:
                starts[i] = time.monotonic() - start
            if stop.wait(samples[i % len(samples)].slot) or lost.is_set():
                return "INTERRUPTED"
            with lock:
                finishes[i] = time.monotonic() - start
                if len(finishes) == request_count:
                    stop.set()
            return "CANDIDATE_READY"

    workers = [
        TimerWorker(
            slots=per_worker,
            dispatch=Dispatch(),
            artifact_digest="a" * 64,
            gateway=None,
            checkpoint=None,
        )
        for _ in range(count)
    ]
    try:
        with ThreadPoolExecutor(max_workers=count) as executor:
            start = time.monotonic()
            loops = [executor.submit(_serve, worker, stop) for worker in workers]
            try:
                if not stop.wait(125):
                    raise TimeoutError("did not finish within test budget")
            finally:
                stop.set()
            for loop in loops:
                loop.result()
    finally:
        for worker in workers:
            worker.close()
    if (
        set(starts) != set(range(request_count))
        or set(finishes) != set(starts)
        or claims
    ):
        raise ValueError("incomplete batch")
    peak = max(
        sum(starts[i] <= t < finishes[i] for i in starts) for t in starts.values()
    )
    if peak > count * per_worker:
        raise ValueError("slot bound violated")
    return peak, max(starts.values()), max(finishes.values()), sum(renewals)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("backend", nargs="?", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument(
        "--claim-ms", type=int, default=50, choices=range(2001), metavar="0..2000"
    )
    options = parser.parse_args()
    sys.path.insert(0, str(options.backend / "scripts"))
    sys.path.insert(0, str(options.backend / "agent-runtime-langgraph/src"))
    from replay_graph_capacity import load_samples
    from workflow_agent_runtime import worker

    if not hasattr(worker.BoundedGraphWorker, "wait_for_poll"):
        parser.error("expected the event-driven Worker")
    samples = load_samples()
    configurations = [(1, 2), (1, 4), (2, 4), (1, 8)]
    print(
        "Workers x slots | peak | last start (s) | last finish (s) | renewed claims",
        flush=True,
    )
    with ThreadPoolExecutor(max_workers=len(configurations)) as executor:
        trials = {
            config: executor.submit(simulate, *config, samples, options.claim_ms / 1000)
            for config in configurations
        }
        for (count, slots), future in trials.items():
            peak, start, finish, renewals = future.result()
            print(
                f"{count} x {slots}  {peak:11}  {start:15.4f}  {finish:15.4f}  {renewals:10}",
                flush=True,
            )


if __name__ == "__main__":
    main()
