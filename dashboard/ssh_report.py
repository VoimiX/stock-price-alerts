"""Publish aggregate counters only. No raw messages or account names."""
from collections import Counter
import ipaddress
import json
import os
import re
import socket
import sqlite3
import subprocess
from contextlib import closing
from datetime import datetime
import time
from pathlib import Path

EVENT = re.compile(r'^(Accepted|Failed) \S+ for .*? from (\S+) port \d+')
LIMIT = 1000


def activity(events, banned, country, now):
    start = now - 86400
    hours = [dict(ts=start + i * 3600, total=0, flagged=0) for i in range(24)]
    sources = {}
    truncated = len(banned or []) > LIMIT

    def source(ip):
        return sources.setdefault(ip, dict(ip=ip, failed=0, accepted=0, last=0))

    for ip in sorted(banned or [])[:LIMIT]:
        source(ip)
    for ts, message in events:
        match = EVENT.match(message)
        if not match or not start <= ts < now:
            continue
        try:
            ip = str(ipaddress.ip_address(match[2]))
        except ValueError:
            continue
        hour = hours[(ts - start) // 3600]
        failed = match[1] == 'Failed'
        hour['total'] += 1
        hour['flagged'] += int(failed)
        if len(sources) >= LIMIT and ip not in sources:
            truncated = True
            continue
        row = source(ip)
        row['failed' if failed else 'accepted'] += 1
        row['last'] = max(ts, row['last'])
    rows = sorted(sources.values(), key=lambda r: (-r['failed'], -r['last'], r['ip']))
    for row in rows:
        ip = row['ip']
        row.update(country=country(ip), banned=ip in (banned or {}))
        if row['banned']:
            row.update(bannedUntil=banned[ip][0], banCount=banned[ip][1])
    failed = sum(h['flagged'] for h in hours)
    return dict(asOf=now, since=start, hours=hours, failed=failed,
                accepted=sum(h['total'] for h in hours) - failed,
                blocked=None if banned is None else len(banned),
                truncated=truncated, sources=rows)


def events(start):
    cmd = ['journalctl', '-q', '--since', '@' + str(start), '-o', 'short-unix',
           '--no-pager', '_COMM=sshd', '+', '_COMM=sshd-session']
    with subprocess.Popen(cmd, stdout=subprocess.PIPE, text=True, errors='replace') as proc:
        for line in proc.stdout:
            ts, _, message = line.partition(' ')
            yield int(ts.split('.')[0]), message.partition(': ')[2]
        if proc.wait() != 0:
            raise RuntimeError('SSH journal unavailable')


def ban_details(output, database='/var/lib/fail2ban/fail2ban.sqlite3'):
    # fail2ban-client prints local server time. Use its deadline even if the
    # configured duration changed after the original database entry.
    active = {}
    starts = {}
    for line in output.splitlines():
        if not line.strip():
            continue
        address, *rest = line.split(maxsplit=1)
        ip = str(ipaddress.ip_address(address))
        active[ip] = (None, None)
        if not rest:
            continue
        try:
            start, end = rest[0].split(' = ')
            starts[ip] = int(datetime.strptime(start.split(' + ')[0], '%Y-%m-%d %H:%M:%S').timestamp())
            active[ip] = (int(datetime.strptime(end, '%Y-%m-%d %H:%M:%S').timestamp()), None)
        except (ValueError, OverflowError):
            continue
    if not starts:
        return active
    try:
        with closing(sqlite3.connect(Path(database).as_uri() + '?mode=ro', uri=True, timeout=1)) as db:
            for ip, ts, count in db.execute("SELECT ip, timeofban, bancount FROM bips WHERE jail='sshd'"):
                if ip in starts and abs(starts[ip] - ts) <= 1 and count > 0:
                    active[ip] = (active[ip][0], count)
    except sqlite3.Error:
        pass  # Keep active bans visible when history is unavailable.
    return active


def bans():
    try:
        result = subprocess.check_output(['fail2ban-client', 'get', 'sshd', 'banip', '--with-time'],
                                         timeout=5, text=True)
        return ban_details(result)
    except (OSError, ValueError, subprocess.SubprocessError):
        return None


def subnet_rules(entries):
    networks = {}
    for entry in entries:
        expr = entry.get('rule', {}).get('expr', [])
        if not any('drop' in part for part in expr):
            continue
        fields = {}
        for part in expr:
            if 'match' in part:
                m = part['match']
                if m['op'] != '==':
                    break
                key = m['left'].get('payload', {})
                fields[(key.get('protocol'), key.get('field'))] = m['right']
        else:
            if fields.get(('tcp', 'dport')) != 22 or len(fields) != 2:
                continue
            for proto in ('ip', 'ip6'):
                address = fields.get((proto, 'saddr'))
                if isinstance(address, dict) and 'prefix' in address:
                    prefix = address['prefix']
                    net = ipaddress.ip_network((prefix['addr'], prefix['len']))
                    packets = next((p['counter']['packets'] for p in expr if 'counter' in p), None)
                    networks[net] = dict(cidr=str(net), size=net.num_addresses, packets=packets)
    return networks


def add_subnets(data, db=None):
    try:
        raw = subprocess.check_output(['/usr/sbin/nft', '-j', 'list', 'chain', 'inet',
                                       'tickerping_ssh_deny', 'input'], timeout=5)
        networks = subnet_rules(json.loads(raw)['nftables'])
    except (OSError, ValueError, KeyError, TypeError, AttributeError, subprocess.SubprocessError):
        data['subnets'] = None
        return
    if db:
        for net, info in networks.items():
            entry, bits = db.get_with_prefix_len(str(net.network_address))
            if entry and bits <= net.prefixlen:
                info['country'] = entry.get('country', {}).get('iso_code', '')
    data['subnets'] = list(networks.values())
    for row in data['sources']:
        address = ipaddress.ip_address(row['ip'])
        for net in networks:
            if address in net:
                row['subnet'] = str(net)
                break


def drop_count(entries):
    counts = [item['counter']['packets'] for entry in entries
              for expr in [entry.get('rule', {}).get('expr', [])]
              if any('drop' in part for part in expr)
              for item in expr if 'counter' in item]
    if not counts:
        raise ValueError('Missing drop counters')
    return sum(counts)


def drop_history(samples, now):
    start = now - 86400
    hours = [dict(ts=start + i * 3600, total=None) for i in range(24)]
    for (prev, before, boot), (ts, after, current) in zip(samples, samples[1:]):
        if not (start < ts <= now and 0 < ts - prev <= 300 and current == boot and after >= before):
            continue
        hour = hours[(ts - start - 1) // 3600]
        hour['total'] = (hour['total'] or 0) + after - before
    return hours


def firewall_report(now, country, folder=Path('/var/log/tickerping-firewall')):
    raw = subprocess.check_output(['/usr/sbin/nft', '-j', 'list', 'chain', 'inet',
                                   'tickerping_input', 'input'], timeout=5)
    total = drop_count(json.loads(raw)['nftables'])
    path = Path('/var/lib/tickerping-ssh/counters.json')
    samples = json.loads(path.read_text()) if path.exists() else []
    samples = [s for s in samples if now - 86700 <= s[0] < now]
    samples.append([now, total, Path('/proc/sys/kernel/random/boot_id').read_text().strip()])
    tmp = path.with_suffix('.tmp')
    tmp.write_text(json.dumps(samples))
    tmp.replace(path)
    hours = drop_history(samples, now)
    result = dict(total=total, hours=hours, since=max(now - 86400, samples[0][0]))
    if not (folder / 'drops.log').exists():
        return result
    result.update(packet_stats(folder, now, country))
    return result


COMMON_SERVICES = {
    'TCP/22': 'SSH', 'TCP/23': 'Telnet', 'TCP/80': 'HTTP', 'TCP/443': 'HTTPS',
    'UDP/443': 'QUIC', 'TCP/445': 'SMB', 'TCP/1433': 'MS SQL Server',
    'TCP/3306': 'MySQL', 'TCP/3389': 'RDP', 'UDP/3389': 'RDP', 'TCP/5432': 'PostgreSQL',
    'TCP/5900': 'VNC', 'TCP/6379': 'Redis', 'TCP/8080': 'HTTP (альт.)', 'TCP/27017': 'MongoDB',
    'UDP/1900': 'SSDP', 'UDP/5678': 'MikroTik MNDP', 'UDP/21027': 'Syncthing',
    'TCP/53': 'DNS', 'UDP/53': 'DNS', 'UDP/123': 'NTP', 'UDP/161': 'SNMP',
}


def service_name(endpoint):
    if endpoint in COMMON_SERVICES:
        return COMMON_SERVICES[endpoint]
    proto, port = endpoint.split('/')
    try:
        return socket.getservbyport(int(port), proto.lower())
    except OSError:
        return None


def packet_stats(folder, now, country):
    ips, ports, countries = Counter(), Counter(), Counter()
    last_seen = {}
    latest = 0
    count = 0
    # Read newest first and cap distinct sources to bound memory during floods.
    for index in range(5):
        path = folder / ('drops.log' if not index else f'drops.log.{index}')
        if not path.exists():
            break
        with path.open() as stream:
            for line in stream:
                try:
                    ts, ip, proto, port = line.split()
                    ts = int(ts)
                    if not now - 86400 <= ts < now or proto not in ('TCP', 'UDP'):
                        continue
                    if not 0 <= int(port) <= 65535:
                        continue
                except ValueError:
                    continue
                latest = max(latest, ts)
                count += 1
                ports[proto + '/' + port] += 1
                if len(ips) < 20000 or ip in ips:
                    ips[ip] += 1
                    last_seen[ip] = max(last_seen.get(ip, 0), ts)
    codes = {ip: country(ip) for ip in ips}
    unique = Counter(codes.values())
    for ip, n in ips.items():
        countries[codes[ip]] += n
    return dict(logged=count, latest=latest, limited=sum(ips.values()) < count,
                sources=[dict(ip=ip, country=codes[ip], count=n, last=last_seen[ip]) for ip, n in ips.most_common(10)],
                ports=[[key, n, service_name(key)] for key, n in ports.most_common(10)],
                countries=[(code, n, unique[code]) for code, n in countries.most_common(10)])


def main():
    import maxminddb
    now = int(time.time())
    try:
        db = maxminddb.open_database('/var/lib/tickerping-geo/country.mmdb')
    except (OSError, ValueError):
        db = None

    def country(ip):
        return ((db.get(ip) if db else None) or {}).get('country', {}).get('iso_code', '')

    data = activity(events(now - 86400), bans(), country, now)
    add_subnets(data, db)
    try:
        data['firewall'] = firewall_report(now, country)
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        print('Firewall summary unavailable', type(error).__name__)
    path = Path('/run/tickerping-ssh/report.json')
    tmp = path.with_suffix('.tmp')
    tmp.write_text(json.dumps(data), encoding='utf-8')
    os.chmod(tmp, 0o640)
    tmp.replace(path)


if __name__ == '__main__':
    main()
