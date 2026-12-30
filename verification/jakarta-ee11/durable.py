"""Synchronous JPA admission drill. One independent insert per engine in each round."""

from concurrent.futures import Future, ThreadPoolExecutor
from contextlib import ExitStack
import errno
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import platform
from queue import Queue
import secrets
from threading import Thread

from continuity import call, request, require, worker, write
from journal import COLUMNS
from replication import configure, docker, start_replica, volume, wait_until
from shipment import digest, persist, relay


ENGINES = {'postgres': 'POSTGRESQL', 'mysql': 'MYSQL', 'mariadb': 'MARIADB'}
ROUNDS = ('first', 'readonly', 'disconnect', 'resumed', 'uncertain')
REMOTE = os.environ.get('GITHUB_ACTIONS') == 'true'
HOST = platform.system() + '-' + platform.machine()


def encode(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True).encode()


def record(folder, step, data):
    path = folder / step
    unavailable = step in ('readonly-prepare', 'uncertain-commit')
    if unavailable:
        folder.chmod(0o500)
    try:
        persist(path, data)
    except PermissionError as error:
        require(unavailable and error.errno == errno.EACCES and not path.exists(), 'Unexpected recorder failure')
        return {'error': 'EACCES'}
    finally:
        if unavailable:
            folder.chmod(0o700)
    require(not unavailable, 'Write succeeded on read-only destination')
    return {'digest': digest(path.read_bytes())}


def replay(folder):
    # Reopen only persisted files. A prepared image is never a commit decision.
    confirmed = []
    for marker in folder.glob('*-commit'):
        decision = json.loads(marker.read_bytes())
        image = (folder / marker.name.replace('-commit', '-prepare')).read_bytes()
        require(decision['prepared'] == digest(image), 'Commit marker does not match its image')
        confirmed.append((json.loads(image), decision))
    return sorted(confirmed, key=lambda pair: pair[0]['sequence'])


def receive(channel):
    root = Path('recording') / channel
    folder = root / 'store'
    folder.mkdir(parents=True)
    report = {}
    steps = ['ready']
    for key in ROUNDS:
        steps.append(key + '-prepare')
        if key not in ('readonly', 'disconnect'):
            steps.append(key + '-commit')
    for step in [*steps, 'replay']:
        path = root / f'sync-{step}.json'
        relay('receive', path, channel)
        data = path.read_bytes()
        if step == 'ready':
            require(json.loads(data)['sender'] == 'Linux-x86_64', 'Expected a Linux x64 producer')
            result = {'host': HOST}
        elif step == 'replay':
            result = {'records': replay(folder)}
        else:
            result = record(folder, step, data)
        result['request'] = digest(data)
        report[step] = result if step != 'replay' else {'digest': digest(encode(result['records']))}
        ack = root / f'synced-{step}.json'
        persist(ack, encode(result))
        relay('publish', ack, channel)
    persist(root / 'report.json', encode(report))


class Recorder:
    def __init__(self, folder):
        self.folder = folder
        folder.mkdir()
        self.report = {'sender': HOST, 'remote': REMOTE, 'receipts': {}}
        if REMOTE:
            host = self.exchange('ready', {'sender': HOST})['host']
            require(host == 'Darwin-arm64' and HOST == 'Linux-x86_64', 'Unexpected recorder placement')
            self.report['recorder'] = host

    def exchange(self, step, message):
        data = encode(message)
        if REMOTE:
            path = self.folder / f'sync-{step}.json'
            persist(path, data)
            relay('publish', path)
            ack = self.folder / f'synced-{step}.json'
            relay('receive', ack)
            result = json.loads(ack.read_bytes())
            require(result.pop('request') == digest(data), 'Receipt belongs to a different request')
        elif step == 'replay':
            result = {'records': replay(self.folder)}
        else:
            result = record(self.folder, step, data)
        if step == 'replay':
            self.report['replay'] = digest(encode(result['records']))
        elif step != 'ready':
            self.report['receipts'][step] = result
        return result


class Bridge(BaseHTTPRequestHandler):
    def do_POST(self):
        data = self.rfile.read(int(self.headers['Content-Length'])).decode()
        receipt = Future()
        self.server.pending.put((self.path, data, receipt))
        status = receipt.result(timeout=95)
        if status is not None:
            self.send_response(status)
            self.end_headers()
        # Otherwise close the connection with no reply, even though the remote file exists.

    def log_message(self, *args):
        pass


def batch(queue, phase, paths, requests):
    values, gates = {}, []
    for _ in paths:
        path, value, gate = queue.get(timeout=30)
        values[path] = value
        gates.append(gate)
    require(set(values) == {'/' + phase + path for path in paths.values()}, 'Unexpected in-flight transaction')
    require(not any(task.done() for task in requests.values()), 'Early client response')
    return {db: values['/' + phase + path] for db, path in paths.items()}, gates


def release(gates, status):
    for gate in gates:
        gate.set_result(status)


