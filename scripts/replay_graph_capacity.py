"""Offline capacity sensitivity study. No network, database, or model calls.

Python 3.11+. Run from any directory. Both queues use an idealised joint admission
gate: one slot and one model permit are held continuously until their respective
estimated service times. This is not a reproduction of QUOTA retries or polling.
"""

import argparse
import json
import math
from collections import deque
from dataclasses import dataclass
from datetime import datetime
from heapq import heapreplace
from itertools import permutations
from pathlib import Path
from statistics import mean

LIVE = (
    Path(__file__).resolve().parents[1]
    / "docs/quality/artifacts/verifier-v4-tool-repair-full-flow-20261223/live"
)


@dataclass(frozen=True)
class Sample:
    candidate: float
    knowledge: float
    validation: float
    slot: float
    model: float
    finish: float


def seconds(after, before):
    return (
        datetime.fromisoformat(after) - datetime.fromisoformat(before)
    ).total_seconds()


def load_samples(directory=LIVE):
    raw = json.loads((directory / "runtime-evidence.json").read_text(encoding="utf-8"))
    history = json.loads(
        (directory / "checkpoint-history.json").read_text(encoding="utf-8")
    )
    samples = []
    for run in sorted(raw["runs"], key=lambda r: r["created_at"]):
        rid = run["id"]
        steps = {x["step"]: x for page in history[str(rid)] for x in page["items"]}
        if (
            not json.loads(steps[6]["stateJson"])["candidate_ref"]
            or steps[8]["status"] != "CANDIDATE_READY"
        ):
            raise ValueError("Unexpected checkpoint topology")
        elapsed = [seconds(steps[i]["createdAt"], run["started_at"]) for i in range(9)]
        (attempt,) = (a for a in raw["verificationAttempts"] if a["run_id"] == rid)
        (verdict,) = (
            v
            for v in raw["verificationVerdicts"]
            if v["call_attempt_id"] == attempt["call_attempt_id"]
        )
        primary = [
            json.loads(m["response_json"])["latency_millis"]
            for m in raw["models"]
            if m["run_id"] == rid
        ]
        if len(primary) != 2 or elapsed != sorted(elapsed):
            raise ValueError("Invalid stage order or call count")
        samples.append(
            Sample(
                elapsed[6],
                elapsed[4] - elapsed[3],
                elapsed[8] - elapsed[7],
                elapsed[8],
                sum(primary) / 1000
                + seconds(verdict["created_at"], attempt["created_at"]),
                seconds(run["workflow_resumed_at"], steps[8]["createdAt"]),
            )
        )
    if not samples or any(
        min(vars(s).values()) < 0 or s.model > s.slot for s in samples
    ):
        raise ValueError("Check clock skew and phase assumptions")
    return samples


def replay(samples, arrivals, slots, permits, active=16, scale=1.0):
    """FIFO, no dropping, no retry, no deadline cancellation. Seconds."""
    if (
        not samples
        or not arrivals
        or min(slots, permits, active) < 1
        or not math.isfinite(scale)
        or scale <= 0
    ):
        raise ValueError("Positive capacities, a sample set and arrivals required")
    if sorted(arrivals) != arrivals or any(
        not math.isfinite(t) or t < 0 for t in arrivals
    ):
        raise ValueError("Use sorted non-negative timestamps")
    workers = [0.0] * min(slots, active)
    models = [0.0] * permits
    rows = []
    for i, arrival in enumerate(arrivals):
        s = samples[i % len(samples)]
        start = max(arrival, workers[0], models[0])
        # Preserve the non-model part while varying the model stage duration.
        occupied = s.slot - s.model + scale * s.model
        heapreplace(workers, start + occupied)
        heapreplace(models, start + scale * s.model)
        rows.append((start - arrival, start - arrival + occupied + s.finish))
    return rows


