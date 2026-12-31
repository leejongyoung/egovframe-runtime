"""Synchronous JPA admission, versioned recovery and loss of all commit evidence."""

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
import hosts
from ledger import KEYS
from ledger_recovery import verify_ledger
from reconciliation import (RevisionOrderError, acknowledge, claim, compare, create_witnesses, encode, inspect_pending,
                            operation, path_for, pending, recover, reject_duplicates, restore_revision)
from replication import configure, docker, promote_if_fenced, start_replica, volume, wait_until
from shipment import digest, persist, relay


ENGINES = {'postgres': 'POSTGRESQL', 'mysql': 'MYSQL', 'mariadb': 'MARIADB'}
ROUNDS = ('first', 'readonly', 'disconnect', 'resumed', 'uncertain', 'revise', 'other', 'undo', 'latest', 'adjust')
EDITS = {'revise': '/sync-uncertain/second', 'undo': '/sync-uncertain/aborted',
         'latest': '/sync-uncertain/third', 'adjust': '/sync-other/second',
         'lostedit': '/sync-uncertain/fourth', 'lostchange': '/sync-other/third'}
UNCONFIRMED = {'uncertain', 'revise', 'other', 'adjust'}
ROLLBACK = {'disconnect', 'undo'}
LOST = ('losta', 'lostb', 'lostedit', 'lostchange')
REMOTE = os.environ.get('GITHUB_ACTIONS') == 'true'
HOST = platform.system() + '-' + platform.machine()
RECORDER_HOSTS = ('Darwin-arm64', 'Darwin-x86_64')


def record(folder, step, data):
    path = folder / step
    unavailable = step == 'readonly-prepare' or (step.endswith('-commit') and step[:-7] in UNCONFIRMED)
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


def dispatch(folder, step, data):
    if step in ('ledger-live', 'ledger-images'):
        keys = KEYS[:2] if step == 'ledger-live' else KEYS
        return {'images': [json.loads((folder / f'ledger-{key}-prepare').read_bytes()) for key in keys]}
    if step in ('scan', 'restart'):
        return {'pending': pending(folder)}
    if step == 'repair':
        proposals = json.loads(data)
        require(len(proposals) == 2 and proposals[0] == proposals[1], 'Conflicting repair plans')
        return {'claims': {pair[0]['prepared']: claim(folder, pair) for pair in zip(*proposals)}}
    if step in ('rescan', 'replay', 'loss'):
        return {'records': replay(folder), 'pending': pending(folder)}
    return record(folder, step, data)


def receive(channel):
    root = Path('recording') / channel
    folder = root / 'store'
    folder.mkdir(parents=True)
    report = {}
    steps = ['ready']
    for key in ROUNDS:
        steps.append(key + '-prepare')
        if key != 'readonly' and key not in ROLLBACK:
            steps.append(key + '-commit')
    steps.extend(['scan', 'restart', 'repair', 'rescan', 'replay'])
    steps.extend(key + '-prepare' for key in LOST)
    steps.append('loss')
    for key in KEYS:
        steps.append(f'ledger-{key}-prepare')
        if key == 'void':
            steps.append('ledger-live')
    for step in [*steps, 'ledger-images']:
        path = root / f'sync-{step}.json'
        relay('receive', path, channel)
        data = path.read_bytes()
        if step == 'ready':
            require(json.loads(data)['sender'] == 'Linux-x86_64', 'Expected a Linux x64 producer')
            result = {'host': HOST}
        else:
            result = dispatch(folder, step, data)
        result['request'] = digest(data)
        if 'records' in result:
            report[step] = {'digest': digest(encode(result['records'])), 'pending': len(result['pending'])}
        elif step in ('scan', 'restart'):
            report[step] = {'pending': len(result['pending'])}
        else:
            report[step] = result
        ack = root / f'synced-{step}.json'
        persist(ack, encode(result))
        relay('publish', ack, channel)
    persist(root / 'report.json', encode(report))
    hosts.serve('mac', root, channel)


