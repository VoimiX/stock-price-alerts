import unittest

from collections import Counter
from traffic import add_sample, parse_web, BAN


class TrafficTest(unittest.TestCase):
    def test_split_hour(self):
        rows = {0: Counter(), 3600: Counter()}
        add_sample(rows, 3602, 5, 1, 2)
        self.assertEqual(rows[0]['rx'], 3072)
        self.assertEqual(rows[3600]['tx'], 4096)
        self.assertEqual(rows[3600]['sampleSeconds'], 2)

    def test_request_categories(self):
        totals = Counter()
        for line in ['1 127.0.0.1 - 200 admin', '2 192.0.2.1 US 401 admin',
                     '3 192.0.2.1 US 401 admin v2 0.1',
                     '4 192.0.2.1 - 404 other v2http 0.1',
                     '5 192.0.2.1 US 502 admin v2 0.1',
                     '6 192.0.2.2 FR 404 router v2 0.1']:
            parse_web(totals, line.split())
        self.assertEqual(totals, dict(https=4, http=1, suspicious=3, errors=1,
                                      country_US=3, country_XX=1, country_FR=1))

    def test_ban_events(self):
        prefix = '2026-12-22 11:10:00,000 fail2ban.actions [21]: NOTICE [sshd-slow] '
        self.assertIsNone(BAN.match(prefix + 'Restore Ban 192.0.2.1'))
        self.assertIsNone(BAN.match(prefix + 'Unban 192.0.2.1'))
        self.assertEqual(BAN.match(prefix + 'Ban 192.0.2.1')[2], 'sshd-slow')
