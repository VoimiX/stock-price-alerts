"""Publish aggregate counters only. No raw messages or account names."""
import ipaddress
import json
import os
import re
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
    path = Path('/run/tickerping-ssh/report.json')
    tmp = path.with_suffix('.tmp')
    tmp.write_text(json.dumps(data), encoding='utf-8')
    os.chmod(tmp, 0o640)
    tmp.replace(path)


if __name__ == '__main__':
    main()
