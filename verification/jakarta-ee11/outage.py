"""Pools and a JTA coordinator that outlive a killed or silent database, without restarting the JVM."""

from collections import Counter
from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
import json
import socket
import subprocess
import tempfile
from pathlib import Path
from threading import Event, Thread
import time

from continuity import java, request, require
from pooled import ENGINES, participants
from replication import admin, docker, wait_until
from reconciliation import encode
from shipment import persist


# Longer than two full pool waits, so every client meets the outage with a request of its own.
CRASH = 8
SILENCE = 25
LONGEST = 20
CLIENTS = 2


class Link:
    """A fixed address in front of one database. Published ports change when a container restarts."""

    def __init__(self, port):
        self.backend = port
        self.flowing = Event()
        self.flowing.set()
        self.answering = Event()
        self.answering.set()
        self.server = socket.create_server(('127.0.0.1', 0))
        self.port = self.server.getsockname()[1]
        Thread(target=self.accept, daemon=True).start()

    def accept(self):
        while True:
            try:
                client, _ = self.server.accept()
            except OSError:
                return
            Thread(target=self.connect, args=(client,), daemon=True).start()

    def connect(self, client):
        self.flowing.wait()
        try:
            server = socket.create_connection(('127.0.0.1', self.backend), timeout=5)
        except OSError:
            client.close()
            return
        server.settimeout(None)
        for source, target, gates in ((client, server, (self.flowing,)),
                                      (server, client, (self.flowing, self.answering))):
            Thread(target=self.pump, args=(source, target, gates), daemon=True).start()

    def pump(self, source, target, gates):
        try:
            while data := source.recv(65536):
                # Silence, not a reset: both peers keep an apparently healthy connection.
                for gate in gates:
                    gate.wait()
                target.sendall(data)
            # Only this direction has ended; the peer may still be reading the other one.
            target.shutdown(socket.SHUT_WR)
        except OSError:
            for end in (source, target):
                try:
                    end.shutdown(socket.SHUT_RDWR)
                except OSError:
                    pass

    def close(self):
        self.flowing.set()
        self.answering.set()
        self.server.close()


@contextmanager
def links(env, dbs):
    with ExitStack() as stack:
        routed, opened = env.copy(), {}
        for name, engine in ENGINES.items():
            opened[name] = Link(int(env[f'JAKARTA_{engine}_PORT']))
            stack.callback(opened[name].close)
            routed[f'JAKARTA_{engine}_PORT'] = str(opened[name].port)
        yield routed, opened


@contextmanager
def pools(root, env, mode, store, label):
    log = root / f'target/pools-{label}.log'
    with tempfile.TemporaryDirectory() as folder, log.open('w') as output:
        ready = Path(folder) / 'port'
        command = [*java(root / 'target/migrate-reports'), 'probe.jpa.PoolServer', mode, ready, store]
        with subprocess.Popen(command, env=env, cwd=store.parent, stdout=output, stderr=subprocess.STDOUT) as process:
            try:
                deadline = time.monotonic() + 90
                while not (ready.exists() and ready.stat().st_size):
                    require(process.poll() is None and time.monotonic() < deadline,
                            f'{label}: {log.read_text()[-3500:]}')
                    time.sleep(0.1)
                yield process, int(ready.read_text())
            finally:
                process.kill()


def ask(port, *parts, timeout=60):
    status, text = request(port, 'POST', '/' + '/'.join(parts), timeout)
    return status, json.loads(text)


def told(port, *parts, timeout=60):
    status, answer = ask(port, *parts, timeout=timeout)
    require(status == 200, f'{parts}: {answer}')
    return answer


class Load:
    """Two clients per target. Each name is submitted once and never retried."""

    def __init__(self, port, targets, prefix):
        self.port, self.prefix, self.results, self.stopped = port, prefix, [], Event()
        self.pool = ThreadPoolExecutor(max_workers=2 * len(targets))
        self.tasks = [self.pool.submit(self.run, target, client) for target in targets for client in range(CLIENTS)]

    def run(self, target, client):
        number = 0
        while not self.stopped.is_set():
            name = f'{self.prefix}-{client}-{number}'
            started = time.monotonic()
            status, answer = ask(self.port, 'write', target, name)
            self.results.append({'target': target, 'name': name, 'ok': status == 200, 'answer': answer,
                                 'start': started, 'end': time.monotonic()})
            number += 1
            time.sleep(0.02)

    def recovered(self, targets, since, streak=10):
        for target in targets:
            tail = sorted((r for r in self.results if r['target'] == target and r['start'] > since),
                          key=lambda r: r['end'])[-streak:]
            if len(tail) < streak or not all(r['ok'] for r in tail):
                return False
        return True

    def stop(self):
        self.stopped.set()
        for task in self.tasks:
            task.result(timeout=60)
        self.pool.shutdown()
        return self.results


def stored(db, prefix):
    sql = f"SELECT name FROM crud_employee WHERE name LIKE '{prefix}-%';"
    return Counter(db.run(db.client, sql.encode()).decode().split())


