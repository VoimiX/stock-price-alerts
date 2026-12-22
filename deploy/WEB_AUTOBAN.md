# Permanent HTTP(S) bans

The tickerping-web jail follows new records in the shared nginx access log.
The filter uses the fixed route field and, for VCS and WordPress, the path field.
Keep the field order in sync with nginx.conf.example. Test changes with fail2ban-regex.

OpenWrt LuCI (/cgi-bin/luci) uses the router category. The adminScan category
includes /hudson, /jenkins, /phpmyadmin, /actuator and Tomcat Manager endpoints /manager/html,
/manager/text, /manager/status and /manager/jmxproxy. These rules match the
normalized path from its root, case-insensitively, including subpaths.
The adminScan category also matches the exact paths /cgi-bin/home.tcl, /version,
/api, /sitecore/login, /openapi.json and /weblogin.cgi (case-insensitive,
optional trailing slash). Neither / nor /admin/api/* triggers this rule.
A single HTTP or HTTPS request triggers the existing permanent ban policy.
Query parameters and User-Agent do not contribute to the match.

Before enabling the jail, add these sets inside table inet tickerping_ip_deny
in /etc/tickerping/ip-deny.nft and the corresponding rules in its inbound chain.
Keep the existing rules. Apply the same additions to the live table atomically.

    set auto_blocked { type ipv4_addr; }
    set auto_blocked6 { type ipv6_addr; }

    ip saddr @auto_blocked counter drop
    ip6 saddr @auto_blocked6 counter drop

Install web_autoban.py, web_bans.py and ssh_report.py in /usr/local/lib/tickerping.
Enable tickerping-web-bans.socket. Install tickerping-web.conf in /etc/fail2ban/filter.d,
tickerping-permanent.conf in action.d and tickerping-web.local in jail.d.
Validate with fail2ban-client -t. On first installation run fail2ban-client reload.
For later changes to an existing jail run fail2ban-client reload tickerping-web.

The socket writer checks ban-protected.txt again under its lock. Keep administrator
and management IPs there. Use only a trusted nginx remote_addr, never unverified
forwarded headers. Automatic bans also exclude successful admin IPs from the last
24 hours of available logs. A shared IP can affect multiple clients.

Stopping the jail does not remove existing blocks. To revoke one, protect the IP
first, clear its Fail2ban ticket, then remove its entry from both the persistent
file and live automatic set under the same /run/tickerping-web-lock/ban.lock.
The manual sets and the two SSH jails are independent.

## HTTP(S) rule counters

Install web_rules.py next to ssh_report.py. The SSH report collects counters
every two minutes. It reads sanitized nginx records, tickerping-web ticket
times and active automatic nftables entries. No extra API or jail is required.
Keep /var/lib/tickerping-ssh/web-rules.json across deployments. It stores file
positions, counts, last match times and at most one attribution per active IP.
No request bodies, raw URLs or credentials are persisted in the counter file.

Matches include repeats and historical paths still present on first run.
Requests without recorded paths cannot be reconstructed. The ban column counts
active web bans only. A matching request close to the ticket time takes
precedence over the historical six-hour replay of older tools/other routes.
Unmatched tickets appear separately. Rotated logs that disappeared before
collection cannot be recovered. Extend web_rules.py when adding nginx routes.
