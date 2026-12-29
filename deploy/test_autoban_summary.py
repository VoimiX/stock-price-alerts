from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import ssh_report
import web_rules


class AutobanSummaryTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.state = Path(tmp.name) / 'ports.json'

    def summary(self, rows, hits):
        web = dict(since=None, total=sum(hits.values()),
                   rows=[dict(rule=k, ips=hits.get(k, 0)) for k in web_rules.RULES])
        return ssh_report.autoban_summary(rows, web, web_rules, self.state)

    @patch('ssh_report.subprocess.check_output')
    def test_categories_and_legacy_port_bans(self, read):
        read.return_value = '120.123456 host python[1]: Port scan autoban 192.0.2.1 distinct: 5\n'
        rows = [dict(cidr='192.0.2.' + str(i), automatic=True) for i in range(1, 8)]
        rows[1]['banReason'] = 'ports'
        rows += [rows[0], dict(cidr='192.0.2.0/24'), dict(cidr='192.0.2.8')]
        hits = {'/boaform/': 2, '/phpmyadmin': 1, '/.git/index': 1, '/wp-config.php': 1}
        result = self.summary(rows, hits)
        self.assertEqual(result['total'], 7)
        self.assertEqual([g['ips'] for g in result['groups']], [2, 2, 1, 1, 1, 0, 0, 0, 0])
        self.assertCountEqual([r['rule'] for g in result['groups'] for r in g.get('rules', [])], web_rules.RULES)
        read.return_value = ''
        self.assertEqual(self.summary(rows, hits), result)

    @patch('ssh_report.subprocess.check_output', side_effect=OSError)
    def test_unknown_and_empty(self, read):
        result = self.summary([dict(cidr='192.0.2.1', automatic=True)], {})
        self.assertEqual(result['groups'][-1], dict(key='unknown', ips=1))
        self.assertEqual(self.summary([], {})['total'], 0)
