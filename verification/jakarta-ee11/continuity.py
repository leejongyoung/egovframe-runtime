"""Live JPA compatibility checks against the runner's disposable DBs only."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager
from http.client import HTTPConnection, RemoteDisconnected
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import signal
import subprocess
import tempfile
from threading import Thread
import time
import xml.etree.ElementTree as ET


def require(condition, message):
    if not condition:
        raise AssertionError(message)


def request(port, method, path, timeout=15):
    connection = HTTPConnection('127.0.0.1', port, timeout=timeout)
    try:
        connection.request(method, path)
        response = connection.getresponse()
        return response.status, response.read().decode()
    finally:
        connection.close()


def call(port, method, path, expected=200):
    status, text = request(port, method, path, 100 if '?' in path else 15)
    require(status == expected, f'{method} {path}: {status} {text}')
    return text


class Forwarder(BaseHTTPRequestHandler):
    """One stable endpoint, without retries. Each in-flight request keeps its backend."""

    def do_GET(self):
        status, body = request(self.server.backend, self.command, self.path, 95)
        self.send_response(status)
        self.end_headers()
        self.wfile.write(body.encode())

    do_POST = do_GET


@contextmanager
def gateway(backend):
    with ThreadingHTTPServer(('127.0.0.1', 0), Forwarder) as server:
        server.backend = backend
        thread = Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()


def java(reports):
    # Reuse the exact JDK and test classpath that verified the corresponding DB mapping.
    suite = ET.parse(reports / 'TEST-probe.jpa.MigrationIT.xml')
    props = {item.get('name'): item.get('value') for item in suite.findall('./properties/property')}
    return [Path(props['java.home']) / 'bin/java', '-cp', props['java.class.path']]


@contextmanager
def worker(root, env, actor, log_name=None):
    reports = root / ('target/migrate-reports' if actor == 'NEW' else 'legacy/target/seed-reports')
    if actor == 'TAKEOVER':
        reports = root / 'legacy/target/rebuild-reports'
    log_dir = reports if actor == 'TAKEOVER' else root / 'target'
    log = log_dir / f'worker-{log_name or actor}.log'
    with tempfile.TemporaryDirectory() as folder, log.open('w') as output:
        ready = Path(folder) / 'port'
        command = [*java(reports), 'probe.jpa.LiveStore', actor, ready]
        with subprocess.Popen(command, env=env, stdout=output, stderr=subprocess.STDOUT) as process:
            try:
                deadline = time.monotonic() + 90
                while process.poll() is None and time.monotonic() < deadline:
                    if ready.exists() and ready.stat().st_size:
                        yield process, int(ready.read_text())
                        return
                    time.sleep(0.1)
                raise RuntimeError(f'{actor} did not start: {log.read_text()[-3000:]}')
            finally:
                if process.poll() is None:
                    process.terminate()
                    try:
                        process.wait(timeout=10)
                    except subprocess.TimeoutExpired:
                        process.kill()


def park(pool, backend, endpoint, paths, gates):
    waiting = {f'/{db}/{key}': pool.submit(call, endpoint, 'POST', f'/{db}/{key}?{gate}')
               for db in paths for key, gate in gates.items()}
    deadline = time.monotonic() + 45
    while set(call(backend, 'GET', '/pending').splitlines()) != waiting.keys():
        for future in waiting.values():
            if future.done():
                raise RuntimeError(f'Gate not reached: {future.result()}')
        if time.monotonic() >= deadline:
            raise TimeoutError(f'Blocked requests: {list(waiting)}')
        time.sleep(0.05)
    return waiting


def crash(process, waiting):
    process.kill()
    require(process.wait(timeout=10) == -signal.SIGKILL, 'JVM did not exit by SIGKILL')
    for future in waiting.values():
        try:
            future.result(timeout=10)
        except (RemoteDisconnected, ConnectionResetError):
            continue
        raise AssertionError('An in-flight request received a response before the crash')


def write(port, path, actor):
    receipt = call(port, 'POST', path)
    require(receipt.endswith(f':{path.split("/")[-1]}:{actor}'), f'{path}: {receipt}')
    return receipt


def cutover(pool, candidate, legacy, ledger):
    with gateway(candidate) as proxy:
        url = proxy.server_port
        held = park(pool, candidate, url, ledger, {'drain': 'drain'})

        def traffic(db, actor):
            longest = 0
            for i in range(4):
                path = f'/{db}/{actor}-{i}'
                start = time.monotonic()
                receipt = write(url, path, actor)
                ledger[db][path] = receipt
                require(call(url, 'GET', path) == receipt, f'Read after write: {path}')
                longest = max(longest, time.monotonic() - start)
            return longest

        timings = []
        for actor, backend in [('NEW', candidate), ('OLD', legacy)]:
            proxy.backend = backend
            futures = [pool.submit(traffic, db, actor) for db in ledger]
            timings.extend(f.result() for f in futures)
        require(set(call(candidate, 'GET', '/pending').splitlines()) == held.keys(), 'No overlap')
        call(candidate, 'POST', '/release')
        for path, future in held.items():
            receipt = future.result(timeout=15)
            require(receipt.endswith(':drain:NEW'), path)
            ledger[path.split('/')[1]][path] = receipt
            require(call(url, 'GET', path) == receipt, f'Legacy cannot read drained request: {path}')
        return {'requests': sum(len(rows) for rows in ledger.values()) * 2,
                'drained': len(held), 'max_ordinary_write_read_ms': round(max(timings) * 1000)}


def verify_replay(port, ledger, fault, actor):
    for db, rows in ledger.items():
        call(port, 'GET', f'/{db}/{fault}-before', expected=404)
        path = f'/{db}/{fault}-after'
        committed = call(port, 'GET', path)
        require(committed.endswith(f':{fault}-after:{actor}'), path)
        require(call(port, 'POST', path) == committed, f'Duplicate replay: {path}')
        rows[path] = committed
        for path, expected in rows.items():
            require(call(port, 'GET', path) == expected, f'Lost operation: {path}')


def verify_continuity(root, env, instances):
    databases = {'POSTGRESQL' if key == 'postgres' else key.upper(): db for key, db in instances.items()}
    original = {key: db.rows().splitlines() for key, db in databases.items()}
    ledger = {key: {} for key in databases}
    for key, db in databases.items():
        if key == 'POSTGRESQL':
            settings = db.run(db.client, b'SHOW fsync; SHOW synchronous_commit;').splitlines()
            require(settings == [b'on', b'on'], f'{key}: {settings}')
        else:
            settings = db.run(db.client, b'SELECT @@innodb_flush_log_at_trx_commit;').strip()
            require(settings == b'1', f'{key}: {settings}')

    with ThreadPoolExecutor(max_workers=9) as pool, worker(root, env, 'NEW') as new, worker(root, env, 'OLD') as old:
        result = cutover(pool, new[1], old[1], ledger)
        for fault, (process, port), actor in [('jvm', new, 'NEW'), ('db', old, 'OLD')]:
            waiting = park(pool, port, port, ledger, {fault + '-before': 'before', fault + '-after': 'after'})
            for key in ledger:
                path = f'/{key}/{fault}-ack'
                ledger[key][path] = write(port, path, actor)
            if fault == 'db':
                # No dump, graceful DB shutdown, or automatic retry between the ACK and SIGKILL.
                ids = [db.container for db in databases.values()]
                subprocess.run(['docker', 'kill', '--signal=KILL', *ids], check=True)
                codes = subprocess.check_output(['docker', 'inspect', '-f', '{{.State.ExitCode}}', *ids], text=True)
                require(codes.splitlines() == ['137'] * len(ids), f'Database exit codes: {codes}')
            crash(process, waiting)
            if fault == 'jvm':
                verify_replay(old[1], ledger, fault, actor)

    subprocess.run(['docker', 'start', *ids], check=True)
    for db in databases.values():
        db.connect(env)
    result['databases'] = {}
    with worker(root, env, 'RESTART') as (_, port):
        verify_replay(port, ledger, 'db', 'OLD')
        for key, db in databases.items():
            persisted = db.rows().splitlines()
            require(persisted[:len(original[key])] == original[key], f'Changed baseline: {key}')
            require(len(persisted) == len(original[key]) + len(ledger[key]), f'Unexpected row count: {key}')
            path = f'/{key}/resumed'
            receipt = write(port, path, 'RESTART')
            require(call(port, 'GET', path) == receipt, f'Post-restart write failed: {key}')
            result['databases'][key] = {'acknowledged': len(ledger[key]) - 2, 'committed_without_reply': 2,
                                        'uncommitted_absent': 2, 'replayed_once': 2,
                                        'original_rows': len(original[key]), 'db_exit': 137, 'resumed': receipt}
    evidence = json.dumps(result, ensure_ascii=False, indent=2)
    (root / 'target/continuity.json').write_text(evidence + '\n', encoding='utf-8')
    print(evidence, flush=True)
