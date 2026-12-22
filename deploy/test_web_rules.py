from pathlib import Path
import tempfile
import unittest

import web_rules as rules


class WebRulesTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.log = Path(tmp.name) / 'access.log'
        self.state = Path(tmp.name) / 'stats.json'
        self.ip = '192.0.2.1'

    def add(self, ts, kind, path, ip=None):
        with self.log.open('a') as f:
            f.write(f'{ts} {ip or self.ip} US 404 {kind} v2http .01 - - -:id GET {path} - -\n')

    def collect(self, starts):
        result = rules.report({self.ip, '2001:db8::1'}, starts, self.log, self.state)
        self.assertEqual(len(result['rows']), len(set(rules.RULES)))
        self.assertEqual(result['total'], result['unknown'] + sum(row['ips'] for row in result['rows']))
        return {r['rule']: (r['hits'], r['ips'], r['last']) for r in result['rows']}

    def test_rotation_and_delayed_ban(self):
        self.add(100, 'adminScan', '/API/')
        self.add(101, 'adminScan', '/api')
        self.add(103, 'env', '/.env.secret')
        self.assertEqual(self.collect({})['/api'], (2, 0, 101))
        self.log.rename(self.log.with_suffix('.log.1'))
        self.add(105, 'vcs', '/.git/index', '2001:db8::1')
        starts = {self.ip: 100, '2001:db8::1': 105, '192.0.2.2': 106}
        result = self.collect(starts)
        self.assertEqual(result['/api'], (2, 1, 101))
        self.assertEqual(result['/.git/index'], (1, 1, 105))
        self.assertEqual(result['.env'], (1, 0, 103))
        self.assertNotIn('.env.secret', self.state.read_text())
        self.log.with_suffix('.log.1').unlink()
        self.assertEqual(result, self.collect(starts))

    def test_historical_replay(self):
        self.add(100, 'tools', '/cgi-bin/home.tcl')
        self.add(101, 'tools', '/phpmyadmin/')
        self.add(102, 'other', '/openapi.json')
        result = self.collect({self.ip: 900})
        self.assertEqual(result['/phpmyadmin'], (1, 1, 101))
        self.assertEqual(result['/openapi.json'], (1, 0, 102))
        self.assertEqual(result, self.collect({self.ip: 900}))

    def test_categories(self):
        for kind, group in [('router', rules.ROUTER), ('adminScan', rules.ADMIN + rules.EXACT),
                            ('vcs', rules.VCS), ('vulnerability', rules.POST)]:
            for path in group:
                self.assertEqual(rules.classify(kind, path.removeprefix('POST ')), path)
        self.assertEqual(rules.classify('wordpress', '/blog/wp-config.php'), '/wp-config.php')
        self.assertEqual(rules.classify('adminScan', '/%61ctuator/health'), '/actuator')
        for path in ('/', '/api/test', '/admin/api/security', '/versioning'):
            self.assertIsNone(rules.classify('adminScan', path))
        self.assertIsNone(rules.classify('vcs', '/.git/objects'))
        self.assertIsNone(rules.classify('wordpress', '/wp-login.php'))
