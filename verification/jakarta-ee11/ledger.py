"""Test coordinator: the decision is binding before any participant may commit."""

from contextlib import closing
import json
import os
import sqlite3

from continuity import require
from reconciliation import encode
from shipment import boot, digest, persist, relay


KEYS = ('book', 'void', 'edit', 'defer', 'blocked')
STEPS = ('open', *KEYS[:2], 'resolve', *KEYS[2:], 'duplicate', 'conflict', 'recover', 'rescan')
READS = ('resolve', 'recover', 'rescan')


def dispatch(path, step, message):
    # Open an existing database on every operation. A missing ledger is not an empty ledger.
    mode = 'rwc' if step == 'open' else 'ro' if step == 'blocked' or step in READS else 'rw'
    with closing(sqlite3.connect(path.resolve().as_uri() + '?mode=' + mode, uri=True)) as db:
        db.execute('PRAGMA synchronous=FULL')
        if step == 'open':
            with db:
                db.execute('CREATE TABLE decisions (op_key TEXT PRIMARY KEY, position INTEGER UNIQUE NOT NULL, '
                           'prepared TEXT NOT NULL, outcome TEXT NOT NULL CHECK(outcome IN (\'commit\',\'rollback\')))')
            return {'status': 'ready'}
        if step in READS:
            require(db.execute('PRAGMA integrity_check').fetchall() == [('ok',)], 'Corrupt decision ledger')
            db.row_factory = sqlite3.Row
            return {'entries': [dict(row) for row in db.execute('SELECT * FROM decisions ORDER BY position')]}
        try:
            with db:
                db.execute('INSERT INTO decisions VALUES (:op_key,:position,:prepared,:outcome)', message)
        except sqlite3.IntegrityError:
            existing = db.execute('SELECT position,prepared,outcome FROM decisions WHERE op_key=?',
                                  (message['op_key'],)).fetchone()
            same = existing == (message['position'], message['prepared'], message['outcome'])
            return {'status': 'duplicate' if same else 'conflict'}
        except sqlite3.OperationalError as exc:
            if step != 'blocked' or 'readonly' not in str(exc):
                raise
            return {'status': 'readonly'}
        return {'status': 'stored'}


def serve(folder):
    report = {'receiver': boot(), 'steps': {}}
    for step in STEPS:
        path = folder / f'ledger-{step}.json'
        relay('receive', path)
        data = path.read_bytes()
        command = json.loads(data)
        require(command['sender'] != report['receiver'], 'Ledger must use an independent kernel')
        result = dispatch(folder / 'decisions.sqlite', step, command['message'])
        report['steps'][step] = result
        ack = folder / f'decided-{step}.json'
        persist(ack, encode({'request': digest(data), 'receiver': report['receiver'], 'result': result}))
        relay('publish', ack)
    persist(folder / 'ledger-report.json', encode(report))


class Ledger:
    def __init__(self, folder):
        self.folder = folder
        self.remote = os.environ.get('GITHUB_ACTIONS') == 'true'
        self.sender = boot() if self.remote else 'local'
        self.receiver = None

    def exchange(self, step, message):
        if not self.remote:
            return dispatch(self.folder / 'decisions.sqlite', step, message)
        data = encode({'sender': self.sender, 'message': message})
        path = self.folder / f'ledger-{step}.json'
        persist(path, data)
        relay('publish', path)
        ack = self.folder / f'decided-{step}.json'
        relay('receive', ack)
        response = json.loads(ack.read_bytes())
        require(response['request'] == digest(data) and response['receiver'] != self.sender,
                'Invalid ledger receipt')
        require(self.receiver in (None, response['receiver']), 'Ledger host changed')
        self.receiver = response['receiver']
        return response['result']
