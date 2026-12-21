import ipaddress
from pathlib import Path
import tempfile
import time
import unittest
from unittest.mock import patch

import web_autoban as auto


class AutoBanTest(unittest.TestCase):
    def test_protection(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            allow = root / 'allow'
            log = root / 'access.log'
            allow.write_text('9.9.9.0/24 # trusted\n')
            log.write_text(f'{time.time()} 8.8.8.8 US 401 admin\n')
            archive = root / 'access.log.1'
            archive.write_text(f'{time.time()} 2606:4700:4700::1111 US 200 admin\n')
            with patch.multiple(auto, ALLOW=allow, LOG=log):
                for raw in ['127.0.0.1', '::1', '10.0.0.1', '::ffff:8.8.8.8',
                            '9.9.9.9', '2606:4700:4700::1111']:
                    self.assertTrue(auto.protected(ipaddress.ip_address(raw)))
                self.assertFalse(auto.protected(ipaddress.ip_address('8.8.8.8')))
                archive.write_text(f'{time.time()-90000} 2606:4700:4700::1111 US 200 admin\n')
                self.assertFalse(auto.protected(ipaddress.ip_address('2606:4700:4700::1111')))
                allow.write_text('')
                self.assertTrue(auto.protected(ipaddress.ip_address('8.8.8.8')))
