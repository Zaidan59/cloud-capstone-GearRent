import importlib.util
from pathlib import Path
import sys
import unittest


SCRIPTS_DIR = Path(__file__).parents[1] / 'scripts'
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

SCRIPT = SCRIPTS_DIR / 'capacity.py'
spec = importlib.util.spec_from_file_location('capacity', SCRIPT)
capacity = importlib.util.module_from_spec(spec)
spec.loader.exec_module(capacity)

REPORT_SCRIPT = SCRIPTS_DIR / 'capacity_report.py'
report_spec = importlib.util.spec_from_file_location('capacity_report', REPORT_SCRIPT)
capacity_report = importlib.util.module_from_spec(report_spec)
report_spec.loader.exec_module(capacity_report)


class MeasurementMathTest(unittest.TestCase):
    def test_cpu_units_are_normalized_to_millicores(self):
        self.assertAlmostEqual(capacity.cpu_millicores('25000000n'), 25)
        self.assertAlmostEqual(capacity.cpu_millicores('12500u'), 12.5)
        self.assertAlmostEqual(capacity.cpu_millicores('100m'), 100)
        self.assertAlmostEqual(capacity.cpu_millicores('0.5'), 500)

    def test_memory_binary_and_decimal_units(self):
        self.assertEqual(capacity.memory_mib('192Mi'), 192)
        self.assertEqual(capacity.memory_mib('1Gi'), 1024)
        self.assertEqual(capacity.memory_mib('1048576'), 1)
        self.assertAlmostEqual(capacity.memory_mib('100M'), 100000000 / 1048576)

    def test_nearest_rank_percentile(self):
        self.assertIsNone(capacity.percentile([], 95))
        self.assertEqual(capacity.percentile(range(1, 101), 95), 95)
        self.assertEqual(capacity.percentile([7], 95), 7)

    def test_cost_is_per_successful_request(self):
        model = {'hours_per_month': 720, 'monthly_successful_requests': 100000,
                 'vcpu_hour_idr': 1000, 'gib_hour_idr': 100,
                 'storage_gib_month_idr': 500, 'storage_gib': 20,
                 'vm_vcpu': 2, 'vm_memory_gib': 4, 'fixed_monthly_idr': 0}
        result = capacity.cost_model(model)
        self.assertEqual(result['monthly_total_idr'], 1738000)
        self.assertEqual(result['idr_per_1000_successful_requests'], 17380)
        model['monthly_successful_requests'] = 0
        with self.assertRaises(ValueError):
            capacity.cost_model(model)

    def _sample_record(self, replicas, pod_samples, peak_cpu, peak_mem):
        return {
            'before': {
                'replicas': replicas,
                'containers': [{
                    'resources': {
                        'requests': {'cpu': '100m', 'memory': '192Mi'},
                        'limits': {'cpu': '500m', 'memory': '512Mi'},
                    }
                }],
            },
            'metrics_samples': [{'pods': pod_samples}],
            'summary': {'cpu_max_m': peak_cpu, 'memory_max_mib': peak_mem},
        }

    def test_compute_headroom_single_replica(self):
        records = [
            self._sample_record(
                1,
                [{'containers': [{'cpu_m': 200.0, 'memory_mib': 240.0}]}],
                200.0,
                240.0,
            )
        ]
        headroom = capacity_report.compute_headroom(records)
        self.assertEqual(headroom['replicas'], 1)
        self.assertAlmostEqual(headroom['cpu_limit_headroom_percent'], 60.0)
        self.assertAlmostEqual(headroom['memory_limit_headroom_percent'], (1 - 240.0 / 512.0) * 100)
        self.assertEqual(headroom['proposed_memory_request_mib'], 320)

    def test_compute_headroom_scales_with_multiple_replicas(self):
        records = [
            self._sample_record(
                2,
                [
                    {'containers': [{'cpu_m': 160.0, 'memory_mib': 210.0}]},
                    {'containers': [{'cpu_m': 140.0, 'memory_mib': 190.0}]},
                ],
                300.0,
                400.0,
            )
        ]
        headroom = capacity_report.compute_headroom(records)
        self.assertEqual(headroom['replicas'], 2)
        self.assertAlmostEqual(headroom['total_cpu_limit'], 1000.0)
        self.assertAlmostEqual(headroom['total_memory_limit'], 1024.0)
        self.assertAlmostEqual(headroom['cpu_limit_headroom_percent'], 70.0)
        self.assertAlmostEqual(headroom['memory_limit_headroom_percent'], (1 - 400.0 / 1024.0) * 100)
        self.assertAlmostEqual(headroom['peak_pod_memory'], 210.0)
        # 210 * 1.25 = 262.5 -> rounded up to multiple of 64 = 320Mi per pod
        self.assertEqual(headroom['proposed_memory_request_mib'], 320)


if __name__ == '__main__':
    unittest.main()
