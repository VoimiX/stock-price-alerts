import ipaddress
import unittest
from unittest.mock import patch

import port_watch as watch


class PortWatchTest(unittest.TestCase):
    def test_rolling_subnet_window(self):
        lines = ['# tp-time 8.8.8.%d 100000' % i for i in [1, 2, 2, 3]]
        lines += ['# tp-time 8.8.9.4 100000', '# tp-time 8.8.8.5 13600', '# tp-ban 8.8.8.9 ports']
        self.assertFalse(watch.distributed_candidates('\n'.join(lines), 100000))
        lines.append('# tp-time 8.8.8.4 13601')
        groups = watch.distributed_candidates('\n'.join(lines), 100000)
        net = ipaddress.ip_network('8.8.8.0/24')
        self.assertEqual(list(groups), [net])
        live = {ipaddress.ip_network(ip): dict(automatic=True) for ip in groups[net]}
        self.assertEqual(watch.eligible_networks(groups, live, []), [net])
        for raw in ('8.8.8.90', '8.8.8.0/25', '8.8.0.0/16'):
            self.assertFalse(watch.eligible_networks(groups, live, [ipaddress.ip_network(raw)]))
        self.assertFalse(watch.eligible_networks(groups, {**live, net: {}}, []))
        live[ipaddress.ip_network('8.8.8.1')] = {}
        self.assertFalse(watch.eligible_networks(groups, live, []))

    def test_persistent_subnet_rule(self):
        config = 'table inet t {\n    chain inbound {\n        type filter hook prerouting priority -310;\n    }\n}\n# tp-ban 8.8.8.1 ports\n'
        saved, commands = watch.subnet_rules(config, [ipaddress.ip_network('8.8.8.0/24')], 100000)
        self.assertIn('ip saddr 8.8.8.0/24 counter last drop comment "tp-distributed-100000"', saved)
        self.assertIn('add rule inet tickerping_ip_deny inbound', commands[0])
        self.assertTrue(saved.endswith('# tp-ban 8.8.8.1 ports\n'))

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
