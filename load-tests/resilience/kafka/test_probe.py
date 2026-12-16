"""Exercise the orchestration boundaries with an in-memory Compose callback."""

import subprocess
import unittest
from unittest.mock import Mock, patch

import kafka
from faults import group_ready, rebalance


class ProbeTests(unittest.TestCase):
    def test_group_with_no_members_can_still_have_a_backlog(self):
        dc = Mock(return_value='owner_2=0 committed_2=-1 end_2=1 owner_0=0 committed_0=0 end_0=3 '
                               'owner_1=0 committed_1=1 end_1=2 stable=0 members=0 assigned=0 partitions=3 '
                               'committed=1 end=6 lag=5 uncommitted=1\n')
        sample = kafka.group_snapshot(dc)
        self.assertEqual("onlineorder-merchant", sample["group"])
        self.assertEqual(0, sample["members"])
        self.assertEqual(5, sample["lag"])
        self.assertEqual(1, sample["uncommitted"])
        self.assertEqual([0, 1, 2], [p['partition'] for p in sample['positions']])
        self.assertIsNone(sample['positions'][2]['committed'])

    def test_wait_ready_only_requests_cluster_metadata(self):
        dc = Mock(return_value="brokers=3")
        with patch.object(kafka, "_install"):
            self.assertEqual({"brokers": 3}, kafka.wait_ready(dc))
        self.assertEqual(1, dc.call_count)
        self.assertEqual("ready", dc.call_args.args[-1])

    def test_leader_must_be_stable_before_injection(self):
        dc = Mock(side_effect=["leader=1 partitions=3", "leader=2 isr=3"])
        with self.assertRaisesRegex(RuntimeError, "Unstable"):
            kafka.drill(dc)
        self.assertEqual(["exec", "exec"], [call.args[0] for call in dc.call_args_list])

    def test_early_failure_restarts_only_the_target_broker_and_waits_for_isr(self):
        dc = Mock(side_effect=["leader=2 partitions=3", "leader=2 isr=3", "accepted=2", "",
                               "leader=3 isr=2", "accepted=1 rejected=1", "", "leader=3 isr=3"])
        with self.assertRaisesRegex(ValueError, "workload failed"):
            kafka.drill(dc, Mock(side_effect=ValueError("workload failed")))
        self.assertEqual(("kill", "-s", "SIGKILL", "kafka2"), dc.call_args_list[3].args)
        self.assertEqual(("start", "kafka2"), dc.call_args_list[-2].args)
        self.assertEqual(("topology", "3"), dc.call_args_list[-1].args[-2:])

    def test_recovery_and_validation_after_one_transient_topology_result(self):
        dc = Mock(side_effect=["leader=3 partitions=6", "leader=3 isr=3", "accepted=2", "",
                               subprocess.CalledProcessError(1, "probe"), "pending=1", "leader=2 isr=2",
                               "accepted=1 rejected=1", "", "leader=2 isr=3", "verified=4"])
        with patch("kafka.time.sleep"):
            report = kafka.drill(dc, lambda: {"paid": 1})
        self.assertEqual([3, 2, 3], [report[k]["isr"] for k in ("before", "during", "after")])
        self.assertEqual(6, report["partitions"])
        self.assertEqual(4, report["verified_records"])
        self.assertEqual({"paid": 1}, report["during_failure"])

    def test_config_restored_after_a_timeout_or_callback_failure(self):
        for timeout in (False, True):
            block = subprocess.TimeoutExpired("probe", 60) if timeout else "min_isr=3"
            dc = Mock(side_effect=["min_isr=2", block, "min_isr=2"])
            action = Mock(side_effect=ValueError("workload failed"))
            with self.assertRaises(subprocess.TimeoutExpired if timeout else ValueError):
                kafka.with_required_isr(dc, action)
            self.assertEqual(int(not timeout), action.call_count)
            self.assertEqual(["require-isr", "block", "release"], [c.args[-1] for c in dc.call_args_list])

    def test_config_precondition_failure_leaves_the_topic_untouched(self):
        dc = Mock(return_value="min_isr=1")
        with self.assertRaisesRegex(RuntimeError, "Unexpected"):
            kafka.with_required_isr(dc, self.fail)
        self.assertEqual(1, dc.call_count)

    def test_restore_failure_cannot_appear_as_a_success(self):
        dc = Mock(side_effect=["min_isr=2", "min_isr=3", "min_isr=3"])
        with self.assertRaisesRegex(RuntimeError, "release"):
            kafka.with_required_isr(dc, lambda: "ok")


