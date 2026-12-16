"""Short-lived, private, loopback-only deployment used by the resilience exercises."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
import hashlib
import json
import os
import re
from pathlib import Path
import subprocess
import time
from urllib.request import build_opener, ProxyHandler, Request
from uuid import uuid4

import kafka
from redis import failover as sentinel


HERE = Path(__file__).resolve().parent
DEFAULT_JAR = HERE.parents[1] / 'backend/build/libs/OnlineOrder-0.0.1-SNAPSHOT.jar'
HTTP = build_opener(ProxyHandler({}))


def check(condition, message):
    if not condition:
        raise RuntimeError(message)


def wait_for(operation, seconds=60, interval=.4):
    """Retry read-only probes only. A mutation must complete exactly once in the harness."""
    deadline = time.monotonic() + seconds
    while True:
        try:
            return operation()
        except (RuntimeError, OSError, subprocess.SubprocessError, ValueError) as error:
            if time.monotonic() >= deadline:
                raise RuntimeError(f'{operation.__name__} did not converge: {error}') from error
            time.sleep(interval)


def fetch(url, timeout=4):
    with HTTP.open(Request(url), timeout=timeout) as response:
        return response.read().decode()


class Lab:
    def __init__(self, output, jar, partitions, budget, hot_limit, checkout_wait_ms=250):
        self.project = 'foodbank-lab-' + uuid4().hex[:16]
        self.out = output
        self.budget = budget
        self.partitions = partitions
        self.apps = []
        self.management = []
        self.jar = jar.resolve(strict=True)
        self.env = dict(os.environ, RESILIENCE_JAR=str(self.jar), LAB_PARTITIONS=str(partitions),
                        LAB_QUOTAS='false', LAB_CHECKOUT_WAIT_MS=str(checkout_wait_ms),
                        HOT_IDS='1' if hot_limit else '', HOT_LIMIT=str(hot_limit or 2))
        self.summary = {'project': self.project, 'jar_sha256': hashlib.sha256(self.jar.read_bytes()).hexdigest(),
                        'partitions': partitions, 'total_pool': budget, 'hot_limit': hot_limit,
                        'checkout_wait_ms': checkout_wait_ms, 'passed': False}

    def record(self, key, value):
        self.summary[key] = value
        tmp = self.out / 'snapshot.tmp'
        tmp.write_text(json.dumps(self.summary, indent=2, sort_keys=True) + '\n')
        tmp.replace(self.out / 'result.json')
        print(key, json.dumps(value, ensure_ascii=False), flush=True)

    def dc(self, *args, timeout=120):
        cmd = ['docker', 'compose', '-p', self.project, '-f', 'compose.yml', '-f', 'redis/compose.yml',
               '-f', 'kafka/compose.yml', *args]
        try:
            return subprocess.run(cmd, cwd=HERE, env=self.env, capture_output=True, text=True, check=True,
                                  timeout=timeout).stdout.strip()
        except subprocess.CalledProcessError as error:
            with (self.out / 'compose-errors.log').open('a') as log:
                log.write(error.stderr + '\n' + error.stdout + '\n')
            raise

    def sql(self, query):
        return self.dc('exec', '-T', 'db', 'psql', '-XAt', '-v', 'ON_ERROR_STOP=1', '-U', 'postgres',
                       '-d', 'onlineorder', '-c', query, timeout=12)

    def endpoint(self, service, port):
        address = self.dc('port', service, str(port))
        check(address.startswith('127.0.0.1:') and address[10:].isdigit(), f'Unexpected published port: {address}')
        return 'http://' + address

    def wait_app(self, name):
        management = self.endpoint(name, 8081)
        def healthy():
            response = json.loads(fetch(management + '/actuator/health'))
            check(response['status'] == 'UP', f'{name} health is {response["status"]}')
        wait_for(healthy, seconds=75)
        return self.endpoint(name, 8080), management

    def scale(self, count):
        check(count in (1, 2, 3) and self.budget % count == 0, 'Choose a budget divisible by each instance count')
        print(f'Starting {count} app(s), {self.budget // count} connections each', flush=True)
        # Keep a constant total connection budget. Recreate the whole application tier between runs.
        if self.apps:
            self.dc('stop', *[f'app{i+1}' for i in range(len(self.apps))])
        self.env['POOL_PER_APP'] = str(self.budget // count)
        names = [f'app{i+1}' for i in range(count)]
        self.dc('up', '-d', '--no-deps', '--force-recreate', *names)
        with ThreadPoolExecutor(count) as pool:
            endpoints = list(pool.map(self.wait_app, names))
        self.apps, self.management = map(list, zip(*endpoints))

    def start_infrastructure(self):
        components = ['db', 'redis1', 'redis2', 'sentinel1', 'sentinel2', 'sentinel3',
                      'kafka1', 'kafka2', 'kafka3', 'kafka-probe']
        try:
            self.dc('up', '-d', '--wait', *components)
        except subprocess.CalledProcessError as error:
            # The experimental kafka-native binary occasionally exits 139 on ARM at first boot.
            # Only recover before any workload. Never auto-restart during intentional broker loss.
            if not re.search(r'kafka[123]-1 exited \(139\)', error.stderr or ''):
                raise
            self.record('native_startup_retry', True)
            self.dc('up', '-d', '--no-recreate', '--wait', *components)

    @contextmanager
    def running(self):
        self.out.mkdir(parents=True, exist_ok=False)
        os.environ['RESILIENCE_JAR'] = str(self.jar)
        self.dc('config', '--quiet')
        check(not self.dc('ps', '-aq'), 'Fresh Compose project already in use')
        self.record('cleanup_command', f'RESILIENCE_JAR="$PWD/compose.yml" docker compose -p {self.project} -f compose.yml -f redis/compose.yml '
                    '-f kafka/compose.yml down -v')
        try:
            self.start_infrastructure()
            sentinel.wait_ready(self.dc)
            kafka.wait_ready(self.dc)
            yield self
        except BaseException as error:
            self.record('failure', str(error))
            try:
                (self.out / 'failed-stack.log').write_text(self.dc('logs', '--no-color', '--tail', '140'))
            except subprocess.SubprocessError:
                pass
            raise
        finally:
            self.dc('down', '-v', timeout=150)
            check(not self.dc('ps', '-aq'), 'Temporary containers remain')
            self.record('cleaned', True)
