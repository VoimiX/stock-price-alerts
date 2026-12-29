"""Hourly Moscow traffic history. Only counters and country codes leave the collector."""
import gzip
import json
import os
import re
import subprocess
import sys
import time
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from zoneinfo import ZoneInfo

HOUR = 3600
PROBES = {'apiConfig', 'restSettings', 'ptzConfig', 'lapi', 'env', 'vcs', 'wordpress', 'tools', 'system', 'router', 'adminScan', 'cgi', 'cctv', 'vpn', 'vulnerability'}
SSH = re.compile(r'^(Accepted|Failed) \S+ for .*? from \S+ port \d+')
BAN = re.compile(r'^(.{19}).*\[(sshd|sshd-slow|tickerping-web)\] Ban \S+')
STAMP = Path('/var/lib/tickerping-traffic/last')


def lines(path, start):
    for file in sorted(path.parent.glob(path.name + '*')):
        if file.stat().st_mtime < start:
            continue
        with (gzip.open if file.suffix == '.gz' else open)(file, 'rt', errors='replace') as stream:
            yield from stream


def parse_web(row, fields):
    ip, country, code, kind = fields[1:5]
    if ip in ('127.0.0.1', '::1'):
        return
    http = fields[5:6] == ['v2http']
    row['http' if http else 'https'] += 1
    row['country_' + (country if re.fullmatch('[A-Z]{2}', country) else 'XX')] += 1
    if code.startswith('5'):
        row['errors'] += 1
    elif (http or code in ('400', '403', '429') or kind in PROBES
          or (code == '401' and len(fields) > 5)):
        row['suspicious'] += 1


def add_sample(rows, end, seconds, rx, tx):
    # Split the measured interval at hour boundaries. sadf reports KiB/s.
    start = end - seconds
    while start < end:
        hour = start // HOUR * HOUR
        stop = min(end, hour + HOUR)
        if hour in rows:
            for name, rate in [('rx', rx), ('tx', tx)]:
                rows[hour][name] += round(rate * 1024 * (stop - start))
            rows[hour]['sampleSeconds'] += stop - start
        start = stop


def network(rows, start, now):
    interface = os.environ.get('TRAFFIC_INTERFACE', 'ens3')
    for file in sorted(Path('/var/log/sysstat').glob('sa[0-9][0-9]')):
        if file.stat().st_mtime < start:
            continue
        data = subprocess.check_output(['sadf', '-d', str(file), '--', '-n', 'DEV'], text=True)
        for line in data.splitlines():
            a = line.split(';')
            if len(a) < 8 or a[3] != interface:
                continue
            end = int(datetime.strptime(a[2], '%Y-%m-%d %H:%M:%S UTC').replace(tzinfo=timezone.utc).timestamp())
            if start < end <= now:
                add_sample(rows, end, int(a[1]), float(a[6]), float(a[7]))


def meter_delta(previous, current, hours):
    if not previous or previous['boot'] != current['boot']:
        return
    start, end = previous['at'], current['at']
    seconds = end - start
    if not 0 < seconds <= 900:
        return
    arrived, passed, opened = (current[k] - previous[k] for k in ('arrived', 'passed', 'connections'))
    if min(arrived - passed, passed, opened) < 0:
        return
    totals = dict(fwPassed=passed, fwDropped=arrived - passed, fwNew=opened, fwSeconds=seconds)
    # Difference of rounded cumulative shares preserves integer totals at midnight.
    cursor = start
    while cursor < end:
        hour = cursor // HOUR * HOUR
        stop = min(end, hour + HOUR)
        row = hours.setdefault(str(hour), {})
        for key, total in totals.items():
            left = round(total * (cursor - start) / seconds)
            right = round(total * (stop - start) / seconds)
            row[key] = row.get(key, 0) + right - left
        cursor = stop


def firewall(rows, now):
    state = STAMP.with_name('meter.json')
    saved = json.loads(state.read_text()) if state.exists() else {}
    output = subprocess.check_output(
        ['/usr/sbin/nft', '-j', 'list', 'table', 'inet', 'tickerping_meter'],
        text=True, timeout=5)
    counters = {r['counter']['name']: r['counter'] for r in json.loads(output)['nftables']
                if 'counter' in r}
    sample = dict(at=now, boot=Path('/proc/sys/kernel/random/boot_id').read_text().strip(),
                  arrived=counters['arrived']['bytes'], passed=counters['passed']['bytes'],
                  connections=counters['connections']['packets'])
    hours = saved.get('hours', {})
    meter_delta(saved.get('sample'), sample, hours)
    # Keep unsaved hours across DB failures. Replay absolute hourly values via save().
    hours = {h: v for h, v in hours.items() if int(h) in rows}
    tmp = state.with_suffix('.tmp')
    tmp.write_text(json.dumps(dict(sample=sample, hours=hours)))
    tmp.replace(state)
    for h, values in hours.items():
        rows[int(h)].update(values)


