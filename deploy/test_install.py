import ipaddress
import json
from pathlib import Path
import tempfile
import unittest

import install


class RestoreTest(unittest.TestCase):
    def setUp(self):
        self.trusted = [ipaddress.ip_network('192.0.2.1')]
        self.data = json.loads((install.BASE / 'blocklists/permanent.json').read_text())

    def test_conflict(self):
        self.data['all_ports'].append('192.0.2.0/24')
        with self.assertRaises(ValueError):
            install.render(self.data, self.trusted)

    def test_invalid_input(self):
        self.data['auto_blocked'].append('::1')
        with self.assertRaises(ValueError):
            install.render(self.data, self.trusted)
        with self.assertRaises(ValueError):
            install.plan('eth0";', self.trusted)

    def test_restore_and_repeat(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            files = install.plan('eth0', self.trusted, root)
            for name in ['input.nft', 'port-watch.nft']:
                self.assertIn('"eth0"', files[root / name])
            for name in ['ip-deny.nft', 'ssh-deny.nft']:
                self.assertIn('counter drop', files[root / name])
                (root / name).write_text('newer')
            repeat = install.plan('eth0', self.trusted, root)
            self.assertNotIn(root / 'ip-deny.nft', repeat)
            self.assertNotIn(root / 'ssh-deny.nft', repeat)
