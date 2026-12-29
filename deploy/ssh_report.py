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


def ban_details(output, database='/var/lib/fail2ban/fail2ban.sqlite3', jail='sshd'):
    # fail2ban-client prints local server time. Use its deadline even if the
    # configured duration changed after the original database entry.
    active = {}
    starts = {}
    for line in output.splitlines():
        if not line.strip():
            continue
        address, *rest = line.split(maxsplit=1)
        ip = str(ipaddress.ip_address(address))
        active[ip] = (None, None, None)
        if not rest:
            continue
        try:
            start, end = rest[0].split(' = ')
            started, seconds = start.split(' + ')
            starts[ip] = int(datetime.strptime(started, '%Y-%m-%d %H:%M:%S').timestamp())
            until = int(datetime.strptime(end, '%Y-%m-%d %H:%M:%S').timestamp())
            active[ip] = (until, None, int(seconds) if seconds.isdigit() else None)
        except (ValueError, OverflowError):
            continue
    if not starts:
        return active
    try:
        with closing(sqlite3.connect(Path(database).as_uri() + '?mode=ro', uri=True, timeout=1)) as db:
            for ip, ts, count in db.execute("SELECT ip, timeofban, bancount FROM bips WHERE jail=?", (jail,)):
                if ip in starts and abs(starts[ip] - ts) <= 1 and count > 0:
                    active[ip] = (active[ip][0], count, active[ip][2])
    except sqlite3.Error:
        pass  # Keep active bans visible when history is unavailable.
    return active


def bans(jail):
    try:
        result = subprocess.check_output(['fail2ban-client', 'get', jail, 'banip', '--with-time'],
                                         timeout=5, text=True)
        return ban_details(result, jail=jail)
    except (OSError, ValueError, subprocess.SubprocessError):
        return None


def ssh_summary(events, country, now):
    rules = {name: bans(name) for name in ('sshd', 'sshd-slow')}
    active = {}
    for name, entries in rules.items():
        for ip, (until, count, duration) in (entries or {}).items():
            active.setdefault(ip, []).append(dict(jail=name, until=until, count=count, duration=duration))
    # Keep the effective deadline for older clients. Counts belong to individual jails.
    effective = {}
    for ip, details in active.items():
        details.sort(key=lambda d: d['until'] or 0, reverse=True)
        effective[ip] = (details[0]['until'] if all(d['until'] for d in details) else None,
                         details[0]['count'] if len(details) == 1 else None)
    available = any(entries is not None for entries in rules.values())
    data = activity(events, effective if available else None, country, now)
    data['jails'] = {name: len(entries) if entries is not None else None for name, entries in rules.items()}
    for row in data['sources']:
        if row['banned']:
            row['bans'] = active[row['ip']]
    return data


def note_last(row, statements, now):
    if not row.get('packets'):
        return
    for part in statements:
        used = (part.get('last') or {}).get('used')
        if isinstance(used, int) and 0 <= used < now * 1000:
            row['lastPacket'] = int(now - used / 1000)
            return


def subnet_rules(entries):
    now = time.time()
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
                    note_last(networks[net], expr, now)
    return networks


def full_blocks(entries):
    now = time.time()
    sets = {s['name']: s.get('elem', []) for entry in entries if (s := entry.get('set'))}
    networks = {}
    for entry in entries:
        rule = entry.get('rule', {})
        expr = rule.get('expr', [])
        if rule.get('chain') != 'inbound' or not any('drop' in part for part in expr):
            continue
        conditions = [part for part in expr if 'counter' not in part and 'drop' not in part and 'last' not in part]
        if len(conditions) != 1:
            continue
        match = conditions[0].get('match', {})
        payload = match.get('left', {}).get('payload', {})
        if match.get('op') != '==' or payload.get('field') != 'saddr' or payload.get('protocol') not in ('ip', 'ip6'):
            continue
        source = match['right']
        group = isinstance(source, str) and source.startswith('@')
        rule_packets = next((p['counter'].get('packets') for p in expr if 'counter' in p), None)
        for item in (sets[source[1:]] if group else [source]):
            # A set's rule counter covers all members. Older sets have no per-IP data.
            statements = [] if group else expr
            packets = None if group else rule_packets
            if group and isinstance(item, dict) and 'elem' in item:
                element = item['elem']
                item = element['val']
                statements = [element]
                packets = element.get('counter', {}).get('packets')
            if isinstance(item, dict):
                prefix = item['prefix']
                item = (prefix['addr'], prefix['len'])
            net = ipaddress.ip_network(item)
            label = str(net.network_address) if net.num_addresses == 1 else str(net)
            networks[net] = dict(cidr=label, size=net.num_addresses, packets=packets, allPorts=True)
            note_last(networks[net], statements, now)
            tag = re.fullmatch(r'tp-distributed-([0-9]+)', rule.get('comment', ''))
            if tag and net.version == 4 and net.prefixlen == 24:
                networks[net].update(banReason='distributed', bannedAt=int(tag[1]))
            if source in ("@auto_blocked", "@auto_blocked6"):
                networks[net]["automatic"] = True
    return networks


