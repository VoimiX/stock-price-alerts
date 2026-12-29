import json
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

    def test_correct_cached_reason_without_recounting_requests(self):
        self.add(100.664, 'env', '/.env.txt')
        self.add(100.774, 'adminScan', '/envcheck-test.html')
        self.collect({})
        saved = json.loads(self.state.read_text())
        saved.pop('preciseOwners', None)
        saved['owners'] = {self.ip: [100, '*.html', 0]}
        self.state.write_text(json.dumps(saved))
        for _ in range(2):
            report = rules.report({self.ip: 'env'}, {self.ip: 100}, self.log, self.state)
            rows = {r['rule']: (r['hits'], r['ips']) for r in report['rows']}
            self.assertEqual(rows['.env'], (1, 1))
            self.assertEqual(rows['*.html'], (1, 0))
            self.assertEqual((report['total'], report['unknown']), (1, 0))

    def test_tag_wins_over_earlier_request(self):
        self.add(100.100, 'adminScan', '/test.html')
        self.add(100.200, 'vcs', '/.git/index')
        rules.report({self.ip: 'vcs'}, {self.ip: 100}, self.log, self.state)
        self.assertEqual(json.loads(self.state.read_text())['owners'][self.ip][1], '/.git/index')

    def test_same_category_milliseconds_and_stable_tie_on_upgrade(self):
        self.add(100.900, 'adminScan', '/api')
        self.add(100.700, 'adminScan', '/version')
        self.add(100.700, 'adminScan', '/hudson')
        self.collect({})
        saved = json.loads(self.state.read_text())
        saved.pop('preciseOwners', None)
        saved['owners'] = {self.ip: [100, '/api', 0]}
        self.state.write_text(json.dumps(saved))
        for _ in range(2):
            self.assertEqual(self.collect({self.ip: 100})['/version'], (1, 1, 100))

    def test_rotated_log_infer_only_unambiguous_tag(self):
        self.add(100, 'adminScan', '/test.html')
        other = '2001:db8::1'
        result = rules.report({self.ip: 'env', other: 'vcs'}, {self.ip: 100, other: 100},
                              self.log, self.state)
        self.assertEqual((result['total'], result['unknown']), (2, 1))
        self.assertEqual(json.loads(self.state.read_text())['owners'], {self.ip: [100, '.env', 0]})

    def test_nemesiis_requires_both_path_markers(self):
        path = '/example/NemesIIS-RCE/test/System.Environment.MachineName'
        self.add(98, 'other', path)
        self.add(99, 'other', '/')
        self.state.write_text('{"offsets":{}}')
        self.assertEqual(self.collect({})[rules.NEMESIIS], (1, 0, 98))
        self.add(100, 'vulnerability', path.lower())
        for _ in range(2):
            self.assertEqual(self.collect({self.ip: 101})[rules.NEMESIIS], (2, 1, 100))
        for bad in ['/NemesIIS-RCE', '/System.Environment.MachineName', '/?q=' + path]:
            self.assertIsNone(rules.classify('vulnerability', bad))

    def test_nemesiis_shell_and_upgrade(self):
        path = '/WScript.Shell/X-Cmd/Windows/WinSxS/test_aspnet_webadmin/default.aspx/'
        self.add(98, 'other', '/NemesIIS-RCE/System.Environment.MachineName')
        self.add(99, 'other', path)
        self.collect({})
        saved = json.loads(self.state.read_text())
        saved.pop('nemesiisShellIndexed')
        saved['hits'][rules.NEMESIIS] = 1
        self.state.write_text(json.dumps(saved))
        for _ in range(2):
            self.assertEqual(self.collect({})[rules.NEMESIIS], (2, 0, 99))
        self.add(100, 'vulnerability', path.lower())
        self.assertEqual(self.collect({self.ip: 101})[rules.NEMESIIS], (3, 1, 100))
        for marker in ('WScript.Shell', 'X-Cmd', 'WinSxS', 'aspnet_webadmin', 'default.aspx'):
            self.assertIsNone(rules.classify('vulnerability', path.replace(marker, 'other')))
        self.assertIsNone(rules.classify('vulnerability', '/?value=' + path))

    def test_vpn_requires_method_and_path(self):
        method, path = rules.SSTP.split()
        self.add(100, 'vpn', path)
        self.log.write_text(self.log.read_text() +
                            f'101 {self.ip} US 405 vpn v2 .01 - - -:id {method} {path} - -\n')
        self.assertEqual(self.collect({self.ip: 101})[rules.SSTP], (1, 1, 101))
        self.assertIsNone(rules.classify('vpn', path + 'extra', method))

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

    def test_html_admin_scan(self):
        for path in ('/druid/index.html', '/INDEX.HTML?x=1', '/admin/index.html',
                     '/dir/index%2ehtml', '/test.html/'):
            self.assertEqual(rules.classify('adminScan', path), '*.html')
        for path in ('/', '/admin/', '/admin/app.js', '/?next=index.html',
                     '/file.html.txt', '/file.html/path', '/file.htm'):
            self.assertIsNone(rules.classify('adminScan', path))
        self.assertEqual(rules.classify('adminScan', '/jenkins/index.html'), '/jenkins')
        self.assertEqual(rules.classify('router', '/boaform/login.html'), '/boaform/')
        self.add(100, 'adminScan', '/druid/index.html')
        self.assertEqual(self.collect({self.ip: 101})['*.html'], (1, 1, 100))

    def test_php_admin_scan(self):
        for path in ('/admin/config.php', '/wp-login.PHP?x=1', '/index%2ephp', '/phpinfo.php/'):
            self.assertEqual(rules.classify('adminScan', path), '*.php')
        for path in ('/?next=index.php', '/x.php.js', '/x.php/path', '/admin/api/security'):
            self.assertIsNone(rules.classify('adminScan', path))
        self.assertEqual(rules.classify('adminScan', '/phpmyadmin/index.php'), '/phpmyadmin')
        self.assertEqual(rules.classify('wordpress', '/wp-config.php'), '/wp-config.php')
        self.add(100, 'adminScan', '/admin/config.php')
        self.assertEqual(self.collect({self.ip: 101})['*.php'], (1, 1, 100))

    def test_sap_uploader_history_and_first_request(self):
        path = rules.SAP_UPLOADER
        self.add(99, 'other', path)
        self.collect({})
        saved = json.loads(self.state.read_text())
        saved.pop('sapUploaderIndexed')
        saved['hits'].pop(path)
        self.state.write_text(json.dumps(saved))
        for _ in range(2):
            self.assertEqual(self.collect({})[path], (1, 0, 99))
        self.add(100, 'vulnerability', path.upper() + '/?x=1')
        for _ in range(2):
            report = rules.report({self.ip: 'vulnerability'}, {self.ip: 100}, self.log, self.state)
            row = next(r for r in report['rows'] if r['rule'] == path)
            self.assertEqual((row['hits'], row['ips']), (2, 1))
        for bad in [path + 'more', path + '/child', '/?value=' + path, '/prefix' + path]:
            self.assertIsNone(rules.classify('vulnerability', bad))

    def test_tbk_dvr_history_and_new_ticket(self):
        import base64
        query = base64.b64encode(b'cmd=test\nmdb=z\nopt=a\nmdc=b').decode()
        with self.log.open('a') as f:
            for keys in ('opt,cmd,mdb,mdc,,,,', 'q1:' + query, 'q1:!bad', 'opt,cmd,mdb', '-'):
                f.write(f'99.000 {self.ip} US 404 other v2http .01 - - -:id GET /device.rsp {keys} mdc\n')
        self.collect({})
        saved = json.loads(self.state.read_text())
        saved.pop('tbkIndexed')
        saved['hits'].pop(rules.TBK_DVR)
        self.state.write_text(json.dumps(saved))
        for _ in range(2):
            self.assertEqual(self.collect({})[rules.TBK_DVR], (2, 0, 99))
        self.add(100, 'vulnerability', '/DEVICE.RSP/')
        for _ in range(2):
            self.assertEqual(self.collect({self.ip: 100})[rules.TBK_DVR], (3, 1, 100))
        self.assertIn(rules.TBK_DVR, rules.REASON_RULES['vulnerability'])

    def test_endpoint_rules_live_and_replayed_once(self):
        from unittest.mock import patch
        for tag, path in rules.ENDPOINTS.items():
            self.assertEqual(rules.classify(tag, path.upper() + '/?x=1'), path)
            for other in (path + 'X', path + '/child', '/?next=' + path, '/prefix' + path):
                self.assertIsNone(rules.classify(tag, other))
        for path in rules.ENDPOINTS.values():
            self.add(99, 'other', path)
        self.collect({})
        state = json.loads(self.state.read_text())
        state.pop('endpointsIndexed')
        for path in rules.ENDPOINTS.values():
            state['hits'].pop(path)
        self.state.write_text(json.dumps(state))
        active = {f'192.0.2.{i}': tag for i, tag in enumerate(rules.ENDPOINTS, 1)}
        config = self.state.with_name('deny.nft')
        config.write_text(''.join(f'# tp-time {ip} 50000\n' for ip in active))
        with patch('web_rules.subprocess.check_output', return_value=''):
            starts = rules.tickets(active, config)
        self.assertEqual(starts, dict.fromkeys(active, 50000))
        for _ in range(2):
            rows = rules.report(active, starts, self.log, self.state)['rows']
            self.assertEqual([(r['hits'], r['ips']) for r in rows if r['rule'] in rules.ENDPOINTS.values()],
                             [(1, 1)] * len(rules.ENDPOINTS))
        self.add(50001, 'apiConfig', '/api/config')
        self.assertEqual(self.collect({self.ip: 50000})['/api/config'][0], 2)

    def test_lapi_boundary_and_legacy_ptz_history(self):
        for path in ('/lapi', '/LAPI/', '/Lapi/system?x=1', rules.PTZ, rules.PTZ + '/child'):
            self.assertEqual(rules.classify('lapi', path), rules.LAPI)
        for path in ('/LAPItest', '/?next=/LAPI/', '/prefix/LAPI/'):
            self.assertIsNone(rules.classify('lapi', path))
        self.add(99, 'other', rules.PTZ)
        self.add(100, 'other', '/LaPi/device')
        self.collect({})
        saved = json.loads(self.state.read_text())
        saved.pop('lapiIndexed')
        saved.update(hits={rules.PTZ: 1}, last={rules.PTZ: 99}, owners={self.ip: [150, rules.PTZ, 0]})
        self.state.write_text(json.dumps(saved))
        self.add(160, 'lapi', '/lapi/device', '192.0.2.2')
        for _ in range(2):
            report = rules.report({self.ip: 'ptzConfig', '192.0.2.2': 'lapi'},
                                  {self.ip: 150, '192.0.2.2': 160}, self.log, self.state)
            row = next(r for r in report['rows'] if r['rule'] == rules.LAPI)
            self.assertEqual((row['hits'], row['ips'], row['last']), (3, 2, 160))
            self.assertNotIn(rules.PTZ, [r['rule'] for r in report['rows']])

    def test_cctv_assets_and_history(self):
        for path in rules.CCTV:
            self.assertEqual(rules.classify('cctv', path.upper() + '/?v=1'), path)
            for bad in (path + '.bak', path + '/child', '/?next=' + path, '/prefix' + path):
                self.assertIsNone(rules.classify('cctv', bad))
        for path in ('/favicon.ico', '/images/logo.png', '/wmf/base/images/favicon.svg'):
            self.assertIsNone(rules.classify('cctv', path))
        path = rules.CCTV[0]
        self.add(99, 'other', path)
        self.collect({})
        saved = json.loads(self.state.read_text())
        saved.pop('cctvIndexed')
        saved['hits'].pop(path)
        self.state.write_text(json.dumps(saved))
        for _ in range(2):
            self.assertEqual(self.collect({})[path], (1, 0, 99))
        self.add(100, 'cctv', path.upper())
        for _ in range(2):
            report = rules.report({self.ip: 'cctv'}, {self.ip: 100}, self.log, self.state)
            row = next(r for r in report['rows'] if r['rule'] == path)
            self.assertEqual((row['hits'], row['ips']), (2, 1))

    def test_shell(self):
        for path in ('/shell', '/SHELL/', '/shell?q=test'):
            self.assertEqual(rules.classify('vulnerability', path), '/shell')
        for path in ('/shell.php', '/shell/a', '/shellfish', '/?q=/shell'):
            self.assertIsNone(rules.classify('vulnerability', path))
        self.add(98, 'other', '/shell')
        self.add(100, 'vulnerability', '/shell')
        for _ in range(2):
            self.assertEqual(self.collect({self.ip: 101})['/shell'], (2, 1, 100))

    def test_cgi(self):
        for path in ('/cgi-bin', '/CGI-bin/syscmd', '/path/%63gi-bin/test'):
            self.assertEqual(rules.classify('cgi', path), rules.CGI)
        for path in ('/cgi-bin-old', '/mycgi-bin/test'):
            self.assertIsNone(rules.classify('cgi', path))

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
