"""Recover missing confirmations from committed JPA witnesses, never from a prepare alone."""

from concurrent.futures import ThreadPoolExecutor
import json
import os
import re
from threading import Barrier

from continuity import call, request, require
from journal import COLUMNS
from replication import wait_until
from shipment import digest, persist


def encode(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True).encode()


def create_witnesses(db):
    db.run(db.client, b'CREATE TABLE probe_commit (op_key VARCHAR(80) PRIMARY KEY, '
           b'employee_id BIGINT NOT NULL UNIQUE, confirmed INTEGER NOT NULL DEFAULT 0);')


def restore_witness(db, employee_id):
    sql = ('INSERT INTO probe_commit (op_key,employee_id,confirmed) '
           f'SELECT name,id,1 FROM crud_employee WHERE id={employee_id};')
    db.run(db.client, sql.encode())


def acknowledge(databases, frame, decision):
    require(decision['prepared'] == digest(encode(frame)), 'Approval for a different transaction')
    for name, db in databases.items():
        employee_id = int(decision['ids'][name])
        sql = (f'UPDATE probe_commit SET confirmed=1 WHERE employee_id={employee_id} AND confirmed=0; '
               f'SELECT op_key FROM probe_commit WHERE employee_id={employee_id} AND confirmed=1;')
        require(db.run(db.client, sql.encode()).decode().strip() == frame['key'], 'Missing operation witness')


def pending(folder):
    return [json.loads(path.read_bytes()) for path in sorted(folder.glob('*-prepare'))
            if not path.with_name(path.name.replace('-prepare', '-commit')).exists()]


def claim(folder, proposals):
    # Competing workers publish a fully synced file without ever overwriting a winner.
    images = {digest(path.read_bytes()): path for path in folder.glob('*-prepare')}
    barrier = Barrier(len(proposals), timeout=15)

    def publish(item):
        index, decision = item
        prepared = images[decision['prepared']]
        target = prepared.with_name(prepared.name.replace('-prepare', '-commit'))
        data = encode(decision)
        temp = folder / f'.decision-{index}'
        persist(temp, data)
        try:
            barrier.wait()
            try:
                os.link(temp, target)
                return 'created'
            except FileExistsError:
                require(target.read_bytes() == data, 'Conflicting confirmation')
                return 'duplicate'
        finally:
            temp.unlink()

    with ThreadPoolExecutor(max_workers=len(proposals)) as pool:
        outcomes = sorted(pool.map(publish, enumerate(proposals)))
    fd = os.open(folder, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)
    return {'outcomes': outcomes, 'digest': digest(encode(proposals[0]))}


def evidence(db, key, expected):
    require(re.fullmatch('sync-[a-z]+', key), 'Invalid operation key')
    postgres = db.engine == 'postgres'
    quote = 'quote_nullable' if postgres else 'QUOTE'
    values = ','.join(f'{quote}(e.{col})' for col in COLUMNS)
    query = (f"SELECT p.employee_id,concat_ws(',',{values}) FROM probe_commit p "
             'JOIN crud_employee e ON e.id=p.employee_id AND e.name=p.op_key '
             f"WHERE p.op_key='{key}' AND p.confirmed=0;")
    client = db.client if postgres else [*db.client, '--raw']
    row = db.run(client, query.encode()).decode().rstrip('\n')
    if not row:
        return 'absent', None
    employee_id, image = row.split('|' if postgres else '\t', 1)
    return ('match', employee_id) if image == expected else ('mismatch', None)


def compare(frames, databases):
    decisions = []
    observations = {}
    for frame in frames:
        key = frame['key']
        results = {name: evidence(db, key, frame['images'][name]) for name, db in databases.items()}
        observations[key] = {name: state for name, (state, _) in results.items()}
        # Never infer a commit from the sibling engines in the transport batch.
        if all(state == 'match' for state, _ in results.values()):
            decisions.append({'prepared': digest(encode(frame)), 'ids': {k: v for k, (_, v) in results.items()},
                              'rows': {name: digest(db.rows()) for name, db in databases.items()}})
    return decisions, observations


def inspect_pending(recorder, sources, replicas):
    # Keep the operation key and ID intact but change the actual committed row.
    frames = recorder.exchange('scan', {})['pending']
    for dept in ('다른 내용', '연속성'):
        for name, db in sources.items():
            sql = f"UPDATE crud_employee SET dept='{dept}' WHERE name='sync-uncertain';"
            db.run(db.client, sql.encode())
            expected = db.rows()
            wait_until(name + ' evidence replication', lambda: replicas[name].rows() == expected)
        if dept == '다른 내용':
            decisions, states = compare(frames, replicas)
            require(not decisions and set(states['sync-uncertain'].values()) == {'mismatch'} and
                    set(states['sync-disconnect'].values()) == {'absent'}, 'Unsafe approval on conflicting evidence')
            recorder.report['withheld'] = states


def reject_duplicates(port, receipts, databases):
    before = {name: db.rows() for name, db in databases.items()}
    with ThreadPoolExecutor(max_workers=6) as pool:
        requests = [(path, pool.submit(request, port, 'POST', path)) for path in receipts for _ in range(2)]
        for path, task in requests:
            require(task.result() == (409, receipts[path]), path + ': duplicate approval or incorrect ID')
    for name, db in databases.items():
        require(db.rows() == before[name], name + ': duplicate request changed business data')
        count = db.run(db.client, b'SELECT COUNT(*) FROM probe_commit WHERE confirmed=1;')
        require(int(count) == 3, name + ': unexpected witness count')


def recover(recorder, databases, engines, port):
    frames = recorder.exchange('restart', {})['pending']
    with ThreadPoolExecutor(max_workers=2) as pool:
        attempts = [pool.submit(compare, frames, databases) for _ in range(2)]
        plans = [future.result() for future in attempts]
        require(plans[0] == plans[1], 'Independent readers disagree')
        decisions, states = plans[0]
        require(len(decisions) == 1 and set(states['sync-disconnect'].values()) == {'absent'},
                'Recovery requires an exact committed witness')
        recorder.report['compared'] = states
        repair = pool.submit(recorder.exchange, 'repair', [plan[0][0] for plan in plans])
        for engine in engines.values():
            require(call(port, 'POST', f'/{engine}/sync-uncertain', expected=503) == 'existing',
                    'Retry accepted before decision read-back')
        outcome = repair.result()
    require(outcome['outcomes'] == ['created', 'duplicate'] and outcome['digest'] == digest(encode(decisions[0])),
            'Expected exactly one immutable confirmation')
    recorder.report['repair'] = outcome

    # Refresh from the durable journal, not the winning worker's response.
    snapshot = recorder.exchange('rescan', {})
    require(len(snapshot['pending']) == 1 and not compare(snapshot['pending'], databases)[0], 'Repeat repair possible')
    frame, decision = next((f, d) for f, d in snapshot['records'] if d == decisions[0])
    acknowledge(databases, frame, decision)
    receipts = {f"/{engine}/{frame['key']}": f"{decision['ids'][name]}:{frame['key']}:NEW"
                for name, engine in engines.items()}
    reject_duplicates(port, receipts, databases)
    return receipts