BAN_REASONS = {'apiConfig', 'restSettings', 'ptzConfig', 'lapi', 'router', 'env', 'adminScan', 'cgi', 'cctv', 'vpn', 'vulnerability', 'vcs', 'wordpress', 'ports'}


def ban_reasons(path):
    try:
        lines = path.read_text().splitlines()
    except OSError:
        return {}
    result = {}
    for line in lines:
        if line.startswith('# tp-ban '):
            fields = line.split()
            if len(fields) == 4 and fields[3] in BAN_REASONS:
                result[fields[2]] = fields[3]
    return result


# nft 1.0.9 emits only the first statement per set element in JSON. With
# "counter; last;" the second is available in numeric text ("last used 12s").
# Only enrich existing rows. Never infer a packet time from the poll time.
SET_HIT = re.compile(r'(?<![\w.:/])([0-9a-fA-F:.]+)\s+counter packets \d+ bytes \d+ last used (\d+)(ms|s)\b')


def set_last_packets(networks, text, now):
    for address, elapsed, unit in SET_HIT.findall(text):
        row = networks.get(ipaddress.ip_network(address))
        if row and row.get('allPorts') and row.get('packets') and 'lastPacket' not in row:
            age = int(elapsed) / (1000 if unit == 'ms' else 1)
            if age < now:
                row['lastPacket'] = int(now - age)


def add_subnets(data, db=None):
    networks = {}
    errors = (OSError, ValueError, KeyError, TypeError, AttributeError, subprocess.SubprocessError)
    try:
        raw = subprocess.check_output(['/usr/sbin/nft', '-j', 'list', 'chain', 'inet',
                                       'tickerping_ssh_deny', 'input'], timeout=5)
        networks = subnet_rules(json.loads(raw)['nftables'])
    except errors:
        data['sshRulesUnavailable'] = True
    try:
        raw = subprocess.check_output(['/usr/sbin/nft', '-j', 'list', 'table', 'inet',
                                       'tickerping_ip_deny'], timeout=5)
        entries = json.loads(raw)['nftables']
        networks.update(full_blocks(entries))
    except errors:
        data['fullRulesUnavailable'] = True
        if data.get('sshRulesUnavailable'):
            data['subnets'] = None
            return
    if not data.get('fullRulesUnavailable') and any(
            'last' in part for item in entries for part in item.get('set', {}).get('stmt', [])):
        try:
            text = subprocess.check_output(['/usr/sbin/nft', '-n', 'list', 'table', 'inet',
                                            'tickerping_ip_deny'], text=True, timeout=5)
            set_last_packets(networks, text, time.time())
        except errors:
            # Missing timestamps must never hide the blocklist or its counters.
            pass
    reasons = ban_reasons(Path('/etc/tickerping/ip-deny.nft'))
    for info in networks.values():
        if info.get('automatic') and info['cidr'] in reasons:
            info['banReason'] = reasons[info['cidr']]
    if db:
        for net, info in networks.items():
            entry, bits = db.get_with_prefix_len(str(net.network_address))
            if entry and bits <= net.prefixlen:
                info['country'] = entry.get('country', {}).get('iso_code', '')
    data['subnets'] = list(networks.values())
    auto = {net.network_address for net, info in networks.items() if info.get('automatic')}
    distributed = {n for n, info in networks.items() if info.get('banReason') == 'distributed'}
    for row in data.get('firewall', {}).get('sources', []) + data['sources']:
        if any(ipaddress.ip_address(row['ip']) in n for n in distributed):
            row.update(automatic=True, banReason='distributed')
        if ipaddress.ip_address(row['ip']) in auto:
            row['automatic'] = True
            raw = str(ipaddress.ip_address(row['ip']))
            if raw in reasons:
                row['banReason'] = reasons[raw]
    for row in data.get('firewall', {}).get('sources', []):
        address = ipaddress.ip_address(row['ip'])
        row['allPorts'] = any(info.get('allPorts') and address in net for net, info in networks.items())
    for row in data['sources']:
        address = ipaddress.ip_address(row['ip'])
        for net, info in networks.items():
            if address in net:
                row['subnet'] = info['cidr']
                if info.get('allPorts'):
                    row['allPorts'] = True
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


