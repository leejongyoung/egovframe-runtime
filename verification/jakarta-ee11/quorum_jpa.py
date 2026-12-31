"""Exercise Spring's actual transactional writer and its detached DB participants."""

from concurrent.futures import ThreadPoolExecutor
from contextlib import ExitStack
import os

from continuity import call, crash, request, require, worker
from durable import ENGINES, batch, connect_bridge, release
from ledger import Ledger
from ledger_recovery import outstanding, resolve_prepared
from quorum import Quorum
from reconciliation import (acknowledge, create_witnesses, encode, operation, path_for, reject_duplicates,
                            restore_revision)
from replication import docker, volume
from shipment import digest, persist


def begin(pool, queue, dbs, port, key, sequence, edit=''):
    frame = {'key': 'sync-' + key, 'sequence': sequence, 'edit': edit, 'images': {}}
    paths = {name: path_for(frame, engine) for name, engine in ENGINES.items()}
    before = {name: db.rows() for name, db in dbs.items()}
    tasks = {name: pool.submit(request, port, 'POST', path, 195) for name, path in paths.items()}
    values, gates = batch(queue, 'prepare', paths, tasks)
    ids, revisions = {}, {}
    for name, db in dbs.items():
        employee_id, revision, image = values[name].split(':', 2)
        require(employee_id.isdigit() and int(revision) == (2 if edit else 1), 'Unexpected JPA revision')
        ids[name], revisions[name], frame['images'][name] = employee_id, int(revision), image
        require(db.rows() == before[name] and outstanding(db) == {frame['key']}, 'Not a detached JPA prepare')
    decision = {'ids': ids, 'revisions': revisions, 'prepared': digest(encode(frame))}
    return {'frame': frame, 'decision': decision, 'outcome': 'commit'}, paths, tasks, gates


def success(exchange, step, inflight, queue, dbs, copies):
    entry, paths, tasks, gates = inflight
    receipt = exchange(step, entry)
    require(receipt == {'status': 'stored', 'digest': digest(encode(entry)), 'copies': copies}, 'Missing quorum')
    release(gates, 204)
    ids, confirmations = batch(queue, 'commit', paths, tasks)
    require(ids == entry['decision']['ids'] and all(not outstanding(db) for db in dbs.values()), 'Missing commit')
    acknowledge(dbs, entry['frame'], entry['decision'])
    release(confirmations, 204)
    for name, task in tasks.items():
        require(task.result(15) == (200, f"{ids[name]}:{entry['frame']['key']}:NEW"), 'Wrong JPA approval')


def interrupt(process, tasks, gates):
    try:
        crash(process, tasks)
    finally:
        release(gates, None)


def resolve(dbs, entry):
    frame, outcome = entry['frame'], entry['outcome']
    require(digest(encode(frame)) == entry['decision']['prepared'], 'Wrong decision for prepared transaction')
    for db in dbs.values():
        actions = [(frame, outcome)]
        require(resolve_prepared(db, actions) == {frame['key']: outcome} and not resolve_prepared(db, actions),
                'Prepared transaction not resolved exactly once')
    if outcome == 'commit':
        acknowledge(dbs, frame, entry['decision'])


def exercise(root, env, dbs, channel, queue, pool):
    report = {}

    def exchange(step, message=None):
        result = channel.exchange(step, message or {})
        report[step] = result
        return result

    start = exchange('start')
    with worker(root, env, 'NEW', 'quorum-primary') as (process, port):
        for name, engine in ENGINES.items():
            before = dbs[name].rows()
            require(call(port, 'POST', f'/{engine}/sync-cancel?rollback', expected=503) == 'rollback',
                    'Expected Spring rollback after flush')
            require(dbs[name].rows() == before and not outstanding(dbs[name]) and queue.empty(), 'Rollback leaked')
        success(exchange, 'insert', begin(pool, queue, dbs, port, 'member', 0), queue, dbs, 3)
        successor = exchange('elect')
        require(successor['leader'] != start['leader'] and successor['term'] > start['term'], 'No new leader')
        change, _, tasks, gates = begin(pool, queue, dbs, port, 'modify', 1, '/sync-member/updated')
        receipt = exchange('change', change)
        require(receipt == {'status': 'stored', 'copies': 2, 'digest': digest(encode(change))}, 'No majority')
        interrupt(process, tasks, gates)
    recovered = exchange('recover')['entries']
    require(len(recovered) == 2 and recovered[-1] == change, 'Decision missing after JVM crash')
    resolve(dbs, recovered[-1])
    for db in dbs.values():
        require(b'updated' in db.rows(), 'JPA edit lost after coordinator interruption')
    with worker(root, env, 'NEW', 'quorum-minority') as (process, port):
        require(len(exchange('isolate')['members']) == 1, 'Expected minority')
        blocked, _, tasks, gates = begin(pool, queue, dbs, port, 'minority', 2)
        require(exchange('blocked', blocked) == {'status': 'no-quorum'}, 'Isolated ledger authorized commit')
        interrupt(process, tasks, gates)
    healed = exchange('heal', blocked)['entries']
    require(healed == [*recovered, dict(blocked, outcome='rollback')], 'Missing explicit rollback after quorum')
    resolve(dbs, healed[-1])
    with worker(root, env, 'NEW', 'quorum-resume') as (_, port):
        success(exchange, 'resume', begin(pool, queue, dbs, port, 'resumed', 3), queue, dbs, 2)
    return report, exchange


