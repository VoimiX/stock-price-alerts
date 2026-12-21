import tempfile
import unittest
from pathlib import Path
from unittest.mock import Mock, patch

from firewall_log import metadata
from ssh_report import service_name, add_subnets, drop_count, drop_history, packet_stats


class FirewallTest(unittest.TestCase):
    @patch('ssh_report.subprocess.check_output', return_value=b'{"nftables":[]}')
    @patch('ssh_report.full_blocks')
    @patch('ssh_report.subnet_rules')
    def test_firewall_sources_show_only_all_port_blocks(self, ssh, full, nft):
        from ipaddress import ip_network
        ssh.return_value = {ip_network('192.0.2.0/24'): {}}
        full.return_value = {ip_network(cidr): {'allPorts': True} for cidr in
                             ('192.0.2.1', '198.51.100.0/24', '2001:db8::1')}
        rows = [dict(ip=ip) for ip in ('192.0.2.1', '192.0.2.2', '198.51.100.5', '2001:db8::1', '2001:db8::2')]
        add_subnets(dict(sources=[], firewall=dict(sources=rows)))
        self.assertEqual([True, False, True, True, False], [row['allPorts'] for row in rows])

    def test_metadata(self):
        self.assertEqual('192.0.2.1 TCP 80', metadata('IP 192.0.2.1.25 > 192.0.2.2.80: tcp 0'))
        self.assertEqual('2001:db8::1 UDP 42', metadata('IP6 2001:db8::1.33 > ::1.42: UDP, length 9'))
        self.assertIsNone(metadata(' [|nflog]'))
        self.assertIsNone(metadata('IP 192.0.2.1.25 > 192.0.2.2.99999: tcp 0'))

    def test_counts(self):
        def rule(n, verdict):
            return {'rule': {'expr': [{'counter': {'packets': n}}, {verdict: None}]}}
        self.assertEqual(9, drop_count([rule(3, 'drop'), rule(6, 'drop'), rule(11, 'accept')]))
        samples = [[1, 7, 'a'], [101, 9, 'a'], [200, 0, 'a'], [301, 20, 'b'], [402, 23, 'b']]
        hours = drop_history(samples, 402)
        self.assertEqual(5, hours[-1]['total'])
        self.assertIsNone(hours[0]['total'])

    def test_rotation(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            (d / 'drops.log').write_text('86402 192.0.2.1 TCP 21\npartial')
            (d / 'drops.log.1').write_text('1 192.0.2.3 UDP 53\n86401 192.0.2.1 TCP 21\n')
            data = packet_stats(d, 86403, lambda _: 'FR')
            self.assertEqual([('FR', 2, 1)], data['countries'])
            self.assertEqual(['TCP/21', 2], data['ports'][0][:2])
            self.assertEqual(2, data['logged'])
            self.assertEqual(86402, data['sources'][0]['last'])

    def test_last_packet_per_ip(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            (d / 'drops.log').write_text('99 192.0.2.1 TCP 21\n98 192.0.2.1 UDP 53\n'
                                         '97 2001:db8::1 TCP 90\n101 192.0.2.1 TCP 21\n')
            data = packet_stats(d, 100, lambda _: 'FR')
            self.assertEqual({'192.0.2.1': 99, '2001:db8::1': 97},
                             {r['ip']: r['last'] for r in data['sources']})

    @patch('ssh_report.subprocess.check_output', return_value=b'{"nftables":[]}')
    @patch('ssh_report.subnet_rules')
    def test_geo(self, rules, nft):
        import ipaddress
        db = Mock()
        data = dict(sources=[])
        for bits, expected in [(24, 'FR'), (25, None)]:
            rules.return_value = {ipaddress.ip_network('192.0.2.0/24'): {}}
            db.get_with_prefix_len.return_value = ({'country': {'iso_code': 'FR'}}, bits)
            add_subnets(data, db)
            self.assertEqual(expected, data['subnets'][0].get('country'))

    def test_service(self):
        self.assertEqual('HTTPS', service_name('TCP/443'))
        self.assertEqual('QUIC', service_name('UDP/443'))
        with patch('socket.getservbyport', side_effect=OSError()):
            self.assertIsNone(service_name('TCP/56992'))

    def test_country_counts_include_sources_outside_top_ten(self):
        with tempfile.TemporaryDirectory() as tmp:
            d = Path(tmp)
            lines = [f'100 192.0.2.{i} TCP 22\n' for i in range(1, 13)]
            (d / 'drops.log').write_text(''.join(lines + [lines[0]]))
            data = packet_stats(d, 101, lambda ip: 'CA' if ip.endswith('.12') else 'FR')
            self.assertEqual([('FR', 12, 11), ('CA', 1, 1)], data['countries'])
            self.assertEqual(10, len(data['sources']))
            self.assertEqual(13, data['logged'])
