# TickerPing host protection

Use a dedicated Ubuntu host with systemd, SSH on TCP/22 and the dashboard
listening only on 127.0.0.1:8080 with Basic authentication. Keep the provider
console and a second SSH session available. Check which interface receives
public traffic with `ip route`. The input policy drops unsolicited traffic
except TCP/22,80,443, DHCP replies and the ICMP traffic in input.nft.

## Prepare a replacement host

* Install nginx, libnginx-mod-http-js, libnginx-mod-http-geoip2, nftables,
  fail2ban, python3, python3-systemd, python3-maxminddb, tcpdump, logrotate,
  util-linux and iproute2. Disable the distro default nginx site before applying.
  Avoid competing firewall managers and global ruleset flushes.
* Create the tickerping service user and group. Supply the country database
  at /var/lib/tickerping-geo/country.mmdb and a valid certificate and key
  in /etc/letsencrypt/live/tickerping-ip/{fullchain,privkey}.pem.
  Configure renewal separately with the webroot /var/www/tickerping-acme.
* Create /etc/tickerping (root, 0700) and ban-protected.txt inside it
  (root, 0600). Include all management IPs or CIDRs, one per line.
  This protects the permanent ban writer. SSH jails use their own settings.
* Review [permanent.json](blocklists/permanent.json) before applying it.
  The public snapshot contains only permanent addresses and prefixes.
  The four sets distinguish manual and automatic IPv4 and IPv6 addresses.
  all_ports includes standalone drop rules and subnets. ssh_only is TCP/22.
  Temporary Fail2ban tickets and protected IPs stay on the host.
  The snapshot from 2026-12-30 (Moscow time) preserves blocked IPs and prefixes.
  Ban timestamps, reasons and packet counters remain on the host.
  Back up certificate files and the private /etc/tickerping/mtls settings separately.

From the repository root, replace ens3 as appropriate. Omit --apply for
preflight only. The installer checks the interface, required files and nft
rules in a disposable network namespace. The apply phase installs configs,
checks nginx and Fail2ban, enables services and starts the timers.

    sudo --preserve-env=SSH_CONNECTION python3 -I -B deploy/install.py --interface ens3 --apply

Existing ip-deny.nft and ssh-deny.nft take precedence over the snapshot.
Each permanent IPv4 and IPv6 set uses a per-element counter. Match the four
sets before subnets so an IP listed individually gets credit for its drops.
The dashboard shows packets since the element was added or the set was last
recreated. Adding an address leaves existing counters intact. Legacy sets
without counters report an unknown count. Snapshots contain addresses only.

Keep the set statements in the order `counter; last;`. The report reads the
per-address counters from nft JSON and the last match age from numeric output
on nft 1.0.9. Standalone rules use `counter last drop`. No packet log is
required. An existing positive counter without a recorded last match has no
timestamp until it receives another packet.
Conflicting managed files stop installation for review. The installer targets
a prepared new host. It does not roll back partial installs. On error review
the failing command and rerun after fixing it. Check a fresh SSH login,
the dashboard authentication challenge, `fail2ban-client status`,
`systemctl list-timers 'tickerping-*'` and `nft list table inet tickerping_input`.
Network accounting uses the separate [traffic setup](TRAFFIC.md).

## Port checks and snapshots

New inbound TCP SYN and UDP packets refresh a per-IP destination port
number for 24 hours. Every 15 seconds after the previous run, the checker
looks for five distinct numbers and invokes the permanent ban writer.
The sets hold up to 65536 pairs per IP family and reset on restart.
A short overlap between polls can be missed. Source addresses can be spoofed.
Check `journalctl -u tickerping-port-check.service` for the cause.
See [HTTP(S) bans](WEB_AUTOBAN.md) for other triggers and revocation.

To update the public snapshot run `sudo python3 -B deploy/export_blocks.py > ~/blocks-review.json`
on the VDS using a trusted checkout and a private output path. Review the
diff before replacing deploy/blocklists/permanent.json and committing it.
The exporter expects the two TickerPing deny tables in the shipped format.
New bans are not automatically published.