class Recorder:
    def __init__(self, folder):
        self.folder = folder
        folder.mkdir()
        self.report = {'sender': HOST, 'remote': REMOTE, 'receipts': {}}
        if REMOTE:
            host = self.exchange('ready', {'sender': HOST})['host']
            require(host in RECORDER_HOSTS and HOST == 'Linux-x86_64', 'Unexpected recorder placement')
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
        else:
            result = dispatch(self.folder, step, data)
        if 'records' in result:
            self.report[step] = digest(encode(result['records']))
        elif step not in ('ready', 'scan', 'restart', 'repair', 'ledger-live', 'ledger-images'):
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
    waiting = {}
    for _ in paths:
        path, value, gate = queue.get(timeout=30)
        waiting[path] = value, gate
    require(set(waiting) == {'/' + phase + path for path in paths.values()}, 'Unexpected in-flight transaction')
    require(not any(task.done() for task in requests.values()), 'Early client response')
    entries = {db: waiting['/' + phase + path] for db, path in paths.items()}
    return ({db: value for db, (value, _) in entries.items()}, {db: gate for db, (_, gate) in entries.items()})


def release(gates, status):
    for gate in gates.values():
        gate.set_result(status)


def exercise(port, queue, pool, recorder, sources, replicas):
    approved = {}
    for index, key in enumerate(ROUNDS):
        frame = {'sequence': index, 'key': 'sync-' + key, 'edit': EDITS.get(key, '')}
        paths = {db: path_for(frame, engine) for db, engine in ENGINES.items()}
        before = {db: source.rows() for db, source in sources.items()}
        requests = {db: pool.submit(request, port, 'POST', path, 195) for db, path in paths.items()}
        images, gates = batch(queue, 'prepare', paths, requests)
        require(all(source.rows() == before[db] for db, source in sources.items()), 'Commit before remote write')
        frame['images'] = images
        receipt = recorder.exchange(key + '-prepare', frame)
        if key == 'readonly':
            require(receipt == {'error': 'EACCES'}, 'Expected actual permission failure')
            release(gates, 503)
        else:
            require(receipt == {'digest': digest(encode(frame))}, 'Invalid durable image receipt')
            release(gates, None if key in ROLLBACK else 204)
        if key == 'readonly' or key in ROLLBACK:
            for db, task in requests.items():
                require(task.result(15) == (503, 'unconfirmed'), 'Unrecorded write accepted')
                require(sources[db].rows() == replicas[db].rows() == before[db], 'Denied transaction leaked')
            continue
        ids, gates = batch(queue, 'commit', paths, requests)
        rows = {db: source.rows() for db, source in sources.items()}
        revisions = {}
        for db, path in paths.items():
            require(rows[db] != before[db] and path.split('/')[-1].encode() in rows[db], 'Missing DB commit')
            wait_until(db + ' visible on replica', lambda: replicas[db].rows() == rows[db])
            sql = f"SELECT revision FROM probe_commit WHERE op_key='{operation(frame)}';"
            revisions[db] = int(sources[db].run(sources[db].client, sql.encode()))
        decision = {'prepared': receipt['digest'], 'ids': ids, 'revisions': revisions,
                    'rows': {db: digest(data) for db, data in rows.items()}}
        receipt = recorder.exchange(key + '-commit', decision)
        if key in UNCONFIRMED:
            require(receipt == {'error': 'EACCES'}, 'Expected failed decision write')
            release(gates, 503)
            for db, task in requests.items():
                require(task.result(15) == (503, 'unconfirmed'), 'Unconfirmed decision accepted')
                require(call(port, 'POST', paths[db], expected=503) == 'existing', 'Retry bypassed confirmation')
            continue
        require(receipt == {'digest': digest(encode(decision))}, 'Invalid durable decision receipt')
        require(not any(task.done() for task in requests.values()), 'Success before decision receipt')
        acknowledge(sources, frame, decision)
        release(gates, 204)
        for db, task in requests.items():
            target = frame['edit'].split('/')[1] if frame['edit'] else frame['key']
            expected = f'{ids[db]}:{target}:NEW'
            require(task.result(15) == (200, expected), 'Incorrect success response')
            approved[paths[db]] = expected
    return approved


