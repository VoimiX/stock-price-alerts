"""Fail2ban adapter for TickerPing's locked, persistent nftables writer."""
import ipaddress
import json
from pathlib import Path
import socket
import sys
import time

ALLOW = Path('/etc/tickerping/ban-protected.txt')
LOG = Path('/var/log/tickerping-https/access.log')


def protected(addr):
    if (not addr.is_global or addr.is_reserved or addr.is_multicast or
            getattr(addr, 'ipv4_mapped', None) or '%' in str(addr)):
        return True
    trusted = [ipaddress.ip_network(s) for line in ALLOW.read_text().splitlines()
               if (s := line.partition('#')[0].strip())]
    if not trusted or any(addr in network for network in trusted):
        return True
    cutoff = time.time() - 86400
    for path in [LOG, *(LOG.with_suffix(f'.log.{i}') for i in range(1, 5))]:
        if path != LOG and not path.exists():
            continue
        with path.open('rb') as stream:
            for line in stream:
                if b' admin' not in line:
                    continue
                fields = line.split(None, 5)
                if (len(fields) >= 5 and fields[4] == b'admin' and fields[3].startswith(b'2')
                        and float(fields[0]) >= cutoff and ipaddress.ip_address(fields[1].decode()) == addr):
                    return True
    return False


def block(addr, reason=''):
    ip = str(addr)
    request = dict(automatic=True, reason=reason, client='127.0.0.1', ips=[ip], protected=[], selected=[ip])
    with socket.socket(socket.AF_UNIX) as sock:
        sock.settimeout(10)
        sock.connect('/run/tickerping-web-bans.sock')
        sock.sendall(json.dumps(request).encode())
        sock.shutdown(socket.SHUT_WR)
        with sock.makefile('rb') as response:
            result = json.loads(response.read(2048))
    if ip not in result['blocked'] and ip not in result['protected']:
        raise RuntimeError('Firewall did not confirm the ban')


if __name__ == '__main__':
    mode, raw, *reason = sys.argv[1:]
    address = ipaddress.ip_address(raw)
    if mode == 'ignore':
        sys.exit(0 if protected(address) else 1)
    if mode != 'ban':
        sys.exit(2)
    if not protected(address):
        block(address, reason[0] if reason else '')
