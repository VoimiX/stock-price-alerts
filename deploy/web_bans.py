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
from ssh_report import BAN_REASONS, ban_reasons, full_blocks

CONFIG = Path('/etc/tickerping/ip-deny.nft')
ALLOW = Path('/etc/tickerping/ban-protected.txt')
TABLE = 'tickerping_ip_deny'


def nft(*args):
    return subprocess.check_output(['/usr/sbin/nft', *args], timeout=1)


def live():
    return full_blocks(json.loads(nft('-j', 'list', 'table', 'inet', TABLE))['nftables'])


def install(ips, automatic=False, reason=''):
    old = CONFIG.read_bytes()
    new = old.decode()
    commands = []
    for version, name in ((4, 'blocked'), (6, 'blocked6')):
        if automatic:
            name = "auto_" + name
        additions = [str(addr) for addr in ips if addr.version == version]
        if not additions:
            continue
        match = re.search(r'\bset\s+' + name + r'\s*\{\s*type\s+ipv' + str(version) +
                          r'_addr\s*;?\s*(?:elements\s*=\s*\{([^{}]*)\}\s*;?\s*)?\}', new)
        if not match:
            raise ValueError('unexpected nft config')
        previous = [str(ipaddress.ip_address(x.strip())) for x in (match[1] or '').split(',') if x.strip()]
        merged = list(dict.fromkeys(previous + additions))
        block = 'set %s {\n        type ipv%d_addr\n        elements = { %s }\n    }' % (
            name, version, ', '.join(merged))
        new = new[:match.start()] + block + new[match.end():]
        commands.append('add element inet %s %s { %s }' % (TABLE, name, ', '.join(additions)))

    if automatic:
        # Keep the reason in the same atomic update and rollback as the set.
        for ip in ips:
            new = re.sub(r'(?m)^# tp-ban ' + re.escape(str(ip)) + r' [a-zA-Z]+\n?', '', new)
            if reason in BAN_REASONS:
                new = new.rstrip() + f'\n# tp-ban {ip} {reason}\n'

    def replace(data):
        with tempfile.NamedTemporaryFile(dir=CONFIG.parent, delete=False) as tmp:
            tmp.write(data)
            tmp.flush()
            os.fsync(tmp.fileno())
        try:
            os.replace(tmp.name, CONFIG)
        finally:
            Path(tmp.name).unlink(missing_ok=True)

    # Submit both families in a single nft transaction.
    args = (';\n'.join(commands),)
    nft('-c', *args)
    replace(new.encode())
    try:
        nft(*args)
    except Exception:
        replace(old)
        raise


def handle(request):
    def address(raw):
        if not isinstance(raw, str) or '%' in raw:
            raise ValueError('invalid IP')
        return ipaddress.ip_address(raw)

    client = address(request['client'])
    ips = list(dict.fromkeys(request['ips']))
    if not 1 <= len(ips) <= 7:
        raise ValueError('invalid page')
    protected = {client, *(address(ip) for ip in request['protected'])}
    trusted = [ipaddress.ip_network(line) for raw in ALLOW.read_text().splitlines()
               if (line := raw.partition('#')[0].strip())]
    if not trusted:
        raise ValueError('empty protection list')
    networks = live()
    blocked, eligible, exempt = [], [], []
    for ip in ips:
        addr = address(ip)
        if any(addr in net for net in networks):
            blocked.append(ip)
        elif addr in protected or any(addr in net for net in trusted):
            exempt.append(ip)
        elif (addr.is_global and (addr.version == 4 or addr.ipv4_mapped is None) and not addr.is_multicast
              and not addr.is_reserved):
            eligible.append(ip)
    if request['selected'] and request['selected'] == eligible:
        automatic = request.get("automatic") is True
        install(list(dict.fromkeys(address(ip) for ip in eligible)), automatic, request.get('reason', ''))
        networks = live()
        if not all(any(ipaddress.ip_address(ip) in net for net in networks) for ip in eligible):
            raise RuntimeError('unconfirmed firewall update')
        blocked.extend(eligible)
        print('Automatic web ban:' if automatic else 'Blocked via dashboard:', *eligible, file=sys.stderr)
        eligible = []
    result = dict(blocked=blocked, eligible=eligible, protected=exempt)
    auto = [ip for ip in blocked if networks.get(ipaddress.ip_network(ip), {}).get('automatic')]
    if auto:
        result['automatic'] = auto
        reasons = ban_reasons(CONFIG)
        result['automaticReasons'] = [reasons.get(str(address(ip)), '') for ip in auto]
    return result


if __name__ == '__main__':
    import fcntl
    request = json.loads(sys.stdin.buffer.read(2048))
    with open('/run/tickerping-web-lock/ban.lock', 'a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        print(json.dumps(handle(request)))
