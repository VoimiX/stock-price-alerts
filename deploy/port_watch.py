"""Check live nftables port pairs. Each pair expires 24h after its last hit."""
import ipaddress
import json
import re
from pathlib import Path
import subprocess
import sys
import time

sys.path.insert(0, str(Path(__file__).resolve().parent))
import ssh_report
import web_autoban
import web_bans


def candidates(entries):
    seen = {}
    for entry in entries:
        group = entry.get('set', {})
        if group.get('name') not in ('seen4', 'seen6'):
            continue
        for item in group.get('elem', []):
            value = item.get('elem', item)
            raw, port = value.get('val', value)['concat']
            addr = ipaddress.ip_address(raw)
            seen.setdefault(addr, set()).add(int(port))
    return {addr: ports for addr, ports in seen.items() if len(ports) >= 5}


def trusted_hosts():
    interfaces = json.loads(subprocess.check_output(['ip', '-j', 'addr'], timeout=5))
    hosts = {ipaddress.ip_address(a['local']) for i in interfaces for a in i['addr_info']}
    for _, message in ssh_report.events(int(time.time()) - 86400):
        match = ssh_report.EVENT.match(message)
        if match and match[1] == 'Accepted':
            hosts.add(ipaddress.ip_address(match[2]))
    return hosts


def enforce(matches):
    if not matches:
        return
    blocked = web_bans.live()
    pending = {ip: ports for ip, ports in matches.items()
               if not any(ip in net for net in blocked)}
    if not pending:
        return
    trusted = trusted_hosts()
    for addr, ports in pending.items():
        if addr in trusted or web_autoban.protected(addr):
            continue
        web_autoban.block(addr, 'ports')
        if any(addr in net for net in web_bans.live()):
            print('Port scan autoban', addr, 'distinct:', len(ports), 'ports:', sorted(ports)[:5])


def distributed_candidates(config, now):
    groups = {}
    for raw, ts in re.findall(r'^# tp-time ([0-9.]+) (\d+)$', config, re.M):
        if not now - 86400 < int(ts) <= now:
            continue
        ip = ipaddress.IPv4Address(raw)
        net = ipaddress.ip_network((ip, 24), strict=False)
        if net.is_global and not net.is_multicast and not net.is_reserved:
            groups.setdefault(net, set()).add(ip)
    return {net: ips for net, ips in groups.items() if len(ips) >= 4}


def eligible_networks(groups, live, protected):
    covered = {n for n in live if n.version == 4 and n.prefixlen <= 24}
    return [net for net, ips in groups.items()
            if not any(net.subnet_of(n) for n in covered)
            and not any(net.overlaps(n) for n in protected if n.version == 4)
            and sum(bool(live.get(ipaddress.ip_network(ip), {}).get('automatic')) for ip in ips) >= 4]


def protected_networks(now):
    trusted = [ipaddress.ip_network(s) for line in web_bans.ALLOW.read_text().splitlines()
               if (s := line.partition('#')[0].strip())]
    if not trusted:
        raise ValueError('empty protection list')
    hosts = trusted_hosts()
    log = web_autoban.LOG
    for path in [log, *(log.with_suffix(f'.log.{i}') for i in range(1, 5))]:
        if path != log and not path.exists():
            continue
        with path.open('rb') as stream:
            for line in stream:
                f = line.split(None, 5)
                if len(f) >= 5 and f[4] == b'admin' and f[3].startswith(b'2') and float(f[0]) >= now - 86400:
                    hosts.add(ipaddress.ip_address(f[1].decode()))
    return trusted + [ipaddress.ip_network(ip) for ip in hosts]


def subnet_rules(config, nets, now):
    marker = re.search(r'chain\s+inbound\s*\{[^{}]*?(?=\})', config)
    if not marker:
        raise ValueError('unexpected inbound chain')
    rules = [f'ip saddr {net} counter last drop comment "tp-distributed-{now}"' for net in nets]
    pos = marker.end()
    saved = config[:pos].rstrip() + '\n' + ''.join('        ' + r + '\n' for r in rules) + '    ' + config[pos:]
    return saved, [f'add rule inet {web_bans.TABLE} inbound {r}' for r in rules]


def distribute():
    import fcntl
    groups = distributed_candidates(web_bans.CONFIG.read_text(), int(time.time()))
    if not groups or not eligible_networks(groups, web_bans.live(), []):
        return
    protected = protected_networks(int(time.time()))
    with open('/run/tickerping-web-lock/ban.lock', 'a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        old = web_bans.CONFIG.read_bytes()
        now = int(time.time())
        current = distributed_candidates(old.decode(), now)
        nets = eligible_networks({n: current[n] for n in groups if n in current}, web_bans.live(), protected)
        if not nets:
            return
        saved, commands = subnet_rules(old.decode(), nets, now)
        web_bans.commit_rules(old, saved, commands)
        print('Distributed scan autoban', *nets)


if __name__ == '__main__':
    data = subprocess.check_output(['/usr/sbin/nft', '-j', '-n', 'list', 'table',
                                    'inet', 'tickerping_port_watch'], timeout=10)
    enforce(candidates(json.loads(data)['nftables']))
    distribute()
