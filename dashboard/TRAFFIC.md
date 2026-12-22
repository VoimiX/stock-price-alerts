# Network traffic

The admin-only /admin/api/stats?traffic=7d endpoint accepts 24h (completed
hours), 7d and 30d (Moscow dates including today). PostgreSQL stores hourly
aggregates for 35 days. No IPs, credentials or URLs are stored in this table.

Deploy the application first to create tp.network_hourly. Install traffic.py
under /usr/local/lib/tickerping and the matching service and timer under
/etc/systemd/system. Check TRAFFIC_INTERFACE against the public interface.
Requires sysstat, python3-psycopg2, the existing nginx, NFLOG and Fail2ban
logs, and local peer access for the tickerping OS user to the tickerping DB.
Run systemctl daemon-reload, start tickerping-traffic.service, then enable
and start tickerping-traffic.timer. The first run reads up to 30 days.
Subsequent runs replay at least two hours and resume from the last successful
update after downtime. Repeated snapshots keep the maximum per counter.

Traffic volume estimates integrate measured ens3 rates, including non-web
traffic. Missing sysstat intervals are left out. External nginx counts include
admin assets. Legacy logs lack the protocol and country breakdown. NFLOG is
rate limited. Ban counts are Fail2ban events, including manual jail actions,
not unique addresses. SSH attempts count Accepted and Failed journal entries.