def replay_tenants(
    samples,
    arrivals,
    tenants,
    slots,
    permits,
    *,
    active=16,
    tenant_active=4,
    first_tenant_active=None,
    calls=32,
    tenant_calls=8,
    scale=1.0,
):
    """Approximate last-dispatch rotation. One shared account, zero scheduling delay.

    Resource time is charged as one continuous interval here. Actual dispatch
    rotates active tenants but acquires call permits separately and can defer.
    """
    if (
        not samples
        or not arrivals
        or len(arrivals) != len(tenants)
        or (first_tenant_active is not None and first_tenant_active < 1)
        or min(slots, permits, active, tenant_active, calls, tenant_calls) < 1
        or not math.isfinite(scale)
        or scale <= 0
        or sorted(arrivals) != arrivals
        or any(not math.isfinite(t) or t < 0 for t in arrivals)
    ):
        raise ValueError("Invalid tenant trace or limits")
    n = len(arrivals)
    queues = {t: deque() for t in tenants}
    for i, tenant in enumerate(tenants):
        queues[tenant].append(i)
    turns = dict.fromkeys(tenants, 0)
    workers = [0.0] * min(n, slots, active)
    models = [0.0] * min(n, permits, calls)
    busy = {
        t: [0.0]
        * min(
            len(q),
            first_tenant_active
            if t == 0 and first_tenant_active is not None
            else tenant_active,
        )
        for t, q in queues.items()
    }
    using = {t: [0.0] * min(len(q), tenant_calls) for t, q in queues.items()}
    rows = [None] * n
    now = 0.0
    for seq in range(1, n + 1):
        earliest = max(now, workers[0], models[0])
        now, _, tenant = min(
            (max(earliest, arrivals[q[0]], busy[t][0], using[t][0]), turns[t], t)
            for t, q in queues.items()
            if q
        )
        i = queues[tenant].popleft()
        turns[tenant] = seq
        s = samples[i % len(samples)]
        end = now + (s.slot - s.model) + scale * s.model
        released = now + scale * s.model
        heapreplace(workers, end)
        heapreplace(busy[tenant], end)
        heapreplace(models, released)
        heapreplace(using[tenant], released)
        rows[i] = (now - arrivals[i], end + s.finish - arrivals[i])
    return rows


def skewed_batch(rate, minutes, hot, tenants=10, lag=1):
    """Largest tenant arrives first. Others follow after lag seconds."""
    if not 1 <= hot < rate or tenants < 2 or not 0 <= lag < 60:
        raise ValueError("At least two tenants and two requests required")
    times, owners = [], []
    for i in range(rate * minutes):
        minute, offset = divmod(i, rate)
        times.append(minute * 60 + (0 if offset < hot else lag))
        owners.append(0 if offset < hot else 1 + (offset - hot) % (tenants - 1))
    return times, owners


def p95(values):
    seq = sorted(values)
    return seq[math.ceil(len(seq) * 0.95) - 1]


def sizing(slots_per_worker, required_slots, lost_workers=0):
    """Number of processes implied by a physical slot target, not a latency promise."""
    if min(slots_per_worker, required_slots) < 1 or lost_workers < 0:
        raise ValueError("Invalid capacity or failure allowance")
    return math.ceil(required_slots / slots_per_worker) + lost_workers


def rate_bounds(samples, slots, permits):
    """Independent, ideal busy-time ceilings. Excludes traffic burstiness."""
    if not samples or min(slots, permits) < 1:
        raise ValueError("Positive capacity and duration samples required")
    return (
        60 * slots / mean(s.slot for s in samples),
        60 * permits / mean(s.model for s in samples),
    )


def archived_batch(samples, directory=LIVE):
    """Compare the absolute times against the archive, not just a simulated percentage."""
    raw = json.loads((directory / "runtime-evidence.json").read_text(encoding="utf-8"))
    runs = sorted(raw["runs"], key=lambda r: r["created_at"])
    if len(samples) != len(runs) or len({x["tenant_code"] for x in raw["usage"]}) != 1:
        raise ValueError("Expected a matching single tenant batch")
    ts = [seconds(r["created_at"], runs[0]["created_at"]) for r in runs]
    measured = [
        (
            seconds(r["started_at"], r["created_at"]),
            seconds(r["workflow_resumed_at"], r["created_at"]),
        )
        for r in runs
    ]
    projected = replay_tenants(samples, ts, [0] * len(ts), 2, 2)
    return ts, measured, projected


def reorder_study(samples, slots, permits, hot_limit):
    """Keep 8+1+1 and each ordering fixed for ten minutes. No new observations."""
    if len(samples) != 5:
        raise ValueError("Fixed five-record sensitivity study")
    ts, owners = skewed_batch(10, 10, 8)
    rows = []
    for order in permutations(samples):
        trials = replay_tenants(
            order, ts, owners, slots, permits, first_tenant_active=hot_limit
        )
        first, other = (
            [r for t, r in zip(owners, trials, strict=True) if (t == 0) == is_first]
            for is_first in (True, False)
        )
        rows.append(
            (
                p95(v[0] for v in first),
                p95(v[0] for v in other),
                p95(v[1] for v in trials),
                max(p95(v[1] for v in group) for group in (first, other)),
            )
        )
    return rows