class RebalanceTests(unittest.TestCase):
    def setUp(self):
        self.lab = Mock(apps=['node1', 'node2', 'node3'], management=[1, 2, 3], partitions=3)
        self.lab.wait_app.return_value = ('back', 4)
        self.customer = self.enterContext(patch('faults.Customer'))
        self.customer.return_value.pay.side_effect = range(1, 35)
        self.receipt = self.enterContext(patch('faults.merchant_receipt'))
        self.snapshot = self.enterContext(patch('faults.kafka.group_snapshot'))
        self.before = self.group([2, 2, 1], [6, 3, 0], 3)
        self.other = self.group([1, 3, 1], [6, 3, 6], 2)
        self.drained = self.group([1, 3, 1], [7, 3, 11], 2)

    @staticmethod
    def group(owners, offsets, size):
        return dict(stable=1, members=3 * size, lag=0, assigned=3, partitions=3,
                    positions=[dict(partition=i, owner=owner, end=offset, committed=offset)
                               for i, (owner, offset) in enumerate(zip(owners, offsets))])

    def test_unstable_assignment_is_not_ready_even_with_no_lag(self):
        self.snapshot.side_effect = [dict(self.before, stable=0), self.before]
        with patch('lab.time.sleep'):
            self.assertEqual(self.before, group_ready(self.lab, 3))
        self.assertEqual(2, self.snapshot.call_count)

    def test_stop_actual_owner_and_replay_across_distinct_live_nodes(self):
        self.snapshot.side_effect = [self.before, self.other, self.other, self.drained, self.before]
        result = rebalance(self.lab)
        self.customer.assert_called_once_with("node2")
        self.assertEqual("node1", self.customer.return_value.url)
        self.assertEqual("node3", self.customer.return_value.pay.call_args_list[0].kwargs['replay_at'])
        self.assertEqual("back", self.customer.return_value.pay.call_args.kwargs['replay_at'])
        self.assertEqual(('kill', '-s', 'SIGKILL', 'app2'), self.lab.dc.call_args_list[0].args)
        self.assertEqual(('start', 'app2'), self.lab.dc.call_args_list[-1].args)
        self.assertEqual([0, 1], result['transferred_partitions'])
        self.assertEqual([0], result['advanced_partitions'])
        self.assertEqual(12, result['orders_during_loss'])
        self.assertEqual(13, self.receipt.call_count)

    def test_unrelated_commits_cannot_prove_takeover(self):
        self.snapshot.side_effect = [self.before, self.other] + [self.other] * 5
        with self.assertRaisesRegex(RuntimeError, "No new commit"):
            rebalance(self.lab)
        self.lab.dc.assert_called_with('start', 'app2')

    def test_unresolved_owner_cannot_trigger_an_injection(self):
        self.snapshot.return_value = self.group([0, 2, 1], [6, 3, 0], 3)
        with self.assertRaisesRegex(RuntimeError, "Unresolved assignment"):
            rebalance(self.lab)
        self.lab.dc.assert_not_called()

    def test_unchanged_ownership_invalidates_the_result(self):
        self.snapshot.side_effect = [self.before, self.other, self.group([1, 2, 1], [7, 3, 5], 2)]
        with self.assertRaisesRegex(RuntimeError, "No confirmed successor"):
            rebalance(self.lab)
        self.lab.dc.assert_called_with('start', 'app2')
