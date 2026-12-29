import unittest
from unittest.mock import patch
import json
from ssh_report import add_subnets
from ssh_report import activity, ban_details, ssh_summary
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
            self.assertEqual((start + 604800, None, 604800), ban_details(line, path)['2001:db8::1'])
            self.assertFalse(path.exists())
            db = sqlite3.connect(path)
            db.execute('CREATE TABLE bips (ip, timeofban, bancount, jail)')
            db.executemany('INSERT INTO bips VALUES (?,?,?,?)', [
                ('2001:db8::1', start, 5, 'sshd'), ('2001:db8::1', start, 9, 'sshd-slow')])
            db.commit()
            db.close()
            self.assertEqual(9, ban_details(line, path, 'sshd-slow')['2001:db8::1'][1])
            bans = ban_details(line, path)
            self.assertEqual(604800, bans['2001:db8::1'][2])
            row = activity([], bans, str, start + 1)['sources'][0]
            self.assertEqual((5, start + 604800), (row['banCount'], row['bannedUntil']))
            self.assertIsNone(ban_details(line.replace('18 17:', '18 18:'), path)['2001:db8::1'][1])

    @patch('ssh_report.time.time', return_value=200000.25)
    @patch('ssh_report.subprocess.check_output')
    def test_packet_dates(self, nft, clock):
        def rule(src, last):
            match = dict(op='==', left=dict(payload=dict(protocol='ip', field='saddr')), right=src)
            return dict(rule=dict(chain='inbound', expr=[dict(match=match), dict(counter=dict(packets=9)),
                                                         dict(last=last), dict(drop=None)]))
        members = [dict(elem=dict(val=ip, counter=dict(packets=count)))
                   for ip, count in [('192.0.2.1', 4), ('192.0.2.2', 8), ('192.0.2.3', 0)]]
        entries = [dict(set=dict(name='blocked', stmt=[dict(counter=None), dict(last=None)], elem=members)),
                   rule('@blocked', dict(used=2000)), rule(dict(prefix=dict(addr='198.51.100.0',len=24)),dict(used=10750)),
                   rule('203.0.113.1', None)]
        raw = json.dumps(dict(nftables=entries))
        nft.side_effect = [json.dumps(dict(nftables=[])), raw,
                           '192.0.2.1 counter packets 4 bytes 123 last used 125s, '
                           '192.0.2.2 counter packets 8 bytes 200 last used never, '
                           '192.0.2.3 counter packets 0 bytes 0 last used 0s']
        data = dict(sources=[])
        add_subnets(data)
        self.assertEqual([199875, None, None, 199989, None],
                         [r.get('lastPacket') for r in data['subnets']])
        nft.side_effect = [json.dumps(dict(nftables=[])), raw, OSError()]
        add_subnets(data)
        self.assertEqual([4,8,0,9,9], [r['packets'] for r in data['subnets']])

    @patch('ssh_report.subprocess.check_output')
    def test_all_ports_and_single_ips(self, nft):
        prefix = dict(prefix=dict(addr='192.0.2.0', len=24))
        def rule(source, ssh=False):
            def match(proto, field, value):
                return dict(match=dict(op='==', left=dict(payload=dict(protocol=proto, field=field)), right=value))
            expr = [match('ip', 'saddr', source)]
            if ssh:
                expr.append(match('tcp', 'dport', 22))
            return dict(rule=dict(chain='inbound', expr=expr+[dict(counter=dict(packets=9)), dict(drop=None)]))
        entries = [dict(set=dict(name='blocked', elem=['198.51.100.1'])), rule('@blocked'),
                   rule(prefix), rule('203.0.113.1', True)]
        nft.side_effect = [json.dumps(dict(nftables=[rule(prefix, True)])), json.dumps(dict(nftables=entries))]
        data = dict(sources=[dict(ip='198.51.100.1'), dict(ip='192.0.2.5')])
        add_subnets(data)
        self.assertEqual(['192.0.2.0/24', '198.51.100.1'], [n['cidr'] for n in data['subnets']])
        self.assertEqual([9, None], [n['packets'] for n in data['subnets']])
        self.assertTrue(all(n['allPorts'] for n in data['subnets'] + data['sources']))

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

    @patch('ssh_report.bans')
    def test_jail_overlap(self, read):
        read.side_effect = [{'192.0.2.1': (90000, 2, 86400), '192.0.2.2': (99000, 1, 28800)},
                            {'192.0.2.1': (690000, 1, 604800), '192.0.2.3': (650000, None, 604800)}]
        data = ssh_summary([], str, 86400)
        self.assertEqual({'sshd': 2, 'sshd-slow': 2}, data['jails'])
        self.assertEqual(3, data['blocked'])
        self.assertEqual(3, len(data['sources']))
        row = data['sources'][0]
        self.assertEqual(690000, row['bannedUntil'])
        self.assertEqual([604800, 86400], [b['duration'] for b in row['bans']])
        self.assertEqual([('sshd-slow', 1), ('sshd', 2)], [(b['jail'], b['count']) for b in row['bans']])

    @patch('ssh_report.subprocess.check_output')
    def test_partial_and_total_failure(self, read):
        read.side_effect = [OSError(), '192.0.2.1', OSError(), OSError(), '', '']
        data = ssh_summary([], str, 86400)
        self.assertEqual({'sshd': None, 'sshd-slow': 1}, data['jails'])
        self.assertEqual(1, data['blocked'])
        self.assertTrue(data['sources'][0]['banned'])
        self.assertIsNone(data['sources'][0]['bannedUntil'])
        self.assertIsNone(ssh_summary([], str, 86400)['blocked'])
        self.assertEqual(0, ssh_summary([], str, 86400)['blocked'])
