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
    db.run(db.client, b'CREATE TABLE probe_commit (op_key VARCHAR(80) PRIMARY KEY, employee_id BIGINT NOT NULL, '
           b'revision INTEGER NOT NULL, row_image TEXT NOT NULL, confirmed INTEGER NOT NULL DEFAULT 0, '
           b'UNIQUE(employee_id,revision)); CREATE TABLE probe_hold (op_key VARCHAR(80) PRIMARY KEY);')


def image_sql(db):
    quote = 'quote_nullable' if db.engine == 'postgres' else 'QUOTE'
    return "concat_ws(','," + ','.join(f'{quote}(e.{col})' for col in COLUMNS) + ')'


def operation(frame):
    key = frame['key']
    require(re.fullmatch('sync-[a-z]+', key), 'Invalid operation key')
    return key


def path_for(frame, engine):
    return f"/{engine}/{operation(frame)}" + frame['edit']


class RevisionOrderError(ValueError):
    pass


def restore_revision(db, frame, decision):
    key = operation(frame)
    employee_id = int(decision['ids'][db.engine])
    revision = int(decision['revisions'][db.engine])
    prior = db.run(db.client, ('SELECT COALESCE(MAX(revision),0) FROM probe_commit '
                               f'WHERE employee_id={employee_id};').encode())
    if int(prior) + 1 != revision or bool(frame['edit']) != (revision > 1):
        raise RevisionOrderError(f'{key}: missing predecessor or duplicate revision')
    sql = f"INSERT INTO crud_employee ({','.join(COLUMNS)}) VALUES ({frame['images'][db.engine]})"
    if revision > 1:
        if db.engine == 'postgres':
            sql += ' ON CONFLICT (id) DO UPDATE SET ' + ','.join(f'{c}=excluded.{c}' for c in COLUMNS[1:])
        else:
            sql += ' ON DUPLICATE KEY UPDATE ' + ','.join(f'{c}=VALUES({c})' for c in COLUMNS[1:])
    elif db.engine == 'postgres':
        sql += f"; SELECT setval('crud_employee_id_seq',{employee_id},true)"
    sql += (f"; INSERT INTO probe_commit (op_key,employee_id,revision,row_image,confirmed) "
            f"SELECT '{key}',e.id,{revision},{image_sql(db)},1 FROM crud_employee e WHERE e.id={employee_id};")
    db.run(db.client, f'BEGIN; {sql} COMMIT;'.encode())
    client = db.client if db.engine == 'postgres' else [*db.client, '--raw']
    saved = db.run(client, f"SELECT row_image FROM probe_commit WHERE op_key='{key}';".encode())
    require(saved.decode().rstrip('\n') == frame['images'][db.engine], f'{key}: historical image differs')
    if 'rows' in decision:
        require(digest(db.rows()) == decision['rows'][db.engine], f'{key}: checkpoint mismatch')


def acknowledge(databases, frame, decision):
    require(decision['prepared'] == digest(encode(frame)), 'Approval for a different transaction')
    for name, db in databases.items():
        employee_id = int(decision['ids'][name])
        where = (f"op_key='{operation(frame)}' AND employee_id={employee_id} "
                 f"AND revision={int(decision['revisions'][name])}")
        sql = (f'UPDATE probe_commit SET confirmed=1 WHERE {where} AND confirmed=0; '
               f'SELECT op_key FROM probe_commit WHERE {where} AND confirmed=1;')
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


def evidence(db):
    # A later update may legitimately change the row. Check every historical image
    # against its prepare, and only the head of each history against the current row.
    query = (f"SELECT p.op_key,p.employee_id,p.revision,p.confirmed,p.row_image,{image_sql(db)} "
             "FROM probe_commit p JOIN crud_employee e ON e.id=p.employee_id ORDER BY p.employee_id,p.revision;")
    postgres = db.engine == 'postgres'
    client = db.client if postgres else [*db.client, '--raw']
    witnesses, heads = {}, {}
    for line in db.run(client, query.encode()).decode().splitlines():
        key, employee_id, revision, confirmed, image, live = line.split('|' if postgres else '\t')
        previous = heads.get(employee_id, (0, False))
        count = previous[0] + 1
        heads[employee_id] = (count, count == int(revision) and image == live)
        if confirmed == '0':
            witnesses[key] = (employee_id, int(revision), image)
    return witnesses, heads