def kill(*dbs):
    docker('kill', '--signal=KILL', *(db.container for db in dbs))


def restart(env, dbs, opened, names):
    docker('start', *(dbs[name].container for name in names))
    for name in names:
        dbs[name].connect(env)
        opened[name].backend = int(env[f'JAKARTA_{ENGINES[name]}_PORT'])


def recover(port):
    # Branches younger than the orphan interval are left alone by the first passes.
    started = time.monotonic()
    for _ in range(3):
        told(port, 'scan', timeout=240)
        time.sleep(1.2)
    return round(time.monotonic() - started, 1)


def records(store):
    """Transactions Narayana still considers unfinished in its file store."""
    return sum(path.is_file() for path in store.rglob('AtomicAction/*'))


def judge(results, began, ending, restored, targets):
    report = {}
    for target in targets:
        mine = [r for r in results if r['target'] == target]
        during = [r for r in mine if r['start'] > began and r['end'] < ending]
        after = [r for r in mine if r['start'] > restored]
        require(len(during) >= CLIENTS, f'{target}: requests did not end during the outage')
        require(not any(r['ok'] for r in during), f'{target}: success reported without a database')
        longest = max(r['end'] - r['start'] for r in mine)
        require(longest < LONGEST, f'{target}: request held for {longest:.1f} s')
        report[target] = {'failed_during': dict(Counter(r['answer'] for r in during)), 'longest_s': round(longest, 2),
                          'failed_after': sum(not r['ok'] for r in after),
                          'first_success_ms': round((min(r['end'] for r in after if r['ok']) - restored) * 1000)}
    return report


def audit(results, dbs, prefix, coordinated):
    rows = {name: stored(db, prefix) for name, db in dbs.items()}
    report = {}
    for name, engine in ENGINES.items():
        mine = [r for r in results if r['target'] in (engine, 'ALL')]
        acknowledged = {r['name'] for r in mine if r['ok']}
        require(set(rows[name].values()) <= {1}, f'{prefix} {name}: duplicated rows')
        require(acknowledged <= set(rows[name]), f'{prefix} {name}: acknowledged rows lost')
        require(not participants(dbs[name]), f'{prefix} {name}: branch left in doubt')
        report[name] = {'acknowledged': len(acknowledged), 'refused': len(mine) - len(acknowledged),
                        'refused_but_stored': len(set(rows[name]) - acknowledged)}
    if coordinated:
        require(rows['postgres'] == rows['mysql'] == rows['mariadb'], f'{prefix}: partial global commit')
    return report


def under_load(port, store, env, dbs, opened, victims, targets, prefix, silent):
    load = Load(port, targets, prefix)
    try:
        time.sleep(2)
        if silent:
            for name in victims:
                opened[name].flowing.clear()
        else:
            kill(*(dbs[name] for name in victims))
        began = time.monotonic()
        time.sleep(SILENCE if silent else CRASH)
        ending = time.monotonic()
        if silent:
            for name in victims:
                opened[name].flowing.set()
        else:
            restart(env, dbs, opened, victims)
        restored = time.monotonic()
        wait_until(f'{prefix}: pool did not reconnect', lambda: load.recovered(targets, restored))
    finally:
        results = load.stop()
    coordinator = {}
    if targets == ['ALL']:
        coordinator = {'recovery_s': recover(port), 'records_left': records(store)}
    capacity = told(port, 'capacity')
    require(set(capacity.values()) == {3}, f'{prefix}: pool lost capacity {capacity}')
    return {'requests': judge(results, began, ending, restored, targets),
            'rows': audit(results, dbs, prefix, targets == ['ALL']), **coordinator}


def failures_until_success(port, target, prefix):
    """Stale connections are met by the first callers when nobody used the pool during the outage."""
    for attempt in range(40):
        status, _ = ask(port, 'write', target, f'{prefix}-{attempt}')
        if status == 200:
            return attempt
    raise AssertionError(f'{prefix}: pool never recovered')


def at_commit(port, store, env, dbs, opened, name, prefix, fault):
    """Break one database after the commit decision, exactly before its XA COMMIT is sent."""
    point = ENGINES[name] + '-commit'
    told(port, 'arm', point)
    with ThreadPoolExecutor(max_workers=1) as pool:
        sent = pool.submit(ask, port, 'write', 'ALL', f'{prefix}-0')
        wait_until(point, lambda: told(port, 'held') == point)
        if fault == 'reply':
            # The server commits; the coordinator never hears about it.
            opened[name].answering.clear()
        else:
            kill(dbs[name])
        told(port, 'release')
        status, answer = sent.result(timeout=60)
    if fault == 'reply':
        require(stored(dbs[name], prefix) == {f'{prefix}-0': 1}, f'{name}: commit did not reach the server')
        opened[name].answering.set()
    else:
        restart(env, dbs, opened, [name])
    before = {n: sum(stored(db, prefix).values()) for n, db in dbs.items()}
    seconds = recover(port)
    after = {n: sum(stored(db, prefix).values()) for n, db in dbs.items()}
    return {'answer': answer, 'acknowledged': status == 200, 'before_recovery': before, 'after_recovery': after,
            'in_doubt': {n: len(participants(db)) for n, db in dbs.items()},
            'recovery_s': seconds, 'records_left': records(store)}