def exercise(port, queue, pool, recorder, sources, replicas):
    approved = {}
    for index, key in enumerate(ROUNDS):
        paths = {db: f'/{engine}/sync-{key}' for db, engine in ENGINES.items()}
        before = {db: source.rows() for db, source in sources.items()}
        requests = {db: pool.submit(request, port, 'POST', path, 195) for db, path in paths.items()}
        images, gates = batch(queue, 'prepare', paths, requests)
        require(all(source.rows() == before[db] for db, source in sources.items()), 'Commit before remote write')
        frame = {'sequence': index, 'images': images}
        receipt = recorder.exchange(key + '-prepare', frame)
        if key == 'readonly':
            require(receipt == {'error': 'EACCES'}, 'Expected actual permission failure')
            release(gates, 503)
        else:
            require(receipt == {'digest': digest(encode(frame))}, 'Invalid durable image receipt')
            release(gates, None if key == 'disconnect' else 204)
        if key in ('readonly', 'disconnect'):
            for db, task in requests.items():
                require(task.result(15) == (503, 'prepare'), 'Unrecorded write accepted')
                require(sources[db].rows() == replicas[db].rows() == before[db], 'Denied transaction leaked')
            continue
        ids, gates = batch(queue, 'commit', paths, requests)
        rows = {db: source.rows() for db, source in sources.items()}
        for db, path in paths.items():
            require(path.split('/')[-1].encode() in rows[db], 'Decision sent before DB commit')
            wait_until(db + ' visible on replica', lambda: replicas[db].rows() == rows[db])
        decision = {'prepared': receipt['digest'], 'ids': ids, 'rows': {db: digest(data) for db, data in rows.items()}}
        receipt = recorder.exchange(key + '-commit', decision)
        if key == 'uncertain':
            require(receipt == {'error': 'EACCES'}, 'Expected failed decision write')
            release(gates, 503)
            for db, task in requests.items():
                require(task.result(15) == (503, 'commit'), 'Unconfirmed decision accepted')
                require(call(port, 'POST', paths[db], expected=503) == 'existing', 'Retry bypassed confirmation')
            continue
        require(receipt == {'digest': digest(encode(decision))}, 'Invalid durable decision receipt')
        require(not any(task.done() for task in requests.values()), 'Success before decision receipt')
        release(gates, 204)
        for db, task in requests.items():
            expected = f'{ids[db]}:sync-{key}:NEW'
            require(task.result(15) == (200, expected), 'Incorrect success response')
            approved[paths[db]] = expected
    return approved


def verify_durable(root, databases, cutover):
    recorder = Recorder(root / 'target/durable')
    network = 'jakarta-' + secrets.token_hex(8)
    with ExitStack() as stack:
        docker('network', 'create', network)
        stack.callback(docker, 'network', 'rm', network)
        env, sources = stack.enter_context(databases(replicated=True))
        for name, source in sources.items():
            source.restore(cutover[name])
        replicas = {name: start_replica(source, stack, network) for name, source in sources.items()}
        for name, replica in replicas.items():
            replica.connect({})
            configure(sources[name], replica, network)
        nodes = [*sources.values(), *replicas.values()]
        disks = {volume(db) for db in nodes}
        bridge = stack.enter_context(ThreadingHTTPServer(('127.0.0.1', 0), Bridge))
        bridge.pending = Queue()
        thread = Thread(target=bridge.serve_forever, daemon=True)
        thread.start()
        stack.callback(thread.join)
        stack.callback(bridge.shutdown)
        env['JAKARTA_RECORDER_PORT'] = str(bridge.server_port)
        with ThreadPoolExecutor(max_workers=3) as pool, worker(root, env, 'NEW', 'durable') as (process, port):
            approved = exercise(port, bridge.pending, pool, recorder, sources, replicas)
            docker('kill', '--signal=KILL', *(db.container for db in nodes))
            process.kill()
    require(len(disks) == 6 and disks.isdisjoint(docker('volume', 'ls', '-q').splitlines()), 'Source disks remain')
    records = recorder.exchange('replay', {})['records']
    require(len(records) == 2, 'Unexpected number of confirmed batches')
    with databases() as (env, recovered):
        for name, db in recovered.items():
            db.restore(cutover[name])
        for key, (image, decision) in zip(('first', 'resumed'), records):
            for phase, data in [('prepare', image), ('commit', decision)]:
                require(digest(encode(data)) == recorder.report['receipts'][key + '-' + phase]['digest'],
                        'Replayed data differs from acknowledged data')
            for name, db in recovered.items():
                sql = f"INSERT INTO crud_employee ({','.join(COLUMNS)}) VALUES ({image['images'][name]});"
                if name == 'postgres':
                    sql += f" SELECT setval('crud_employee_id_seq',{int(decision['ids'][name])},true);"
                db.run(db.client, sql.encode())
                require(digest(db.rows()) == decision['rows'][name], name + ': replay mismatch')
        with worker(root, env, 'OLD', 'durable-replay') as (_, port):
            for path, receipt in approved.items():
                require(call(port, 'GET', path) == receipt, 'Missing acknowledged write')
            for engine in ENGINES.values():
                for key in ('readonly', 'disconnect', 'uncertain'):
                    call(port, 'GET', f'/{engine}/sync-{key}', expected=404)
                path = f'/{engine}/sync-recovered'
                require(write(port, path, 'OLD') == call(port, 'GET', path), 'Could not resume writes')
    recorder.report.update(lost_disks=len(disks), approved_recovered=approved)
    persist(root / 'target/durable.json', encode(recorder.report))


if __name__ == '__main__':
    require(REMOTE and HOST == 'Darwin-arm64', 'Expected Apple silicon recording host')
    with ThreadPoolExecutor(max_workers=6) as executor:
        list(executor.map(receive, [f'log-{boot}-jdk{java}' for boot in ('4.1.4', '4.2.1') for java in (17, 21, 25)]))
