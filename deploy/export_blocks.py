"""Write a reviewed permanent ban snapshot to stdout. Requires root on the VDS."""
import ipaddress
import json
import subprocess

from install import SETS


def snapshot(entries):
    data = {key: [] for key in [*SETS, 'all_ports', 'ssh_only']}
    for item in entries:
        if 'set' in item:
            group = item['set']
            addresses = (a['elem']['val'] if isinstance(a, dict) else a for a in group.get('elem', []))
            data[group['name']] = sorted(str(ipaddress.ip_address(a)) for a in addresses)
        if 'rule' not in item:
            continue
        rule = item['rule']
        if not any('drop' in expr for expr in rule['expr']):
            raise ValueError('Unexpected verdict')
        for expr in rule['expr']:
            match = expr.get('match', {})
            if match.get('left', {}).get('payload', {}).get('field') != 'saddr':
                continue
            source = match['right']
            if isinstance(source, str) and source.startswith('@'):
                continue
            if isinstance(source, dict):
                source = (source['prefix']['addr'], source['prefix']['len'])
            net = ipaddress.ip_network(source)
            key = 'ssh_only' if rule['table'] == 'tickerping_ssh_deny' else 'all_ports'
            data[key].append(str(net) if net.num_addresses > 1 else str(net.network_address))
    return data


def read(*cmd):
    return json.loads(subprocess.check_output(cmd))['nftables']


if __name__ == '__main__':
    args = ['nft', '-jn', 'list', 'table', 'inet']
    live = snapshot(read(*args, 'tickerping_ip_deny') + read(*args, 'tickerping_ssh_deny'))
    saved = snapshot(read('unshare', '-n', 'sh', '-ec',
                          'nft -f /etc/tickerping/ip-deny.nft; nft -f /etc/tickerping/ssh-deny.nft; '
                          'nft -jn list ruleset'))
    if any(sorted(live[key]) != sorted(saved[key]) for key in live):
        raise SystemExit('Live and persistent bans differ. Review before publishing.')
    print(json.dumps(saved, indent=4))
