"""Three independent etcd processes on the ledger runner; never authorize from a stale read."""

import base64
import json

from continuity import require
from election import bridge, cluster, ctl
from reconciliation import encode, operation
from replication import docker, wait_until
from shipment import digest


STEPS = ('start', 'insert', 'elect', 'change', 'recover', 'isolate', 'blocked', 'heal', 'resume', 'scan')
PREFIX = '/jpa/decisions/'


def status(member):
    result = ctl(member, 'endpoint', 'status', '--write-out=json')
    require(not result.returncode, result.stderr)
    return json.loads(result.stdout)[0]['Status']


def read(member, *, local=False):
    mode = 's' if local else 'l'
    result = ctl(member, 'get', '--prefix', '--print-value-only', '--consistency=' + mode, PREFIX)
    require(not result.returncode, result.stderr)
    values = [json.loads(base64.b64decode(line)) for line in result.stdout.splitlines() if line]
    return sorted(values, key=lambda item: item['frame']['sequence'])


def append(member, entry):
    frame = entry['frame']
    require(entry['decision']['prepared'] == digest(encode(frame)), 'Unbound participant image')
    key = PREFIX + operation(frame)
    value = base64.b64encode(encode(entry)).decode()
    result = ctl(member, 'txn', data=f'version("{key}") = "0"\n\nput {key} {value}\n\nget {key}\n\n')
    require(not result.returncode, result.stderr)
    if result.stdout.startswith('SUCCESS'):
        return 'stored'
    require(result.stdout.startswith('FAILURE'), 'Unexpected transaction result')
    return 'duplicate' if result.stdout.splitlines()[-1] == value else 'conflict'


class Quorum:
    def __init__(self, stack):
        self.members = cluster(stack, bridge(stack, internal=True))
        self.live = dict(self.members)
        self.ids = {name: status(node)['header']['member_id'] for name, node in self.members.items()}
        require(len(set(self.ids.values())) == 3, 'Shared ledger member')
        self.elect()

    def elect(self):
        def elected():
            leaders = {status(member).get('leader') for member in self.live.values()}
            return len(leaders) == 1 and next(iter(leaders)) in {self.ids[n] for n in self.live}

        wait_until('replicated ledger election', elected)
        leader = status(next(iter(self.live.values())))['leader']
        self.leader = next(name for name in self.live if self.ids[name] == leader)
        self.endpoint = self.live[self.leader]
        wait_until('linearizable ledger', lambda: not ctl(self.endpoint, 'endpoint', 'health').returncode)
        return {'leader': self.leader, 'term': status(self.endpoint)['raftTerm'], 'members': sorted(self.live)}

    def converge(self):
        entries = read(self.endpoint)
        for member in self.live.values():
            wait_until('local Raft apply', lambda: read(member, local=True) == entries)
        return entries

    def stop_leader(self):
        victim = self.live.pop(self.leader)
        docker('kill', '--signal=KILL', victim)
        require(docker('inspect', '-f', '{{.State.ExitCode}}', victim) == '137', 'Leader survived')
        return self.leader

    def restart(self, name):
        member = self.members[name]
        docker('start', member)
        self.live[name] = member
        wait_until('restarted member', lambda: not ctl(member, 'endpoint', 'health').returncode)

    def exchange(self, step, message):
        if step == 'start':
            return self.elect()
        if step == 'elect':
            before = self.converge()
            self.first = self.stop_leader()
            result = self.elect()
            require(self.converge() == before, 'Decision lost on leader failover')
            return result
        if step == 'recover':
            return {'entries': self.converge()}
        if step == 'isolate':
            self.second = self.stop_leader()
            self.endpoint = next(iter(self.live.values()))
            wait_until('loss of majority', lambda: not status(self.endpoint).get('leader'))
            return {'members': sorted(self.live)}
        if step == 'heal':
            self.restart(self.first)
            result = self.elect()
            entries = self.converge()
            require(entries == self.before_cut, 'Stale member lost a newer decision')
            require(append(self.endpoint, dict(message, outcome='rollback')) == 'stored', 'Abort lost race')
            return dict(result, entries=self.converge())
        if step == 'scan':
            self.restart(self.second)
            result = self.elect()
            entries = self.converge()
            require(append(self.endpoint, entries[0]) == 'duplicate', 'Duplicate accepted after rejoin')
            require(append(self.endpoint, dict(entries[0], outcome='rollback')) == 'conflict', 'Decision reversed')
            require(self.converge() == entries, 'Rejoin changed history')
            return dict(result, entries=entries, copies={k: digest(encode(read(v, local=True)))
                                                        for k, v in self.live.items()})
        # Never submit a potentially delayed put after a failed quorum check.
        probe = ctl(self.endpoint, 'get', '--consistency=l', PREFIX + operation(message['frame']))
        if probe.returncode:
            require(not status(self.endpoint).get('leader') and read(self.endpoint, local=True) == self.before_cut,
                    'Unexpected ledger read failure')
            return {'status': 'no-quorum'}
        require(append(self.endpoint, message) == 'stored', 'Repeated decision')
        entries = self.converge()
        require(entries[-1] == message, 'Decision read-back mismatch')
        if step == 'change':
            self.before_cut = entries
        return {'status': 'stored', 'digest': digest(encode(message)), 'copies': len(self.live)}
