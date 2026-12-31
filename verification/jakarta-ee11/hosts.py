"""Majority-durable decisions on three separately hosted machines.

One coordinator writes each decision once. This is not a consensus protocol: concurrent proposers are
covered by the etcd drill. Hosted runners cannot reach each other, so messages travel as run artifacts.
"""

from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import errno
import json
import os
from pathlib import Path
import platform
import subprocess
import time

from continuity import require, worker
from reconciliation import create_witnesses, encode, operation
from replication import docker, volume
from shipment import digest, persist, relay


SITES = {'x64': 'Linux-x86_64', 'arm64': 'Linux-aarch64', 'mac': 'Darwin-x86_64'}
MAJORITY = 2
REMOTE = os.environ.get('GITHUB_ACTIONS') == 'true'


def identity():
    """Hardware as reported by the guest, and a hash that changes with every kernel boot."""
    if platform.system() == 'Darwin':
        cpu, boot = (subprocess.check_output(['sysctl', '-n', key], text=True).strip()
                     for key in ('machdep.cpu.brand_string', 'kern.bootsessionuuid'))
    else:
        fields = dict(line.split(':', 1) for line in Path('/proc/cpuinfo').read_text().splitlines() if ':' in line)
        fields = {key.strip(): value.strip() for key, value in fields.items()}
        cpu = fields.get('model name') or f"implementer {fields['CPU implementer']} part {fields['CPU part']}"
        boot = Path('/proc/sys/kernel/random/boot_id').read_text()
    return {'host': platform.system() + '-' + platform.machine(), 'cpu': cpu, 'boot': digest(boot.encode())}


class Replica:
    def __init__(self, folder):
        self.folder = folder
        folder.mkdir(parents=True)

    def handle(self, message):
        action = message['action']
        if action == 'identify':
            return identity()
        if action == 'leave':
            return {'entries': len(list(self.folder.iterdir()))}
        if action == 'read':
            return {'entries': [json.loads(path.read_bytes()) for path in sorted(self.folder.iterdir())]}
        require(action in ('store', 'store-readonly'), 'Unknown request')
        entry = message['entry']
        require(entry['decision']['prepared'] == digest(encode(entry['frame'])), 'Unbound decision')
        path = self.folder / operation(entry['frame'])
        if path.exists():
            return {'status': 'duplicate' if path.read_bytes() == encode(entry) else 'conflict'}
        if action == 'store-readonly':
            self.folder.chmod(0o500)
        try:
            persist(path, encode(entry))
        except PermissionError as error:
            require(action == 'store-readonly' and error.errno == errno.EACCES, 'Unexpected storage failure')
            return {'status': 'EACCES'}
        finally:
            self.folder.chmod(0o700)
        require(action == 'store' and path.read_bytes() == encode(entry), 'Read-back mismatch')
        return {'status': 'stored'}


def serve(site, folder, channel=None):
    """Answer one coordinator until it releases this host."""
    replica, log = Replica(folder / 'replica'), []
    while True:
        path = folder / f'host-{site}-{len(log)}.json'
        relay('receive', path, channel)
        data = path.read_bytes()
        message = json.loads(data)
        result = replica.handle(message)
        log.append({'action': message['action'], 'request': digest(data), 'at': time.time(),
                    'result': digest(encode(result))})
        ack = folder / f'hosted-{site}-{len(log) - 1}.json'
        persist(ack, encode({'request': digest(data), 'result': result}))
        relay('publish', ack, channel)
        if message['action'] == 'leave':
            persist(folder / 'replica.json', encode({'site': site, **identity(), 'log': log}))
            return


