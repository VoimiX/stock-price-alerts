# Permanent HTTP(S) bans

The port checker also evaluates permanent IPv4 autobans every 15 seconds. Four distinct
active, automatically blocked hosts in the same /24 within the preceding 24 hours trigger
a persistent all-port drop for the subnet. Individual rules keep their original reasons.
Manual bans, temporary SSH bans and IPv6 do not count. Overlap with a protected range,
a local interface or a successful SSH or dashboard login in the past day skips the subnet.
The firewall file keeps timestamps in # tp-time records. The dashboard counts subnet
rules separately from individual IPs. The blocklist export preserves coverage only.

The tickerping-web jail follows new records in the shared nginx access log.
The filter uses the fixed route field and, for VCS and WordPress, the path field.
Keep the field order in sync with nginx.conf.example. Test changes with fail2ban-regex.

A first request to /api/config or /rest/settings triggers a permanent all-port
configuration ban. These paths allow one optional trailing slash and no children.
The CCTV rule covers /LAPI and all paths below /LAPI/, including the old PTZ
configuration endpoint. Match the original path case-insensitively for any
HTTP(S) method. Query values, headers, /LAPItest and nested /foo/LAPI/ do
not trigger these rules. The usual protected-address exclusions still apply.
The reporting backfill only counts historical hits and never initiates bans.

The exact /developmentserver/metadatauploader path (SAP NetWeaver Visual Composer,
CVE-2025-31324) matches any HTTP(S) method, ignoring case and one trailing slash.
The first match triggers a permanent all-port ban with the usual exclusions.
Query values and headers cannot trigger it. Historical requests count as hits only.
A matching path alone does not prove exploitation.

The exact /shell path (any method, case-insensitive, optional trailing slash)
is a vulnerability probe associated with MVPower DVR (CVE-2016-20016).
The first request triggers the permanent jail with the usual exclusions.
Query values and User-Agent alone do not match. Historical hits do not trigger bans.

NemesIIS (CVE-2026-142748) uses the vulnerability category. Match both
NemesIIS-RCE and System.Environment.MachineName in order in the raw HTTP(S)
path, ignoring case. Also recognize the variant with both WScript.Shell and
X-Cmd in the path plus a Windows/WinSxS ASP.NET WebAdmin default.aspx path.
The one-time history scan skips previously counted signatures. Query parameters and headers cannot trigger this rule.
The first match invokes the permanent jail with the usual protected IP exclusions.
Historical matches count as hits only.

The vpn category matches only SSTP_DUPLEX_POST /sra_{BA195980-CD49-458b-9E23-C84EE0ADCD75}/ on HTTP or HTTPS.
Query parameters are ignored. The first match triggers a permanent all-port ban with the usual protected IP exclusions.

The vulnerability category takes priority for /device.rsp with all four query
names opt, cmd, mdb and mdc (TBK DVR, CVE-2024-3721). nginx checks distinct
names before truncation, regardless of order or method. A matching request
triggers the existing permanent web ban with its usual exemptions. A path
alone does not qualify. Historical matches count as hits only.

The cctv category triggers a permanent ban on the first request for
`/wmf/base/images/wisenet_logo_0.png`, `/wmf/base/images/wisenet_icon.ico` or
`/image/loginlogo-dh.jpg`. Matching uses the full case-insensitive path with
an optional trailing slash. Generic favicons, logos and query values do not
trigger this rule. Historical matches count as hits only.

A complete cgi-bin segment anywhere in the normalized path triggers a permanent ban on the first request.
Matching ignores case and query parameters. The LuCI and home.tcl rules below take precedence.

A normalized path ending in .php or .html (case-insensitive, optional trailing slash)
triggers the permanent adminScan ban on the first HTTP(S) request, including
unauthenticated 401 responses. Query values alone never match. Existing
CGI, router, environment and wp-config.php rules retain their own attribution.
The dashboard lists *.php and *.html separately under admin scans.
The dashboard loads at /admin/ and serves its HTML internally. An explicit
request for /admin/index.html matches the rule. Historical requests do not trigger bans.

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

    set auto_blocked { type ipv4_addr; counter; last; }
    set auto_blocked6 { type ipv6_addr; counter; last; }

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
