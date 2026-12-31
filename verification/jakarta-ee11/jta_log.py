"""Keep the coordinator's decisions on a synchronous pair of databases, then lose the one it was using."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack, contextmanager
import json
import secrets
import shutil
import signal
import time

from continuity import require
from outage import Link, ask, kill, pools, recover, stored, told
from pooled import participants
from reconciliation import encode
from replication import admin, configure, docker, pg, promote_if_fenced, start_replica, volume, wait_until
from shipment import persist


LOG_IMAGE = 'postgres:17.6-alpine'


def standing(dbs, prefix):
    return {name: sum(stored(db, prefix).values()) for name, db in dbs.items()}


def settled(dbs, prefix, rows):
    counts = standing(dbs, prefix)
    in_doubt = {name: len(participants(db)) for name, db in dbs.items()}
    require(set(counts.values()) == {rows} and not any(in_doubt.values()), f'{prefix}: {counts}, in doubt {in_doubt}')
    return counts


def decisions(db):
    """Unfinished transactions in Narayana's own table."""
    return int(pg(db, "SELECT count(*) FROM jbosststxtable WHERE typename LIKE '%AtomicAction%';"))


def hold(port, pool, point, name):
    told(port, 'arm', point)
    sent = pool.submit(ask, port, 'write', 'ALL', name)
    wait_until(point, lambda: told(port, 'held') == point)
    return sent


def stop_after_first_commit(process, port, pool, dbs, prefix):
    """PostgreSQL has committed; MySQL and MariaDB depend on the log alone."""
    sent = hold(port, pool, 'MYSQL-commit', f'{prefix}-0')
    boundary = {'rows': standing(dbs, prefix), 'in_doubt': {name: len(participants(db)) for name, db in dbs.items()}}
    require(boundary == {'rows': {'postgres': 1, 'mysql': 0, 'mariadb': 0},
                         'in_doubt': {'postgres': 0, 'mysql': 1, 'mariadb': 1}}, f'Wrong boundary {boundary}')
    process.kill()
    require(process.wait(timeout=10) == -signal.SIGKILL and sent.exception(timeout=30) is not None,
            'Coordinator survived')
    return boundary


def refused(sent):
    status, answer = sent.result(timeout=60)
    require(status != 200, 'Commit acknowledged without a durable decision')
    return answer


def lose_single_log(root, env, dbs, pool):
    store = root / 'target/jta-log/single/store'
    store.mkdir(parents=True)
    with pools(root, env, 'jta', store, 'log-single') as (process, port):
        boundary = stop_after_first_commit(process, port, pool, dbs, 'single')
    shutil.rmtree(store)
    store.mkdir()
    with pools(root, env, 'jta', store, 'log-single-lost') as (_, port):
        recover(port)
    after = standing(dbs, 'single')
    require(after == {'postgres': 1, 'mysql': 0, 'mariadb': 0} and not any(participants(db) for db in dbs.values()),
            f'The control did not lose atomicity: {after}')
    return {'boundary': boundary, 'after_recovery': after}


class Pair:
    """A log database and its synchronous standby, reached through one fixed address."""

    def __init__(self, databases, stack):
        self.primary = stack.enter_context(databases(images=(LOG_IMAGE,)))[1]['postgres']
        network = 'jakarta-log-' + secrets.token_hex(8)
        docker('network', 'create', network)
        stack.callback(docker, 'network', 'rm', network)
        stack.callback(self.primary.remove)
        self.standby = start_replica(self.primary, stack, network)
        self.standby.connect({})
        configure(self.primary, self.standby, network)
        self.link = Link(self.port(self.primary))
        stack.callback(self.link.close)

    @staticmethod
    def port(db):
        found = {}
        db.connect(found)
        return int(found['JAKARTA_POSTGRESQL_PORT'])

    def senders(self):
        return pg(self.primary, "SELECT count(*) FROM pg_stat_replication WHERE state='streaming';")

    @contextmanager
    def standby_away(self):
        upstream = pg(self.standby, 'SHOW primary_conninfo;')
        self.follow('')
        wait_until('log standby detached', lambda: self.senders() == '0')
        yield
        self.follow(upstream)

    def follow(self, upstream):
        value = upstream.replace("'", "''")
        pg(self.standby, f"ALTER SYSTEM SET primary_conninfo = '{value}';\nSELECT pg_reload_conf();")

    def restart_primary(self):
        docker('start', self.primary.container)
        self.link.backend = self.port(self.primary)

    def lose_primary(self):
        """Container and volume are gone before the standby may take over."""
        source, target = volume(self.primary), volume(self.standby)
        lost = time.monotonic()
        kill(self.primary)
        self.primary.remove()
        require(promote_if_fenced(self.primary, self.standby, source, target), 'Log standby was not promoted')
        promoted = round((time.monotonic() - lost) * 1000)
        self.link.backend = self.port(self.standby)
        return promoted


def deciding(port, pool, dbs, name):
    """Every branch is prepared and the decision cannot reach the standby."""
    sent = pool.submit(ask, port, 'write', 'ALL', name)
    wait_until('decision in flight', lambda: all(len(participants(db)) == 1 for db in dbs.values()))
    time.sleep(1)
    require(not sent.done(), 'Decision did not wait for the standby')
    return sent


