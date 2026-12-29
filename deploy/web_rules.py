"""Read-only HTTP rule attribution. Never issue or retract firewall decisions."""
import base64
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
PTZ = '/LAPI/V1.0/PTZ/CustomProtocal/Configuration'
LAPI = '/LAPI/'
ENDPOINTS = {'apiConfig': '/api/config', 'restSettings': '/rest/settings'}
LAPI_TAGS = ('lapi', 'ptzConfig')
CONFIG_RULES = ('.env', '/wp-config.php', ENDPOINTS['apiConfig'], ENDPOINTS['restSettings'])
SSTP = 'SSTP_DUPLEX_POST /sra_{BA195980-CD49-458b-9E23-C84EE0ADCD75}/'
SHELL = '/shell'
TBK_DVR = '/device.rsp (opt, cmd, mdb, mdc)'
SAP_UPLOADER = '/developmentserver/metadatauploader'
CGI = '/cgi-bin/'
CCTV = ('/wmf/base/images/wisenet_logo_0.png', '/wmf/base/images/wisenet_icon.ico', '/image/loginlogo-dh.jpg')
PHP = '*.php'
HTML = '*.html'
NEMESIIS = 'NemesIIS (CVE-2026-142748)'
NEMESIIS_PATH = re.compile(r'^/(?:[^?]*nemesiis-rce[^?]*system\.environment\.machinename|(?=[^?]*wscript\.shell)(?=[^?]*x-cmd)[^?]*/windows/winsxs/[^/?]*aspnet_webadmin[^/?]*/default\.aspx(?:/|[?]|$))', re.I)
RULES = (SSTP, CGI, PHP, HTML, NEMESIIS, SHELL, SAP_UPLOADER, TBK_DVR) + CCTV + ROUTER + ADMIN + EXACT + POST + VCS + CONFIG_RULES + (LAPI,)


# These are the route tags persisted by the ban writer, not dashboard group names.
REASON_RULES = {
    **{tag: (LAPI,) for tag in LAPI_TAGS},
    **{tag: (path,) for tag, path in ENDPOINTS.items()},
    'env': ('.env',), 'wordpress': ('/wp-config.php',), 'vcs': VCS,
    'router': ROUTER, 'adminScan': ADMIN + EXACT + (PHP, HTML),
    'vulnerability': POST + (NEMESIIS, SHELL, SAP_UPLOADER, TBK_DVR), 'vpn': (SSTP,), 'cgi': (CGI,), 'cctv': CCTV,
}


def classify(kind, path, method=''):
    if kind == 'vpn':
        return SSTP if f'{method} {path}' == SSTP else None
    # nginx uses normalized URI for routing, but the VCS/WordPress jail
    # additionally tests the raw logged path.
    raw = path.partition('?')[0].lower()
    if kind in LAPI_TAGS:
        return LAPI if raw == '/lapi' or raw.startswith('/lapi/') else None
    if kind in ENDPOINTS:
        return ENDPOINTS[kind] if raw.removesuffix('/') == ENDPOINTS[kind].lower() else None
    if kind == 'cctv':
        asset = raw.removesuffix('/')
        return asset if asset in CCTV else None
    if kind == 'env':
        return '.env'
    if kind == 'vulnerability':
        if raw.removesuffix('/') == '/device.rsp':
            return TBK_DVR
        if raw.removesuffix('/') == SAP_UPLOADER:
            return SAP_UPLOADER
        if raw in (SHELL, SHELL + '/'):
            return SHELL
        if NEMESIIS_PATH.match(path):
            return NEMESIIS
        return next((rule for rule in POST if rule[5:].lower() == raw), None)
    if kind == 'wordpress' and re.search(r'/wp-config\.php/?$', raw):
        return '/wp-config.php'
    if kind == 'vcs':
        for rule in VCS:
            if (rule.endswith('/') and rule in raw + '/' or
                    not rule.endswith('/') and re.search(re.escape(rule.lower()) + '/?$', raw)):
                return rule
    uri = posixpath.normpath('/' + unquote(raw).lower().lstrip('/'))
    if kind == 'cgi':
        return CGI if CGI in uri + '/' else None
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
        for rule in ADMIN:
            if (uri + '/').startswith(rule + '/'):
                return rule
        return next((rule for rule in (PHP, HTML) if uri.endswith(rule[1:])), None)
    return None