def settle(db, name, others):
    """What an operator has to do by hand: follow the outcome the other databases already have."""
    if db.engine == 'postgres':
        gid = db.run(db.client, b'SELECT gid FROM pg_prepared_xacts;').decode().strip()
        db.run(db.client, f"{'COMMIT' if others else 'ROLLBACK'} PREPARED '{gid}';".encode())
    else:
        xid = admin(db, "XA RECOVER FORMAT='SQL';").strip().split('\t')[-1]
        admin(db, f"XA {'COMMIT' if others else 'ROLLBACK'} {xid};")
    return {'decision': 'commit' if others else 'rollback', 'rows': sum(stored(db, name).values()),
            'in_doubt': len(participants(db))}


def verify_outage(root, databases, cutover):
    report = {}
    with databases(prepared=True) as (env, dbs), links(env, dbs) as (routed, opened):
        for name, db in dbs.items():
            db.restore(cutover[name])
        admin(dbs['mysql'], "GRANT XA_RECOVER_ADMIN ON *.* TO 'probe'@'%';")

        @contextmanager
        def running(mode, drill):
            # A log of its own: records left by one drill would slow down every later recovery.
            store = root / f'target/outage/{mode}-{drill}/store'
            store.mkdir(parents=True)
            with pools(root, routed, mode, store, f'{mode}-{drill}') as (_, port):
                told(port, 'capacity')
                yield port, store

        for mode in ('dbcp', 'hikari', 'jta'):
            coordinated = mode == 'jta'
            targets = ['ALL'] if coordinated else list(ENGINES.values())
            with running(mode, 'idle') as (port, _):
                kill(*dbs.values())
                restart(env, dbs, opened, ENGINES)
                idle = {target: failures_until_success(port, target, f'{mode}-idle') for target in targets}
                require(not any(idle.values()), f'{mode}: stale connection reached the application {idle}')
            result = {'idle_restart_failures': idle}
            for fault in ('crash', 'silence'):
                for victims in [[name] for name in ENGINES] if coordinated else [list(ENGINES)]:
                    key = f'{fault}-{victims[0]}' if coordinated else fault
                    with running(mode, key) as (port, store):
                        result[key] = under_load(port, store, env, dbs, opened, victims, targets, f'{mode}-{key}',
                                                 fault == 'silence')
            if coordinated:
                for fault in ('kill', 'reply'):
                    for name in ENGINES:
                        key = f'commit-{fault}-{name}'
                        with running(mode, key) as (port, store):
                            outcome = at_commit(port, store, env, dbs, opened, name, f'{mode}-{key}', fault)
                        require(set(outcome['after_recovery'].values()) == {1}
                                and not any(outcome['in_doubt'].values()), f'{key}: {outcome}')
                        result[key] = outcome
            report[mode] = result
            print('Outage:', json.dumps({mode: result}), flush=True)

        # The same faults with the settings the libraries ship. Recorded, not required: fixes belong upstream.
        with running('dbcp-default', 'silence') as (port, _), ThreadPoolExecutor(max_workers=1) as pool:
            opened['mariadb'].flowing.clear()
            started = time.monotonic()
            sent = pool.submit(ask, port, 'write', 'MARIADB', 'shipped-silence-0')
            time.sleep(SILENCE)
            held = not sent.done()
            opened['mariadb'].flowing.set()
            sent.result(timeout=60)
            report['dbcp-default'] = {'mariadb_held_through_silence': held,
                                      'released_after_s': round(time.monotonic() - started, 1)}
        with running('jta-default', 'commit') as (port, store):
            kill(*dbs.values())
            restart(env, dbs, opened, ENGINES)
            shipped = {'idle_restart_failures': failures_until_success(port, 'ALL', 'shipped-idle')}
            for name in ENGINES:
                prefix = f'shipped-commit-{name}'
                outcome = at_commit(port, store, env, dbs, opened, name, prefix, 'kill')
                if outcome['in_doubt'][name]:
                    others = [count for n, count in outcome['after_recovery'].items() if n != name]
                    require(others[0] == others[1], f'{prefix}: no single outcome to follow')
                    outcome['by_hand'] = settle(dbs[name], prefix, others[0])
                require(len({sum(stored(db, prefix).values()) for db in dbs.values()}) == 1, f'{prefix}: still partial')
                shipped[prefix] = outcome
                # The next drill must not trip over connections this one left stale.
                failures_until_success(port, 'ALL', prefix + 'warm')
            report['jta-default'] = shipped
        print('Outage:', json.dumps({key: report[key] for key in ('dbcp-default', 'jta-default')}), flush=True)
    persist(root / 'target/outage.json', encode(report))
