"""Convert nginx syslog to bounded, redacted request diagnostics."""
import logging
import re
import socket
import time
from collections import OrderedDict
from logging.handlers import RotatingFileHandler

# Match only nginx's own message prefix, never text inside request data.
REASONS = {
    "client sent plain HTTP request to HTTPS port": "plain_http",
    "client sent HTTP/1.1 request without": "missing_host",
    "client sent invalid host header": "invalid_host",
    "client sent duplicate host header": "duplicate_host",
    "client sent invalid header": "invalid_header",
    "client sent too long header": "long_header",
    "client sent too large request": "long_header",
    "client sent invalid method": "invalid_method",
    "client sent invalid request": "invalid_request",
    "client sent invalid version": "invalid_version",
    "client sent invalid content length": "invalid_length",
    "client sent invalid chunked body": "invalid_chunks",
    "access forbidden by rule": "access_denied",
    "limiting requests": "rate_limit",
    "connect() failed": "connect_failed",
    "upstream timed out": "upstream_timeout",
    "upstream prematurely closed connection": "upstream_closed",
    "upstream sent invalid header": "upstream_header",
}
HEADER = re.compile(r'^<\d+>.{0,96}? (tp_err|tp_end): (.*)')
ERROR = re.compile(r'(?:\d{4}/\d\d/\d\d \d\d:\d\d:\d\d )?(?:\[\w+\] )?(\d+)#\d+: \*(\d+) (.*)')
END = re.compile(r'(\d+) (\d+) ([0-9a-f]{32}) (\d{3})$')


class Matcher:
    def __init__(self):
        self.pending = OrderedDict()

    def accept(self, packet, now):
        match = HEADER.match(packet.decode("ascii", "replace"))
        if not match:
            return
        tag, msg = match.groups()
        if tag == 'tp_err':
            err = ERROR.match(msg)
            if not err:
                return
            reason = next((v for k, v in REASONS.items() if err[3].startswith(k)), None)
            if reason:
                key = err[1], err[2]
                self.pending[key] = (now, reason)
                self.pending.move_to_end(key)
                if len(self.pending) > 2048:
                    self.pending.popitem(last=False)
        else:
            end = END.fullmatch(msg.rstrip())
            if end:
                event = self.pending.pop((end[1], end[2]), None)
                if event and now - event[0] <= 5 and int(end[4]) >= 400:
                    return end[3] + " " + event[1]


def main():
    sock = socket.socket(fileno=3)
    handler = RotatingFileHandler('/var/log/tickerping-reasons/info.log',
                                  maxBytes=1024 * 1024, backupCount=4)
    logger = logging.getLogger('reasons')
    logger.setLevel(logging.INFO)
    logger.addHandler(handler)
    matcher = Matcher()
    while True:
        event = matcher.accept(sock.recv(8192), time.monotonic())
        if event:
            logger.info('%d %s', int(time.time()), event)


if __name__ == '__main__':
    main()
