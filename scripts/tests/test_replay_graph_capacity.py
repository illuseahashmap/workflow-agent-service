"""Offline contract tests for replay_graph_capacity.py."""

import sys
import unittest
from pathlib import Path
from unittest.mock import patch

with patch.object(sys, "path", [str(Path(__file__).resolve().parents[1]), *sys.path]):
    from replay_graph_capacity import (
        Sample,
        archived_batch,
        load_samples,
        p95,
        rate_bounds,
        reorder_study,
        replay,
        replay_tenants,
        sizing,
        skewed_batch,
    )


class CapacityReplayTest(unittest.TestCase):
    def setUp(self):
        self.samples = [
            Sample(
                candidate=1, knowledge=0.1, validation=2, slot=4, model=3, finish=0.5
            )
        ]

    def test_slot_counts_are_conditional_on_failure_target(self):
        self.assertEqual([sizing(4, target, 1) for target in (4, 8, 10)], [2, 3, 4])
        self.assertEqual(sizing(5, 10, 1), 3)
        self.assertEqual(sizing(4, 10), 3)
        for args in ((0, 8), (4, 0), (4, 8, -1)):
            with self.assertRaises(ValueError):
                sizing(*args)

    def test_independent_busy_time_bounds(self):
        caps = rate_bounds(load_samples(), 2, 2)
        self.assertEqual(tuple(round(x, 2) for x in caps), (7.75, 8.13))
        self.assertEqual(rate_bounds(self.samples, 2, 2), (30, 40))

    def test_observed_timing_stays_separate_from_estimates(self):
        ts, observed, simulated = archived_batch(load_samples())
        self.assertEqual(round(ts[-1], 3), 0.310)
        self.assertEqual(
            [round(max(x), 2) for x in zip(*observed, strict=True)], [31.57, 45.84]
        )
        self.assertEqual(
            [round(max(x), 2) for x in zip(*simulated, strict=True)], [30.07, 44.34]
        )

    def test_ordering_can_flip_an_apparent_30_second_pass(self):
        result = reorder_study(load_samples(), 8, 8, 8)
        self.assertEqual(len(result), 120)
        self.assertEqual(
            [
                (round(min(col), 2), round(max(col), 2))
                for col in zip(*result, strict=True)
            ][:3],
            [(0, 0), (13.06, 13.74), (28.49, 31.71)],
        )

    def test_only_one_tenant_has_override_and_peers_keep_limits(self):
        result = replay_tenants(
            self.samples,
            [0] * 6,
            [0, 1, 0, 1, 0, 1],
            8,
            8,
            tenant_active=1,
            first_tenant_active=3,
        )
        self.assertEqual([r[0] for r in result], [0, 0, 0, 4, 0, 8])
        with self.assertRaises(ValueError):
            replay_tenants(self.samples, [0], [0], 8, 8, first_tenant_active=0)

    def test_one_slot_and_finalization_do_not_overlap_slots(self):
        self.assertEqual(
            replay(self.samples, [0, 0, 1], 1, 2), [(0, 4.5), (4, 8.5), (7, 11.5)]
        )

    def test_permit_is_released_before_worker_slot(self):
        self.assertEqual(
            replay(self.samples, [0, 0, 0], 2, 1), [(0, 4.5), (3, 7.5), (6, 10.5)]
        )

    def test_active_limit_caps_even_with_idle_slots(self):
        self.assertEqual(replay(self.samples, [0, 0], 8, 8, active=1)[1], (4, 8.5))

    def test_scale_affects_only_model_window(self):
        self.assertEqual(replay(self.samples, [0], 1, 1, scale=2), [(0, 7.5)])

    def test_invalid_capacity_and_order(self):
        for bad in (0, -1):
            with self.assertRaises(ValueError):
                replay(self.samples, [0], bad, 1)
        with self.assertRaises(ValueError):
            replay(self.samples, [1, 0], 1, 1)

    def test_dispatch_rotates_when_eligible_and_never_preempts(self):
        rows = replay_tenants(self.samples, [0, 0, 0, 1], [0, 0, 0, 1], 1, 2)
        self.assertEqual([r[0] for r in rows], [0, 8, 12, 3])

    def test_call_and_active_caps_are_distinct(self):
        ts = [0, 0, 1]
        owners = [0, 0, 1]
        calls = replay_tenants(self.samples, ts, owners, 8, 8, tenant_calls=1)
        active = replay_tenants(self.samples, ts, owners, 8, 8, tenant_active=1)
        self.assertEqual([r[0] for r in calls], [0, 3, 0])
        self.assertEqual([r[0] for r in active], [0, 4, 0])
        for cap in [{"calls": 1}, {"permits": 1}]:
            rows = replay_tenants(self.samples, ts, owners, 8, **({"permits": 8} | cap))
            self.assertEqual([r[0] for r in rows], [0, 6, 2])

    def test_lifting_a_single_tenant_cap_can_hurt_other_tenants(self):
        samples = load_samples()
        ts, owners = skewed_batch(10, 10, 8)
        for slots, permits, limit, expected in [
            (8, 8, 4, (17.75, 0, 35.72)),
            (8, 8, 6, (14.74, 0, 32.71)),
            (8, 8, 8, (0, 13.74, 28.49)),
            (12, 10, 8, (0, 0, 17.97)),
        ]:
            rows = replay_tenants(
                samples, ts, owners, slots, permits, tenant_active=limit
            )
            waits = [
                p95(
                    r[0] for r, t in zip(rows, owners, strict=True) if (t == 0) == first
                )
                for first in [True, False]
            ]
            self.assertEqual(
                tuple(round(x, 2) for x in [*waits, p95(r[1] for r in rows)]), expected
            )

    def test_invalid_tenant_arrivals(self):
        with self.assertRaises(ValueError):
            replay_tenants(self.samples, [0], [], 1, 1)
        with self.assertRaises(ValueError):
            skewed_batch(5, 4, 5)

    def test_fixed_archive_rank_and_configuration(self):
        samples = load_samples()
        self.assertEqual(len(samples), 5)
        self.assertEqual(p95(range(1, 21)), 19)
        starts = [60 * (i // 8) for i in range(80)]
        for slots, permits, active, target in (
            (4, 4, 16, 33.17),
            (8, 4, 16, 32.52),
            (8, 8, 4, 33.17),
            (8, 8, 16, 17.97),
        ):
            values = replay(samples, starts, slots, permits, active)
            self.assertEqual(round(p95(v[1] for v in values), 2), target)


if __name__ == "__main__":
    unittest.main()
