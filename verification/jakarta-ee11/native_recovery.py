"""Destroy both DB copies before shipping anything. Keep only the base and direct log devices."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import json
import os
import secrets

from continuity import call, crash, park, require, verify_replay, worker, write
from replication import admin, configure, docker, pg, start_replica, volume, wait_until


# The Oracle minimal server image omits mysqlbinlog. Use the matching Debian client.
MYSQL_READER = ('mysql:8.0.46-debian@'
                'sha256:9382e4f6f7f013231049ab854de9d0810594d028f4237b67102acc7ade8e3a99')
PGDATA = '/var/lib/postgresql/data'


def device(stack):
    disk = docker('volume', 'create')
    stack.callback(docker, 'volume', 'rm', disk)
    return disk


def physical_backup(db, base):
    require(pg(db, 'SHOW fsync; SHOW synchronous_commit;').splitlines() == ['on', 'remote_apply'],
            'PostgreSQL durability disabled')
    require(docker('exec', db.container, 'readlink', PGDATA + '/pg_wal') == '/journal', 'WAL not isolated')
    docker('run', '--rm', '--network', 'container:' + db.container, '-u', 'postgres', '-e', 'PGPASSWORD',
           '-v', base + ':' + PGDATA, '--entrypoint', 'sh', db.image, '-ec',
           'chmod 700 "$PGDATA"; pg_basebackup -w -U probe -h 127.0.0.1 -D "$PGDATA" -c fast -X stream; '
           'pg_verifybackup "$PGDATA"', env=dict(os.environ, PGPASSWORD=db.password))


def recover_pg(stack, original, base, env, wal=None, target=None):
    # Always start from a fresh copy. Recovery must never modify the saved base or WAL.
    options = ['-v', base + ':/base:ro']
    script = 'chmod 700 "$PGDATA"; cp -a /base/. "$PGDATA/"; '
    settings = ['-c', 'synchronous_standby_names=', '-c', 'synchronous_commit=on', '-c', 'listen_addresses=*']
    if wal:
        options.extend(['-v', wal + ':/journal:ro'])
        script += 'touch "$PGDATA/recovery.signal"; '
        settings.extend(['-c', 'restore_command=cp /journal/%f %p'])
    if target:
        settings.extend(['-c', 'recovery_target_name=' + target, '-c', 'recovery_target_action=promote'])
    container = docker('run', '-d', '-u', 'postgres', '-p', '127.0.0.1::5432', *options,
                       '--entrypoint', 'sh', original.image, '-ec',
                       script + 'exec postgres -D "$PGDATA" "$@"', 'restore', *settings)
    db = type(original)(original.image, container, original.password, original.port, None)
    stack.callback(db.remove)
    db.connect(env)
    wait_until('PostgreSQL recovery completion', lambda: pg(db, 'SELECT pg_is_in_recovery();') == 'f')
    return db


def binlog_position(db):
    settings = admin(db, 'SELECT @@log_bin_basename,@@binlog_format,@@sync_binlog,@@innodb_flush_log_at_trx_commit;')
    require(settings.split('\t') == ['/journal/probe-bin', 'ROW', '1', '1'], f'{db.engine}: {settings}')
    file, offset, *_ = admin(db, 'SHOW MASTER STATUS;').split('\t')
    return file, int(offset)


def apply_binlog(db, disk, file, offset):
    if db.engine == 'mysql':
        reader = ['--platform', 'linux/amd64', '--entrypoint', 'mysqlbinlog', MYSQL_READER]
    else:
        reader = ['--entrypoint', 'mariadb-binlog', db.image]
    statements = docker('run', '--rm', '--network', 'none', '-v', disk + ':/journal:ro', *reader,
                        '--verify-binlog-checksum', '--force-if-open', f'--start-position={offset}', '/journal/' + file)
    require('BINLOG ' in statements, f'{db.engine}: no row events in {file}')
    admin(db, 'SET SESSION sql_log_bin=0;\n' + statements + '\n')


def lose_both(root, env, sources, replicas):
    ledger = {'POSTGRESQL' if name == 'postgres' else name.upper(): {} for name in sources}
    nodes = [*sources.values(), *replicas.values()]
    ids = [db.container for db in nodes]
    with ThreadPoolExecutor(max_workers=9) as pool, worker(root, env, 'NEW', 'native-source') as (process, port):
        for key, receipts in ledger.items():
            path = f'/{key}/native-first'
            receipts[path] = write(port, path, 'NEW')
        pg(sources['postgres'], "SELECT pg_create_restore_point('before_last_writes'); SELECT pg_switch_wal();")
        second = {}
        for name in ('mysql', 'mariadb'):
            admin(sources[name], 'FLUSH BINARY LOGS;')
            second[name], _ = binlog_position(sources[name])

        # No query of the source rows, application journal or export after this boundary.
        held = park(pool, port, port, ledger, {'native-before': 'before', 'native-after': 'after',
                                              'native-ack': 'durable'})
        call(port, 'POST', '/release')
        for key, receipts in ledger.items():
            path = f'/{key}/native-ack'
            receipt = held.pop(path).result(timeout=15)
            require(receipt.endswith(':native-ack:NEW'), receipt)
            receipts[path] = receipt
        docker('kill', '--signal=KILL', *ids)
        crash(process, held)
    codes = docker('inspect', '-f', '{{.State.ExitCode}}', *ids).splitlines()
    require(codes == ['137'] * len(ids), f'Unexpected DB exits: {codes}')
    for db in nodes:
        db.remove()
    return ledger, second


def check_stage(db, count):
    result = db.run(db.client, b"SELECT COUNT(*) FROM crud_employee WHERE name LIKE 'native-%';")
    require(int(result) == count and len(db.rows().splitlines()) == 5 + count, f'{db.engine}: wrong recovery boundary')
    expected = '보관 후 수정' if count == 3 else '이행'
    deleted = 'NOT ' if count == 3 else ''
    query = (f"SELECT COUNT(*) FROM crud_employee WHERE (id=1 AND dept='{expected}') "
             f"OR (id=5 AND deleted_date IS {deleted}NULL);")
    require(int(db.run(db.client, query.encode())) == 2, f'{db.engine}: partial update or soft delete')
    if count:
        require(int(db.run(db.client, b"SELECT COUNT(*) FROM crud_employee WHERE name='native-first';")) == 1,
                f'{db.engine}: missing first commit')
    if db.engine == 'postgres' and count:
        return pg(db, 'SELECT pg_last_wal_replay_lsn();')


def verify_native(root, databases, images, cutover):
    result = {}
    with ExitStack() as stack:
        logs = {image.split(':')[0]: device(stack) for image in images}
        base = device(stack)
        for image in images:
            name = image.split(':')[0]
            if name != 'postgres':
                docker('run', '--rm', '--network', 'none', '-v', logs[name] + ':/journal',
                       '--entrypoint', 'chown', image, 'mysql:mysql', '/journal')
        network = 'jakarta-' + secrets.token_hex(8)
        docker('network', 'create', network)
        stack.callback(docker, 'network', 'rm', network)
        with databases(replicated=True, logs=logs) as (env, sources), ExitStack() as mirrors:
            for name, db in sources.items():
                db.restore(cutover[name])
            replicas = {name: start_replica(db, mirrors, network) for name, db in sources.items()}
            lost = {volume(db) for db in [*sources.values(), *replicas.values()]}
            retained = {base, *logs.values()}
            require(len(lost) == 6 and len(retained) == 4 and lost.isdisjoint(retained), 'Shared storage')
            positions = {}
            for name, db in sources.items():
                replica = replicas[name]
                replica.connect({})
                configure(db, replica, network)
                require(db.rows() == replica.rows(), f'{name}: base replication mismatch')
                if name == 'postgres':
                    physical_backup(db, base)
                else:
                    # No writes since the cutover dump was restored. Capture its exact start position.
                    positions[name] = binlog_position(db)
            ledger, second = lose_both(root, env, sources, replicas)
        disks = set(docker('volume', 'ls', '-q').splitlines())
        require(lost.isdisjoint(disks) and retained <= disks, 'Unexpected disks after double loss')

        with databases(images=[db.image for name, db in sources.items() if name != 'postgres']) as (env, recovered):
            original = sources['postgres']
            with ExitStack() as controls:
                control = recover_pg(controls, original, base, {})
                require(control.rows() == cutover['postgres'][0], 'Physical backup differs')
                check_stage(control, 0)
            with ExitStack() as point:
                partial = recover_pg(point, original, base, {}, logs['postgres'], 'before_last_writes')
                point_lsn = check_stage(partial, 1)
            recovered['postgres'] = recover_pg(stack, original, base, env, logs['postgres'])
            end_lsn = check_stage(recovered['postgres'], 3)
            require(point_lsn and end_lsn and point_lsn != end_lsn, 'WAL replay did not advance')
            result['postgres'] = {'point_lsn': point_lsn, 'end_lsn': end_lsn}
            for name, (file, start) in positions.items():
                db = recovered[name]
                db.restore(cutover[name])
                check_stage(db, 0)
                require(file != second[name], f'{name}: binary log did not rotate')
                apply_binlog(db, logs[name], file, start)
                check_stage(db, 1)
                apply_binlog(db, logs[name], second[name], 4)
                check_stage(db, 3)
                result[name] = {'first': file, 'offset': start, 'last': second[name]}
            with worker(root, env, 'OLD', 'native-recovered') as (_, port):
                verify_replay(port, ledger, 'native', 'NEW')
                for name, db in recovered.items():
                    key = 'POSTGRESQL' if name == 'postgres' else name.upper()
                    path = f'/{key}/native-resumed'
                    receipt = write(port, path, 'OLD')
                    require(call(port, 'GET', path) == receipt and len(db.rows().splitlines()) == 9,
                            f'{name}: registration after replay failed')
                    result[name].update(base_only=0, at_boundary=1, recovered=len(ledger[key]),
                                        uncommitted_absent=1, lost_volumes=2, resumed=receipt)
    (root / 'target/native-recovery.json').write_text(json.dumps(result, indent=2) + '\n')
    print('Native recovery:', json.dumps(result), flush=True)
