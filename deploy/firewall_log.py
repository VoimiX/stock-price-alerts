"""Keep only normalized NFLOG metadata, never raw packets or tcpdump output."""
import ipaddress
import logging
from logging.handlers import RotatingFileHandler
import re
import subprocess
import time

PACKET = re.compile(r'^IP6? ([0-9a-fA-F:.]+)\.\d+ > [0-9a-fA-F:.]+\.(\d+): (tcp|udp)\b', re.I)


def metadata(line):
    m = PACKET.match(line)
    if not m:
        return None
    try:
        ip = ipaddress.ip_address(m[1])
        port = int(m[2])
    except ValueError:
        return None
    if port <= 65535:
        return f'{ip} {m[3].upper()} {port}'


def main():
    log = logging.getLogger('drops')
    log.setLevel(logging.INFO)
    log.addHandler(RotatingFileHandler('/var/log/tickerping-firewall/drops.log',
                                      maxBytes=5 * 1024 * 1024, backupCount=4))
    cmd = ['/usr/bin/tcpdump', '-i', 'nflog:42', '-nn', '-q', '-t', '-l', '-s', '0']
    with subprocess.Popen(cmd, stdout=subprocess.PIPE, text=True, errors='replace') as proc:
        for line in proc.stdout:
            record = metadata(line)
            if record:
                log.info('%d %s', int(time.time()), record)
    raise RuntimeError('NFLOG collector stopped')


if __name__ == '__main__':
    main()