def mirror(stack, sources, env):
    network = 'jakarta-' + secrets.token_hex(8)
    docker('network', 'create', network)
    stack.callback(docker, 'network', 'rm', network)
    # Remove connected primaries before deleting their replication network.
    for source in sources.values():
        stack.callback(source.remove)
    replicas = {name: start_replica(source, stack, network) for name, source in sources.items()}
    standby = env.copy()
    for name, replica in replicas.items():
        replica.connect(standby)
        configure(sources[name], replica, network)
    disks = {volume(db) for db in [*sources.values(), *replicas.values()]}
    return replicas, standby, disks


def connect_bridge(stack, env):
    bridge = stack.enter_context(ThreadingHTTPServer(('127.0.0.1', 0), Bridge))
    bridge.pending = Queue()
    thread = Thread(target=bridge.serve_forever, daemon=True)
    thread.start()
    stack.callback(thread.join)
    stack.callback(bridge.shutdown)
    env['JAKARTA_RECORDER_PORT'] = str(bridge.server_port)
    return bridge


def restore_history(recorder, records, cutover, recovered, expected_rows):
    for name, db in recovered.items():
        db.restore(cutover[name])
        create_witnesses(db)
    receipts = recorder.report['receipts']
    require([frame['sequence'] for frame, _ in records] == [0, 3, 4, 5, 6, 8, 9], 'Wrong transaction order')
    for frame, decision in records:
        key = operation(frame).removeprefix('sync-')
        require(digest(encode(frame)) == receipts[key + '-prepare']['digest'] == decision['prepared'],
                'Unrecognized transaction image')
        confirmed = receipts[key + '-commit'].get('digest')
        if not confirmed:
            confirmed = recorder.report['repair'][decision['prepared']]['digest']
        require(digest(encode(decision)) == confirmed, 'Decision hash mismatch')
    latest = next(record for record in records if record[0]['key'] == 'sync-latest')

    def refuse(db):
        before = db.rows()
        try:
            restore_revision(db, *latest)
        except RevisionOrderError:
            require(db.rows() == before, 'Invalid revision changed the DB')
            return
        raise AssertionError('Out-of-order revision accepted')

    for name, db in recovered.items():
        for frame, decision in records:
            restore_revision(db, frame, decision)
            if frame['key'] == 'sync-uncertain':
                refuse(db)  # Revision three before revision two.
        refuse(db)  # Revision three a second time.
        require(digest(db.rows()) == expected_rows[name], name + ': stale final state')
        sql = ("SELECT count(*) FROM crud_employee WHERE (name='sync-uncertain' AND dept='third') "
               "OR (name='sync-other' AND dept='second');")
        require(int(db.run(db.client, sql.encode())) == 2, name + ': later edits lost')
    recorder.report['history'] = [{'key': frame['key'], 'sequence': frame['sequence'],
                                   'revisions': decision['revisions']} for frame, decision in records]


