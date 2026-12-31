"""Native prepared transactions with independent images and commit decisions, synthetic DBs only."""

from contextlib import ExitStack

from continuity import call, require, worker
from ledger import KEYS, Ledger
from reconciliation import (create_witnesses, encode, image_sql, operation, path_for,
                            reject_duplicates, restore_revision)
from replication import admin, docker, volume
from shipment import digest


def prepare(db, frame):
    key = operation(frame)
    employee_id = frame['id']
    if frame['edit']:
        dept = frame['edit'].split('/')[-1]
        mutation = (f"UPDATE crud_employee SET dept='{dept}',modified_by='NEW',modified_date=CURRENT_TIMESTAMP "
                    f"WHERE id={employee_id} AND name='sync-book';")
    else:
        mutation = ("INSERT INTO crud_employee (id,name,dept,created_by,created_date) "
                    f"VALUES ({employee_id},'{key}','first','NEW',CURRENT_TIMESTAMP);")
    postgres = db.engine == 'postgres'
    start = 'BEGIN;' if postgres else f"XA START '{key}';"
    end = f"PREPARE TRANSACTION '{key}';" if postgres else f"XA END '{key}'; XA PREPARE '{key}';"
    sql = (f"{start} {mutation} INSERT INTO probe_commit (op_key,employee_id,revision,row_image) "
           f"SELECT '{key}',e.id,{frame['revision']},{image_sql(db)} FROM crud_employee e WHERE e.id={employee_id}; "
           f"SELECT row_image FROM probe_commit WHERE op_key='{key}'; {end}")
    client = db.client if postgres else [*db.client, '--raw']
    image = db.run(client, sql.encode()).decode().strip()
    require(image and '\n' not in image, 'Expected a single prepared image')
    return image


def outstanding(db):
    if db.engine == 'postgres':
        return set(db.run(db.client, b'SELECT gid FROM pg_prepared_xacts;').decode().splitlines())
    return {line.split('\t')[-1] for line in admin(db, 'XA RECOVER;').splitlines()}


def finish(db, key, outcome):
    action = 'COMMIT' if outcome == 'commit' else 'ROLLBACK'
    command = f'{action} PREPARED' if db.engine == 'postgres' else f'XA {action}'
    db.run(db.client, f"{command} '{key}';".encode())


def resolve_prepared(db, actions):
    xids = outstanding(db)
    resolved = {}
    for frame, outcome in actions:
        key = operation(frame)
        if key in xids and outcome != 'unknown':
            finish(db, key, outcome)
            resolved[key] = outcome
    return resolved


