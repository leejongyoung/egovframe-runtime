"""Exercise a real replication-link cut, then rebuild from a portable synthetic checkpoint."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import secrets
import subprocess

from continuity import call, crash, park, require, worker
from journal import record_changes, replay_changes
from replication import (configure, docker, pg, promote_if_fenced, replica_status, semi_status,
                         start_replica, volume, wait_until)


def boot_marker():
    # Compare kernel boots without publishing a host identifier.
    return hashlib.sha256(Path('/proc/sys/kernel/random/boot_id').read_bytes()).hexdigest()


def reject_write(replica):
    variable = 'PGPASSWORD' if replica.engine == 'postgres' else 'MYSQL_PWD'
    result = subprocess.run(['docker', 'exec', '-i', '-e', variable, replica.container, *replica.client],
                            input=b"UPDATE crud_employee SET dept='split' WHERE id=1;",
                            env={**os.environ, variable: replica.password}, capture_output=True, timeout=15)
    expected = b'read-only transaction' if replica.engine == 'postgres' else b'ERROR 1290'
    require(result.returncode != 0 and expected in result.stderr,
            f'{replica.engine}: expected read-only rejection, got {result.stderr!r}')
    return expected.decode()


def streaming(primary, replica):
    if primary.engine == 'postgres':
        return pg(primary, "SELECT count(*) FROM pg_stat_replication WHERE state='streaming' AND sync_state='sync';") == '1'
    thread = 'Replica' if primary.engine == 'mysql' else 'Slave'
    state = replica_status(replica)
    return (state[thread + '_IO_Running'] == state[thread + '_SQL_Running'] == 'Yes'
            and semi_status(primary).get('clients') == '1')


def partition(root, env, network, primaries, replicas, disks):
    results = {}
    paths = {'POSTGRESQL' if name == 'postgres' else name.upper(): name for name in primaries}
    # Only the application-facing loopback ports survive on the primary's default bridge.
    for name, db in primaries.items():
        docker('network', 'disconnect', network, db.container)
        db.connect(env)
        networks = [set(json.loads(docker('inspect', '-f', '{{json .NetworkSettings.Networks}}', node.container)))
                    for node in (db, replicas[name])]
        require(not networks[0].intersection(networks[1]), f'{name}: shared replication network remains')

    with ThreadPoolExecutor(max_workers=len(paths)) as pool, worker(root, env, 'NEW', 'partition') as (_, port):
        held = park(pool, port, port, paths, {'drain': 'drain'})
        for name, primary in primaries.items():
            replica = replicas[name]
            require(not promote_if_fenced(primary, replica, *disks[name]), f'{name}: unsafe promotion')
            rejection = reject_write(replica)
            results[name] = {'promotion_refused': True, 'standby_rejection': rejection}
        require(set(call(port, 'GET', '/pending').splitlines()) == held.keys(), 'No overlap during partition')
        for name, db in primaries.items():
            docker('network', 'connect', '--alias', 'source-' + name, network, db.container)
        for name, db in primaries.items():
            wait_until(name + ' rejoin', lambda: streaming(db, replicas[name]))
        call(port, 'POST', '/release')
        for path, request in held.items():
            name = paths[path.split('/')[1]]
            receipt = request.result(timeout=15)
            require(receipt == '8:drain:NEW' and call(port, 'GET', path) == receipt, f'{name}: {receipt}')
            results[name]['accepted'] = receipt
    return results


def archive_and_lose(root, env, primaries):
    vault = root / 'target/vault'
    vault.mkdir()
    if os.environ.get('GITHUB_ACTIONS') == 'true':
        (vault / 'producer.boot').write_text(boot_marker())
    network = 'jakarta-' + secrets.token_hex(8)
    with ExitStack() as stack:
        docker('network', 'create', network)
        stack.callback(docker, 'network', 'rm', network)
        for primary in primaries.values():
            stack.callback(primary.remove)
        replicas = {name: start_replica(db, stack, network) for name, db in primaries.items()}
        disks = {}
        for name, replica in replicas.items():
            replica.connect({})
            primary = primaries[name]
            configure(primary, replica, network)
            disks[name] = volume(primary), volume(replica)
            require(disks[name][0] != disks[name][1], 'Expected distinct disks')
            require(primary.rows() == replica.rows(), name + ': initial copy differs')
        evidence = partition(root, env, network, primaries, replicas, disks)
        # Freeze the base before starting the post-backup writer.
        for name, primary in primaries.items():
            rows, dump = primary.checkpoint()
            wait_until(name + ' catch-up', lambda: replicas[name].rows() == rows)
            require(len(rows.splitlines()) == 6, name + ': divergent rows')
            (vault / (name + '.rows')).write_bytes(rows)
            (vault / (name + '.sql')).write_bytes(dump)
            evidence[name]['synced_rows'] = len(rows.splitlines())

        nodes = [*primaries.values(), *replicas.values()]
        ids = [db.container for db in nodes]
        paths = {'POSTGRESQL' if name == 'postgres' else name.upper(): name for name in primaries}
        with ThreadPoolExecutor(max_workers=9) as pool, worker(root, env, 'NEW', 'journal') as (process, port):
            held = park(pool, port, port, paths, {'late-open': 'before', 'late-uncertain': 'after',
                                                  'late-ack': 'durable'})
            for name, db in primaries.items():
                record_changes(vault, db)
            call(port, 'POST', '/release')
            for key, name in paths.items():
                receipt = held.pop(f'/{key}/late-ack').result(timeout=15)
                require(receipt.endswith(':late-ack:NEW'), receipt)
                evidence[name]['post_backup_ack'] = receipt
            # No dump, journal read or replication wait between acknowledgement and loss.
            docker('kill', '--signal=KILL', *ids)
            crash(process, held)
        codes = docker('inspect', '-f', '{{.State.ExitCode}}', *ids).splitlines()
        require(codes == ['137'] * len(ids), f'Unexpected exit codes: {codes}')
        for db in nodes:
            db.remove()
        remaining = set(docker('volume', 'ls', '-q').splitlines())
        for name, pair in disks.items():
            require(remaining.isdisjoint(pair), name + ': original storage still present')
            evidence[name]['lost_volumes'] = len(pair)
    (root / 'target/disaster.json').write_text(json.dumps(evidence, indent=2) + '\n')


def restore_archive(vault, destinations):
    if os.environ.get('GITHUB_ACTIONS') == 'true':
        require((vault / 'producer.boot').read_text() != boot_marker(), 'Producer kernel still in use')
    for name, db in destinations.items():
        rows = (vault / (name + '.rows')).read_bytes()
        db.restore((rows, (vault / (name + '.sql')).read_bytes()))
        replay_changes(vault, db)
        print(f'{name}: restored {len(rows.splitlines())} base rows + 2 post-backup commits', flush=True)
