"""One recovery epoch. No expiry-based takeover of a possibly live writer."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
import json
import secrets
import subprocess

from continuity import call, require, worker, write
from disaster import reject_write, restore_archive
from replication import admin, docker, pg, volume, wait_until
from shipment import inserts


ETCD = ('gcr.io/etcd-development/etcd:v3.5.21@'
        'sha256:fd158fbe55240e252947bbd2e8dddc217997ff43978071fac2bd202b6ad15c03')


def bridge(stack, internal=False):
    name = 'jakarta-' + secrets.token_hex(8)
    docker('network', 'create', *(['--internal'] if internal else []), name)
    stack.callback(docker, 'network', 'rm', name)
    return name


def ctl(member, *args, data=None):
    # The launcher never supplies a fallback endpoint on the other side of a cut.
    return subprocess.run(['docker', 'exec', '-i', member, '/usr/local/bin/etcdctl',
                           '--endpoints=http://127.0.0.1:2379', '--command-timeout=3s', *args],
                          text=True, input=data, capture_output=True, timeout=12)


def discard(member):
    # A drill may already have destroyed this member together with its volume.
    if docker('ps', '-aq', '--filter', 'id=' + member):
        docker('rm', '-fv', member)


def start_member(stack, network, name, peers, state='new'):
    initial = ','.join(f'{peer}={url}' for peer, url in peers.items())
    member = docker('run', '-d', '--network', network, '--network-alias', name, '-v', '/tmp/etcd',
                    ETCD, '/usr/local/bin/etcd', '--name', name, '--data-dir', '/tmp/etcd/data',
                    '--initial-cluster', initial, '--initial-cluster-state', state,
                    '--initial-cluster-token', network,
                    '--initial-advertise-peer-urls', peers[name], '--listen-peer-urls', 'http://0.0.0.0:2380',
                    '--listen-client-urls', 'http://127.0.0.1:2379',
                    '--advertise-client-urls', 'http://127.0.0.1:2379')
    stack.callback(discard, member)
    return member


def cluster(stack, network):
    peers = {name: f'http://{name}:2380' for name in ('east', 'west', 'witness')}
    members = {name: start_member(stack, network, name, peers) for name in peers}
    for member in members.values():
        wait_until('etcd quorum bootstrap', lambda: ctl(member, 'endpoint', 'health').returncode == 0)
    return members


def seal(db, readonly):
    value = 'on' if readonly else 'off'
    if db.engine == 'postgres':
        pg(db, 'SET default_transaction_read_only=off;\n'
               f'ALTER DATABASE jakarta_probe SET default_transaction_read_only={value};')
    else:
        admin(db, f'SET GLOBAL read_only={value};')
    if readonly:
        reject_write(db)


def claim(member, site, db):
    key = '/owner/' + db.engine
    # A partitioned member may answer a local read but cannot complete a ReadIndex.
    # Never submit a potentially pending ownership change without a live quorum.
    probe = ctl(member, 'get', '--consistency=l', key)
    if probe.returncode:
        status = ctl(member, 'endpoint', 'status', '--write-out=json')
        require(not status.returncode and not json.loads(status.stdout)[0]['Status'].get('leader'),
                probe.stderr)
        return 'no-quorum'
    response = ctl(member, 'txn', data=f'version("{key}") = "0"\n\nput {key} {site}\n\nget {key}\n\n')
    require(not response.returncode, response.stderr)
    if response.stdout.startswith('FAILURE'):
        return 'owned'
    require(response.stdout.startswith('SUCCESS'), response.stdout)
    seal(db, False)
    return 'granted'


def race(members, sites):
    with ThreadPoolExecutor(max_workers=6) as pool:
        attempts = {(site, name): pool.submit(claim, members[site], site, db)
                    for site, (_, databases) in sites.items() for name, db in databases.items()}
        return {site: {name: attempts[site, name].result() for name in databases}
                for site, (_, databases) in sites.items()}


def observe(member, name, *, stale=False):
    result = ctl(member, 'get', '--print-value-only', '--consistency=' + ('s' if stale else 'l'), '/owner/' + name)
    require(not result.returncode, result.stderr)
    return result.stdout.strip()


def transfer_after_exit(notice, old, disk, new, member, expected):
    output, _ = notice.communicate(timeout=60)
    require(notice.returncode == 0 and output.strip() == '137', 'No confirmed writer exit')
    old.remove()
    require(not docker('ps', '-aq', '--filter', 'id=' + old.container), 'Old writer still present')
    require(not docker('volume', 'ls', '-q', '--filter', 'name=' + disk), 'Old disk still present')
    require(new.rows() == expected, 'Failover candidate is behind')
    key = '/owner/' + new.engine
    result = ctl(member, 'txn', data=f'value("{key}") = "east"\n\nput {key} west\n\nget {key}\n\n')
    require(not result.returncode and result.stdout.startswith('SUCCESS'), 'Ownership changed during fencing')
    seal(new, False)
    return observe(member, new.engine)


def failover(root, members, east, west, env):
    # The original writer has finished its only new transaction. Replay that
    # insert via the recovery session without opening the standby to clients.
    for name, db in west.items():
        cursor = int(db.run(db.client, b'SELECT MAX(id) FROM crud_employee;'))
        sql, _, count = inserts(east[name], 'crud_employee', cursor)
        require(count == 1, 'Unexpected recovery writer delta')
        if name == 'postgres':
            pg(db, 'SET default_transaction_read_only=off;\n' + sql)
        else:
            admin(db, 'USE jakarta_probe; SET NAMES utf8mb4; ' + sql)
        require(db.rows() == east[name].rows(), f'{name}: failover delta differs')
        reject_write(db)

    with ThreadPoolExecutor(max_workers=len(east)) as pool, ExitStack() as stack:
        watches = {}
        for name, old in east.items():
            notice = subprocess.Popen(['docker', 'wait', old.container], stdout=subprocess.PIPE, text=True)
            stack.callback(notice.kill)
            watches[name] = pool.submit(transfer_after_exit, notice, old, volume(old), west[name],
                                        members['west'], old.rows())
        # The fault injector only terminates the writer; each watcher must fence
        # its disk and win a compare-and-swap before enabling writes.
        docker('kill', '--signal=KILL', *(db.container for db in east.values()))
        for name, watch in watches.items():
            require(watch.result() == 'west', f'{name}: no successor')

    receipts = {}
    with worker(root, env, 'TAKEOVER') as (_, port):
        for name, db in west.items():
            key = 'POSTGRESQL' if name == 'postgres' else name.upper()
            path = f'/{key}/takeover'
            receipt = write(port, path, 'TAKEOVER')
            require(call(port, 'GET', path) == receipt and len(db.rows().splitlines()) == 10,
                    f'{name}: write after re-election failed')
            receipts[name] = receipt
    return receipts


@contextmanager
def elect_writer(databases, archive, reports, root):
    with ExitStack() as stack:
        control = bridge(stack, internal=True)
        members = cluster(stack, control)
        sites = {site: stack.enter_context(databases(network=bridge(stack))) for site in ('east', 'west')}
        for _, nodes in sites.values():
            restore_archive(archive, nodes)
            for db in nodes.values():
                seal(db, True)
        env, east = sites['east']
        west_env, west = sites['west']
        for name in east:
            links = [set(json.loads(docker('inspect', '-f', '{{json .NetworkSettings.Networks}}', db.container)))
                     for db in (east[name], west[name])]
            require(links[0].isdisjoint(links[1]), f'{name}: shared candidate network')

        # West sees an empty local key, but cannot authorize a writer from stale state.
        docker('network', 'disconnect', control, members['west'])
        wait_until('east majority', lambda: ctl(members['east'], 'endpoint', 'health').returncode == 0)
        results = race(members, sites)
        for name, db in west.items():
            require(results['east'][name] == 'granted' and results['west'][name] == 'no-quorum', str(results))
            require(observe(members['west'], name, stale=True) == '', 'Isolated peer saw winner')
            reject_write(db)

        # Rejoin before reversing the partition: a disconnected peer's address must
        # not be recycled for a different member with live Raft streams.
        docker('network', 'connect', '--alias', 'west', control, members['west'])
        wait_until('west rejoin', lambda: ctl(members['west'], 'endpoint', 'health').returncode == 0)
        docker('network', 'disconnect', control, members['east'])
        wait_until('west majority', lambda: ctl(members['west'], 'endpoint', 'health').returncode == 0)
        for name, db in west.items():
            require(observe(members['west'], name) == 'east', 'Lost committed owner')
            require(claim(members['west'], 'west', db) == 'owned', 'Second promotion')
            reject_write(db)
        yield env  # JDK 17 writes to the original winner with its control link still cut.
        for name, db in west.items():
            require(len(east[name].rows().splitlines()) == 9 and len(db.rows().splitlines()) == 8,
                    f'{name}: unexpected writer after partition')
            reject_write(db)
        receipts = failover(root, members, east, west, west_env)
        docker('network', 'connect', '--alias', 'east', control, members['east'])
        wait_until('rejoined control plane', lambda: ctl(members['east'], 'endpoint', 'health').returncode == 0)
        for name in west:
            require(claim(members['east'], 'east', east[name]) == 'owned', 'Stale owner reclaimed writes')
            for member in members.values():
                require(observe(member, name) == 'west', f'{name}: inconsistent successor')
        reports.mkdir(parents=True, exist_ok=True)
        (reports / 'election.json').write_text(json.dumps({
            'race': results, 'second_promotion': 'refused', 'rejoined_owner': 'west',
            'fenced': True, 'stale_claim': 'refused', 'takeover': receipts,
        }, indent=2) + '\n')