def lose_evidence(recorder, sources, replicas, queue, port):
    # Only prepares leave these hosts. Never send even a failed commit message to the artifact service.
    with ThreadPoolExecutor(max_workers=len(sources)) as pool:
        for index, key in enumerate(LOST):
            frame = {'sequence': len(ROUNDS) + index, 'key': 'sync-' + key, 'edit': EDITS.get(key, '')}
            paths = {db: path_for(frame, engine) for db, engine in ENGINES.items()}
            requests = {db: pool.submit(request, port, 'POST', path, 195) for db, path in paths.items()}
            frame['images'], gates = batch(queue, 'prepare', paths, requests)
            receipt = recorder.exchange(key + '-prepare', frame)
            require(receipt == {'digest': digest(encode(frame))}, 'Missing external prepare')
            # One committed and one aborted transaction of each kind per engine.
            committed = {name: path for i, (name, path) in enumerate(paths.items()) if i % 2 == index % 2}
            for name, gate in gates.items():
                gate.set_result(204 if name in committed else None)
            _, after = batch(queue, 'commit', committed, {name: requests[name] for name in committed})
            release(after, None)
            for task in requests.values():
                require(task.result(15) == (503, 'unconfirmed'), 'Caller could distinguish the lost outcomes')
    # Check pre-loss counts only. Never give the recovery process the key-to-outcome mapping.
    query = (b"SELECT COUNT(*) FROM probe_commit p JOIN crud_employee e ON p.employee_id=e.id "
             b"WHERE p.op_key IN ('sync-losta','sync-lostb','sync-lostedit','sync-lostchange') "
             b"AND p.confirmed=0 GROUP BY p.revision=1;")
    for name, db in sources.items():
        require(db.run(db.client, query).splitlines() == [b'1', b'1'], 'Expected one insert and one edit')
        replica = replicas[name]
        wait_until(name + ' final witnesses', lambda: replica.run(replica.client, query).splitlines() == [b'1', b'1'])


def verify_loss(root, databases, recorder, baseline, approved):
    archive = recorder.exchange('loss', {})
    require(recorder.report['loss'] == recorder.report['replay'], 'Commit record escaped the fault boundary')
    with databases() as (env, restored):
        for name, db in restored.items():
            db.restore(baseline[name])
        decisions, states = compare(archive['pending'], restored)
        unknown = [frame for frame in archive['pending'] if frame['sequence'] >= len(ROUNDS)]
        require({operation(f) for f in unknown} == {'sync-' + key for key in LOST}, 'Lost prepares')
        require(not decisions and len(states) == len(LOST) + len(ROLLBACK)
                and all(set(v.values()) == {'absent'} for v in states.values()), 'Prepare alone became a decision')
        for frame in archive['pending']:
            key = operation(frame)
            require(digest(encode(frame)) == recorder.report['receipts'][key[5:] + '-prepare']['digest'],
                    'Changed prepare after loss')
            for db in restored.values():
                db.run(db.client, f"INSERT INTO probe_hold VALUES ('{key}');".encode())
        # Persist the hold across writer restarts. Neither a retry nor another scan can prove the missing outcome.
        with ExitStack() as stack:
            guarded = env.copy()
            connect_bridge(stack, guarded)
            for cycle in (1, 2):
                with worker(root, guarded, 'NEW', f'loss-{cycle}') as (_, port):
                    for engine in ENGINES.values():
                        for frame in unknown:
                            path = path_for(frame, engine)
                            if not frame['edit']:
                                call(port, 'GET', path, expected=404)
                            require(call(port, 'POST', path, expected=503) == 'held', 'Retry recreated unknown write')
                require(not compare(archive['pending'], restored)[0], 'Second scan invented evidence')
        for name, db in restored.items():
            require(db.rows() == baseline[name][0], 'Unconfirmed transaction leaked into restored state')
        with worker(root, dict(env, JAKARTA_CHECK_HOLDS='true'), 'OLD', 'durable-replay') as (_, port):
            for engine in ENGINES.values():
                for key in ('first', 'resumed', 'uncertain', 'other'):
                    path = f'/{engine}/sync-{key}'
                    require(call(port, 'GET', path) == approved[path], 'Lost approved row')
                for frame in unknown:
                    require(call(port, 'POST', path_for(frame, engine), expected=503) == 'held',
                            'Legacy writer bypassed unresolved operation')
                for key in ('readonly', 'disconnect'):
                    call(port, 'GET', f'/{engine}/sync-{key}', expected=404)
                path = f'/{engine}/sync-recovered'
                require(write(port, path, 'OLD') == call(port, 'GET', path), 'Could not resume writes')
    recorder.report['evidence_loss'] = {'states': states, 'decisions': len(decisions),
                                        'pending': len(archive['pending']), 'unknown': len(unknown)}


