"""Read-only Capacity & FinOps console; uses Python standard library and kubectl."""
import argparse
from datetime import datetime, timezone
import json
from pathlib import Path
import subprocess
import sys

from capacity import cost_model, cpu_millicores, memory_mib


ROOT = Path(__file__).resolve().parents[1]
SUMMARY_FIELDS = (
    'attempts', 'successful', 'statuses', 'actual_rps', 'success_percent',
    'client_p95_ms', 'client_max_ms', 'sample_count', 'cpu_p95_m', 'cpu_max_m',
    'memory_p95_mib', 'memory_max_mib',
)


def positive_integer(value):
    number = int(value)
    if number <= 0:
        raise argparse.ArgumentTypeError('Volume harus lebih besar dari nol.')
    return number


def parse_args(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('action', nargs='?', default='menu',
                        choices=['menu', 'resource', 'results', 'cost', 'scenarios'])
    parser.add_argument('--kubeconfig', help='Default: kubeconfig aktif kubectl.')
    parser.add_argument('--context', help='Default: context aktif kubectl.')
    parser.add_argument('--namespace', default='capstone')
    parser.add_argument('--deployment', default='capstone-app')
    parser.add_argument('--selector', help='Default: matchLabels Deployment.')
    parser.add_argument('--results', nargs='+', type=Path, default=[
        ROOT / 'docs/capacity/results/2026-11-23/live-demo-60s/results.json'])
    parser.add_argument('--model', type=Path,
                        default=ROOT / 'docs/capacity/cost-assumptions.json')
    parser.add_argument('--volumes', nargs='+', type=positive_integer,
                        default=[50000, 100000, 200000])
    return parser.parse_args(argv)


def read_json(path):
    return json.loads(path.expanduser().read_text(encoding='utf-8-sig'))


def kubectl_json(args, command):
    prefix = ['kubectl', '--request-timeout=15s']
    if args.kubeconfig:
        prefix += ['--kubeconfig', str(Path(args.kubeconfig).expanduser())]
    if args.context:
        prefix += ['--context', args.context]
    response = subprocess.run(prefix + command, capture_output=True, text=True,
                              encoding='utf-8', timeout=25)
    if response.returncode:
        # kubectl stderr can contain credential-plugin output; do not print it.
        raise ValueError('kubectl gagal; periksa akses cluster, context dan Metrics API.')
    return json.loads(response.stdout)


def live_resources(args):
    deployment = kubectl_json(args, ['-n', args.namespace, 'get', 'deployment',
                                     args.deployment, '-o', 'json'])
    spec = deployment['spec']
    labels = spec['selector'].get('matchLabels', {})
    selector = args.selector
    if not selector:
        if not labels or spec['selector'].get('matchExpressions'):
            raise ValueError('Gunakan --selector untuk selector Deployment ini.')
        selector = ','.join(f'{key}={value}' for key, value in sorted(labels.items()))
    pods = kubectl_json(args, ['-n', args.namespace, 'get', 'pods', '-l', selector, '-o', 'json'])
    names = {pod['metadata']['name'] for pod in pods['items']
             if not pod['metadata'].get('deletionTimestamp')}
    metrics = kubectl_json(args, ['get', '--raw',
        f'/apis/metrics.k8s.io/v1beta1/namespaces/{args.namespace}/pods'])
    samples = []
    for pod in metrics['items']:
        if pod['metadata']['name'] in names:
            samples.append({
                'name': pod['metadata']['name'], 'metrics_time': pod.get('timestamp'),
                'window': pod.get('window'),
                'containers': [{'name': item['name'],
                                'cpu_m': cpu_millicores(item['usage']['cpu']),
                                'memory_mib': memory_mib(item['usage']['memory'])}
                               for item in pod['containers']],
            })
    missing = sorted(names - {pod['name'] for pod in samples})
    return {
        'observed_at': datetime.now(timezone.utc).isoformat(),
        'namespace': args.namespace, 'deployment': args.deployment,
        'desired_replicas': spec.get('replicas', 1),
        'ready_replicas': deployment.get('status', {}).get('readyReplicas', 0),
        'containers': [{key: item.get(key) for key in ('name', 'image', 'resources')}
                       for item in spec['template']['spec']['containers']],
        'pods': samples, 'missing_metrics_for_pods': missing,
        'sample_total_cpu_m': sum(c['cpu_m'] for p in samples for c in p['containers']),
        'sample_total_memory_mib': sum(c['memory_mib'] for p in samples for c in p['containers']),
        'note': 'Total hanya pod dengan metrik; tidak lengkap jika missing_metrics_for_pods berisi nama.',
    }


def show_results(paths):
    for path in paths:
        record = read_json(path)
        summary = record['summary']
        if not isinstance(summary, dict) or 'attempts' not in summary:
            raise ValueError('File bukan hasil pengukuran capacity.py yang valid.')
        before = record.get('before', {})
        workload = record.get('workload', {})
        print('\nHASIL HISTORIS / TERSIMPAN - bukan load test baru')
        display({
            'file': str(path), 'source': record.get('source'),
            'started_utc': record.get('started_utc'), 'finished_utc': record.get('finished_utc'),
            'executor': record.get('executor'), 'auth_mode': record.get('auth_mode'),
            'replicas': before.get('replicas'),
            'images': [c.get('image') for c in before.get('containers', [])],
            'workers': workload.get('workers'), 'seconds': workload.get('configured_seconds'),
            'deployment_unchanged': record.get('deployment_unchanged'),
            'metrics_error_count': len(record.get('metrics_errors', [])),
            'summary': {key: summary[key] for key in SUMMARY_FIELDS if key in summary},
        })
    print('p95 hanya respons 2xx; CPU/RAM ringkasan adalah total pod tersampel, bukan kapasitas maksimum.')


def display(value):
    print(json.dumps(value, indent=2))


def execute(action, args):
    if action == 'resource':
        print('\nRESOURCE LIVE - requests/limits dibaca dari Deployment aktual')
        display(live_resources(args))
        print('Requests untuk scheduling; bukan batas pemakaian. Ini satu sampel, bukan peak load test.')
    elif action == 'results':
        show_results(args.results)
    else:
        model = read_json(args.model)
        print('\nMODEL BIAYA ILUSTRATIF - bukan tagihan vendor atau biaya seluruh stack')
        if action == 'cost':
            display({'assumptions': model, 'costs': cost_model(model)})
        else:
            display([{'monthly_successful_requests': volume,
                      **cost_model(dict(model, monthly_successful_requests=volume))}
                     for volume in args.volumes])
        print('Volume sukses adalah asumsi. VM tetap: unit cost turun; kecukupan kapasitas tetap perlu diuji.')


def main(argv=None):
    args = parse_args(argv)
    actions = {'1': 'resource', '2': 'results', '3': 'cost', '4': 'scenarios'}
    errors = (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError)
    if args.action != 'menu':
        try:
            execute(args.action, args)
        except errors:
            print('Gagal: periksa file model/hasil, format data atau akses kubectl. Tidak ada data yang diubah.',
                  file=sys.stderr)
            return 1
        return 0
    while True:
        print('\nGEARRENT A02 - CAPACITY & FINOPS\n'
              '1 Resource live\n2 Hasil tersimpan\n3 Asumsi dan biaya bulanan\n'
              '4 Biaya per request untuk beberapa volume\n0 Keluar')
        try:
            choice = input('Pilih: ').strip()
        except (EOFError, KeyboardInterrupt):
            print()
            return 0
        if choice == '0':
            return 0
        if choice not in actions:
            print('Pilih 0-4.')
            continue
        try:
            execute(actions[choice], args)
        except errors:
            print('Gagal: periksa file model/hasil atau akses kubectl; opsi lain tetap dapat digunakan.')


if __name__ == '__main__':
    raise SystemExit(main())
