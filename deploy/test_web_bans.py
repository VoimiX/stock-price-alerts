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
