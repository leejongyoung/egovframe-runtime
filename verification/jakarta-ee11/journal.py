"""Test-only logical journal for the two disjoint post-checkpoint transactions."""

import hashlib
import json
import os

from continuity import require


COLUMNS = ('id', 'name', 'dept', 'created_by', 'created_date', 'modified_by', 'modified_date', 'deleted_date')


def record_changes(vault, db):
    # Read through a separate committed session. The two commits touch disjoint keys;
    # the other request has flushed but remains in its open transaction.
    postgres = db.engine == 'postgres'
    quote = 'quote_nullable' if postgres else 'QUOTE'
    values = ','.join(f'{quote}({col})' for col in COLUMNS)
    client = db.client if postgres else [*db.client, '--raw']
    sql = ['BEGIN;']
    for predicate, count in [("name='late-uncertain'", 1), ("id IN (1,5) OR name='late-ack'", 3)]:
        query = f"SELECT concat_ws(',',{values}) FROM crud_employee WHERE {predicate} ORDER BY id;"
        changes = db.run(client, query.encode()).decode().splitlines()
        require(len(changes) == count, f'{db.engine}: incomplete transaction image')
        rows = ','.join(f'({row})' for row in changes)
        statement = f"INSERT INTO crud_employee ({','.join(COLUMNS)}) VALUES {rows}"
        if postgres:
            statement += ' ON CONFLICT (id) DO UPDATE SET ' + ','.join(f'{c}=excluded.{c}' for c in COLUMNS[1:])
        else:
            statement += ' ON DUPLICATE KEY UPDATE ' + ','.join(f'{c}=VALUES({c})' for c in COLUMNS[1:])
        sql.append(statement + ';')
    if postgres:
        sequence = db.run(client, b'SELECT last_value FROM crud_employee_id_seq;').strip()
        sql.append(f"SELECT setval('crud_employee_id_seq', {int(sequence)}, true);")
    sql.append('COMMIT;')
    current = db.rows()
    require(len(current.splitlines()) == 8 and b'late-open' not in current, 'Uncommitted insert visible')
    # The full row set is only a comparison digest; recovery cannot read it back.
    payload = {'delta': '\n'.join(sql), 'expected': hashlib.sha256(current).hexdigest()}
    with (vault / f'{db.engine}.delta').open('x', encoding='utf-8') as output:
        json.dump(payload, output, ensure_ascii=False)
        output.flush()
        os.fsync(output.fileno())
    directory = os.open(vault, os.O_RDONLY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


def replay_changes(vault, db):
    record = json.loads((vault / f'{db.engine}.delta').read_text(encoding='utf-8'))
    expected = record['expected']
    require(hashlib.sha256(db.rows()).hexdigest() != expected, 'Base dump already contains later changes')
    db.run(db.client, record['delta'].encode())
    require(hashlib.sha256(db.rows()).hexdigest() == expected, f'{db.engine}: journal replay differs')
