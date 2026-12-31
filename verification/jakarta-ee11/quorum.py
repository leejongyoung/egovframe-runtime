"""Three independent etcd processes on the ledger runner; never authorize from a stale read."""

import base64
import json

from continuity import require
from election import bridge, cluster, ctl, start_member
from reconciliation import encode, operation
from replication import docker, wait_until
from shipment import digest


STEPS = ('start', 'insert', 'elect', 'change', 'recover', 'isolate', 'blocked', 'heal', 'resume', 'scan', 'replace')
PREFIX = '/jpa/decisions/'
CANARY = '/jpa/replacement'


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


def roster(member):
    result = ctl(member, 'member', 'list', '--write-out=json')
    require(not result.returncode, result.stderr)
    return {item['ID']: item for item in json.loads(result.stdout)['members']}


def checked(member, *args):
    result = ctl(member, *args)
    require(not result.returncode, result.stderr)
    return result.stdout


def reconfigure(member, *args):
    # etcd refuses membership changes until the remaining voters have been connected for a while.
    def accepted():
        result = ctl(member, 'member', *args)
        require(not result.returncode or 'unhealthy cluster' in result.stderr, result.stderr)
        return not result.returncode

    wait_until('stable voters for reconfiguration', accepted)


class Quorum:
    def __init__(self, stack):
        self.stack = stack
        self.network = bridge(stack, internal=True)
        self.members = cluster(stack, self.network)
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

    def replace(self):
        # The victim never returns: its process, container and data volume are destroyed.
        entries = self.converge()
        lost = self.leader
        victim, lost_id = self.live.pop(lost), self.ids.pop(lost)
        disk, = [m['Name'] for m in json.loads(docker('inspect', '-f', '{{json .Mounts}}', victim))
                 if m['Destination'] == '/tmp/etcd']
        docker('kill', '--signal=KILL', victim)
        docker('rm', '-fv', victim)
        require(not docker('ps', '-aq', '--filter', 'id=' + victim)
                and disk not in docker('volume', 'ls', '-q').splitlines(), 'Lost member storage still exists')
        self.elect()

        # Remove before adding. A dead voter must not raise the majority while the newcomer is empty.
        reconfigure(self.endpoint, 'remove', format(lost_id, 'x'))
        name = 'spare'
        reconfigure(self.endpoint, 'add', name, '--learner', f'--peer-urls=http://{name}:2380')
        peers = {peer: f'http://{peer}:2380' for peer in (*self.live, name)}
        new_id, = roster(self.endpoint).keys() - set(self.ids.values())
        spare = start_member(self.stack, self.network, name, peers, 'existing')
        wait_until('learner start', lambda: not ctl(spare, 'endpoint', 'status').returncode)
        require(roster(self.endpoint)[new_id].get('isLearner') is True, 'Empty member could vote')
        wait_until('learner catch-up', lambda: read(spare, local=True) == entries)
        wait_until('learner promotion', lambda: not ctl(
            self.endpoint, 'member', 'promote', format(new_id, 'x')).returncode)
        self.live[name], self.ids[name] = spare, new_id
        self.members[name] = spare
        voters = roster(self.endpoint)
        require(voters.keys() == set(self.ids.values()) and lost_id not in voters
                and not any(item.get('isLearner') for item in voters.values()), 'Wrong voters after replacement')

        # With one original voter down, every later agreement needs the replacement's vote.
        self.elect()
        absent = next(peer for peer in sorted(self.live) if peer != name)
        docker('kill', '--signal=KILL', self.live.pop(absent))
        joint = self.elect()
        require(name in joint['members'] and len(joint['members']) == 2, 'Replacement not required')
        checked(spare, 'put', CANARY, digest(encode(entries)))
        require(append(spare, entries[0]) == 'duplicate'
                and append(spare, dict(entries[0], outcome='rollback')) == 'conflict', 'Replacement lost history')
        self.restart(absent)
        result = self.elect()
        require(self.converge() == entries, 'Replacement changed history')
        canaries = {checked(node, 'get', '--print-value-only', '--consistency=s', CANARY).strip()
                    for node in self.live.values()}
        require(canaries == {digest(encode(entries))}, 'Write with the replacement was not replicated')
        return dict(result, lost=lost, lost_id=format(lost_id, 'x'), new_id=format(new_id, 'x'), joint=joint,
                    copies={peer: digest(encode(read(node, local=True))) for peer, node in self.live.items()})

    def exchange(self, step, message):
        if step == 'replace':
            return self.replace()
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
