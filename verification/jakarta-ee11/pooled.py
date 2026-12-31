"""DBCP2 and HikariCP with local JPA transactions, then Agroal and Narayana with JTA over three engines."""

import base64
import json
import signal
import subprocess
import time

from continuity import java, require
from reconciliation import encode
from replication import admin
from shipment import digest, persist


ENGINES = {'postgres': 'POSTGRESQL', 'mysql': 'MYSQL', 'mariadb': 'MARIADB'}
COMMITTED = 16


def participants(db):
    """Global transaction IDs only: branch qualifiers differ by design."""
    if db.engine == 'postgres':
        gids = db.run(db.client, b'SELECT gid FROM pg_prepared_xacts;').decode().split()
        return [base64.b64decode(gid.split('_')[1]).hex() for gid in gids]
    if db.engine == 'mysql':
        rows = [line.split('\t') for line in admin(db, 'XA RECOVER CONVERT XID;').splitlines()]
        return [data.removeprefix('0x')[:2 * int(length)].lower() for _, length, _, data in rows]
    rows = [line.split('\t')[-1] for line in admin(db, "XA RECOVER FORMAT='SQL';").splitlines()]
    return [data.split("'")[1].lower() for data in rows]


def run(root, env, mode, store, expected=0):
    output = root / f'target/pooled-{mode}.json'
    output.unlink(missing_ok=True)
    log = root / f'target/pooled-{mode}.log'
    with log.open('w') as stream:
        result = subprocess.run([*java(root / 'target/migrate-reports'), 'probe.jpa.PooledJta', mode, output, store],
                                env=env, cwd=store.parent, stdout=stream, stderr=subprocess.STDOUT, timeout=240)
    require(result.returncode == expected, f'{mode}: {log.read_text()[-3500:]}')
    return json.loads(output.read_bytes())


def interrupt(root, env, mode, store, dbs):
    marker = root / f'target/pooled-{mode}.hold'
    before = {name: db.rows() for name, db in dbs.items()}
    log = root / f'target/pooled-{mode}.log'
    with log.open('w') as stream, subprocess.Popen(
            [*java(root / 'target/migrate-reports'), 'probe.jpa.PooledJta', mode, marker, store],
            env=env, cwd=store.parent, stdout=stream, stderr=subprocess.STDOUT) as process:
        try:
            deadline = time.monotonic() + 90
            while not (marker.exists() and marker.read_text() == mode):
                require(process.poll() is None and time.monotonic() < deadline, f'{mode}: {log.read_text()[-3500:]}')
                time.sleep(0.1)
        finally:
            process.kill()
        require(process.wait(timeout=10) == -signal.SIGKILL, 'Coordinator survived')
    require(all(db.rows() == before[name] for name, db in dbs.items()), 'Prepared rows became visible')
    return {name: participants(db) for name, db in dbs.items()}, before


def verify_pooled(root, databases, cutover):
    store = root / 'target/pooled/store'
    store.mkdir(parents=True)
    report = {}
    with databases(prepared=True) as (env, dbs):
        for name, db in dbs.items():
            db.restore(cutover[name])
        # MySQL 8 lists in-doubt branches only for accounts with this privilege.
        admin(dbs['mysql'], "GRANT XA_RECOVER_ADMIN ON *.* TO 'probe'@'%';")

        for mode in ('local', 'hikari', 'run'):
            result = run(root, env, mode, store)
            prefix = 'jta' if mode == 'run' else mode
            wanted = sorted(f'{prefix}-{i}' for i in range(24) if i % 3 != 2)
            require(len(wanted) == COMMITTED, 'Wrong oracle')
            for name, engine in ENGINES.items():
                stats = result[engine]
                committed = result['committed'] if mode == 'run' else stats['committed']
                stored = [n for n in stats['read'] if n.startswith(prefix)]
                require(sorted(committed) == stored == wanted, f'{name}: partial or missing pooled commit')
                require(stats['active'] == 0 and 1 <= stats['sessions'] <= 3, f'{name}: leaked connection')
                last = dbs[name].run(dbs[name].client, b'SELECT dept FROM crud_employee WHERE id=3;').decode().strip()
                require(last in wanted and not participants(dbs[name]), f'{name}: rolled back edit survived')
            report[mode] = result

        in_doubt, before = interrupt(root, env, 'prepare', store, dbs)
        require([len(in_doubt[name]) for name in ENGINES] == [1, 0, 0], f'Unexpected prepare boundary: {in_doubt}')
        run(root, env, 'recover', store)
        require(all(db.rows() == before[name] and not participants(db) for name, db in dbs.items()),
                'Undecided transaction was not rolled back everywhere')
        report['prepare'] = {'in_doubt': in_doubt, 'outcome': 'rollback'}

        in_doubt, before = interrupt(root, env, 'commit', store, dbs)
        branches = [in_doubt[name] for name in ENGINES]
        require(all(len(ids) == 1 for ids in branches) and branches[0] == branches[1] == branches[2],
                f'Not one global transaction: {in_doubt}')
        recovered = run(root, env, 'recover', store)
        after = {}
        for name, engine in ENGINES.items():
            require('crash-commit' in recovered[engine]['read'] and 'crash-prepare' not in recovered[engine]['read']
                    and not participants(dbs[name]), f'{name}: decided transaction not completed')
            after[name] = dbs[name].rows()
            require(len(after[name].splitlines()) == len(before[name].splitlines()) + 1, f'{name}: duplicate recovery')
        run(root, env, 'recover', store)
        require(all(db.rows() == after[name] for name, db in dbs.items()), 'Second recovery changed data')
        report['commit'] = {'in_doubt': in_doubt, 'outcome': 'commit',
                            'rows': {name: digest(rows) for name, rows in after.items()}}
    persist(root / 'target/pooled.json', encode(report))
    print('Pooled JTA:', json.dumps({k: report[k] for k in ('prepare', 'commit')}), flush=True)