class Hosts:
    def __init__(self, folder):
        self.folder = folder
        self.sent = dict.fromkeys(SITES, 0)
        self.live = list(SITES)
        self.local = {} if REMOTE else {site: Replica(folder / site) for site in SITES}

    def send(self, site, message):
        number = self.sent[site]
        self.sent[site] += 1
        if not REMOTE:
            return self.local[site].handle(message)
        data = encode(message)
        path = self.folder / f'host-{site}-{number}.json'
        persist(path, data)
        relay('publish', path)
        ack = self.folder / f'hosted-{site}-{number}.json'
        relay('receive', ack)
        response = json.loads(ack.read_bytes())
        require(response['request'] == digest(data), 'Receipt for a different request')
        return response['result']

    def all(self, messages):
        with ThreadPoolExecutor(max_workers=len(SITES)) as pool:
            tasks = {site: pool.submit(self.send, site, message) for site, message in messages.items()}
            return {site: task.result() for site, task in tasks.items()}

    def store(self, entry, readonly=()):
        replies = self.all({site: {'action': 'store-readonly' if site in readonly else 'store', 'entry': entry}
                            for site in self.live})
        states = {site: reply['status'] for site, reply in replies.items()}
        require('conflict' not in states.values(), f'Conflicting decision: {states}')
        copies = sum(state in ('stored', 'duplicate') for state in states.values())
        return {'status': 'stored' if copies >= MAJORITY else 'no-quorum', 'digest': digest(encode(entry)),
                'copies': copies}

    def read(self):
        # Any committed decision is on two of three hosts, so any two hosts must reveal it.
        require(len(self.live) >= MAJORITY, 'Cannot decide without a majority')
        replies = self.all({site: {'action': 'read'} for site in self.live})
        found = {}
        for site, reply in replies.items():
            for entry in reply['entries']:
                key = operation(entry['frame'])
                require(found.setdefault(key, (entry, []))[0] == entry, key + ': replicas disagree')
                found[key][1].append(site)
        return found

    def release(self, site):
        self.live.remove(site)
        return self.send(site, {'action': 'leave'})


def await_host_loss():
    """A hosted virtual machine is discarded with its job; wait for GitHub to report that."""
    run = '/'.join(['repos', os.environ['GITHUB_REPOSITORY'], 'actions/runs', os.environ['GITHUB_RUN_ID'],
                    'attempts', os.environ['GITHUB_RUN_ATTEMPT'], 'jobs?per_page=100'])
    deadline = time.monotonic() + 300
    while time.monotonic() < deadline:
        jobs = json.loads(subprocess.check_output(['gh', 'api', run]))['jobs']
        job, = [item for item in jobs if item['name'] == os.environ['PEER_JOB']]
        if job['status'] == 'completed':
            require(job['conclusion'] == 'success', 'Peer host failed before its planned loss')
            return {'job': job['id'], 'runner': job['runner_name'], 'completed_at': job['completed_at']}
        time.sleep(5)
    raise TimeoutError('Peer host is still running')


