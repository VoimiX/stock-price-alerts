"""Restore TickerPing host protection on a prepared Ubuntu server."""
import argparse
import ipaddress
import json
import os
from pathlib import Path
import re
import subprocess
import tempfile
import time

BASE = Path(__file__).resolve().parent
ETC = Path('/etc/tickerping')
SITE = Path('/etc/nginx/sites-enabled/tickerping')
LOG = Path('/var/log/tickerping-https')
SETS = {'blocked': 4, 'blocked6': 6, 'auto_blocked': 4, 'auto_blocked6': 6}
FAIL = {
    'tickerping-history.local': 'fail2ban.d',
    'tickerping-web.conf': 'filter.d',
    'tickerping-permanent.conf': 'action.d',
    'tickerping-web.local': 'jail.d',
    'tickerping-ssh.local': 'jail.d',
    'tickerping-ssh-slow.local': 'jail.d',
}


def run(*cmd):
    subprocess.run(cmd, check=True)


def render(data, trusted):
    if set(data) != set(SETS) | {'all_ports', 'ssh_only'}:
        raise ValueError('Unexpected blocklist keys')
    if not trusted:
        raise ValueError('Empty management allowlist')

    def validate(raw):
        net = ipaddress.ip_network(raw)
        if any(net.version == t.version and net.overlaps(t) for t in trusted):
            raise ValueError('Blocklist overlaps a protected address')
        return net

    lines = ['table inet tickerping_ip_deny {']
    for name, version in SETS.items():
        lines.append(f'    set {name} {{')
        lines.append(f'        type ipv{version}_addr')
        lines.extend(['        counter', '        last'])
        addresses = []
        for raw in data[name]:
            ip = ipaddress.ip_address(raw)
            if validate(raw).version != version:
                raise ValueError('Address family mismatch')
            addresses.append(str(ip))
        if addresses:
            lines.append('        elements = { ' + ', '.join(addresses) + ' }')
        lines.append('    }')
    lines += ['    chain inbound {', '        type filter hook prerouting priority -310; policy accept;']
    for name, version in SETS.items():
        family = 'ip' if version == 4 else 'ip6'
        lines.append(f'        {family} saddr @{name} counter drop')
    ssh = ['table inet tickerping_ssh_deny {', '    chain input {',
           '        type filter hook input priority -5; policy accept;']
    for key, target, suffix in [('all_ports', lines, ''), ('ssh_only', ssh, ' tcp dport 22')]:
        for raw in data[key]:
            net = validate(raw)
            family = 'ip' if net.version == 4 else 'ip6'
            addr = net.network_address if net.num_addresses == 1 else net
            target.append(f'        {family} saddr {addr}{suffix} counter last drop')
    return {name: '\n'.join(body + ['    }', '}', ''])
            for name, body in [('ip-deny.nft', lines), ('ssh-deny.nft', ssh)]}


