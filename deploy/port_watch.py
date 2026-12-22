"""Check live nftables port pairs. Each pair expires 24h after its last hit."""
import ipaddress
import json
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


if __name__ == '__main__':
    data = subprocess.check_output(['/usr/sbin/nft', '-j', '-n', 'list', 'table',
                                    'inet', 'tickerping_port_watch'], timeout=10)
    enforce(candidates(json.loads(data)['nftables']))