def collect(start, now):
    rows = {h: Counter() for h in range(start, now + 1, HOUR)}

    def bucket(ts):
        return rows.get(int(ts) // HOUR * HOUR) if ts <= now else None

    def coverage(first, *keys):
        for h, row in rows.items():
            if h + HOUR > first:
                for key in keys:
                    row.setdefault(key, 0)

    try:
        firewall(rows, now)
    except (OSError, ValueError, KeyError, subprocess.SubprocessError) as error:
        print('Firewall counters unavailable:', error, file=sys.stderr)
    network(rows, start, now)
    web = Path('/var/log/tickerping-https/access.log')
    since = int(web.with_name('started').read_text())
    coverage(since, 'https', 'suspicious', 'errors')
    first_http = now + HOUR
    for line in lines(web, start):
        a = line.split(maxsplit=6)
        if len(a) < 5:
            continue
        ts = float(a[0])
        if a[5:6] == ['v2http']:
            first_http = min(first_http, ts)
        row = bucket(ts)
        if row is not None:
            parse_web(row, a)
    coverage(first_http, 'http')
    if start < since + 86400:
        for line in lines(Path('/var/log/nginx/access.log'), start):
            a = line.split(maxsplit=5)
            if len(a) < 5 or a[0] in ('127.0.0.1', '::1'):
                continue
            ts = datetime.strptime(a[3][1:] + ' ' + a[4][:-1], '%d/%b/%Y:%H:%M:%S %z').timestamp()
            row = bucket(ts)
            if row is not None and ts < first_http:
                row['legacy'] += 1

    first = now + HOUR
    for line in lines(Path('/var/log/tickerping-firewall/drops.log'), start):
        a = line.split()
        if len(a) != 4 or not a[0].isdigit():
            continue
        ts = int(a[0])
        first = min(first, ts)
        row = bucket(ts)
        if row is not None:
            row['drops'] += 1
    coverage(first, 'drops')

    first = now + HOUR
    cmd = ['journalctl', '-q', '--since', '@' + str(start), '-o', 'short-unix',
           '--no-pager', '_COMM=sshd', '+', '_COMM=sshd-session']
    with subprocess.Popen(cmd, stdout=subprocess.PIPE, text=True, errors='replace') as proc:
        for line in proc.stdout:
            ts, _, text = line.partition(' ')
            if not ts.split('.')[0].isdigit():
                continue
            ts = float(ts)
            first = min(first, ts)
            match = SSH.match(text.partition(': ')[2])
            row = bucket(ts)
            if row is not None and match:
                row['failed' if match[1] == 'Failed' else 'accepted'] += 1
        if proc.wait():
            raise RuntimeError('SSH journal unavailable')
    coverage(start if STAMP.exists() else first, 'failed', 'accepted')

    first = now + HOUR
    zone = ZoneInfo('Europe/Moscow')
    for line in lines(Path('/var/log/fail2ban.log'), start):
        if not re.match(r'^\d{4}-\d\d-\d\d ', line):
            continue
        ts = datetime.fromisoformat(line[:19]).replace(tzinfo=zone).timestamp()
        first = min(first, ts)
        match = BAN.match(line)
        row = bucket(ts)
        if row is not None and match:
            row['webBans' if match[2] == 'tickerping-web' else 'sshBans'] += 1
    coverage(first, 'sshBans', 'webBans')
    return rows


def save(conn, rows, now):
    # Counters are recalculated from logs. A retry or rotation must never double or reduce them.
    with conn.cursor() as q:
        q.execute("SET LOCAL statement_timeout = '10s'")
        q.execute("""INSERT INTO tp.network_hourly AS old (ts, metrics, sampled_at)
            SELECT key::bigint, value, %s FROM jsonb_each(%s::jsonb)
            ON CONFLICT (ts) DO UPDATE SET sampled_at = excluded.sampled_at,
            metrics = (SELECT jsonb_object_agg(k, greatest(old.metrics->k, excluded.metrics->k))
                       FROM jsonb_object_keys(old.metrics || excluded.metrics) AS keys(k))
            WHERE old.sampled_at <= excluded.sampled_at""",
                  (now, json.dumps({h: r for h, r in rows.items() if r})))
        q.execute('DELETE FROM tp.network_hourly WHERE ts < %s', (now - 35 * 86400,))


if __name__ == '__main__':
    import pwd
    import psycopg2
    now = int(time.time())
    backfill = not STAMP.exists() or not STAMP.read_text().isdigit() or '--backfill' in sys.argv
    last = now - 30 * 86400 if backfill else int(STAMP.read_text())
    start = max(now - 30 * 86400, min(last, now) - 2 * HOUR) // HOUR * HOUR
    data = collect(start, now)
    user = pwd.getpwnam('tickerping')
    marker = STAMP.open('a+')
    os.setgroups([])
    os.setgid(user.pw_gid)
    os.setuid(user.pw_uid)
    with psycopg2.connect(dbname='tickerping', connect_timeout=5) as conn:
        save(conn, data, now)
    with marker:
        marker.truncate(0)
        marker.write(str(now))
    print('Network hours processed:', sum(bool(r) for r in data.values()))