def run_review(samples):
    ts, observed, predicted = archived_batch(samples)
    print(f"Archive: five arrivals within {ts[-1]:.3f} s. Max waits / total seconds")
    for label, trial in [("actual", observed), ("simulation 2/2", predicted)]:
        print(label, *(round(max(col), 2) for col in zip(*trial, strict=True)))
    for slots, permits in [(2, 2), (4, 2), (4, 4), (8, 8)]:
        w, m = rate_bounds(samples, slots, permits)
        print(
            f"{slots} slots/{permits} permits, ideal jobs/min {w:.2f} / {m:.2f}, load at 8/min {8 / w:.1%} / {8 / m:.1%}"
        )
    print(
        "Required physical slots after failure | workers at 4 slots each, loss of 0 vs 1"
    )
    for n in [4, 8, 10]:
        print(n, sizing(4, n), sizing(4, n, 1))
    print("8+1+1 stress, 120 permutations of 5 historical timings, 10 minutes each.")
    print(
        "slots permits A_cap | A_wait95, others_wait95, total95, worst group total95 | min..max seconds"
    )
    for slots, permits, cap in [
        (8, 8, 4),
        (8, 8, 6),
        (8, 8, 8),
        (12, 8, 8),
        (8, 10, 8),
        (10, 10, 8),
        (12, 10, 8),
    ]:
        trials = reorder_study(samples, slots, permits, cap)
        print(
            f"{slots:5} {permits:7} {cap:5}",
            *(f"{min(v):.2f}..{max(v):.2f}" for v in zip(*trials, strict=True)),
        )


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--rate", type=int, default=8, help="runs per minute (1..1000)")
    parser.add_argument("--minutes", type=int, default=10)
    parser.add_argument(
        "--scale", type=float, default=1, help="model service-time multiplier"
    )
    parser.add_argument(
        "--hot",
        type=int,
        help="requests from one tenant per batch (default: 75%, rounded down)",
    )
    parser.add_argument(
        "--review",
        action="store_true",
        help="fixed archive, saturation and ordering checks",
    )
    args = parser.parse_args()
    if args.review:
        if args.hot is not None or (args.rate, args.minutes, args.scale) != (8, 10, 1):
            parser.error("--review uses fixed inputs; omit custom traffic options")
        run_review(load_samples())
        return
    if args.hot is not None and not 1 <= args.hot < args.rate:
        parser.error("--hot must be positive and below the batch size")
    if (
        not 1 <= args.rate <= 1000
        or not 1 <= args.minutes <= 60
        or not 0 < args.scale <= 20
    ):
        parser.error("rate 1..1000, minutes 1..60, scale (0,20]")
    s = load_samples()
    print("Measured means in seconds (overlapping spans, not additive)")
    print(" ".join(f"{k}={mean(getattr(v, k) for v in s):.3f}" for k in vars(s[0])))
    print(
        f"Simulation: {args.rate}/min, {args.minutes} min, model x{args.scale}, no deadline enforcement"
    )
    print("arrivals  slots permits active    wait95   total95   over120")
    for burst in (False, True):
        times = [
            (i // args.rate) * 60 if burst else i * 60 / args.rate
            for i in range(args.rate * args.minutes)
        ]
        for slots, permits, active in [
            (2, 2, 16),
            (4, 2, 16),
            (4, 4, 16),
            (8, 4, 16),
            (8, 8, 4),
            (8, 8, 16),
            (16, 8, 16),
            (16, 16, 16),
        ]:
            rows = replay(s, times, slots, permits, active, args.scale)
            wait, total = zip(*rows)
            shape = "batch" if burst else "uniform"
            print(
                f"{shape:8} {slots:5} {permits:7} {active:6} {p95(wait):9.2f} {p95(total):9.2f} {sum(x >= 120 for x in total):9}"
            )

    if args.rate > 1:
        hot = args.hot or max(1, args.rate * 3 // 4)
        ts, owners = skewed_batch(args.rate, args.minutes, hot)
        print(
            f"Tenant A submits {hot} first, others submit {args.rate - hot} one second later."
        )
        print("slots permits tenant_A_cap  A_wait95  others_wait95  total95")
        for slots, permits, limit in [
            (4, 4, 4),
            (8, 4, 4),
            (8, 8, 4),
            (8, 8, 6),
            (8, 8, 8),
            (12, 10, 8),
            (12, 8, 4),
            (8, 2, 4),
        ]:
            rows = replay_tenants(
                s,
                ts,
                owners,
                slots,
                permits,
                first_tenant_active=limit,
                scale=args.scale,
            )
            a = p95(x[0] for x, t in zip(rows, owners, strict=True) if t == 0)
            other = p95(x[0] for x, t in zip(rows, owners, strict=True) if t != 0)
            print(
                f"{slots:5} {permits:7} {limit:13} {a:9.2f} {other:14.2f} {p95(x[1] for x in rows):8.2f}"
            )


if __name__ == "__main__":
    main()