def autoban_summary(subnets, web, rules, state=Path('/var/lib/tickerping-ssh/port-times.json')):
    automatic = {row['cidr']: row.get('banReason') for row in subnets if row.get('automatic')}
    known = {ip for ip, reason in automatic.items() if reason == 'ports'}
    # Older rules predate reason tags. Only credit a port ban with journal evidence.
    old = json.loads(state.read_text()) if state.exists() else {}
    times = {ip: ts for ip, ts in old.items() if ip in automatic}
    if known - times.keys() or len(automatic) > web['total'] + len(known | times.keys()):
        try:
            journal = subprocess.check_output([
                'journalctl', '-u', 'tickerping-port-check.service', '--no-pager',
                '-o', 'short-unix', '-g', '^Port scan autoban ', '-n', '5000'
            ], text=True, timeout=5)
            for line in journal.splitlines():
                match = re.search(r'^(\d+)\.\d+ .* Port scan autoban (\S+) distinct:', line)
                if match and match[2] in automatic and automatic[match[2]] in (None, 'ports'):
                    times[match[2]] = max(int(match[1]), times.get(match[2], 0))
        except (OSError, subprocess.SubprocessError):
            pass
    if old != times:
        tmp = state.with_suffix('.tmp')
        tmp.write_text(json.dumps(times))
        tmp.replace(state)
    ports = len(known | times.keys())
    categories = {
        'router': rules.ROUTER, 'admin': rules.ADMIN + rules.EXACT + (rules.PHP, rules.HTML),
        'vcs': rules.VCS, 'config': rules.CONFIG_RULES, 'vulnerability': rules.REASON_RULES['vulnerability'], 'vpn': (rules.SSTP,),
        'cgi': (rules.CGI,), 'cctv': rules.CCTV + (rules.LAPI,),
    }
    groups = [dict(key='ports', ips=ports, last=max(times.values(), default=None))]
    for key, names in categories.items():
        rows = [r for r in web['rows'] if r['rule'] in names]
        groups.append(dict(key=key, ips=sum(r['ips'] for r in rows), rules=rows))
    other = len(automatic) - sum(g['ips'] for g in groups)
    if other < 0:
        raise ValueError('Conflicting automatic ban classifications')
    if other:
        groups.append(dict(key='unknown', ips=other))
    return dict(total=len(automatic), groups=groups, since=web['since'])


def main():
    import maxminddb
    now = int(time.time())
    try:
        db = maxminddb.open_database('/var/lib/tickerping-geo/country.mmdb')
    except (OSError, ValueError):
        db = None

    def country(ip):
        return ((db.get(ip) if db else None) or {}).get('country', {}).get('iso_code', '')

    data = ssh_summary(events(now - 86400), country, now)
    try:
        data['firewall'] = firewall_report(now, country)
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        print('Firewall summary unavailable', type(error).__name__)
    add_subnets(data, db)
    if not data.get('fullRulesUnavailable'):
        try:
            # Python isolated mode excludes the script directory.
            import sys
            sys.path.insert(0, str(Path(__file__).resolve().parent))
            import web_rules
            active = {r['cidr']: r.get('banReason') for r in data['subnets']
                      if r.get('automatic') and r.get('banReason') != 'ports'}
            data['webRules'] = web_rules.report(active, web_rules.tickets(active))
            data['autoban'] = autoban_summary(data['subnets'], data['webRules'], web_rules)
        except (OSError, ValueError, KeyError, TypeError, subprocess.SubprocessError) as error:
            print('Web rule statistics unavailable', type(error).__name__)
    path = Path('/run/tickerping-ssh/report.json')
    tmp = path.with_suffix('.tmp')
    # The dashboard API reads at most 256 KiB. Preserve totals if rows need trimming.
    payload = json.dumps(data, separators=(',', ':'))
    while len(payload) > 262144 and data['sources']:
        data['truncated'] = True
        del data['sources'][-50:]
        payload = json.dumps(data, separators=(',', ':'))
    tmp.write_text(payload, encoding='utf-8')
    os.chmod(tmp, 0o640)
    tmp.replace(path)


if __name__ == '__main__':
    main()
