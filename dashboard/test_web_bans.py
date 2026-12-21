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
        self.before = [ipaddress.ip_network('1.1.1.0/24')]

    @patch('web_bans.nft')
    @patch('web_bans.live')
    def test_confirm_once_and_verify(self, live, nft):
        live.side_effect = [self.before, self.before, self.before + [ipaddress.ip_network('8.8.8.8')]]
        self.assertEqual(bans.handle(self.request), dict(blocked=['1.1.1.2'], eligible=['8.8.8.8']))
        result = bans.handle(dict(self.request, selected=['8.8.8.8']))
        self.assertEqual(result, dict(blocked=['1.1.1.2', '8.8.8.8'], eligible=[]))
        self.assertEqual(nft.call_count, 2)
        self.assertEqual(nft.call_args.args[-2], '8.8.8.8')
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