def compare(frames, databases):
    histories = {name: evidence(db) for name, db in databases.items()}
    decisions, observations = [], {}
    for frame in sorted(frames, key=lambda item: item['sequence']):
        key = operation(frame)
        states = observations[key] = {}
        ids, revisions = {}, {}
        for name, (witnesses, heads) in histories.items():
            if key not in witnesses:
                states[name] = 'absent'
                continue
            employee_id, revision, image = witnesses[key]
            if image != frame['images'][name] or not heads[employee_id][1]:
                states[name] = 'mismatch'
                continue
            states[name] = 'match'
            ids[name], revisions[name] = employee_id, revision
        if len(ids) == len(databases):
            decisions.append({'prepared': digest(encode(frame)), 'ids': ids, 'revisions': revisions})
    return decisions, observations


def inspect_pending(recorder, sources, replicas, expected_keys):
    frames = recorder.exchange('scan', {})['pending']
    # Both entities have valid subsequent edits. An unjournaled edit must still fail closed.
    for corrupt in (True, False):
        for name, db in sources.items():
            value = "'다른 내용'" if corrupt else "CASE name WHEN 'sync-uncertain' THEN 'third' ELSE 'second' END"
            sql = f"UPDATE crud_employee SET dept={value} WHERE name IN ('sync-uncertain','sync-other');"
            db.run(db.client, sql.encode())
            expected = db.rows()
            wait_until(name + ' evidence replication', lambda: replicas[name].rows() == expected)
        if corrupt:
            decisions, states = compare(frames, replicas)
            require(not decisions and all(set(states[key].values()) == {'mismatch'} for key in expected_keys),
                    'Unsafe approval on conflicting evidence')
            recorder.report['withheld'] = states


def reject_duplicates(port, receipts, databases, expected_count):
    before = {name: db.rows() for name, db in databases.items()}
    with ThreadPoolExecutor(max_workers=6) as pool:
        requests = [(path, pool.submit(request, port, 'POST', path)) for path in receipts for _ in range(2)]
        for path, task in requests:
            require(task.result() == (409, receipts[path]), path + ': duplicate approval or incorrect ID')
    for name, db in databases.items():
        require(db.rows() == before[name], name + ': duplicate request changed business data')
        count = db.run(db.client, b'SELECT COUNT(*) FROM probe_commit WHERE confirmed=1;')
        require(int(count) == expected_count, name + ': unexpected witness count')


def recover(recorder, databases, engines, port, expected_keys):
    frames = recorder.exchange('restart', {})['pending']
    with ThreadPoolExecutor(max_workers=2) as pool:
        attempts = [pool.submit(compare, frames, databases) for _ in range(2)]
        plans = [future.result() for future in attempts]
        require(plans[0] == plans[1], 'Independent readers disagree')
        decisions, states = plans[0]
        matched = {key for key, values in states.items() if set(values.values()) == {'match'}}
        require(matched == expected_keys and all(set(states[key].values()) == {'absent'}
                for key in ('sync-disconnect', 'sync-undo')), 'Unexpected reconciliation plan')
        recorder.report['compared'] = states
        repair = pool.submit(recorder.exchange, 'repair', [plan[0] for plan in plans])
        for frame in frames:
            if frame['key'] in matched:
                for engine in engines.values():
                    require(call(port, 'POST', path_for(frame, engine), expected=503) == 'existing',
                            'Retry accepted before decision read-back')
        outcomes = repair.result()['claims']
    require(len(outcomes) == len(decisions), 'Incomplete repair')
    for decision in decisions:
        result = outcomes[decision['prepared']]
        require(result['outcomes'] == ['created', 'duplicate'] and result['digest'] == digest(encode(decision)),
                'Expected one immutable confirmation per transaction')
    recorder.report['repair'] = outcomes

    snapshot = recorder.exchange('rescan', {})
    require(len(snapshot['pending']) == 2 and not compare(snapshot['pending'], databases)[0], 'Repeat repair possible')
    receipts = {}
    for frame, decision in snapshot['records']:
        if decision in decisions:
            acknowledge(databases, frame, decision)
            for name, engine in engines.items():
                path = path_for(frame, engine)
                target = frame['edit'].split('/')[1] if frame['edit'] else frame['key']
                receipts[path] = f"{decision['ids'][name]}:{target}:NEW"
    require(len(receipts) == len(matched) * len(engines), 'Missing repaired transactions')
    reject_duplicates(port, receipts, databases, len(snapshot['records']))
    return receipts