def tbk_query(field):
    if field.startswith(('q1:', 'q1s:')):
        try:
            preview = base64.b64decode(field.partition(':')[2], validate=True).decode()
        except ValueError:
            return False
        names = [pair.partition('=')[0] for pair in preview.splitlines() if '=' in pair]
    else:
        names = field.split(',')
    return {'opt', 'cmd', 'mdb', 'mdc'} <= {name.lower() for name in names}


def tickets(active=None, config=Path('/etc/tickerping/ip-deny.nft')):
    raw = subprocess.check_output(['fail2ban-client', 'get', 'tickerping-web', 'banip',
                                   '--with-time'], timeout=5, text=True)
    result = {}
    for line in raw.splitlines():
        if line.strip():
            address, date, clock, *_ = line.split()
            result[str(ipaddress.ip_address(address))] = int(datetime.fromisoformat(date + ' ' + clock).timestamp())
    # Replayed matches have a persistent firewall timestamp but no live jail ticket.
    if active and any(tag in ENDPOINTS or tag in LAPI_TAGS for tag in active.values()):
        for ip, ts in re.findall(r'^# tp-(?:time|blocked-at) (\S+) (\d+)$', config.read_text(), re.M):
            if active.get(ip) in ENDPOINTS or active.get(ip) in LAPI_TAGS:
                result.setdefault(ip, int(ts))
    return result


