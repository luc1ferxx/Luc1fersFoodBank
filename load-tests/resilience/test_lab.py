"""No Docker required. Test the acceptance criteria as well as the success case."""
import contextlib
import io
import json
from pathlib import Path
import subprocess
import tempfile
import unittest
from unittest.mock import Mock, patch

from faults import meter
from lab import Lab
from run import options
from traffic import receipts, stock_load, validate_load


class LabTests(unittest.TestCase):
    @patch('faults.fetch')
    def test_gauge_must_be_present_to_prove_recovery(self, fetch):
        fetch.return_value = 'other_metric{label="value"} 0'
        self.assertEqual(0, meter('test', 'new_counter_total'))
        with self.assertRaises(RuntimeError):
            meter('test', 'open', required=True)
        fetch.return_value = 'open{application="OnlineOrder"} 0'
        self.assertEqual(0, meter('test', 'open', required=True))

    def test_longer_wait_is_opt_in_and_reported(self):
        self.assertEqual(250, options(['default']).checkout_wait_ms)
        wait = options(['burst', '--checkout-wait-ms', '2000']).checkout_wait_ms
        lab = Lab(Path('unused'), Path(__file__), 6, 30, 2, wait)
        self.assertEqual('2000', lab.env['LAB_CHECKOUT_WAIT_MS'])
        self.assertEqual(2000, lab.summary['checkout_wait_ms'])

    def test_parameter_bounds(self):
        with contextlib.redirect_stderr(io.StringIO()):
            for argv in (['../outside'], ['test', '--pool', '29'], ['test', '--pool', '96'],
                         ['test', '--buyers', '20'], ['test', '--rate', '0'], ['test', '--hot-limit', '-2'],
                         ['test', '--checkout-wait-ms', '-1'], ['test', '--checkout-wait-ms', '2001'],
                         ['test', '--partitions', '5'], ['test', '--vus', '1']):
                with self.subTest(argv=argv), self.assertRaises(SystemExit):
                    options(argv)

    def test_fixed_load_cannot_pass_with_drops_idle_nodes_or_mismatched_payments(self):
        def metrics(drops=0, failed=0, checked=1, paid=9, iterations=9):
            return {'dropped_iterations': {'count': drops}, 'http_req_failed': {'value': failed},
                    'checks': {'value': checked}, 'successful_checkouts': {'count': paid},
                    'iterations': {'count': iterations}}
        self.assertEqual(9, validate_load(metrics(), 9, [3, 3, 3]))
        self.assertEqual(10, validate_load(metrics(iterations=10, paid=10), 9, [5, 5]))
        with self.assertRaises(RuntimeError):
            validate_load(metrics(iterations=11, paid=11), 9, [5, 6])
        with self.assertRaises(RuntimeError):
            validate_load(metrics(iterations=10), 9, [3, 3, 3])
        for sample in (metrics(1), metrics(failed=.01), metrics(checked=.99), metrics(paid=8), metrics(iterations=8)):
            with self.assertRaises(RuntimeError):
                validate_load(sample, 9, [3, 3, 3])
        for counts in ([], [4, 5, 0], [4, 4]):
            with self.assertRaises(RuntimeError):
                validate_load(metrics(), 9, counts)

    @patch('traffic.group_ready')
    @patch('traffic.meter', side_effect=[0, 2, 3, 0, 4, 3])
    @patch('traffic.run_k6', side_effect=subprocess.CalledProcessError(99, 'k6'))
    def test_failed_stock_run_still_reports_global_rejections(self, runner, meter_mock, ready):
        lab = Mock(apps=['a', 'b', 'c'], management=['one', 'two', 'three'])
        with self.assertRaises(subprocess.CalledProcessError):
            stock_load(lab, options(['burst']))
        lab.record.assert_called_once_with('stock_admission_rejected_per_node', [0, 2, 0])

    def test_reconciliation_rejects_duplicate_or_incomplete_results(self):
        lab = Mock()
        with patch('traffic.wait_for', side_effect=lambda query, seconds: query()):
            for row in ('1|1|1|0|1|', '2|1|2|2|2|80', '1|1|1|1|1|-1', '1|1|1|1|0|1', '1|1|1|1|1|NaN'):
                lab.sql.return_value = row
                with self.assertRaises(RuntimeError):
                    receipts(lab, 'demo', 1)
            lab.sql.return_value = '1|1|1|1|1|141.25'
            self.assertEqual({'paid': 1, 'inbox_p95_ms': 141.25}, receipts(lab, 'demo', 1))

    def test_scope_and_cleanup_even_when_startup_fails(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict('os.environ'), contextlib.redirect_stdout(io.StringIO()):
            lab = Lab(Path(tmp) / 'run', Path(__file__), 3, 30, 2)
            lab.dc = Mock(side_effect=['', '', subprocess.CalledProcessError(1, 'up'), 'logs', '', ''])
            with self.assertRaises(subprocess.CalledProcessError):
                with lab.running():
                    self.fail('Must fail before the first exercise')
            self.assertEqual(('down', '-v'), lab.dc.call_args_list[-2].args)
            result = json.loads((lab.out / 'result.json').read_text())
            self.assertTrue(result['cleaned'])
            self.assertFalse(result['passed'])
            self.assertRegex(lab.project, '^foodbank-lab-[a-f0-9]{16}$')
            with self.assertRaises(FileExistsError):
                with lab.running():
                    self.fail('No reusing a run directory')

    def test_initial_broker_crash_has_one_bounded_retry(self):
        crash = subprocess.CalledProcessError(139, 'up', stderr='kafka2-1 exited (139)')
        for failure, attempts in [(crash, 2), (subprocess.CalledProcessError(
                1, 'up', stderr='db-1 exited (139)'), 1)]:
            lab = Mock()
            lab.dc.side_effect = failure
            with self.assertRaises(subprocess.CalledProcessError):
                Lab.start_infrastructure(lab)
            self.assertEqual(attempts, lab.dc.call_count)
            if attempts == 2:
                self.assertIn('--no-recreate', lab.dc.call_args.args)
                lab.record.assert_called_once_with('native_startup_retry', True)
            else:
                lab.record.assert_not_called()

    def test_unexpected_existing_project_is_never_torn_down(self):
        with tempfile.TemporaryDirectory() as tmp, patch.dict('os.environ'):
            lab = Lab(Path(tmp) / 'run', Path(__file__), 3, 30, 0)
            self.assertEqual('', lab.env['HOT_IDS'])
            lab.dc = Mock(side_effect=['', 'existing-container'])
            with self.assertRaises(RuntimeError):
                with lab.running():
                    self.fail('Must not touch an existing stack')
            self.assertEqual([('config', '--quiet'), ('ps', '-aq')], [call.args for call in lab.dc.call_args_list])