def exercise(root, env, dbs, hosts, queue, pool):
    from quorum_jpa import begin, interrupt, resolve, success

    report = {'hosts': hosts.all({site: {'action': 'identify'} for site in SITES})}
    if REMOTE:
        require({site: seen['host'] for site, seen in report['hosts'].items()} == SITES, 'Unexpected placement')
        boots = {identity()['boot'], *(seen['boot'] for seen in report['hosts'].values())}
        require(len(boots) == 4, 'Shared kernel')

    def exchange(step, entry):
        report[step] = hosts.store(entry)
        return report[step]

    with worker(root, env, 'NEW', 'hosts-primary') as (process, port):
        success(exchange, 'first', begin(pool, queue, dbs, port, 'spread', 0), queue, dbs, 3)
        # Lose one machine for good, not just its process.
        report['released'] = hosts.release('x64')
        report['lost'] = await_host_loss() if REMOTE else None
        edit, _, tasks, gates = begin(pool, queue, dbs, port, 'moved', 1, '/sync-spread/relocated')
        require(exchange('edit', edit)['copies'] == MAJORITY, 'Two hosts did not confirm the edit')
        interrupt(process, tasks, gates)
    found = hosts.read()
    require(found['sync-moved'] == (edit, hosts.live), 'Decision not on both surviving hosts')
    resolve(dbs, found['sync-moved'][0])

    # One confirmation is not enough to approve, but it may already be binding elsewhere.
    with worker(root, env, 'NEW', 'hosts-doubt') as (process, port):
        doubt, _, tasks, gates = begin(pool, queue, dbs, port, 'doubt', 2)
        before = {name: db.rows() for name, db in dbs.items()}
        report['doubt'] = hosts.store(doubt, readonly=('arm64',))
        require(report['doubt']['status'] == 'no-quorum' and report['doubt']['copies'] == 1, 'Minority approved')
        interrupt(process, tasks, gates)
    require(all(db.rows() == before[name] for name, db in dbs.items()), 'Minority decision became visible')
    found = hosts.read()
    require(found['sync-doubt'] == (doubt, ['mac']), 'Lost the only copy')
    # Write the found decision back before acting on it, so a later reader cannot miss it.
    require(exchange('settled', found['sync-doubt'][0])['copies'] == MAJORITY, 'Decision not completed')
    resolve(dbs, doubt)

    with worker(root, env, 'NEW', 'hosts-orphan') as (process, port):
        orphan, _, tasks, gates = begin(pool, queue, dbs, port, 'orphan', 3)
        interrupt(process, tasks, gates)
    require('sync-orphan' not in hosts.read(), 'Unsent decision exists')
    aborted = dict(orphan, outcome='rollback')
    require(exchange('aborted', aborted)['copies'] == MAJORITY, 'Rollback not durable')
    resolve(dbs, aborted)
    return report


def verify_hosts(root, databases, cutover):
    from durable import connect_bridge
    from quorum_jpa import rebuild

    folder = root / 'target/hosts'
    folder.mkdir()
    hosts = Hosts(folder)
    with ExitStack() as stack:
        with databases(prepared=True) as (env, dbs), ThreadPoolExecutor(max_workers=3) as pool:
            for name, db in dbs.items():
                db.restore(cutover[name])
                create_witnesses(db)
            env['JAKARTA_QUORUM'] = 'true'
            queue = connect_bridge(stack, env).pending
            report = exercise(root, env, dbs, hosts, queue, pool)
            expected = {name: digest(db.rows()) for name, db in dbs.items()}
            volumes = {volume(db) for db in dbs.values()}
            docker('kill', '--signal=KILL', *(db.container for db in dbs.values()))
        require(volumes.isdisjoint(docker('volume', 'ls', '-q').splitlines()), 'Source survived')
        found = hosts.read()
        require(all(sites == hosts.live for _, sites in found.values()), 'Surviving hosts differ')
        entries = sorted((entry for entry, _ in found.values()), key=lambda entry: entry['frame']['sequence'])
        require([entry['outcome'] for entry in entries] == ['commit', 'commit', 'commit', 'rollback'], 'Lost decision')
        rebuild(root, databases, cutover, entries, expected, env['JAKARTA_RECORDER_PORT'], 'hosts')
        for site in list(hosts.live):
            hosts.release(site)
    report.update(remote=REMOTE, sender=identity(), entries=entries, lost_volumes=len(volumes), final_rows=expected)
    persist(root / 'target/hosts.json', encode(report))
    print('Decision hosts:', json.dumps({k: report[k] for k in ('hosts', 'lost', 'doubt')}), flush=True)


if __name__ == '__main__':
    require(REMOTE and identity()['host'] == SITES['arm64'], 'Expected the separate arm64 host')
    channels = [f'log-{boot}-jdk{java}' for boot in ('4.1.4', '4.2.1') for java in (17, 21, 25)]
    with ThreadPoolExecutor(max_workers=len(channels)) as executor:
        list(executor.map(lambda channel: serve('arm64', Path('witness') / channel, channel), channels))
