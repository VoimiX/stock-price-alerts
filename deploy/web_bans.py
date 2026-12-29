"""One bounded JSON request per systemd Unix socket connection."""
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess
import sys
import tempfile
import time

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
                          r'_addr\s*;?\s*(?P<count>counter\s*;?\s*(?P<last>last\s*;?\s*)?)?'
                          r'(?:elements\s*=\s*\{(?P<ips>[^{}]*)\}\s*;?\s*)?\}', new)
        if not match:
            raise ValueError('unexpected nft config')
        previous = [str(ipaddress.ip_address(x.strip())) for x in (match['ips'] or '').split(',') if x.strip()]
        merged = list(dict.fromkeys(previous + additions))
        counter = '        counter\n' if match['count'] else ''
        if match['last']:
            counter += '        last\n'
        block = 'set %s {\n        type ipv%d_addr\n%s        elements = { %s }\n    }' % (
            name, version, counter, ', '.join(merged))
        new = new[:match.start()] + block + new[match.end():]
        commands.append('add element inet %s %s { %s }' % (TABLE, name, ', '.join(additions)))

    now = int(time.time())
    if automatic:
        # Keep the reason in the same atomic update and rollback as the set.
        for ip in ips:
            new = re.sub(r'(?m)^# tp-ban ' + re.escape(str(ip)) + r' [a-zA-Z]+\n?', '', new)
            if reason in BAN_REASONS:
                new = new.rstrip() + f'\n# tp-ban {ip} {reason}\n'
    elif reason == 'webManual':
        for ip in ips:
            new = new.rstrip() + f'\n# tp-web-user {ip}\n'
    for ip in ips:
        # Only automatic IPv4 tags may contribute to distributed scan bans.
        tag = 'tp-time' if automatic and ip.version == 4 else 'tp-blocked-at'
        new = new.rstrip() + f'\n# {tag} {ip} {now}\n'
    commit_rules(old, new, commands)


def commit_rules(old, new, commands):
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


def web_snapshot():
    from web_rules import STATE
    owners = json.loads(STATE.read_text()).get('owners', {}) if STATE.exists() else {}
    reasons = ban_reasons(CONFIG)
    manual = {line[14:] for line in CONFIG.read_text().splitlines() if line.startswith('# tp-web-user ')}
    result = {}
    for net, info in live().items():
        if net.num_addresses != 1:
            continue
        ip = str(net.network_address)
        if info.get('automatic'):
            reason = reasons.get(ip)
            if reason in BAN_REASONS - {'ports'} or (reason is None and ip in owners):
                result[ip] = reason or ''
        elif ip in manual:
            result[ip] = 'manual'
    return result


def legacy_ban_times():
    from web_rules import STATE
    # Older automatic bans have a Fail2ban ticket or a port-check journal time.
    times = {}
    for file in (STATE, STATE.with_name('port-times.json')):
        try:
            data = json.loads(file.read_text())
            if file == STATE:
                data = {ip: row[0] for ip, row in data.get('owners', {}).items()}
            times.update({ip: ts for ip, ts in data.items() if isinstance(ts, int) and ts > 0})
        except (OSError, ValueError, TypeError, IndexError, KeyError, AttributeError):
            continue
    return times


def top_status(ips):
    # This lookup never makes an IP eligible for the page's bulk action.
    if not isinstance(ips, list) or not 1 <= len(ips) <= 10:
        raise ValueError('invalid top size')
    if any(not isinstance(ip, str) or '%' in ip for ip in ips):
        raise ValueError('invalid IP')
    addresses = {ip: ipaddress.ip_address(ip) for ip in ips}
    networks = live()
    subnets = sorted((n for n in networks if n.num_addresses > 1),
                     key=lambda n: n.prefixlen, reverse=True)
    reasons = ban_reasons(CONFIG)
    times = {}
    for tag, ip, ts in re.findall(r'^# (tp-time|tp-blocked-at) (\S+) (\d+)$', CONFIG.read_text(), re.M):
        times[tag, ip] = int(ts)

    legacy = None
    result = {}
    for raw, addr in addresses.items():
        net = ipaddress.ip_network(addr)
        if net not in networks:
            net = next((n for n in subnets if addr in n), None)
        if net is None:
            result[raw] = dict(blocked=False)
            continue
        info = networks[net]
        auto = bool(info.get('automatic'))
        row = dict(blocked=True, automatic=auto)
        if net.num_addresses > 1:
            row.update(subnet=str(net), banReason=info.get('banReason'))
            ts = info.get('bannedAt')
        else:
            ip = str(addr)
            if auto:
                row['banReason'] = reasons.get(ip)
            tag = 'tp-time' if auto and addr.version == 4 else 'tp-blocked-at'
            ts = times.get((tag, ip))
            if auto and not ts:
                if legacy is None:
                    legacy = legacy_ban_times()
                ts = legacy.get(ip)
        if ts:
            row['bannedAt'] = ts
        result[raw] = row
    return result


def handle(request):
    if set(request) == {'topStatus'}:
        return {'statuses': top_status(request['topStatus'])}
    if request == {'webSnapshot': True}:
        return {'addresses': web_snapshot()}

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
        reason = request.get('reason', '') if automatic else ('webManual' if request.get('source') == 'http' else '')
        install(list(dict.fromkeys(address(ip) for ip in eligible)), automatic, reason)
        networks = live()
        if not all(any(ipaddress.ip_address(ip) in net for net in networks) for ip in eligible):
            raise RuntimeError('unconfirmed firewall update')
        blocked.extend(eligible)
        print('Automatic web ban:' if automatic else 'Blocked via dashboard:', *eligible, file=sys.stderr)
        eligible = []
    result = dict(blocked=blocked, eligible=eligible, protected=exempt)
    distributed = {n for n, info in networks.items() if info.get('banReason') == 'distributed'}
    auto = [ip for ip in blocked if networks.get(ipaddress.ip_network(ip), {}).get('automatic')
            or any(address(ip) in n for n in distributed)]
    if auto:
        result['automatic'] = auto
        reasons = ban_reasons(CONFIG)
        result['automaticReasons'] = [reasons.get(str(address(ip)), 'distributed' if any(address(ip) in n for n in distributed) else '') for ip in auto]
    return result


if __name__ == '__main__':
    import fcntl
    request = json.loads(sys.stdin.buffer.read(2048))
    with open('/run/tickerping-web-lock/ban.lock', 'a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        print(json.dumps(handle(request)))