def shipped_store(root, env, databases, dbs, pool):
    """The unmodified JDBCStore, losing its primary while the decision is being committed. Recorded, not required."""
    store = root / 'target/jta-log/shipped/store'
    store.mkdir(parents=True)
    with ExitStack() as stack:
        pair = Pair(databases, stack)
        routed = {**env, 'JAKARTA_LOG_PORT': str(pair.link.port), 'JAKARTA_LOG_PASSWORD': pair.primary.password}
        with pools(root, routed, 'jta-default', store, 'log-shipped') as (process, port):
            require(ask(port, 'write', 'ALL', 'shippedwarm-0')[0] == 200, 'Replicated log refused a commit')
            told(port, 'arm', 'MYSQL-commit')
            pair.follow('')
            wait_until('log standby detached', lambda: pair.senders() == '0')
            sent = deciding(port, pool, dbs, 'shipped-0')
            pair.lose_primary()
            wait_until('coordinator reaction', lambda: sent.done() or told(port, 'held') == 'MYSQL-commit')
            went_on = not sent.done()
            on_standby = decisions(pair.standby)
            process.kill()
        sent.exception(timeout=60)
        with pools(root, routed, 'jta', store, 'log-shipped-promoted') as (_, port):
            recover(port)
    after = standing(dbs, 'shipped')
    require(not any(participants(db) for db in dbs.values()), 'Shipped store left a branch in doubt')
    return {'committed_without_decision': went_on, 'decisions_on_standby': on_standby, 'after_recovery': after,
            'atomic': len(set(after.values())) == 1}


def verify_jta_log(root, databases, cutover):
    report = {}
    with (databases(prepared=True) as (env, dbs), ThreadPoolExecutor(max_workers=2) as pool, ExitStack() as stack):
        for name, db in dbs.items():
            db.restore(cutover[name])
        admin(dbs['mysql'], "GRANT XA_RECOVER_ADMIN ON *.* TO 'probe'@'%';")
        report['single'] = lose_single_log(root, env, dbs, pool)
        report['shipped'] = shipped_store(root, env, databases, dbs, pool)

        pair = Pair(databases, stack)
        routed = {**env, 'JAKARTA_LOG_PORT': str(pair.link.port), 'JAKARTA_LOG_PASSWORD': pair.primary.password}
        store = root / 'target/jta-log/replicated/store'
        store.mkdir(parents=True)
        with pools(root, routed, 'jta', store, 'log-replicated') as (process, port):
            for number in range(6):
                require(ask(port, 'write', 'ALL', f'normal-{number}')[0] == 200, 'Replicated log refused a commit')
            settled(dbs, 'normal', 6)
            require(decisions(pair.primary) == decisions(pair.standby) == 0, 'Finished transactions left in the log')

            # The decision is on one node only: nobody may commit and nobody may be told so.
            with pair.standby_away():
                sent = deciding(port, pool, dbs, 'waiting-0')
                time.sleep(5)
                require(not sent.done() and not any(standing(dbs, 'waiting').values()), 'Unreplicated decision used')
            require(sent.result(timeout=60)[0] == 200, 'Decision lost while the standby was away')
            report['standby_away'] = {'held_s': 6, 'after': settled(dbs, 'waiting', 1)}

            # The local write exists, but the coordinator only sees the connection fail.
            with pair.standby_away():
                sent = deciding(port, pool, dbs, 'unknown-0')
                kill(pair.primary)
                answer = refused(sent)
            pair.restart_primary()
            found = decisions(pair.primary)
            recover(port)
            report['lost_mid_decision'] = {'answer': answer, 'records_found': found,
                                           'after': settled(dbs, 'unknown', 0), 'records_left': decisions(pair.primary)}

            sent = hold(port, pool, 'POSTGRESQL-prepared', 'undecided-0')
            kill(pair.primary)
            told(port, 'release')
            answer = refused(sent)
            pair.restart_primary()
            recover(port)
            report['unavailable'] = {'answer': answer, 'after': settled(dbs, 'undecided', 0)}
            require(ask(port, 'write', 'ALL', 'resumed-0')[0] == 200, 'Coordinator did not reconnect to its log')
            settled(dbs, 'resumed', 1)

            boundary = stop_after_first_commit(process, port, pool, dbs, 'decided')
        pending = decisions(pair.standby)
        require(pending >= 1, 'Decision never reached the standby')
        promoted = pair.lose_primary()
        # A new process with an empty directory: only the promoted table knows the decision.
        shutil.rmtree(store)
        store.mkdir()
        with pools(root, routed, 'jta', store, 'log-promoted') as (_, port):
            recover(port)
            finished = settled(dbs, 'decided', 1)
            rows = {name: db.rows() for name, db in dbs.items()}
            recover(port)
            require(all(db.rows() == rows[name] for name, db in dbs.items()), 'Second recovery changed data')
            require(ask(port, 'write', 'ALL', 'promoted-0')[0] == 200, 'Promoted log is not writable')
            settled(dbs, 'promoted', 1)
        report['primary_lost'] = {'boundary': boundary, 'decisions_on_standby': pending, 'promoted_ms': promoted,
                                  'after_recovery': finished, 'records_left': decisions(pair.standby)}
    persist(root / 'target/jta-log.json', encode(report))
    print('JTA log:', json.dumps(report), flush=True)
