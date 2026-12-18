import unittest
from unittest.mock import patch
import json
from ssh_report import add_subnets
from ssh_report import activity, ban_details
import sqlite3
import tempfile
from pathlib import Path
from datetime import datetime


class ReportTest(unittest.TestCase):
    def test_counts(self):
        failed = 'Failed password for invalid user hidden from 192.0.2.1 port 42 ssh2'
        ok = 'Accepted publickey for hidden from 2001:db8::1 port 32 ssh2'
        result = activity([(0, failed), (1, failed), (86400, ok), (86401, ok),
                           (3, 'Invalid user hidden')], {'192.0.2.1': (90000, 5)}, lambda ip: 'NL', 86401)
        self.assertEqual((1, 1, 1), (result['failed'], result['accepted'], result['blocked']))
        self.assertTrue(result['sources'][0]['banned'])
        self.assertEqual(1, result['hours'][0]['flagged'])
        self.assertEqual(1, result['hours'][-1]['total'])
        self.assertNotIn('hidden', str(result))

    def test_offline(self):
        self.assertIsNone(activity([], None, str, 86400)['blocked'])
        self.assertEqual(0, activity([], {}, str, 86400)['blocked'])

    def test_active_history(self):
        line = '2001:db8::1 \t2026-12-18 17:36:58 + 604800 = 2026-12-25 17:36:58'
        start = int(datetime(2026, 12, 18, 17, 36, 58).timestamp())
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / 'history.db'
            self.assertEqual((start + 604800, None), ban_details(line, path)['2001:db8::1'])
            self.assertFalse(path.exists())
            db = sqlite3.connect(path)
            db.execute('CREATE TABLE bips (ip, timeofban, bancount, jail)')
            db.executemany('INSERT INTO bips VALUES (?,?,?,?)', [
                ('2001:db8::1', start, 5, 'sshd'), ('2001:db8::1', start, 9, 'other')])
            db.commit()
            db.close()
            bans = ban_details(line, path)
            row = activity([], bans, str, start + 1)['sources'][0]
            self.assertEqual((5, start + 604800), (row['banCount'], row['bannedUntil']))
            self.assertIsNone(ban_details(line.replace('18 17:', '18 18:'), path)['2001:db8::1'][1])

    @patch('ssh_report.subprocess.check_output')
    def test_subnets(self, nft):
        def match(protocol, field, value):
            payload = dict(protocol=protocol, field=field)
            return dict(match=dict(op='==', left=dict(payload=payload), right=value))

        def rule(port):
            src = match('ip', 'saddr', dict(prefix=dict(addr='192.0.2.0', len=24)))
            return dict(rule=dict(expr=[src, match('tcp', 'dport', port),
                                        dict(counter=dict(packets=0)), dict(drop=None)]))

        data = dict(sources=[dict(ip='192.0.2.7'), dict(ip='192.0.3.7')])
        nft.return_value = json.dumps(dict(nftables=[rule(443)]))
        add_subnets(data)
        self.assertEqual([], data['subnets'])
        nft.return_value = json.dumps(dict(nftables=[rule(22)]))
        add_subnets(data)
        self.assertEqual([dict(cidr='192.0.2.0/24', size=256, packets=0)], data['subnets'])
        self.assertEqual('192.0.2.0/24', data['sources'][0]['subnet'])
        self.assertNotIn('subnet', data['sources'][1])
        nft.side_effect = OSError()
        add_subnets(data)
        self.assertIsNone(data['subnets'])
