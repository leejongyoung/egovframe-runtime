"""Destroy only this run's disposable primaries. Promote from native replication, never a post-fault dump."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import json
import os
import secrets
import subprocess
import time

from continuity import call, crash, park, require, verify_replay, worker, write
from shipment import Sender


def docker(*args, **kwargs):
    return subprocess.check_output(['docker', *args], text=True, timeout=60, **kwargs).strip()


def wait_until(description, condition):
    deadline = time.monotonic() + 45
    while not condition():
        if time.monotonic() >= deadline:
            raise TimeoutError(description)
        time.sleep(0.25)


def volume(db):
    path = '/var/lib/postgresql/data' if db.engine == 'postgres' else '/var/lib/mysql'
    mounts = json.loads(docker('inspect', '-f', '{{json .Mounts}}', db.container))
    name, = [m['Name'] for m in mounts if m['Type'] == 'volume' and m['Destination'] == path]
    return name


def pg(db, sql):
    return db.run(db.client, sql.encode()).decode().strip()


def admin(db, sql, headers=False):
    args = [] if headers else ['--skip-column-names']
    return docker('exec', '-i', '-e', 'MYSQL_PWD', db.container, db.engine, '-u', 'root', '--batch', *args,
                  input=sql, env=dict(os.environ, MYSQL_PWD=db.admin_password))


def start_replica(primary, stack, network):
    host = 'source-' + primary.engine
    docker('network', 'connect', '--alias', host, network, primary.container)
    args = ['run', '-d', '--network', network, '-p', f'127.0.0.1::{primary.port}']
    if primary.engine == 'postgres':
        subnet = docker('network', 'inspect', '-f', '{{(index .IPAM.Config 0).Subnet}}', network)
        docker('exec', '-i', '-u', 'postgres', primary.container, 'sh', '-c', 'cat >> "$PGDATA/pg_hba.conf"',
               input=f'\nhost replication probe {subnet} scram-sha-256\n')
        require(pg(primary, 'SELECT pg_reload_conf();') == 't', 'PostgreSQL reload failed')
        settings = {'PGPASSWORD': primary.password}
        command = ['-u', 'postgres', '--entrypoint', 'sh', primary.image, '-ec',
                   'chmod 700 "$PGDATA"; pg_basebackup -w -h source-postgres -U probe -D "$PGDATA" '
                   '-X stream -c fast -R; exec postgres -D "$PGDATA" -c listen_addresses=*']
    else:
        prefix = primary.engine.upper()
        settings = {prefix + '_DATABASE': 'jakarta_probe', prefix + '_USER': 'probe',
                    prefix + '_PASSWORD': primary.password, prefix + '_ROOT_PASSWORD': primary.admin_password}
        command = [primary.image, '--server-id=22', '--relay-log=probe-relay', '--sync-relay-log=1',
                   '--log-bin=probe-bin', '--sync-binlog=1', '--binlog-format=ROW',
                   '--character-set-server=utf8mb4', '--collation-server=utf8mb4_unicode_ci']
        if primary.engine == 'mysql':
            command.append('--plugin-load-add=semisync_replica.so')
    flags = [option for name in settings for option in ('-e', name)]
    container = docker(*args, *flags, *command, env={**os.environ, **settings})
    replica = type(primary)(primary.image, container, primary.password, primary.port, primary.admin_password)
    stack.callback(replica.remove)
    return replica


def semi_status(primary):
    role = 'source' if primary.engine == 'mysql' else 'master'
    prefix = f'Rpl_semi_sync_{role}_'
    values = admin(primary, f"SHOW GLOBAL STATUS LIKE '{prefix}%';")
    return {key[len(prefix):]: value for key, value in (line.split('\t') for line in values.splitlines())}


def replica_status(replica):
    command = 'SHOW REPLICA STATUS' if replica.engine == 'mysql' else 'SHOW SLAVE STATUS'
    header, values = admin(replica, command + ';', headers=True).splitlines()
    status = dict(zip(header.split('\t'), values.split('\t')))
    require(status['Last_SQL_Errno'] == '0', f'{replica.engine} relay SQL error {status["Last_SQL_Errno"]}')
    return status


def configure(primary, replica, network):
    if primary.engine == 'postgres':
        require(pg(replica, 'SELECT pg_is_in_recovery();') == 't', 'Expected physical standby')
        pg(primary, "ALTER SYSTEM SET synchronous_standby_names = '*';\n"
                    "ALTER SYSTEM SET synchronous_commit = 'remote_apply';\nSELECT pg_reload_conf();")
        wait_until('PostgreSQL synchronous standby', lambda: pg(primary,
                   "SELECT count(*) FROM pg_stat_replication WHERE state='streaming' AND sync_state='sync';") == '1')
        require(pg(primary, 'SHOW synchronous_commit;') == 'remote_apply', 'Asynchronous PostgreSQL')
        return

    # No application writers during the initial snapshot and binlog coordinate capture.
    mysql = primary.engine == 'mysql'
    ip = docker('inspect', '-f', '{{(index .NetworkSettings.Networks "' + network + '").IPAddress}}', replica.container)
    password = secrets.token_hex(14)
    account = f"'probe_stream'@'{ip}'"
    admin(primary, f"CREATE USER {account} IDENTIFIED BY '{password}'; GRANT REPLICATION SLAVE ON *.* TO {account};")
    replica.restore(primary.checkpoint())
    file, position, *_ = admin(primary, 'SHOW MASTER STATUS;').split('\t')
    role = 'source' if mysql else 'master'
    admin(primary, f"SET GLOBAL rpl_semi_sync_{role}_timeout=120000; "
                   f"SET GLOBAL rpl_semi_sync_{role}_wait_point='AFTER_SYNC'; "
                   f"SET GLOBAL rpl_semi_sync_{role}_enabled=ON;")
    if mysql:
        admin(replica, f"SET GLOBAL super_read_only=ON; SET GLOBAL rpl_semi_sync_replica_enabled=ON; "
                       f"CHANGE REPLICATION SOURCE TO SOURCE_HOST='source-mysql', SOURCE_USER='probe_stream', "
                       f"SOURCE_PASSWORD='{password}', SOURCE_SSL=1, SOURCE_LOG_FILE='{file}', "
                       f"SOURCE_LOG_POS={position}, SOURCE_CONNECT_RETRY=1; START REPLICA;")
    else:
        admin(replica, f"SET GLOBAL read_only=ON; SET GLOBAL rpl_semi_sync_slave_enabled=ON; "
                       f"CHANGE MASTER TO MASTER_HOST='source-mariadb', MASTER_USER='probe_stream', "
                       f"MASTER_PASSWORD='{password}', MASTER_LOG_FILE='{file}', MASTER_LOG_POS={position}, "
                       f"MASTER_CONNECT_RETRY=1; START SLAVE;")
    wait_until(f'{primary.engine} semi-sync client', lambda: semi_status(primary).get('clients') == '1')
    status = replica_status(replica)
    thread = 'Replica' if mysql else 'Slave'
    require(status[thread + '_IO_Running'] == status[thread + '_SQL_Running'] == 'Yes', 'Replica not streaming')
    require(admin(replica, 'SELECT @@global.read_only;') == '1', 'Replica is writable')


def drain_and_promote(replica):
    if replica.engine == 'postgres':
        # Promotion replays every complete record first. Waiting for the received position instead never ends
        # when the primary died halfway through sending a record.
        require(pg(replica, 'SELECT pg_promote(true, 30);') == 't', 'PostgreSQL promotion failed')
        require(pg(replica, 'SELECT pg_is_in_recovery();') == 'f', 'Still in recovery')
        return

    mysql = replica.engine == 'mysql'
    target, origin = ('REPLICA', 'Source') if mysql else ('SLAVE', 'Master')
    admin(replica, f'STOP {target} IO_THREAD;')

    def applied():
        state = replica_status(replica)
        return (state['Relay_' + origin + '_Log_File'] == state[origin + '_Log_File'] and
                state['Exec_' + origin + '_Log_Pos'] == state['Read_' + origin + '_Log_Pos'])

    wait_until(f'{replica.engine} relay replay', applied)
    admin(replica, f'STOP {target}; RESET {target} ALL; SET GLOBAL read_only=OFF;')
    require(admin(replica, 'SELECT @@global.read_only;') == '0', 'Still read-only')


def promote_if_fenced(primary, replica, source_disk, replica_disk):
    # Loss of the replication link alone must never authorize a second writer.
    if docker('ps', '-aq', '--filter', 'id=' + primary.container):
        return False
    if docker('volume', 'ls', '-q', '--filter', 'name=' + source_disk):
        return False
    require(volume(replica) == replica_disk, 'Standby storage changed')
    drain_and_promote(replica)
    return True


def monitor(notice, primary, replica, source_disk, replica_disk):
    # A stopped process or an unreachable Docker daemon is not proof of fencing.
    output, _ = notice.communicate(timeout=180)
    require(notice.returncode == 0 and output.strip() == '137', 'Primary was not killed')
    observed = time.monotonic()
    wait_until('primary fencing', lambda: promote_if_fenced(primary, replica, source_disk, replica_disk))
    return round((time.monotonic() - observed) * 1000)


def lose_primary(primary, port, key):
    # No replication poll, backup, or graceful shutdown after this HTTP acknowledgement.
    receipt = write(port, f'/{key}/storage-final', 'NEW')
    docker('kill', '--signal=KILL', primary.container)
    primary.remove()
    return receipt


def verify_promotion(root, env, primaries, databases):
    network = 'jakarta-' + secrets.token_hex(8)
    result = {}
    promoted_env = env.copy()
    with ExitStack() as stack:
        docker('network', 'create', network)
        stack.callback(docker, 'network', 'rm', network)
        for primary in primaries.values():
            stack.callback(primary.remove)
        replicas = {name: start_replica(db, stack, network) for name, db in primaries.items()}
        baseline = {}
        disks = {}
        for name, replica in replicas.items():
            primary = primaries[name]
            primary.connect(env)
            replica.connect(promoted_env)
            disks[name] = volume(primary), volume(replica)
            require(disks[name][0] != disks[name][1], 'Shared primary and standby storage')
            configure(primary, replica, network)
            baseline[name] = primary.rows()
            require(replica.rows() == baseline[name], f'{name}: initial copy differs')

        keys = {name: 'POSTGRESQL' if name == 'postgres' else name.upper() for name in primaries}
        ledger = {key: {} for key in keys.values()}
        sender = Sender(root, stack, databases, primaries)
        shipping = dict(env, JAKARTA_SHIP_EVENTS='true')
        with ThreadPoolExecutor(max_workers=12) as pool, worker(root, shipping, 'NEW', 'source') as (process, port), ExitStack() as events:
            # Subscribe before the first write. Failure injection never calls the promotion routine.
            watchers = {}
            for name, primary in primaries.items():
                notice = subprocess.Popen(['docker', 'wait', primary.container], stdout=subprocess.PIPE, text=True)
                events.callback(notice.kill)
                watchers[name] = pool.submit(monitor, notice, primary, replicas[name], *disks[name])
            sender.stream(port, ledger, primaries)
            for name, primary in primaries.items():
                rows = primary.rows()
                wait_until(name + ' replicated write', lambda: replicas[name].rows() == rows)
                if name != 'postgres':
                    status = semi_status(primary)
                    require(status['status'] == 'ON' and int(status['yes_tx']) > 0 and status['no_tx'] == '0',
                            f'{name}: semi-sync not active')
            waiting = park(pool, port, port, ledger, {'storage-before': 'before', 'storage-after': 'after'})
            losses = {name: pool.submit(lose_primary, db, port, keys[name]) for name, db in primaries.items()}
            for name, future in losses.items():
                key = keys[name]
                ledger[key][f'/{key}/storage-final'] = future.result()
            crash(process, waiting)
            for name, watcher in watchers.items():
                result[name] = {'promotion_ms': watcher.result(), 'primary_volume_removed': True,
                                'mode': 'remote_apply' if name == 'postgres' else 'AFTER_SYNC'}

        # The writer and primary are gone. No external record exists for the last
        # two commits. Only the promoted replica's transactional outbox can fill the gap.
        require(len(sender.confirmed) == 3, 'Unexpected pre-crash log position')
        sender.send(replicas, 2)
        (root / 'target/shipping.json').write_text(json.dumps({
            'remote': sender.remote, 'segments': sender.confirmed, 'commits_before_loss': 2,
            'recovered_from_outbox': 2, 'uncommitted_absent': 1,
        }, indent=2) + '\n')

        with worker(root, promoted_env, 'PROMOTED') as (_, port):
            verify_replay(port, ledger, 'storage', 'NEW')
            for name, db in replicas.items():
                key = keys[name]
                rows = db.rows().splitlines()
                before = baseline[name].splitlines()
                require(rows[:len(before)] == before and len(rows) == len(before) + len(ledger[key]),
                        f'{name}: missing or extra rows after promotion')
                path = f'/{key}/promoted'
                receipt = write(port, path, 'PROMOTED')
                require(call(port, 'GET', path) == receipt, f'{name}: promoted write failed')
                result[name].update(original_rows=len(before), acknowledged=len(ledger[key]) - 1,
                                    committed_without_reply=1, uncommitted_absent=1, resumed=receipt)
    evidence = json.dumps(result, indent=2)
    (root / 'target/promotion.json').write_text(evidence + '\n', encoding='utf-8')
    print(evidence, flush=True)
