import contextlib
import importlib.util
import io
import json
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch


ROOT = Path(__file__).parents[1]
SCRIPT = ROOT / 'scripts/capacity_console.py'


class CapacityConsoleTest(unittest.TestCase):
    def load_console(self):
        sys.path.insert(0, str(SCRIPT.parent))
        spec = importlib.util.spec_from_file_location('capacity_console', SCRIPT)
        console = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(console)
        return console

    def run_console(self, *arguments, cwd=None, user_input=None):
        return subprocess.run(
            [sys.executable, str(SCRIPT), *arguments], cwd=cwd or ROOT,
            input=user_input, capture_output=True, text=True, timeout=10,
        )

    def test_cost_works_outside_repo_without_cluster(self):
        with tempfile.TemporaryDirectory() as directory:
            result = self.run_console('cost', cwd=directory)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('ILUSTRATIF', result.stdout)
        self.assertIn('1738000', result.stdout)
        self.assertIn('17380', result.stdout)

    def test_scenarios_use_custom_model_without_modifying_it(self):
        model = json.loads((ROOT / 'docs/capacity/cost-assumptions.json').read_text())
        model['vm_vcpu'] = 1
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'model.json'
            original = json.dumps(model)
            path.write_text(original)
            result = self.run_console('scenarios', '--model', str(path), '--volumes', '50000', '200000')
            self.assertEqual(path.read_text(), original)
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('1018000', result.stdout)
        self.assertIn('20360', result.stdout)
        self.assertIn('5090', result.stdout)

    def test_saved_result_has_provenance_and_does_not_print_raw_requests(self):
        record = {
            'started_utc': '2026-11-23T14:04:00Z', 'source': 'historical-source',
            'executor': 'Synthetic test fixture', 'auth_mode': 'bearer_token',
            'workload': {'workers': 8, 'configured_seconds': 60},
            'before': {'replicas': 1, 'containers': [{'image': 'example@sha256:abc'}]},
            'summary': {'attempts': 480, 'successful': 480, 'client_p95_ms': 78},
            'requests': [{'Authorization': 'SECRET_MUST_NOT_PRINT'}],
        }
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / 'results.json'
            path.write_text(json.dumps(record))
            result = self.run_console('results', '--results', str(path))
        self.assertEqual(result.returncode, 0, result.stderr)
        for value in ['HISTORIS', 'historical-source', '2026-11-23', '480']:
            self.assertIn(value, result.stdout)
        self.assertNotIn('SECRET_MUST_NOT_PRINT', result.stdout + result.stderr)

    def test_invalid_model_and_missing_results_fail_without_traceback(self):
        with tempfile.TemporaryDirectory() as directory:
            bad_model = Path(directory) / 'bad.json'
            bad_model.write_text('{invalid')
            for args in [('cost', '--model', str(bad_model)),
                         ('results', '--results', str(Path(directory) / 'missing.json'))]:
                result = self.run_console(*args)
                self.assertNotEqual(result.returncode, 0)
                self.assertIn('Gagal', result.stderr)
                self.assertNotIn('Traceback', result.stderr)

    def test_volume_must_be_positive(self):
        result = self.run_console('scenarios', '--volumes', '0')
        self.assertNotEqual(result.returncode, 0)
        self.assertIn('Volume harus lebih besar dari nol', result.stderr)
        self.assertNotIn('Traceback', result.stderr)

    def test_menu_can_show_cost_and_exit_without_cluster(self):
        result = self.run_console(user_input='3\n0\n')
        self.assertEqual(result.returncode, 0, result.stderr)
        self.assertIn('CAPACITY & FINOPS', result.stdout)
        self.assertIn('1738000', result.stdout)

    def test_live_resource_uses_runtime_selector_and_exact_pod_names(self):
        console = self.load_console()
        deployment = {'spec': {'replicas': 1, 'selector': {'matchLabels': {'app': 'custom'}},
                              'template': {'spec': {'containers': [
                                  {'name': 'app', 'image': 'custom:v1',
                                   'resources': {'limits': {'cpu': '700m', 'memory': '600Mi'}}}
                              ]}}}, 'status': {'readyReplicas': 1}}
        pods = {'items': [{'metadata': {'name': 'custom-abc'}}]}
        metrics = {'items': [
            {'metadata': {'name': 'custom-abc'}, 'timestamp': '2026-12-14T00:00:00Z',
             'window': '30s', 'containers': [{'name': 'app', 'usage': {'cpu': '250m', 'memory': '300Mi'}}]},
            {'metadata': {'name': 'custom-unrelated'}, 'containers': [
                {'name': 'app', 'usage': {'cpu': '900m', 'memory': '900Mi'}}]},
        ]}
        def respond(command, **kwargs):
            self.assertNotIn('shell', kwargs)
            if 'deployment' in command:
                payload = deployment
            elif '--raw' in command:
                payload = metrics
            else:
                self.assertIn('app=custom', command)
                payload = pods
            return subprocess.CompletedProcess(command, 0, json.dumps(payload), '')
        args = console.parse_args(['resource', '--namespace', 'lab', '--deployment', 'custom',
                                   '--context', 'custom-context'])
        with patch.object(console.subprocess, 'run', side_effect=respond):
            result = console.live_resources(args)
        self.assertEqual(result['desired_replicas'], 1)
        self.assertEqual(result['containers'][0]['resources']['limits']['cpu'], '700m')
        self.assertEqual(result['sample_total_cpu_m'], 250)
        self.assertEqual(result['sample_total_memory_mib'], 300)
        metrics['items'] = []
        with patch.object(console.subprocess, 'run', side_effect=respond):
            incomplete = console.live_resources(args)
        self.assertEqual(incomplete['missing_metrics_for_pods'], ['custom-abc'])
        self.assertIn('tidak lengkap', incomplete['note'])

    def test_kubectl_error_does_not_echo_credential_plugin_output(self):
        console = self.load_console()
        output, errors = io.StringIO(), io.StringIO()
        failure = subprocess.CompletedProcess([], 1, '', 'SECRET_FROM_CREDENTIAL_PLUGIN')
        with patch.object(console.subprocess, 'run', return_value=failure), \
                contextlib.redirect_stdout(output), contextlib.redirect_stderr(errors):
            code = console.main(['resource'])
        self.assertEqual(code, 1)
        self.assertIn('Gagal', errors.getvalue())
        self.assertNotIn('SECRET_FROM_CREDENTIAL_PLUGIN', output.getvalue() + errors.getvalue())


if __name__ == '__main__':
    unittest.main()
