"""Ship immutable JPA insert events in order. Replay each segment before acknowledging it."""

from concurrent.futures import ThreadPoolExecutor
import hashlib
import json
import os
from pathlib import Path
import subprocess

from continuity import call, park, require
from journal import COLUMNS


def digest(data):
    return hashlib.sha256(data).hexdigest()


def boot():
    return digest(Path('/proc/sys/kernel/random/boot_id').read_bytes())


def persist(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open('xb') as output:
        output.write(data)
        output.flush()
        os.fsync(output.fileno())
    fd = os.open(path.parent, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


def relay(operation, path, channel=None):
    tool = Path(os.environ['RUNNER_TEMP']) / 'shipment/relay.mjs'
    env = dict(os.environ, CHANNEL=channel) if channel else None
    subprocess.run(['node', tool, operation, path], check=True, env=env)


def inserts(db, table, cursor):
    # Only inserts are streamed here. Writes are serialized across segment boundaries.
    postgres = db.engine == 'postgres'
    quote = 'quote_nullable' if postgres else 'QUOTE'
    values = ','.join(f'{quote}({col})' for col in COLUMNS)
    client = db.client if postgres else [*db.client, '--raw']
    query = f"SELECT id,concat_ws(',',{values}) FROM {table} WHERE id>{int(cursor)} ORDER BY id;"
    raw = db.run(client, query.encode()).decode().splitlines()
    changes = [line.split('|' if postgres else '\t', 1) for line in raw]
    require(changes, f'{db.engine}: empty change segment')
    sql = f"INSERT INTO crud_employee ({','.join(COLUMNS)}) VALUES "
    sql += ','.join('(' + row + ')' for _, row in changes) + ';'
    end = int(changes[-1][0])
    if postgres:
        sql += f"\nSELECT setval('crud_employee_id_seq',{end},true);"
    return sql, end, len(changes)


def apply(frame, index, destinations):
    require(frame['index'] == index and set(frame['db']) == set(destinations), 'Unexpected log segment')
    for name, db in destinations.items():
        data = frame['db'][name]
        db.run(db.client, data['sql'].encode())
        require(digest(db.rows()) == data['digest'], f'{name}: receiver differs at {index}')


class Sender:
    def __init__(self, root, stack, databases, sources):
        self.folder = root / 'target/outgoing'
        self.remote = os.environ.get('GITHUB_ACTIONS') == 'true'
        self.receiver = None if self.remote else stack.enter_context(databases())[1]
        self.positions = {name: 0 for name in sources}
        self.confirmed = []
        self.send(sources, 0)
        for db in sources.values():
            db.run(db.client, b'CREATE TABLE probe_outbox AS SELECT * FROM crud_employee WHERE 1=0;')

    def send(self, sources, count):
        index = len(self.confirmed)
        frame = {'index': index, 'db': {}}
        if self.remote:
            frame['producer'] = boot()
        for name, db in sources.items():
            if not index:
                rows, dump = db.checkpoint()
                sql = dump.decode()
            else:
                sql, self.positions[name], actual = inserts(db, 'probe_outbox', self.positions[name])
                require(actual == count, f'{name}: expected {count} new commits, got {actual}')
                rows = db.rows()
            frame['db'][name] = {'sql': sql, 'digest': digest(rows)}
        payload = json.dumps(frame, ensure_ascii=False).encode()
        path = self.folder / f'segment-{index}.json'
        persist(path, payload)
        if self.remote:
            relay('publish', path)
            ack = self.folder / f'ack-{index}.json'
            relay('receive', ack)
            receipt = json.loads(ack.read_bytes())
            require(receipt['digest'] == digest(payload) and receipt['receiver'] != frame['producer'],
                    'Unconfirmed segment or same host')
        else:
            apply(frame, index, self.receiver)
        self.confirmed.append(digest(payload))

    def stream(self, port, ledger, sources):
        with ThreadPoolExecutor(max_workers=len(sources)) as pool:
            for key in ('storage-check', 'storage-live'):
                waiting = park(pool, port, port, ledger, {key: 'publish'})
                self.send(sources, 1)
                call(port, 'POST', '/published')
                for path, future in waiting.items():
                    receipt = future.result(timeout=15)
                    require(receipt.endswith(f':{key}:NEW'), receipt)
                    ledger[path.split('/')[1]][path] = receipt


def receive():
    from verify import databases
    folder = Path('incoming-log').resolve()
    folder.mkdir()
    receipts = []
    with databases() as (_, destinations):
        for index in range(4):
            path = folder / f'segment-{index}.json'
            relay('receive', path)
            payload = path.read_bytes()
            frame = json.loads(payload)
            require(frame['producer'] != boot(), 'Expected independent receiver kernel')
            persist(folder / 'durable' / path.name, payload)
            apply(frame, index, destinations)
            ack = folder / f'ack-{index}.json'
            receipt = {'digest': digest(payload), 'receiver': boot()}
            persist(ack, json.dumps(receipt).encode())
            relay('publish', ack)
            receipts.append(receipt)
    persist(folder / 'receipts.json', json.dumps(receipts).encode())


if __name__ == '__main__':
    import hosts
    from ledger import serve

    receive()
    serve(Path('incoming-log'))
    hosts.serve('x64', Path('incoming-log'))