def rebuild(root, databases, cutover, entries, expected, recorder, label):
    # Only the migration backup and the surviving decisions are inputs.
    with databases() as (fresh, restored):
        receipts, aborted = {}, []
        for name, db in restored.items():
            db.restore(cutover[name])
            create_witnesses(db)
            for entry in entries:
                frame, decision = entry['frame'], entry['decision']
                require(digest(encode(frame)) == decision['prepared'], 'Changed decision image')
                path = path_for(frame, ENGINES[name])
                if entry['outcome'] == 'rollback':
                    db.run(db.client, f"INSERT INTO probe_hold VALUES ('{operation(frame)}');".encode())
                    require(operation(frame).encode() not in db.rows(), 'Aborted write restored')
                    aborted.append(path)
                    continue
                restore_revision(db, frame, decision)
                target = frame['edit'].split('/')[1] if frame['edit'] else frame['key']
                receipts[path] = f"{decision['ids'][name]}:{target}:NEW"
            require(digest(db.rows()) == expected[name], 'Replay mismatch')
        with worker(root, dict(fresh, JAKARTA_RECORDER_PORT=recorder), 'NEW', label + '-retry') as (_, port):
            reject_duplicates(port, receipts, restored, len(receipts) // len(restored))
            for path in aborted:
                require(call(port, 'POST', path, expected=503) == 'held', 'Abort bypassed')
        with worker(root, fresh, 'OLD', label + '-legacy') as (_, port):
            for path, receipt in receipts.items():
                if path.count('/') == 2:
                    require(call(port, 'GET', path) == receipt, 'Legacy JPA read failed')


def verify_quorum(root, databases, cutover):
    folder = root / 'target/quorum'
    folder.mkdir()
    with ExitStack() as stack:
        remote = os.environ.get('GITHUB_ACTIONS') == 'true'
        channel = Ledger(folder, 'quorum-') if remote else Quorum(stack)
        with databases(prepared=True) as (env, dbs), ThreadPoolExecutor(max_workers=3) as pool:
            for name, db in dbs.items():
                db.restore(cutover[name])
                create_witnesses(db)
            env['JAKARTA_QUORUM'] = 'true'
            queue = connect_bridge(stack, env).pending
            report, exchange = exercise(root, env, dbs, channel, queue, pool)
            expected = {name: digest(db.rows()) for name, db in dbs.items()}
            volumes = {volume(db) for db in dbs.values()}
            docker('kill', '--signal=KILL', *(db.container for db in dbs.values()))
        require(len(volumes) == 3 and volumes.isdisjoint(docker('volume', 'ls', '-q').splitlines()), 'Source survived')
        final = exchange('scan')
        entries = final['entries']
        require(len(final['copies']) == 3 and set(final['copies'].values()) == {digest(encode(entries))},
                'Rejoined replicas disagree')
        require([e['outcome'] for e in entries] == ['commit', 'commit', 'rollback', 'commit']
                and entries[:3] == report['heal']['entries'] and digest(encode(entries[3])) == report['resume']['digest'],
                'Replicated decisions changed')
        # The databases are rebuilt from decisions read back after a permanent member replacement.
        replaced = exchange('replace')
        require(replaced['new_id'] != replaced['lost_id'] and replaced['lost'] not in replaced['copies']
                and len(replaced['copies']) == 3 and set(replaced['copies'].values()) == set(final['copies'].values()),
                'Replacement member disagrees')
        rebuild(root, databases, cutover, entries, expected, env['JAKARTA_RECORDER_PORT'], 'quorum')
        report.update(remote=remote, lost_volumes=len(volumes), final_rows=expected)
        if remote:
            report.update(sender=channel.sender, receiver=channel.receiver)
        persist(root / 'target/quorum.json', encode(report))