def verify_durable(root, databases, cutover):
    recorder = Recorder(root / 'target/durable')
    expected_keys = {'sync-' + key for key in UNCONFIRMED}
    with ExitStack() as stack:
        env, sources = stack.enter_context(databases(replicated=True))
        for name, source in sources.items():
            source.restore(cutover[name])
            create_witnesses(source)
        replicas, standby, disks = mirror(stack, sources, env)
        bridge = connect_bridge(stack, env)
        with ThreadPoolExecutor(max_workers=3) as pool, worker(root, env, 'NEW', 'durable') as (process, port):
            approved = exercise(port, bridge.pending, pool, recorder, sources, replicas)
            process.kill()
        # No pending request or transaction image is carried across the writer restart.
        committed_rows = {name: digest(db.rows()) for name, db in sources.items()}
        inspect_pending(recorder, sources, replicas, expected_keys)
        pairs = {name: (volume(db), volume(replicas[name])) for name, db in sources.items()}
        docker('kill', '--signal=KILL', *(db.container for db in sources.values()))
        for name, source in sources.items():
            source.remove()
            require(promote_if_fenced(source, replicas[name], *pairs[name]), 'Primary not fenced')
        standby['JAKARTA_RECORDER_PORT'] = str(bridge.server_port)
        with worker(root, standby, 'NEW', 'reconcile') as (process, port):
            repaired = recover(recorder, replicas, ENGINES, port, expected_keys)
            approved.update(repaired)
            expected_rows = {name: digest(db.rows()) for name, db in replicas.items()}
            require(expected_rows == committed_rows, 'Drift control changed the final committed rows')
            docker('kill', '--signal=KILL', *(db.container for db in replicas.values()))
            process.kill()
    require(len(disks) == 6 and disks.isdisjoint(docker('volume', 'ls', '-q').splitlines()), 'Source disks remain')
    archive = recorder.exchange('replay', {})
    records = archive['records']
    require(len(records) == 7 and len(archive['pending']) == 2 and recorder.report['rescan'] == recorder.report['replay'],
            'Reconciliation changed after loss of both databases')
    with ExitStack() as stack:
        env, recovered = stack.enter_context(databases(replicated=True))
        restore_history(recorder, records, cutover, recovered, expected_rows)
        baseline = {name: db.checkpoint() for name, db in recovered.items()}
        copies, _, loss_disks = mirror(stack, recovered, env)
        bridge = connect_bridge(stack, env)
        with worker(root, env, 'NEW', 'retry') as (process, port):
            reject_duplicates(port, approved, recovered, len(records))
            lose_evidence(recorder, recovered, copies, bridge.pending, port)
            docker('kill', '--signal=KILL', *(db.container for db in [*recovered.values(), *copies.values()]))
            process.kill()
    require(len(loss_disks) == 6 and loss_disks.isdisjoint(docker('volume', 'ls', '-q').splitlines()),
            'Commit evidence may still be present')
    verify_loss(root, databases, recorder, baseline, approved)
    recorder.report['evidence_loss']['lost_disks'] = len(loss_disks)
    recorder.report.update(lost_disks=len(disks), confirmed_recovered=approved, reconciled=repaired)
    verify_ledger(root, databases, cutover, recorder, ENGINES, connect_bridge)
    persist(root / 'target/durable.json', encode(recorder.report))


if __name__ == '__main__':
    require(REMOTE and HOST in RECORDER_HOSTS, 'Expected a separate macOS recording host')
    with ThreadPoolExecutor(max_workers=6) as executor:
        list(executor.map(receive, [f'log-{boot}-jdk{java}' for boot in ('4.1.4', '4.2.1') for java in (17, 21, 25)]))
