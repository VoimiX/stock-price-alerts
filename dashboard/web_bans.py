"""One bounded JSON request per systemd Unix socket connection."""
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile

sys.path.insert(0, str(Path(__file__).resolve().parent))
from ssh_report import full_blocks

CONFIG = Path('/etc/tickerping/ip-deny.nft')
ALLOW = Path('/etc/tickerping/ban-protected.txt')
TABLE = 'tickerping_ip_deny'


def nft(*args):
    return subprocess.check_output(['/usr/sbin/nft', *args], timeout=1)


def live():
    return full_blocks(json.loads(nft('-j', 'list', 'table', 'inet', TABLE))['nftables'])


def install(ips):
    old = CONFIG.read_bytes()
    text = old.decode()
    match = re.search(r'\bset\s+blocked\s*\{[^{}]*\belements\s*=\s*\{([^{}]*)\}', text)
    if not match:
        raise ValueError('unexpected nft config')
    addresses = [str(ipaddress.IPv4Address(x.strip())) for x in match[1].split(',') if x.strip()]
    merged = list(dict.fromkeys(addresses + ips))
    new = text[:match.start(1)] + ' ' + ', '.join(merged) + ' ' + text[match.end(1):]

    def replace(data):
        with tempfile.NamedTemporaryFile(dir=CONFIG.parent, delete=False) as tmp:
            tmp.write(data)
            tmp.flush()
            os.fsync(tmp.fileno())
        try:
            os.replace(tmp.name, CONFIG)
        finally:
            Path(tmp.name).unlink(missing_ok=True)

    args = ('add', 'element', 'inet', TABLE, 'blocked', '{', ', '.join(ips), '}')
    nft('-c', *args)
    replace(new.encode())
    try:
        nft(*args)
    except Exception:
        replace(old)
        raise


def handle(request):
    client = ipaddress.ip_address(request['client'])
    ips = list(dict.fromkeys(request['ips']))
    if not 1 <= len(ips) <= 7:
        raise ValueError('invalid page')
    protected = {str(client), *request['protected']}
    trusted = [ipaddress.ip_network(line) for raw in ALLOW.read_text().splitlines()
               if (line := raw.partition('#')[0].strip())]
    if not trusted:
        raise ValueError('empty protection list')
    networks = live()
    blocked, eligible = [], []
    for ip in ips:
        addr = ipaddress.ip_address(ip)
        if any(addr in net for net in networks):
            blocked.append(ip)
        elif (str(addr) == ip and addr.version == 4 and addr.is_global and not addr.is_multicast
              and not addr.is_reserved and ip not in protected and not any(addr in net for net in trusted)):
            eligible.append(ip)
    if request['selected'] and request['selected'] == eligible:
        install(eligible)
        networks = live()
        if not all(any(ipaddress.ip_address(ip) in net for net in networks) for ip in eligible):
            raise RuntimeError('unconfirmed firewall update')
        blocked.extend(eligible)
        print('Blocked via dashboard:', *eligible, file=sys.stderr)
        eligible = []
    return dict(blocked=blocked, eligible=eligible)


if __name__ == '__main__':
    import fcntl
    request = json.loads(sys.stdin.buffer.read(2048))
    with open('/run/tickerping-web-lock/ban.lock', 'a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        print(json.dumps(handle(request)))