def report(active, starts, log=LOG, state=STATE):
    # Persist only counters, file positions and a single attribution per banned IP.
    saved = json.loads(state.read_text()) if state.exists() else {}
    hits = Counter(saved.get('hits', {}))
    last = saved.get('last', {})
    # Merge the old exact PTZ rule into its parent without double-counting it.
    if PTZ in hits:
        hits[LAPI] += hits.pop(PTZ)
        last[LAPI] = max(last.get(LAPI, 0), last.pop(PTZ, 0))
    # A previous collector passed just the set of addresses. Untagged bans
    # keep their historical attribution when no original ticket is available.
    if not isinstance(active, dict):
        active = dict.fromkeys(active)
    owners = {ip: row for ip, row in saved.get('owners', {}).items()
              if ip in active and starts.get(ip, row[0]) == row[0]}
    pending = {ip: ts for ip, ts in starts.items() if ip in active and ip not in owners}
    for ip, row in list(owners.items()):
        if row[1] == PTZ:
            row[1] = LAPI
        allowed = REASON_RULES.get(active[ip])
        if allowed and row[1] not in allowed:
            # Even if the ticket expired, never keep a conflicting attribution.
            del owners[ip]
            pending[ip] = row[0]
        elif not saved.get('preciseOwners') and ip in starts and not row[2]:
            # One-time recheck of ties within a category, without replaying hits.
            pending[ip] = row[0]
    offsets, candidates = {}, {}
    since = saved.get('since')
    # Scan retained logs once for this new rule without replaying prior counters or issuing bans.
    backfill = not saved.get('nemesiisShellIndexed')
    shell_backfill = not saved.get('shellIndexed')
    sap_backfill = not saved.get('sapUploaderIndexed')
    cctv_backfill = not saved.get('cctvIndexed')
    tbk_backfill = not saved.get('tbkIndexed')
    endpoints_backfill = not saved.get('endpointsIndexed')
    lapi_backfill = not saved.get('lapiIndexed')
    previous_index = saved.get('nemesiisIndexed')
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
            stream.seek(0 if pending or backfill or shell_backfill or sap_backfill or cctv_backfill or tbk_backfill or endpoints_backfill or lapi_backfill else cursor)
            while stream.tell() < stat.st_size:
                start = stream.tell()
                line = stream.readline()
                if not line.endswith(b'\n'):
                    stream.seek(start)
                    break
                f = line.decode('utf-8', 'replace').split(None, 13)
                if len(f) < 12 or f[5] not in ('v2', 'v2http'):
                    continue
                try:
                    logged_at = float(f[0])
                    ts = int(logged_at)
                    ip = str(ipaddress.ip_address(f[1]))
                except (ValueError, OverflowError):
                    continue
                kind, path = f[4], f[11]
                rule = classify(kind, path, f[10])
                # Backfill visible paths from log versions predating their nginx labels.
                historical = None
                if kind in ('other', 'tools'):
                    historical = classify('adminScan', path) or classify('router', path)
                if kind == 'other' and NEMESIIS_PATH.match(path):
                    historical = NEMESIIS
                if kind == 'other' and path.lower() in (SHELL, SHELL + '/'):
                    historical = SHELL
                if kind == 'other' and path.partition('?')[0].lower().removesuffix('/') == SAP_UPLOADER:
                    historical = SAP_UPLOADER
                if kind == 'other' and not historical:
                    historical = classify('cctv', path)
                if (kind == 'other' and path.partition('?')[0].lower().removesuffix('/') == '/device.rsp'
                        and len(f) > 12 and tbk_query(f[12])):
                    historical = TBK_DVR
                if kind == 'other' and not historical:
                    raw = path.partition('?')[0].lower().removesuffix('/')
                    historical = classify('lapi', path) or next((p for p in ENDPOINTS.values() if p.lower() == raw), None)
                matched = rule or historical
                replay = backfill and matched == NEMESIIS and (
                    not previous_index or not re.match(r'^/[^?]*nemesiis-rce[^?]*system\.environment\.machinename', path, re.I))
                if lapi_backfill and matched == LAPI:
                    replay = not saved.get('endpointsIndexed') or path.partition('?')[0].lower().removesuffix('/') != PTZ.lower()
                if matched and (start >= cursor or replay or (shell_backfill and matched == SHELL)
                                or (sap_backfill and matched == SAP_UPLOADER)
                                or (cctv_backfill and matched in CCTV)
                                or (endpoints_backfill and matched in ENDPOINTS.values())
                                or (tbk_backfill and matched == TBK_DVR)):
                    hits[matched] += 1
                    last[matched] = max(last.get(matched, 0), ts)
                    since = min(since or ts, ts)
                if ip not in pending:
                    continue
                age = pending[ip] - ts
                allowed = REASON_RULES.get(active[ip])
                if rule and -1 <= age <= 60:
                    if allowed and rule not in allowed:
                        continue
                    # Tickets have second precision. Within the matching second,
                    # prefer the earliest nginx timestamp, then the first log line.
                    rank = (0, abs(age), logged_at)
                elif historical in (*ADMIN, '/cgi-bin/luci') and 0 <= age <= 21600:
                    # Historical six-hour replay predates the exact-path rules.
                    if ip in owners or (allowed and historical not in allowed):
                        continue
                    rank = (1, age, -logged_at)
                else:
                    continue
                if ip not in candidates or rank < candidates[ip][0]:
                    candidates[ip] = (rank, matched)
            offsets[key] = stream.tell()
    for ip, ts in pending.items():
        if ip in candidates:
            rank, rule = candidates[ip]
            owners[ip] = [ts, rule, rank[0]]
        elif ip not in owners:
            # A single-rule tag is conclusive even after access log rotation.
            allowed = REASON_RULES.get(active[ip], ())
            if len(allowed) == 1:
                owners[ip] = [ts, allowed[0], 0]
    tmp = state.with_suffix('.tmp')
    tmp.write_text(json.dumps(dict(hits=hits, last=last, offsets=offsets, owners=owners, since=since, nemesiisIndexed=True,
                                   nemesiisShellIndexed=True, shellIndexed=True, preciseOwners=True,
                                   sapUploaderIndexed=True, cctvIndexed=True, tbkIndexed=True, endpointsIndexed=True, lapiIndexed=True)))
    os.replace(tmp, state)
    counts = Counter(row[1] for row in owners.values())
    unknown = len(pending.keys() - owners.keys())
    return dict(since=since, total=len(owners) + unknown, unknown=unknown,
                restored=sum(row[2] for row in owners.values()),
                rows=[dict(rule=rule, hits=hits[rule], ips=counts[rule], last=last.get(rule))
                      for rule in RULES])
