"""Run with python3 -B -m unittest discover -s load-tests/bench."""
import gzip
import json
import tempfile
import unittest
from pathlib import Path

from accept import check, dropped_arrivals


class AcceptanceTests(unittest.TestCase):
    def setUp(self):
        self.run = dict(warmup_k6_exit='0', k6_exit='0', inbox='50 50 0.500000 0.620000')

    def test_exact_budget_passes(self):
        self.assertIn('50/50', check(self.run, 0, 500))

    def test_rejects_missing_orders_and_late_or_unusable_measurements(self):
        for sample in ('', '0 0', '0 0 0 0', '50 49 0.1 0.2', '50 50 0.500001 1', '5 5 NaN 0.1',
                       '5 5 -1 0.1', '5 5 0.5 0.4', 'database unavailable'):
            with self.subTest(sample=sample), self.assertRaises(ValueError):
                check(dict(self.run, inbox=sample), 0, 500)

    def test_rejects_k6_failure_even_when_inbox_is_fast(self):
        for key in ('warmup_k6_exit', 'k6_exit'):
            with self.subTest(key=key), self.assertRaises(ValueError):
                check(dict(self.run, **{key: '99'}), 0, 500)

    def test_rejects_missing_checkouts_and_dropped_arrivals(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'k6.json.gz'
            with gzip.open(path, 'wt') as stream:
                print(json.dumps(dict(type='Metric', metric='dropped_iterations')), file=stream)
            with self.assertRaises(ValueError):
                dropped_arrivals(path)
            with gzip.open(path, 'at') as stream:
                tags = dict(name='POST /payments/checkout', status='200')
                print(json.dumps(dict(type='Point', metric='http_req_duration', data=dict(tags=tags))), file=stream)
                print(json.dumps(dict(type='Point', metric='dropped_iterations', data=dict(value=3))), file=stream)
            self.assertEqual(3, dropped_arrivals(path))
            with self.assertRaises(ValueError):
                check(self.run, dropped_arrivals(path), 500)
