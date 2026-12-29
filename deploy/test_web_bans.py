import ipaddress
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

import web_bans as bans


class WebBansTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        root = Path(tmp.name)
        self.config = root / 'deny.nft'
        self.original = 'set blocked { type ipv4_addr\n elements = { 1.1.1.1 } }\n'
        self.config.write_text(self.original)
        allow = root / 'protected'
        allow.write_text('9.9.9.0/24\n')
        files = patch.multiple(bans, CONFIG=self.config, ALLOW=allow)
        files.start()
        self.addCleanup(files.stop)
        self.request = dict(client='8.8.4.4', ips=['8.8.8.8', '8.8.8.8', '1.1.1.2',
                            '8.8.4.4', '9.9.9.9', '127.0.0.1', '::1'], selected=[], protected=[])
        self.before = {ipaddress.ip_network("1.1.1.0/24"): {}}

    @patch('web_bans.nft')
    @patch('web_bans.live')
    def test_mixed_page(self, live, nft):
        self.config.write_text(self.original + 'set blocked6 { type ipv6_addr }\n')
        ips = ['8.8.8.8', '2606:4700:4700::1111']
        live.side_effect = [{}, {ipaddress.ip_network(ip): {} for ip in ips}]
        req = dict(self.request, ips=ips + ['::1', 'fe80::1', '::ffff:8.8.8.8', '2606:4700:4700::2',
                                         '2606:4700:4700::3'], selected=ips, client='2606:4700:4700::2',
                   protected=['2606:4700:4700:0:0:0:0:3'])
        result = bans.handle(req)
        self.assertEqual(result['blocked'], ips)
        self.assertEqual(result['protected'], ['2606:4700:4700::2', '2606:4700:4700::3'])
        self.assertEqual(nft.call_count, 2)
        self.assertIn('blocked6 { 2606:4700:4700::1111 }', nft.call_args.args[0])
        self.assertIn('elements = { 2606:4700:4700::1111 }', self.config.read_text())
        bans.install([ipaddress.ip_address('2606:4700:4700::4')])
        self.assertIn('2606:4700:4700::1111, 2606:4700:4700::4', self.config.read_text())

    @patch('web_bans.nft')
    @patch('web_bans.live')
    def test_auto_separate_from_manual(self, live, nft):
        self.config.write_text(self.original + 'set auto_blocked { type ipv4_addr }\n'
                              'set auto_blocked6 { type ipv6_addr }\n')
        ips = ['8.8.8.8', '2606:4700:4700::1111']
        entries = []
        for raw, name, family in zip(ips, ['auto_blocked', 'auto_blocked6'], ['ip', 'ip6']):
            entries.extend([{'set': {'name': name, 'elem': [raw]}},
                            {'rule': {'chain': 'inbound', 'expr': [
                                {'match': {'op': '==', 'left': {'payload': {'protocol': family, 'field': 'saddr'}},
                                           'right': '@' + name}}, {'counter': {}}, {'drop': None}]}}])
        after = self.before | bans.full_blocks(entries)
        live.side_effect = [self.before, after, after]
        request = dict(self.request, ips=ips + ['1.1.1.1'], automatic=True, selected=ips, reason='ports')
        self.assertEqual(bans.handle(request)['automatic'], ips)
        reply = bans.handle(dict(request, reason='env', selected=[]))
        self.assertEqual(reply['automatic'], ips)
        self.assertEqual(reply['automaticReasons'], ['ports', 'ports'])
        self.assertIn('auto_blocked6 { 2606:4700:4700::1111 }', nft.call_args.args[0])
        self.assertIn('auto_blocked { 8.8.8.8 }', nft.call_args.args[0])
        self.assertIn(self.original, self.config.read_text())
        self.assertIn('# tp-time 8.8.8.8 ', self.config.read_text())
        self.assertNotIn('# tp-time 2606:', self.config.read_text())

    @patch('web_bans.install')
    @patch('web_bans.live')
    def test_top_status_is_read_only_and_uses_live_rules(self, live, install):
        self.config.write_text(self.original + '# tp-time 8.8.8.8 100\n# tp-ban 8.8.8.8 env\n'
                               '# tp-blocked-at 8.8.8.9 120\n# tp-blocked-at 8.8.8.7 90\n')
        live.return_value = self.before | {
            ipaddress.ip_network('8.8.8.8'): {'automatic': True},
            ipaddress.ip_network('8.8.8.9'): {'lastPacket': 180},
            ipaddress.ip_network('8.8.8.0/24'): {'banReason': 'distributed', 'automatic': True, 'bannedAt': 150},
            ipaddress.ip_network('2001:db8::1'): {'automatic': True}}
        with patch('web_bans.legacy_ban_times', return_value={'2001:db8::1': 125}):
            result = bans.handle({'topStatus': ['8.8.8.8', '8.8.8.9', '8.8.8.7', '1.1.1.2',
                                               '2001:db8:0::1', '192.0.2.1']})['statuses']
        self.assertEqual(result['8.8.8.8'], dict(blocked=True, automatic=True, banReason='env', bannedAt=100))
        self.assertEqual(result['8.8.8.9'], dict(blocked=True, automatic=False, bannedAt=120))
        self.assertEqual(result['8.8.8.7']['subnet'], '8.8.8.0/24')
        self.assertEqual(result['8.8.8.7']['bannedAt'], 150)
        self.assertTrue(result['1.1.1.2']['blocked'])
        self.assertNotIn('bannedAt', result['1.1.1.2'])
        self.assertEqual(result['2001:db8:0::1']['bannedAt'], 125)
        self.assertEqual(result['192.0.2.1'], dict(blocked=False))
        for bad in [[], ['1.1.1.1'] * 11, ['1.1.1.1/24'], ['::1%1'], ['localhost']]:
            with self.assertRaises(ValueError):
                bans.handle({'topStatus': bad})
        install.assert_not_called()

    @patch('web_bans.nft')
    @patch('web_bans.time.time', return_value=12345)
    def test_new_manual_and_ipv6_bans_do_not_contribute_to_distributed_scans(self, clock, nft):
        self.config.write_text(self.original + 'set auto_blocked6 { type ipv6_addr; counter; }\n')
        bans.install([ipaddress.ip_address('8.8.8.8')], reason='webManual')
        bans.install([ipaddress.ip_address('2001:db8::1')], automatic=True, reason='env')
        text = self.config.read_text()
        self.assertIn('# tp-blocked-at 8.8.8.8 12345', text)
        self.assertIn('# tp-blocked-at 2001:db8::1 12345', text)
        self.assertNotIn('# tp-time ', text)

    @patch('web_bans.install')
    @patch('web_bans.live')
    def test_read_only_snapshot(self, live, install):
        live.return_value = self.before | {
            ipaddress.ip_network('2001:db8::/32'): {'banReason': 'distributed'},
            ipaddress.ip_network('2001:db8::1'): {'automatic': True},
            ipaddress.ip_network('8.8.8.8'): {'automatic': True},
            ipaddress.ip_network('8.8.8.9'): {'automatic': True},
            ipaddress.ip_network('8.8.8.10'): {},
            ipaddress.ip_network('8.8.8.11'): {},
            ipaddress.ip_network('8.8.8.12'): {'automatic': True}}
        self.config.write_text(self.original + '# tp-ban 8.8.8.8 adminScan\n# tp-ban 8.8.8.9 ports\n'
                               '# tp-web-user 8.8.8.10\n')
        state = self.config.with_suffix('.json')
        state.write_text('{"owners":{"2001:db8::1":[100,"*.html",1],"8.8.8.9":[101,"*.php",1]}}')
        with patch('web_rules.STATE', state):
            self.assertEqual(bans.handle({'webSnapshot': True})['addresses'], {
                '8.8.8.8': 'adminScan', '2001:db8::1': '', '8.8.8.10': 'manual'})
        install.assert_not_called()

    @patch('web_bans.nft')
    def test_add_to_counted_sets_preserves_counter_and_existing_members(self, nft):
        self.config.write_text('set blocked { type ipv4_addr; counter; elements = { 1.1.1.1 }; }\n'
                               'set auto_blocked6 { type ipv6_addr; counter; }\n')
        bans.install([ipaddress.ip_address('8.8.8.8')])
        bans.install([ipaddress.ip_address('2001:db8::1')], automatic=True, reason='ports')
        bans.install([ipaddress.ip_address('2001:db8::2')], automatic=True, reason='ports')
        text = self.config.read_text()
        self.assertEqual(2, text.count('counter\n'))
        self.assertIn('elements = { 1.1.1.1, 8.8.8.8 }', text)
        self.assertIn('elements = { 2001:db8::1, 2001:db8::2 }', text)
        self.assertEqual('add element inet tickerping_ip_deny auto_blocked6 { 2001:db8::2 }',
                         nft.call_args.args[0])

    @patch('web_bans.nft')
    def test_ban_preserves_last(self, nft):
        self.config.write_text('set blocked { type ipv4_addr; counter; last; }\n')
        bans.install([ipaddress.ip_address('192.0.2.1')])
        bans.install([ipaddress.ip_address('192.0.2.2')])
        self.assertIn('counter\n        last\n        elements = { 192.0.2.1, 192.0.2.2 }',
                      self.config.read_text())

    def test_per_ip_counters_never_use_group_total(self):
        for family, name, prefix in [('ip', 'blocked', '192.0.2.'), ('ip6', 'auto_blocked6', '2001:db8::')]:
            elements = [dict(elem=dict(val=prefix+str(i), counter=dict(packets=n, bytes=123)))
                        for i, n in enumerate([8, 0, 3], start=1)]
            elements.append(prefix+'4')
            match = dict(op='==', left=dict(payload=dict(protocol=family, field='saddr')), right='@'+name)
            entries = [dict(set=dict(name=name, elem=elements)),
                       dict(rule=dict(chain='inbound', expr=[dict(match=match), dict(counter=dict(packets=11)),
                                                             dict(drop=None)]))]
            rows = list(bans.full_blocks(entries).values())
            self.assertEqual([8, 0, 3, None], [row['packets'] for row in rows])
            self.assertEqual([prefix+str(i) for i in range(1, 5)], [row['cidr'] for row in rows])
            self.assertEqual(family == 'ip6', all(row.get('automatic') for row in rows))

    def test_ipv6_report(self):
        entries = [{'set': {'name': 'blocked6', 'elem': ['2001:db8::1']}},
                   {'rule': {'chain': 'inbound', 'expr': [
                       {'match': {'op': '==', 'left': {'payload': {'protocol': 'ip6', 'field': 'saddr'}},
                                  'right': '@blocked6'}}, {'counter': {}}, {'drop': None}]}}]
        self.assertTrue(bans.full_blocks(entries)[ipaddress.ip_network('2001:db8::1')]['allPorts'])

    @patch('web_bans.nft')
    @patch('web_bans.live')
    def test_confirm_once_and_verify(self, live, nft):
        live.side_effect = [self.before, self.before, self.before | {ipaddress.ip_network('8.8.8.8'): {}}]
        self.assertEqual(bans.handle(self.request), dict(blocked=['1.1.1.2'], eligible=['8.8.8.8'], protected=['8.8.4.4', '9.9.9.9']))
        result = bans.handle(dict(self.request, selected=['8.8.8.8'], source='http'))
        self.assertIn('# tp-web-user 8.8.8.8', self.config.read_text())
        self.assertEqual(result, dict(blocked=['1.1.1.2', '8.8.8.8'], eligible=[], protected=['8.8.4.4', '9.9.9.9']))
        self.assertEqual(nft.call_count, 2)
        self.assertIn('blocked { 8.8.8.8 }', nft.call_args.args[0])
        self.assertIn('1.1.1.1, 8.8.8.8', self.config.read_text())

    @patch('web_bans.nft')
    @patch('web_bans.live')
    def test_stale_and_protected(self, live, nft):
        live.return_value = self.before
        for ip in ['9.9.9.9', '8.8.4.4', '127.0.0.1', '::1', '8.8.8.8', '1.1.1.0/24']:
            bans.handle(dict(self.request, selected=[ip], protected=['8.8.8.8']))
        nft.assert_not_called()

    @patch('web_bans.nft', side_effect=[b'', RuntimeError()])
    @patch('web_bans.live', return_value=[])
    def test_rollback(self, live, nft):
        live.return_value = self.before
        with self.assertRaises(RuntimeError):
            bans.handle(dict(self.request, selected=['8.8.8.8']))
        self.assertEqual(self.config.read_text(), self.original)
