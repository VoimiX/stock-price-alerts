"""Read-only HTTP rule attribution. Never issue or retract firewall decisions."""
import ipaddress
import json
import os
import posixpath
import re
import subprocess
from collections import Counter
from datetime import datetime
from pathlib import Path
from urllib.parse import unquote

LOG = Path('/var/log/tickerping-https/access.log')
STATE = Path('/var/lib/tickerping-ssh/web-rules.json')
ADMIN = ('/phpmyadmin', '/actuator', '/hudson', '/jenkins', '/manager/html',
         '/manager/status', '/manager/text', '/manager/jmxproxy')
EXACT = ('/static/admin/javascript/hetong.js', '/cgi-bin/home.tcl', '/version',
         '/api', '/sitecore/login', '/openapi.json', '/weblogin.cgi')
ROUTER = ('/boaform/', '/cgi-bin/luci', '/goform/set_prohibiting')
POST = ('POST /GponForm/diag_Form', 'POST /goform/set_prohibiting')
VCS = ('/.git/config', '/.git/HEAD', '/.git/index', '/.svn/', '/.hg/')
RULES = ROUTER + ADMIN + EXACT + POST + VCS + ('.env', '/wp-config.php')


def classify(kind, path):
    # nginx uses normalized URI for routing, but the VCS/WordPress jail
    # additionally tests the raw logged path.
    raw = path.lower()
    if kind == 'env':
        return '.env'
    if kind == 'vulnerability':
        return next((rule for rule in POST if rule[5:].lower() == raw), None)
    if kind == 'wordpress' and re.search(r'/wp-config\.php/?$', raw):
        return '/wp-config.php'
    if kind == 'vcs':
        for rule in VCS:
            if (rule.endswith('/') and rule in raw + '/' or
                    not rule.endswith('/') and re.search(re.escape(rule.lower()) + '/?$', raw)):
                return rule
    uri = posixpath.normpath('/' + unquote(raw).lower().lstrip('/'))
    if kind == 'router':
        if '/boaform/' in uri + '/':
            return ROUTER[0]
        if (uri + '/').startswith('/cgi-bin/luci/'):
            return ROUTER[1]
        if uri == ROUTER[2]:
            return uri
    if kind == 'adminScan':
        if uri in EXACT:
            return uri
        return next((rule for rule in ADMIN if (uri + '/').startswith(rule + '/')), None)
    return None


def tickets():
    raw = subprocess.check_output(['fail2ban-client', 'get', 'tickerping-web', 'banip',
                                   '--with-time'], timeout=5, text=True)
    result = {}
    for line in raw.splitlines():
        if line.strip():
            address, date, clock, *_ = line.split()
            result[str(ipaddress.ip_address(address))] = int(datetime.fromisoformat(date + ' ' + clock).timestamp())
    return result


def report(active, starts, log=LOG, state=STATE):
    # Persist only counters, file positions and a single attribution per banned IP.
    saved = json.loads(state.read_text()) if state.exists() else {}
    hits = Counter(saved.get('hits', {}))
    last = saved.get('last', {})
    owners = {ip: row for ip, row in saved.get('owners', {}).items()
              if ip in active and starts.get(ip, row[0]) == row[0]}
    pending = {ip: ts for ip, ts in starts.items() if ip in active and ip not in owners}
    offsets, candidates = {}, {}
    since = saved.get('since')
    for index in reversed(range(5)):
        path = log if not index else log.with_name(log.name + '.' + str(index))
        if index and not path.exists():
            continue
        with path.open('rb') as stream:
            stat = os.fstat(stream.fileno())
            key = str(stat.st_ino) + ':' + stream.read(32).split(b' ', 1)[0].hex()
            cursor = saved.get('offsets', {}).get(key, 0)
            if cursor > stat.st_size:
                cursor = 0
            # A request can be logged one collection before the actual ban.
            stream.seek(0 if pending else cursor)
            while stream.tell() < stat.st_size:
                start = stream.tell()
                line = stream.readline()
                if not line.endswith(b'\n'):
                    stream.seek(start)
                    break
                f = line.decode('utf-8', 'replace').split(None, 12)
                if len(f) < 12 or f[5] not in ('v2', 'v2http'):
                    continue
                try:
                    ts = int(float(f[0]))
                    ip = str(ipaddress.ip_address(f[1]))
                except (ValueError, OverflowError):
                    continue
                kind, path = f[4], f[11]
                rule = classify(kind, path)
                # Backfill visible paths from log versions predating their nginx labels.
                historical = None
                if kind in ('other', 'tools'):
                    historical = classify('adminScan', path) or classify('router', path)
                matched = rule or historical
                if matched and start >= cursor:
                    hits[matched] += 1
                    last[matched] = max(last.get(matched, 0), ts)
                    since = min(since or ts, ts)
                if ip not in pending:
                    continue
                age = pending[ip] - ts
                if rule and -1 <= age <= 60:
                    match = (0, abs(age), ts, rule)
                elif historical in (*ADMIN, '/cgi-bin/luci') and 0 <= age <= 21600:
                    # Historical six-hour replay predates the exact-path rules.
                    match = (1, age, ts, historical)
                else:
                    continue
                if ip not in candidates or match < candidates[ip]:
                    candidates[ip] = match
            offsets[key] = stream.tell()
    for ip, (replay, _, ts, rule) in candidates.items():
        owners[ip] = [pending[ip], rule, replay]
    tmp = state.with_suffix('.tmp')
    tmp.write_text(json.dumps(dict(hits=hits, last=last, offsets=offsets, owners=owners, since=since)))
    os.replace(tmp, state)
    counts = Counter(row[1] for row in owners.values())
    unknown = len(pending) - len(candidates)
    return dict(since=since, total=len(owners) + unknown, unknown=unknown,
                restored=sum(row[2] for row in owners.values()),
                rows=[dict(rule=rule, hits=hits[rule], ips=counts[rule], last=last.get(rule))
                      for rule in RULES])
