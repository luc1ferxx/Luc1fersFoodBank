"""Orchestration tests. The independent local Compose check also exercises real Sentinel elections."""
import json
import unittest
from unittest.mock import Mock

from redis.failover import failover


class RedisLab:
    """Only implement the commands used in the drill, without sending a command outside this fixture."""

    def __init__(self, *, ack='1', stale=False, minority=False):
        self.ack = ack
        self.stale = stale
        self.minority = minority
        self.primary = 'redis1'
        self.stopped = None
        self.operations = []
        self.marker = None

    def dc(self, action, *args, timeout):
        if action == 'kill':
            assert args == ('-s', 'SIGKILL', self.primary)
            self.operations.append((action, self.primary))
            self.stopped = self.primary
            self.primary = 'redis2' if self.primary == 'redis1' else 'redis1'
            return ''
        if action == 'start':
            assert args[0] == self.stopped
            self.operations.append((action, self.stopped))
            self.stopped = None
            return ''
        assert action == 'exec' and args[0] == '-T' and args[1] != self.stopped
        name = args[1]
        if args[2] == 'sh':
            assert name == self.primary and 'WAIT 1' in args[4]
            self.marker = 'before'
            return 'OK\n' + self.ack
        if args[2] == 'hostname':
            return name
        assert args[2:4] == ('redis-cli', '--json')
        command = args[6:]
        if command == ('ROLE',):
            if name == self.primary:
                return json.dumps(['master', 5, [] if self.stopped else [['replica', '6379', '5']]])
            return json.dumps(['slave', self.primary, 6379, 'connected', 5])
        if command == ('SENTINEL', 'MASTER', 'foodbank'):
            return json.dumps({'ip': self.primary, 'port': '6379', 'flags': 'master',
                               'num-other-sentinels': '1' if self.minority else '2',
                               'quorum': '2', 'num-slaves': '1'})
        if command == ('SENTINEL', 'CKQUORUM', 'foodbank'):
            return json.dumps('OK 3 usable Sentinels')
        if command[0] == 'GET':
            return json.dumps(None if self.stale and name != self.primary else self.marker)
        if command[0] == 'SET':
            assert name == self.primary and command[2] == 'after'
            self.marker = command[2]
            return json.dumps('OK')
        assert command[0] == 'DEL'
        return '1'


class SentinelTests(unittest.TestCase):
    def test_refuses_to_inject_without_quorum_or_acknowledged_replication(self):
        for pair in [RedisLab(ack='0'), RedisLab(minority=True)]:
            with self.assertRaises((TimeoutError, RuntimeError)):
                failover(pair.dc, timeout=0)
            self.assertEqual([], pair.operations)

    def test_restarts_the_old_primary_even_when_application_probe_fails(self):
        pair = RedisLab()
        with self.assertRaisesRegex(ValueError, 'session lost'):
            failover(pair.dc, on_promoted=Mock(side_effect=ValueError('session lost')), timeout=0)
        self.assertEqual([('kill', 'redis1'), ('start', 'redis1')], pair.operations)

    def test_both_directions_preserve_the_marker_and_use_the_current_primary(self):
        pair = RedisLab()
        for old in ('redis1', 'redis2'):
            result = failover(pair.dc, on_promoted=lambda: self.assertEqual(old, pair.stopped), timeout=0)
            self.assertTrue(result['replication_verified'])
            self.assertEqual(old, result['failed_primary'])
            self.assertEqual(pair.primary, result['promoted_primary'])
            self.assertIsNone(pair.stopped)

    def test_rejoining_without_the_new_write_is_not_a_success(self):
        with self.assertRaisesRegex(RuntimeError, 'Rejoined replica'):
            failover(RedisLab(stale=True).dc, timeout=0)