def inject(recorder, ledger, sources):
    require(ledger.exchange('open', {}) == {'status': 'ready'}, 'Ledger unavailable')
    pending = set()
    for position, key in enumerate(KEYS):
        edit = {'edit': '/sync-book/second', 'defer': '/sync-book/third'}.get(key, '')
        frame = {'sequence': position, 'key': 'sync-' + key, 'edit': edit,
                 'id': 101 if edit else 101 + position, 'revision': {'edit': 2, 'defer': 3}.get(key, 1)}
        before = {name: db.rows() for name, db in sources.items()}
        frame['images'] = {name: prepare(db, frame) for name, db in sources.items()}
        pending.add(frame['key'])
        for name, db in sources.items():
            require(outstanding(db) == pending and db.rows() == before[name], 'Prepare escaped isolation')
        receipt = recorder.exchange(f'ledger-{key}-prepare', frame)
        require(receipt == {'digest': digest(encode(frame))}, 'Independent image not durable')
        proposal = {'op_key': frame['key'], 'position': position, 'prepared': receipt['digest'],
                    'outcome': 'rollback' if key == 'void' else 'commit'}
        result = ledger.exchange(key, proposal)
        if key == 'blocked':
            require(result == {'status': 'readonly'}, 'Accepted a write without a ledger')
            continue
        require(result == {'status': 'stored'}, 'Decision not durable')
        if key == 'book':
            first = proposal
            continue
        if key == 'void':
            # The original connections are gone. Resolve both XIDs using fresh reads from the two stores.
            images = recorder.exchange('ledger-live', {})['images']
            entries = ledger.exchange('resolve', {})['entries']
            actions = plan(images, entries)
            require(actions is not None, 'Unmatched live decisions')
            resolved = {name: resolve_prepared(db, actions) for name, db in sources.items()}
            for name, db in sources.items():
                require(resolved[name] == {'sync-book': 'commit', 'sync-void': 'rollback'}
                        and not outstanding(db) and not resolve_prepared(db, actions), 'Wrong live resolution')
            recorder.report['resolved_xids'] = resolved
            pending.clear()
        elif key == 'edit':
            for db in sources.values():
                finish(db, frame['key'], proposal['outcome'])
            pending.remove(frame['key'])
        # Leave defer in doubt: durable decision, no participant COMMIT before disk loss.
    for name, db in sources.items():
        rows = db.rows()
        require(outstanding(db) == {'sync-defer', 'sync-blocked'} and b'second' in rows
                and b'third' not in rows and b'sync-void' not in rows and b'sync-blocked' not in rows,
                name + ': incorrect state before loss')
        require(int(db.run(db.client, b'SELECT COUNT(*) FROM probe_commit WHERE confirmed=0;')) == 2,
                'Expected two committed but unacknowledged transactions')
    require(ledger.exchange('duplicate', first) == {'status': 'duplicate'}, 'Repeated decision inserted')
    require(ledger.exchange('conflict', dict(first, outcome='rollback')) == {'status': 'conflict'},
            'Conflicting decision overwrote a commit')


def plan(frames, entries):
    # Validate the complete join before applying anything. A missing decision never means rollback.
    by_key = {item['op_key']: item for item in entries}
    keys = {operation(frame) for frame in frames}
    if len(by_key) != len(entries) or len(keys) != len(frames) or not by_key.keys() <= keys:
        return None
    ordered = sorted(frames, key=lambda f: f['sequence'])
    result, revisions = [], {}
    for index, frame in enumerate(ordered):
        item = by_key.get(frame['key'])
        if frame['sequence'] != index:
            return None
        if item is None:
            outcome = 'unknown'
        elif (item['position'] != index or item['prepared'] != digest(encode(frame))
              or item['outcome'] not in ('commit', 'rollback')):
            return None
        else:
            outcome = item['outcome']
        if outcome == 'commit':
            revision = revisions.get(frame['id'], 0) + 1
            if frame['revision'] != revision or bool(frame['edit']) != (revision > 1):
                return None
            revisions[frame['id']] = revision
        result.append((frame, outcome))
    return result


def reconcile(db, actions):
    # Recovery runs offline. Each revision and its applied witness commit together.
    client = db.client if db.engine == 'postgres' else [*db.client, '--raw']
    counts = {'applied': 0, 'already': 0, 'rollback': 0, 'unknown': 0}
    for frame, outcome in actions:
        key = operation(frame)
        proof = db.run(client, (f"SELECT row_image FROM probe_commit WHERE op_key='{key}' AND confirmed=1 "
                               f"AND employee_id={frame['id']} AND revision={frame['revision']};").encode())
        if outcome != 'commit':
            require(not proof, 'Local commit conflicts with unresolved or aborted transaction')
            conflict = 'ON CONFLICT DO NOTHING' if db.engine == 'postgres' else 'ON DUPLICATE KEY UPDATE op_key=op_key'
            db.run(db.client, f"INSERT INTO probe_hold VALUES ('{key}') {conflict};".encode())
            counts[outcome] += 1
        elif proof:
            require(proof.decode().strip() == frame['images'][db.engine], 'Replayed key changed content')
            counts['already'] += 1
        else:
            restore_revision(db, frame, {'ids': {db.engine: frame['id']},
                                         'revisions': {db.engine: frame['revision']}})
            counts['applied'] += 1
    return counts