def plan(interface, trusted, config=ETC):
    if not re.fullmatch(r'[A-Za-z0-9][A-Za-z0-9_.-]{0,14}', interface):
        raise ValueError('Invalid interface')
    data = json.loads((BASE / 'blocklists/permanent.json').read_text())
    files = {}
    for name, body in render(data, trusted).items():
        path = config / name
        if not path.exists():
            files[path] = body
    for name in ['port-watch.nft', 'input.nft', 'https.logrotate']:
        files[config / name] = (BASE / name).read_text().replace('ens3', interface)
    for name in ['web_autoban', 'web_bans', 'port_watch', 'ssh_report', 'web_rules', 'firewall_log', 'nginx_reasons']:
        files[Path('/usr/local/lib/tickerping') / (name + '.py')] = (BASE / (name + '.py')).read_text()
    for path in BASE.glob('tickerping-*'):
        if path.suffix in ('.service', '.timer', '.socket') and not path.name.startswith('tickerping-traffic'):
            files[Path('/etc/systemd/system') / path.name] = path.read_text()
    for name, folder in FAIL.items():
        files[Path('/etc/fail2ban') / folder / name] = (BASE / name).read_text()
    files[Path('/etc/nginx/tickerping-audit.js')] = (BASE / 'tickerping-audit.js').read_text()
    files[SITE.parent.parent / 'sites-available/tickerping'] = (BASE / 'nginx.conf.example').read_text()
    return files


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--interface', required=True)
    parser.add_argument('--apply', action='store_true')
    args = parser.parse_args()
    trusted = [ipaddress.ip_network(v) for line in (ETC / 'ban-protected.txt').read_text().splitlines()
               if (v := line.partition('#')[0].strip())]
    connection = os.environ.get('SSH_CONNECTION')
    if connection:
        peer, _, _, port = connection.split()
        if port != '22' or not any(ipaddress.ip_address(peer) in t for t in trusted):
            raise SystemExit('Check SSH port and management allowlist')
    files = plan(args.interface, trusted)
    run('ip', 'link', 'show', 'dev', args.interface)
    run('id', 'tickerping')
    for path in ['/var/lib/tickerping-geo/country.mmdb', '/etc/letsencrypt/live/tickerping-ip/fullchain.pem',
                 '/etc/letsencrypt/live/tickerping-ip/privkey.pem']:
        if not Path(path).is_file():
            raise SystemExit('Missing ' + path)
    with tempfile.TemporaryDirectory() as tmp:
        rules = Path(tmp) / 'rules.nft'
        names = ['input.nft', 'ip-deny.nft', 'ssh-deny.nft', 'port-watch.nft']
        rules.write_text('\n'.join(files[p] if p in files else p.read_text() for p in (ETC / n for n in names)))
        run('unshare', '-n', 'nft', '-f', str(rules))
    if not args.apply:
        print('Preflight passed. No changes applied.')
        return
    if (SITE.parent / 'default').exists():
        raise SystemExit('Disable the default nginx site first')
    for path, body in files.items():
        if path.is_symlink() or (path.exists() and path.read_text() != body):
            raise SystemExit(f'Review existing configuration first: {path}')
    if (SITE.exists() or SITE.is_symlink()) and SITE.resolve() != SITE.parent.parent / 'sites-available/tickerping':
        raise SystemExit('Unexpected nginx site')
    for path, body in files.items():
        if not path.exists():
            path.parent.mkdir(parents=True, exist_ok=True)
            with path.open('x') as out:
                out.write(body)
            path.chmod(0o600 if path.parent == ETC else 0o644)
    if not SITE.exists():
        SITE.symlink_to(SITE.parent.parent / 'sites-available/tickerping')
    run('install', '-d', '-m', '0751', '-g', 'tickerping', str(LOG))
    for name, body in [('access.log', ''), ('started', str(int(time.time())) + '\n')]:
        path = LOG / name
        if not path.exists():
            with path.open('x') as out:
                out.write(body)
            run('chown', 'www-data:tickerping' if name == 'access.log' else 'root:tickerping', str(path))
            path.chmod(0o640)
    run('nginx', '-t')
    run('fail2ban-client', '-t')
    run('systemctl', 'daemon-reload')
    run('systemctl', 'enable', '--now', 'tickerping-reasons.socket', 'tickerping-web-bans.socket')
    run('systemctl', 'enable', '--now', 'nginx', 'fail2ban')
    run('systemctl', 'reload', 'nginx')
    run('fail2ban-client', 'reload')
    for name in ['ip-deny.service', 'ssh-deny.service', 'input.service', 'firewall.service',
                 'port-watch.service', 'port-check.timer', 'https-rotate.timer', 'ssh.timer']:
        run('systemctl', 'enable', '--now', 'tickerping-' + name)
    run('systemctl', 'start', 'tickerping-port-check.service', 'tickerping-ssh.service')


if __name__ == '__main__':
    main()
