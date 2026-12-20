import math
import tempfile
import unittest
from pathlib import Path

from summarize import cpu_shares, prom_stats


class SummaryTests(unittest.TestCase):
    def test_uses_peak_client_lag_and_peak_age_within_the_plateau(self):
        def measurements(samples):
            with tempfile.TemporaryDirectory() as tmp:
                path = Path(tmp, 'prom.txt')
                path.write_text('10 system_cpu_count 2\n11 system_cpu_count 2\n' + samples)
                return prom_stats(path, 10, 12)

        lag = 'kafka_consumer_fetch_manager_records_lag_max'
        age = 'onlineorder_outbox_oldest_pending_age_seconds'
        actual = measurements(f'''9 {lag} 1000
10 {lag}{{client_id="a"}} 5
10 {lag}{{client_id="b"}} 6
11 {lag} 4
10 {age} 0.1
11 {age} 0.6
12 {age} 8.9
''')
        self.assertEqual(6, actual['consumer_lag_max'])
        self.assertEqual(0.6, actual['outbox_age_max_s'])
        missing = measurements(f'10 {lag} NaN\n')
        self.assertTrue(math.isnan(missing['consumer_lag_max']))
        self.assertTrue(math.isnan(missing['outbox_age_max_s']))

    def test_admission_defaults_and_window(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp, 'prom.txt')
            path.write_text('''9 onlineorder_password_hash_threads 1
10 onlineorder_password_hash_threads 8
11 onlineorder_password_hash_threads 6
10 onlineorder_admission_checkout_rejected_total 12
11 onlineorder_admission_checkout_rejected_total 14
10 onlineorder_fulfilment_merchant_receipts_overdue NaN
11 onlineorder_fulfilment_merchant_receipts_overdue 4
''')
            actual = prom_stats(path, 10, 12)
            self.assertEqual((6, 8), (actual['min_hash'], actual['max_hash']))
            self.assertEqual(2, actual['refused_delta'])
            self.assertEqual(4, actual['overdue_peak'])
            self.assertTrue(math.isnan(actual['min_slots']))

    def test_reads_the_hash_threads_of_runs_from_before_the_pools_own_meters(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp, 'prom.txt')
            path.write_text('10 onlineorder_admission_hash_workers 8\n11 onlineorder_admission_hash_workers 6\n')
            actual = prom_stats(path, 10, 12)
            self.assertEqual((6, 8), (actual['min_hash'], actual['max_hash']))

    def test_cpu_denominator_includes_other_threads_and_excludes_out_of_window_samples(self):
        def sample(second, name, user, system):
            return {'values': {'startTime': f'1970-01-01T00:00:{second}Z', 'eventThread': {'javaName': name},
                               'user': user, 'system': system}}

        shares = cpu_shares([
            sample(10, 'password-hash-2', 0.25, 0.125),
            sample(10, 'password-hash-1', 0.125, 0),
            sample(11, 'merchant-inbox-1', 0.25, 0),
            sample(11, 'other', 0, 0.25),
            sample(12, 'scheduling-2', 0.5, 0),
        ], 10, 12)
        self.assertEqual({'hash_share_pct': 50, 'merchant_share_pct': 25}, shares)
        self.assertEqual({}, cpu_shares([], 10, 12))