def verify_ledger(root, databases, cutover, recorder, engines, bridge):
    folder = root / 'target/ledger'
    folder.mkdir()
    with databases(prepared=True) as (_, sources):
        for name, db in sources.items():
            db.restore(cutover[name])
            create_witnesses(db)
        disks = {volume(db) for db in sources.values()}
        inject(recorder, Ledger(folder), sources)
        docker('kill', '--signal=KILL', *(db.container for db in sources.values()))
    require(len(disks) == 3 and disks.isdisjoint(docker('volume', 'ls', '-q').splitlines()), 'Source survived')

    # No decision proposal, after-commit callback, or source-side witness is a recovery input.
    ledger = Ledger(folder)
    images = recorder.exchange('ledger-images', {})['images']
    entries = ledger.exchange('recover', {})['entries']
    actions = plan(images, entries)
    require(actions and [f['key'] for f, _ in actions] == ['sync-' + k for k in KEYS]
            and [s for _, s in actions] == ['commit', 'rollback', 'commit', 'commit', 'unknown'],
            'Wrong reconciliation outcomes')
    corrupt = dict(images[0], images=dict(images[0]['images'], mysql='changed'))
    require(plan([corrupt, *images[1:]], entries) is None and plan(images, [*entries, entries[0]]) is None
            and plan(images, [e for e in entries if e['op_key'] != 'sync-edit']) is None,
            'Invalid image, duplicate decision or missing predecessor accepted')
    require(all(state == 'unknown' for _, state in plan(images, [])), 'Prepared images treated as decisions')
    with databases() as (env, restored), ExitStack() as stack:
        for name, db in restored.items():
            db.restore(cutover[name])
            create_witnesses(db)
        # Simulate interruption after the first revision; restart using the independent store.
        for db in restored.values():
            require(reconcile(db, actions[:1])['applied'] == 1, 'First commit missing')
        again = ledger.exchange('rescan', {})['entries']
        require(again == entries, 'Decisions changed after reopening')
        resumed = plan(images, again)
        results = {}
        for name, db in restored.items():
            counts = reconcile(db, resumed)
            require(counts == {'already': 1, 'applied': 2, 'rollback': 1, 'unknown': 1}, 'Wrong resume point')
            rows = db.rows()
            repeat = reconcile(db, resumed)
            require(repeat == dict(counts, already=3, applied=0) and db.rows() == rows, 'Repeated apply')
            require(db.run(db.client, b"SELECT dept FROM crud_employee WHERE id=101 AND name='sync-book';").strip()
                    == b'third' and b'sync-void' not in rows and b'sync-blocked' not in rows, 'Wrong final state')
            results[name] = {'resume': counts, 'repeat': repeat, 'rows': digest(rows)}
        guarded = env.copy()
        bridge(stack, guarded)
        with worker(root, guarded, 'NEW', 'ledger') as (_, port):
            receipts = {}
            for engine in engines.values():
                for frame, state in actions:
                    path = path_for(frame, engine)
                    if state == 'commit':
                        receipts[path] = '101:sync-book:NEW'
                    else:
                        call(port, 'GET', path, expected=404)
                        require(call(port, 'POST', path, expected=503) == 'held', 'Unapproved key reused')
            reject_duplicates(port, receipts, restored, 3)
        with worker(root, env, 'OLD', 'ledger-old') as (_, port):
            for engine in engines.values():
                require(call(port, 'GET', f'/{engine}/sync-book') == '101:sync-book:NEW', 'Legacy read failed')
    recorder.report['ledger'] = {'sender': ledger.sender, 'receiver': ledger.receiver, 'lost_disks': len(disks),
                                 'decisions': entries, 'outcomes': {f['key']: s for f, s in actions}, 'db': results}
