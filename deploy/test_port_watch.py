import ipaddress
import unittest
from unittest.mock import patch

import port_watch as watch


class PortWatchTest(unittest.TestCase):
    def test_distinct_numbers(self):
        for name, raw in [('seen4', '192.0.2.1'), ('seen6', '2001:db8::1')]:
            values = [{'elem': {'val': {'concat': [raw, p]}}} for p in (22, 80, 443, 443, 123)]
            entries = [{'set': {'name': name, 'elem': values}}]
            self.assertEqual({}, watch.candidates(entries))
            values.append({'concat': [raw, 8080]})
            self.assertEqual({ipaddress.ip_address(raw): {22, 80, 443, 123, 8080}},
                             watch.candidates(entries))

    @patch.object(watch.web_bans, 'live', return_value=[ipaddress.ip_network('192.0.2.0/24')])
    @patch.object(watch, 'trusted_hosts', return_value={ipaddress.ip_address('2001:db8::1')})
    @patch.object(watch.web_autoban, 'protected', side_effect=lambda ip: str(ip) == '198.51.100.1')
    @patch.object(watch.web_autoban, 'block')
    def test_exclusions(self, block, *_):
        watch.enforce({ipaddress.ip_address(raw): set(range(5)) for raw in
                       ('192.0.2.2', '2001:db8::1', '198.51.100.1', '203.0.113.1')})
        block.assert_called_once_with(ipaddress.ip_address('203.0.113.1'), 'ports')
