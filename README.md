# TickerPing

[Restore firewall, nginx and Fail2ban protection](deploy/README.md)

TickerPing is a personal Telegram bot that tracks stock prices and sends alerts when prices move beyond your thresholds. It runs on Kotlin/JVM and PostgreSQL. It uses one-minute closing prices from the Moscow Exchange (MOEX, TQBR board) and delayed Alpaca SIP data for US stocks on Nasdaq and NYSE.

Anyone can use `/start`, `/help`, `/list`, `/status`, `/top`, `/top_session`, `/map`, `/map_week`, `/map_month`, `/top_week` and `/top_month` in a private chat. The watchlist and thresholds are public. Set `TELEGRAM_CHAT_ID` to the positive ID of your private admin chat. Only this account can use `/user_stats`, `/inbox`, `/reply`, `/watch`, `/remove`, `/health` and `/errors` and receive operational notices. The administrator and every registered private user who has not blocked the bot receive all new price alerts. Each recipient has an independent delivery record. Send /start to see the welcome message and ranking shortcuts. Group messages are ignored. The bot replies in Russian.

## Quick start

1. Create a bot with [BotFather](https://t.me/BotFather), open a private chat with your bot, and press **Start**.
2. Create a `.env` file next to [compose.yaml](compose.yaml). Replace the placeholders with a database password, the bot token, and your numeric Telegram chat ID.

   ```dotenv
   POSTGRES_PASSWORD=your_database_password
   TELEGRAM_TOKEN=your_bot_token
   TELEGRAM_CHAT_ID=your_numeric_chat_id
   ENABLED_MARKETS=MOEX
   PRICE_RETENTION_DAYS=45
   ```

3. Start the service with Docker Compose.

   ```sh
   docker compose up --build -d
   curl http://localhost:8080/health
   ```

4. Send `/status` to the bot to check the latest poll. Use `/list` to see the active rules.

Keep `.env` private. Set `APP_PORT` to override the default local port of 8080.

MOEX is enabled by default. To enable both markets, set `ENABLED_MARKETS=MOEX,US` and add `ALPACA_KEY` and `ALPACA_SECRET` to `.env`. Your Alpaca account needs access to historical SIP bars. Run `docker compose up -d` again to recreate the app container with the new settings.

## PostgreSQL schema

TickerPing uses the `tp` schema. On upgrade, stop older instances before starting this version. The startup transaction moves existing TickerPing tables from `public` to `tp` with their indexes and owned sequences. The database role needs permission to create the schema and must own the tables. For manual queries use `tp.prices` or set the search path to `tp`.

## Admin dashboard

### User activity

The authenticated Audience tab reads /admin/api/stats?activity=7 (7, 14 or 30 Moscow calendar days, optional &before=ID, seven events per page). The tp.user_activity table records private non-admin text activity and block status changes for known users in the update transaction. Only allowlisted public command names or event categories are stored here. Telegram time, database write time and update ID distinguish events from the same second. The daily cleanup removes events older than 30 days. No historical events are inferred from profile counters.

### SSH security

Install fail2ban, nftables, python3-systemd and python3-maxminddb on Ubuntu. Install deploy/tickerping-ssh.local in /etc/fail2ban/jail.d/ for SSH on port 22. Check with fail2ban-client -t and enable the sshd jail. Install deploy/tickerping-history.local in /etc/fail2ban/fail2ban.d/ for 30-day history retention. The initial threshold is five failures in ten minutes. Bans last 8 hours, 1 day, 3 days, then 7 days. The report reads active deadlines from fail2ban-client and counts from the read-only SQLite bips table. Keep a second session available while testing.

Install ssh_report.py as root under /usr/local/lib/tickerping and the matching tickerping-ssh.service and .timer under /etc/systemd/system. Run systemctl daemon-reload and systemctl enable --now tickerping-ssh.timer. The timer publishes a read-only summary every two minutes. The authenticated dashboard at /admin/#ssh reads /admin/api/security?ssh=1. Counts use available sshd Accepted and Failed journal entries from the last 24 hours. Active bans combine sshd and sshd-slow by unique IP. Install deploy/tickerping-ssh-slow.local alongside tickerping-ssh.local in /etc/fail2ban/jail.d/. Validate with fail2ban-client -t before reloading. Each jail has its own ban count and deadline. An unavailable jail makes the total a lower bound. Country lookup reuses the dashboard GeoIP database. The collector uses AF_NETLINK to read active source-prefix drop rules for TCP/22 in the dedicated inet tickerping_ssh_deny input chain. Packet counts reset when rules are recreated. Reload systemd after installing the updated service unit.

### Firewall dashboard

The protected /admin/#firewall tab uses the SSH report endpoint. Install tcpdump, deploy/firewall_log.py under /usr/local/lib/tickerping and tickerping-firewall.service under /etc/systemd/system. Update the SSH collector and its unit too. Reload systemd and enable tickerping-firewall.service. The input.nft file mirrors this VDS only. Keep the two rate-limited NFLOG group 42 rules immediately before their corresponding drops in inet tickerping_input input. Never replace a live ruleset blindly.

Only time, source address, protocol and destination port are retained in /var/log/tickerping-firewall/drops.log (5 MiB plus four backups). Details use up to 24 hours of available sampled TCP/UDP records. Hourly counts use differences between nftables drop counters sampled every two minutes, excluding gaps over five minutes, resets and separate SSH chains. Snapshots persist under /var/lib/tickerping-ssh.

### HTTP and HTTPS traffic

Install deploy/nginx_reasons.py under /usr/local/lib/tickerping and the matching tickerping-reasons.socket and .service under /etc/systemd/system. Enable the socket before reloading nginx. The HTTPS virtual host sends info-level diagnostics over a local Unix datagram socket. Only recognized reasons are persisted under /var/log/tickerping-reasons with a timestamp and request ID (1 MiB per file, four backups). The matcher pairs a worker PID and connection number with the next HTTP/1 request completion within five seconds. Do not use this pairing with multiplexed HTTP/2 or HTTP/3. Unknown, lost and expired diagnostics stay unavailable.

Port 80 shares the rotated security log with port 443. HTTP requests except successful ACME challenges are recorded with the v2http marker and shown for review, with 5xx in the server errors list. For buffered HTTP requests the same body preview and masking rules apply as for HTTPS. Older records default to HTTPS. The HTTP listener still returns 404 outside the ACME challenge directory.

The **Security** tab (`/admin/#security`) summarizes the last 24 hours of HTTP and HTTPS requests including dashboard traffic. The authenticated endpoint `/admin/api/security` caches aggregates for one minute. Use `?page=2` for older flagged requests, seven per page. The nginx log contains epoch time, IP, country, HTTP status and a fixed route category. HTTP 400, 401 with supplied credentials, 403, 429 and known probe paths are flagged for review. The initial Basic challenge is excluded from failed logins. Server errors use a separate list (`?errorsPage=1`). Where available, flagged rows include the method, path, User-Agent and up to eight query parameters in order, including duplicates. The nginx njs module redacts sensitive fields and suspicious values before writing a bounded 2 KiB preview to a single base64 log column. Legacy entries retain only parameter names. Redaction uses heuristics, so treat logs as private. Detailed entries include request time, declared Content-Length and an optional application reason. User-Agent is limited to 256 bytes. Authorization and cookies are excluded. Install Ubuntu's libnginx-mod-http-js and copy deploy/tickerping-audit.js to /etc/nginx/tickerping-audit.js before reloading nginx. The HTTPS server accepts at most 8 KiB per body. Rejected methods and unknown paths are handled by njs without forwarding bodies to the app. Where buffered, a preview of up to 2 KiB is sanitized before base64 encoding for the log. JSON and form fields use secret masking, markup retains tag structure only, and binary or malformed bodies may be omitted. Free-form commands retain their spelling, punctuation and ordinary arguments in a 256-byte preview. For example, CMD(hello;world) is preserved and CMD(hello;token=abc;world) becomes CMD(hello;token=***;world). When a potential secret has ambiguous boundaries the filter omits the body. The filter checks the full input for secrets before shortening the preview. It skips multipart bodies and key material. Existing h:format records contain no recoverable body. Free text and allowed fields can still contain private data. Run `node --test deploy/test_audit.mjs` to check the sanitizer. Paths and User-Agent are untrusted text and may themselves contain sensitive data. Older entries display a dash. Probe categories and rate limits are heuristics, separate from failed authentication.

On Ubuntu create `/var/log/tickerping-https` as root:tickerping (0751, so nginx workers can reopen the log after rotation) with `access.log` owned by www-data:tickerping (0640). Record the start time in epoch seconds in a group-readable `started` file on initial setup. Use the nginx example, install `deploy/https.logrotate` as `/etc/tickerping/https.logrotate` and both `tickerping-https-rotate.*` units under `/etc/systemd/system/`. Run `nginx -t`, reload nginx, then run `systemctl daemon-reload` and `systemctl enable --now tickerping-https-rotate.timer`. The timer checks size every minute and retains four uncompressed archives plus the current file. The 5 MiB rotation threshold can be exceeded between checks.

### Failed sign-ins

The dashboard's **Входы** tab (`/admin/#logins`) reads `GET /admin/api/login-failures` with the same authentication as the dashboard. It lists 15 failures per page, newest first. Pass the last ID as `?before=ID` for older entries. An initial request without credentials only triggers the browser challenge. Each rejected request with a nonempty Authorization header generates one event, so repeated requests can produce multiple entries. Requests blocked by nginx before reaching the app are outside this log.

The audit stores timestamp, username (up to 128 characters), IP, country and failed Basic password length. Counts cover 30 days by IP and by IP plus username, without comparing passwords. The dashboard displays Moscow time. Passwords and authorization headers are never persisted. The daily cleanup removes events older than 30 days. The log is separate from Telegram and the normal stats payload.

For country detection install Ubuntu's `libnginx-mod-http-geoip2`, download [DB-IP Country Lite](https://db-ip.com/db/download/ip-to-country-lite) in MMDB format, verify the published checksum of the uncompressed file and place it at `/var/lib/tickerping-geo/country.mmdb` outside the repository. Replace the file atomically each month. The example nginx config checks for replacements hourly. Run `nginx -t` before reloading. Bind the JVM to loopback and overwrite both `X-Real-IP` and `X-Geo-Country` at the local proxy. Only loopback peers are trusted. Country is an estimate based on the connecting IP. SVG flags come from [flag-icons](https://github.com/lipis/flag-icons) and are bundled locally.

### Setup

The separate React client lives in `dashboard/`. Build it with `npm ci --prefix dashboard` and `npm run build --prefix dashboard` before running Gradle. Docker builds the client automatically. The JVM serves the bundled UI at `/admin/` and a read-only JSON snapshot at `GET /admin/api/stats`. Both accept HTTP Basic authentication or an enrolled client certificate. Set `ADMIN_USER` and `ADMIN_PASSWORD` through the service environment. Leave both unset to disable the dashboard. Never store credentials in the client or commit environment files.

Optional client certificates require the loopback proxy and a root-only /etc/tickerping/mtls directory. In client.tls configure ssl_client_certificate with the dedicated public client CA, ssl_verify_client optional, ssl_verify_depth 1, ssl_session_cache off and ssl_session_tickets off. Supply ADMIN_CERT_PROOF through a private systemd EnvironmentFile (32 random bytes encoded as 64 hex characters). Each device .map file contains one entry `~^SUCCESS:<uppercase-serial-hex>$ <same-proof>;`. Keep nginx configuration dumps private. Never upload the CA signing key or device keys. To revoke certificate access move its .map outside the include pattern, run `nginx -t && systemctl reload nginx` and verify on a new connection. Existing connections may persist until the old workers exit. Basic authentication remains available without a certificate.

Keep the application port private. Use a TLS reverse proxy for remote access. The [example nginx configuration](deploy/nginx.conf.example) assumes an existing certificate and exposes only dashboard routes and ACME challenges. Configure automatic renewal and reload nginx after renewal. The browser refreshes the snapshot every minute.

Charts use Moscow calendar days including today. New users come from bot_users and exclude the administrator. Active users are measured over the previous 24 hours. Successful Telegram API sends are counted by the JVM dispatcher when removing a message from the queue. Replies to /top, /top_session, /top_week and /top_month share the top category, including cache hits and empty rankings. Older replies remain under other messages. Failed attempts include retries. The daily aggregates contain no message text or chat IDs. Direct Python gateway responses are excluded. Earlier deliveries cannot be reconstructed, so the timeline starts at the first recorded attempt. Queue, market and resource metrics describe current state.

### Gateway incident summary

The System tab displays up to ten recent incidents from the gateway. On Linux, create a dedicated system group named `tickerping-report`. Install `gateway/dashboard-gateway.conf` as `/etc/systemd/system/tickerping-gateway.service.d/report.conf` and `gateway/dashboard-jvm.conf` as `/etc/systemd/system/tickerping.service.d/report.conf`. Reload systemd and restart both units. The gateway atomically publishes a group-readable snapshot at `/run/tickerping-report/incidents.json` between polling cycles. The JVM reads only that summary. It needs no access to the gateway database. The dashboard flags snapshots older than 90 seconds. If the JVM itself is offline, use the Telegram admin command `/incidents`.

## Optional Telegram gateway on a single Linux host

The default JVM process polls Telegram directly. In gateway mode an independent [Python service](gateway/gateway.py) owns long polling and posts updates to the local JVM. The gateway needs Python 3.10+ and the standard library. It has no database credentials. A successful HTTP 204 confirms processing, including queuing any reply. Delivery still uses the normal dispatcher. After idle polls and during recovery the gateway sends one loopback GET /ready with its bearer token. This refreshes Telegram activity. The JVM returns 204 only when PostgreSQL and the dispatcher are ready and shutdown has not started. Otherwise it returns 503 for authenticated probes. The detailed /health report remains available for diagnostics.

Upgrade the JVM before enabling the parallel gateway. Older JVM versions use a single cursor and can skip out-of-order requests. The gateway forwards up to four requests concurrently and keeps a window of 20 Telegram updates including running and completed requests awaiting confirmation. Excess updates remain in Telegram. Messages, callbacks and membership events from one sender are processed in order. Other senders may finish earlier. The local offset file also tracks completed IDs beyond a gap. The JVM stores gateway update IDs in tp.gateway_receipts in the reply transaction and cleans up entries older than two days daily.

1. Copy gateway.py, incidents.py, circuit_breaker.py and rate_limit.py from gateway/ to /opt/tickerping/gateway/ and gateway/tickerping-gateway.service to /etc/systemd/system/. Keep the script readable by the dynamic service user. Run systemctl daemon-reload.
2. Generate a random shared secret (32 bytes encoded as 64 hex digits). Set TELEGRAM_GATEWAY_SECRET and HTTP_BIND_HOST=127.0.0.1 in the JVM service environment. Put TELEGRAM_TOKEN, the private admin TELEGRAM_CHAT_ID and the same TELEGRAM_GATEWAY_SECRET in /etc/tickerping/gateway.env, owned by root with mode 0600. Keep environment files out of Git.
3. Restart the updated JVM service first to disable its getUpdates loop. Then run systemctl enable --now tickerping-gateway. Check both services and /health. To revert, stop and disable the gateway before removing TELEGRAM_GATEWAY_SECRET and restarting the JVM.

The JVM checks a four-second deadline before committing. The gateway uses a six-second socket timeout. On failure it replies directly to private text messages or buttons. An acknowledged fallback advances a local offset in /var/lib/tickerping-gateway, so the command is not scheduled for later execution. Membership events during outages may be missed. If a commit succeeds but its acknowledgement is lost, the user may get both a reply and an outage notice. The gateway cannot guarantee delivery during host, network or Telegram outages, or detect a crash after a successful acknowledgement.

The gateway handles the private admin command /incidents independently of the JVM. Use /incidents 1 to inspect a specific outage. The gateway adds the command to the admin menu and sends a recovery summary according to the policy below. The history in StateDirectory/incidents.sqlite3 records UTC timestamps, update IDs, per-incident keyed user hashes, confirmed fallback responses and failed send attempts. No message bodies or raw chat IDs are stored in the incident database.

The first failed probe or request starts an incident. Empty polls and admin reports do not count as fallback requests. Incident tracking starts independently of the circuit breaker. A successful forwarded request also confirms availability. The first successful user request is recorded separately from probe recovery. It means the backend acknowledged the update, not that the recipient read a message. The report shows times in Moscow time.

### Recovery notifications and planned deployments

All incidents remain available in /incidents. After recovery, the admin receives a summary if any user request needed a fallback (including a failed send), or an unplanned outage lasted at least 30 seconds. The first failure is recorded as ConnectionRefused, Timeout, an HTTP status or an exception class. Existing incidents keep their original reason.

For a planned deployment, run `sudo touch /run/tickerping-maintenance` immediately before restarting the JVM. After the gateway confirms recovery, run `sudo unlink /run/tickerping-maintenance`. This marker applies to new incidents only and expires automatically after five minutes. Each incident retains its original deadline across gateway restarts. A planned outage with no affected requests stays silent unless recovery reaches or exceeds that deadline. Probes and user replies continue throughout maintenance.

### Backend circuit breaker

The first two failed calls still allow the next user through. Three consecutive failed forwards or health checks open the circuit. While open, private requests get the fallback immediately. They do not extend the pause. The polling loop schedules one control request after 5 seconds, then waits 10, 20 and finally 30 seconds between failed probes. Only a 204 response from /ready resets an open breaker. A market outage alone does not block commands.

Telegram long polling wakes for probes even without incoming messages. Timings are approximate because the same thread handles Telegram requests. The in-memory breaker resets on restart. The local /incidents command and rate limiter stay available throughout.

### Per-user rate limit

The gateway shares one in-memory token bucket per Telegram user across private text messages and button clicks, including admin commands. Each accepted update costs one token. The defaults allow 10 immediate requests and restore one token per second up to 10. Set positive integers GATEWAY_BURST and GATEWAY_REFILL_SECONDS in gateway.env to adjust the capacity and seconds per token. This is a burst allowance with continuous refill, not a strict rolling window.

Rejected updates are acknowledged locally and never queued for later execution. The gateway warns once per uninterrupted run of rejections and silently acknowledges additional button clicks. Rate limits do not count as outages. Idle buckets expire after a full refill interval and all buckets reset on restart. Direct JVM polling bypasses the gateway limiter.

Run gateway tests with python3 -B -m unittest discover -s gateway.

## Telegram commands

| Command | Action |
| --- | --- |
| `/watch US:NVDA` | Alert when NVDA rises or falls by more than 2% within 24 hours. Requires the US market. |
| `/watch US:NVDA 24h 4` | Set a custom daily threshold of 4%. |
| `/watch MOEX:SBER 7d 5` | Set a 5% threshold over seven days. |
| `/remove US:NVDA 24h` | Remove the daily rule. |
| `/list` | List active rules. |
| `/status` | Show uptime, the latest poll for each market, updates, errors, and stale quotes. Quote age includes trading breaks. |
| `/errors` | Show the last ten warnings and errors across current and rotated logs, newest first, in Moscow time. |
| `/health` | Check market workers, Telegram, the delivery queue, PostgreSQL, JVM resources, and cache statistics. |

### Audience statistics

The admin-only `/user_stats` report counts non-admin accounts from their first private text message after tracking begins. The bot stores the Telegram ID, latest username and first name, first and last message times, public command count and current block status in `bot_users`. No message bodies are stored for analytics.

Today starts at midnight in Moscow. DAU, WAU and MAU count unique accounts that sent text in the last 24 hours, 7 days and 30 days respectively. Feedback text counts as activity but not as a command. Private `my_chat_member` updates track blocks and unblocks for known accounts without changing activity.

### Feedback

Only non-admin users can submit feedback. Send `/feedback Your message` or select `/feedback` and send one text message within 15 minutes. Use `/cancel` to stop. Another command also cancels the prompt. The limit is 3,500 UTF-16 code units.

Tap **Ответить** below a new notification, then send your response as the next message. Use `/inbox` or `/reply` to choose a pending request, including older requests without buttons. Use the navigation buttons to switch pages. The direct command `/reply 42 Your response` also works. The bot routes replies to the original chat. Telegram acceptance closes the request and deletes the inbox record. Failed deliveries remain open.

### Session heatmap

/map sends a PNG of all watched MOEX stocks with positive turnover and complete turnover data for the main session and a close from the preceding main session. Each tile covers a share of the total ruble turnover (sum of ISS candle value). The color shows the change from the previous main session’s last available close to the latest close in the displayed session. Saturation is capped at ±3%. Small tiles may omit text. The map uses the same session calendar as /top_session, including the previous session outside trading hours.

/map_week and /map_month use rolling windows of 7 and 30 days respectively across all MOEX sessions. Turnover excludes the start boundary. The baseline is the last close at or before that boundary, as in /top_week and /top_month. Both maps refresh every 15 minutes and include moves below 1%. Older candles missing turnover are backfilled two tickers per poll.

A background job checks for changes every two minutes. On upgrade, the loader replays the session to fill missing turnover. The queue retains the PNG for retries. The JVM needs java.desktop, fontconfig and a Cyrillic font such as DejaVu Sans. No display server is required.

### Top movers

Each ranking sends up to five gainers and five losers in separate messages, gainers first. Empty groups are skipped. If neither group qualifies, the bot sends one notice. Only moves of at least 1% in either direction qualify. For rolling periods, TickerPing compares the last available price at or before the start of the period with the latest price in the period. A stock needs both prices to qualify.

The MOEX /top_session ranking compares the first available main-session candle open with the latest completed minute close (09:00–19:00 Moscow time). For legacy rows the first available close is used with a notice. Outside the main session both messages show ⚠️ and the last session date. Update MainSession.kt for calendar exceptions after 2027.

| Command | Lookback | Cache lifetime |
| --- | --- | --- |
| `/top` | 24 hours | 2 minutes |
| `/top_session` | MOEX main session | 2 minutes |
| `/top_week` | 7 days | 1 hour |
| `/top_month` | 30 days | 2 hours |

`/rsi` lists watched MOEX stocks with daily RSI(14) at or below 30 or at or above 70. A worker samples the latest available minute every 30 seconds. It sends entry alerts to the same recipients as price alerts and confirms exits at 32 or higher (low zone) and 68 or lower (high zone). The report uses the entry thresholds. The two-point exit buffer reduces repeated notifications. The first valid reading sets a silent baseline. Replay uses only the latest reading and skips notifications for quotes over 30 minutes old. State and notifications commit together in PostgreSQL. Values include the current partial day and are not dividend-adjusted.

MOEX rankings include daily Wilder RSI(14) and EMA(20) in rubles, plus the percentage by which the latest price is above or below the EMA. They use the last available minute close of each Moscow calendar day, including the latest partial day, with up to 45 prior calendar days of local history. Missing days are skipped. These values can differ from official session closes or indicators with a longer warm-up. RSI requires 15 prices and is omitted for a flat series. EMA starts with the mean of the first 20 daily prices and gives each subsequent price a weight of 2/21. Changing the ranking period changes the price comparison only.

A single background worker warms all four Caffeine caches at startup and checks for due refreshes every five seconds. On a cold miss, Telegram requests the same background calculation and waits up to one second. Concurrent requests share the calculation. During a slow or failed refresh, each message includes the previous calculation time in Moscow. Failed refreshes retry after 30 seconds. A committed rule change clears all four rankings. Until the first successful calculation, the bot asks the user to retry. The `topCache` section of the health report shows hits and misses per command since startup.

## Watchlists

The MOEX watchlist contains 64 stocks from the first listing level plus Arenadata (DATA) from the second level. The US watchlist contains one share class for each of the 25 largest companies by market capitalization listed on Nasdaq or NYSE.

Each entry in the `stocks` array contains a `ticker` and a company `name`. Edit [moex.json](config/stocks/moex.json) or [us.json](config/stocks/us.json) and restart the app with `docker compose restart app`. No rebuild is needed. Compose mounts the directory read-only. For a standalone deployment, set `STOCK_LIST_DIR` to the directory containing both files (default `config/stocks` relative to the working directory). TickerPing reads them when monitoring starts. It makes no network requests for the list of companies or their market capitalizations. Alpaca credentials are used for US quotes.

Each listed ticker gets a daily ±2% rule. Removing a ticker from a file removes its automatic rule. Manual rules and exclusions made with `/remove` survive restarts.

For HTTPS connections to `iss.moex.com`, the application uses the bundled Russian Trusted Root CA.

## How alerts work

When a rule becomes active, TickerPing checks the latest one-minute close and processes each subsequent close in order. It waits for enough history to make a comparison. It uses the exchange timestamp for each quote.

- **First alert.** A rise is measured from the lowest eligible close and a fall from the highest. The reference quote must be at least five minutes old and at most 24 hours old for daily rules or seven days old for weekly rules. Both time boundaries are inclusive.
- **Subsequent alerts.** Once the price crosses the threshold, TickerPing queues a message in PostgreSQL. The next comparison uses the price and timestamp of that alert, with a minimum interval of five minutes. When the reference falls outside the rule window, the bot resumes comparing against the lowest and highest eligible closes.
- **Threshold changes.** Editing a threshold preserves the last alert price, its timestamp, and the last minute checked.

A background worker runs at startup and every 24 hours after completion. It deletes quotes older than `PRICE_RETENTION_DAYS` (default 45) for all stocks, including removed tickers and disabled markets. It runs independently of Telegram and market polling. Check `price-cleanup` in HTTP `/health`. Failed runs retry after five minutes.

Use an integer of at least 30 days for the monthly ranking. Allow extra days for weekends and holidays so the ranking can find a reference quote. Increasing retention does not extend the initial download. On first load or after a long interruption, the service can request up to 37 days of history. Each market uses the same source for historical and current prices. Prices are unadjusted for stock splits. Moves within a minute are excluded.

Data feed delays and the polling interval affect delivery time. A crash after Telegram accepts a message but before PostgreSQL records delivery can cause a duplicate.

## Recovery

For gaps shorter than 30 minutes since the last completed market poll, TickerPing processes missed minutes in order. For longer gaps, including exactly 30 minutes, it backfills the available 30-day history, checks the latest price, and sends one summary per market. The initial load produces no recovery summary.

The summary measures each move from the price before the interruption. It includes stocks whose latest price triggered a rule or whose total move exceeded their lowest configured threshold. It also reports how many tickers were unavailable. Once those tickers recover, the bot updates their reference prices without sending a second summary.

After repeated connection failures or an HTTP 429 response, TickerPing pauses MOEX polling and probes the exchange before resuming. The health report shows the next scheduled check in `moexNextProbeAt`.

## Operational alerts and logging

If a market data feed remains unavailable for 15 minutes, TickerPing queues one Telegram alert and another when access returns. A successful response with no new quotes counts as available. PostgreSQL stores the outage state across restarts.

Logback sends WARN and ERROR events to the console. Only TickerPing application events also go to `tickerping.log` in `TICKERPING_LOG_DIR` (default `logs`). It keeps four numbered archives of 10 MB each, with `tickerping.1.log` the newest. Docker Compose mounts a persistent log volume at `/var/log/tickerping`. The `/errors` command reads event headers from the end of these files and survives restarts. Match the `correlationId` to find the full stack trace. Exception messages are omitted.

## Health endpoint

For a native installation, set `HTTP_BIND_HOST=127.0.0.1` to keep the endpoint local. Docker Compose publishes the port on loopback by default.

`GET /health` returns JSON. For a short plain-text response, run `curl -H "Accept: text/plain" http://localhost:8080/health`.

| Status | HTTP | Meaning |
| --- | --- | --- |
| `UP` | 200 | Checks passed. If Telegram is unconfigured, monitoring stays off and `monitoringEnabled` is `false`. |
| `STARTING` | 200 | A worker is waiting for its first successful cycle. A market appears only in `workers` until its first completed poll. |
| `DEGRADED` | 200 | Some tickers failed, a worker encountered a temporary error, messages are awaiting retry or were rejected, or an enabled market has an empty watchlist. |
| `DOWN` | 503 | The database check failed, all tickers in a market failed, MOEX polling is paused after errors, or a worker timed out. The timeout is 90 seconds for Telegram and delivery and 300 seconds for markets. |

- **Time and delivery.** HTTP timestamps use UTC. `lastDataPollAt` records when the last poll with new prices finished. A trading break alone does not lower the status. `queue.pending` includes retries, and `queue.rejected` counts retained failures. A successful delivery cycle can mean the queue was empty.
- **Resources.** Memory values are in bytes. `processResidentBytes` reports Linux resident memory. `heapUsedBytes` and `heapMaxBytes` describe the JVM heap. The `environment*` fields reflect the resources visible to the JVM, including container limits it detects. CPU percentages cover a recent interval and may be zero on the first sample. Unavailable metrics return `null`.
- **Linux host metrics.** Every five seconds the service samples the Linux system visible through `/proc`, which can include other containers. RAM usage is total minus available memory. SWAP usage is total minus free swap. `swapInBytesPerSecond`, `swapOutBytesPerSecond`, and `ioWaitPercent` use the last two samples and are null during warm-up. Telegram uses decimal MB and KB/s.
- **Database storage.** `database.storage` reports the database size, the size of the `prices` table and its indexes in bytes, an estimated quote count (`quoteCount` from `pg_class.reltuples`, null until PostgreSQL has an estimate), and the UTC measurement time. The database-metrics worker refreshes the snapshot at startup and once an hour with a 10-second SQL timeout. On failure it keeps the original timestamp and retries after five minutes. Health requests only read the cached snapshot. Before the first successful measurement, storage statistics are unavailable. Database health and check latency are measured on every request.
- **Database connections.** HikariCP maintains two idle connections and allows up to eight connections per application instance. The connection acquisition timeout is 10 seconds.

## Runtime architecture

TickerPing runs as one JVM process. The Kotlin packages under [tickerping](src/main/kotlin/tickerping) separate market loaders, monitoring, alert decisions, rankings, persistence, notification delivery, Telegram, health checks and scheduling. The SQL query supplies the price bounds for each window. The pure Kotlin [AlertEngine](src/main/kotlin/tickerping/alert/AlertEngine.kt) selects the reference price and applies the threshold.

- **Configuration.** AppConfig reads the environment at startup. Telegram requires both a token and a positive admin ID. Leave both empty for a local run without Telegram or market polling. Enabling US requires both Alpaca keys.
- **Commands.** The command registry controls access, help, user activity counters and the two private Telegram menus. The bot syncs menus at startup. A menu error does not prevent polling.
- **Incoming updates.** Each handler runs inside a transaction with a savepoint per attempt. After three handler failures, TickerPing saves the original Telegram JSON as text in tp.failed_updates and advances the cursor in the same transaction. The payload can contain private messages. Limit database access accordingly. The failedUpdates health field counts retained records. Database outages and transient SQL failures leave the cursor unchanged.
- **Shutdown.** SIGTERM stops long polling and new work. HTTP requests get up to two seconds to finish. Background tasks share a 15-second grace period before interruption and pool closure. Docker Compose allows 30 seconds for shutdown.

## Tests

Run the full suite from the repository root with Docker Compose.

```sh
docker compose -f compose.test.yaml up --abort-on-container-exit --exit-code-from tests
docker compose -f compose.test.yaml down
```

The test stack starts PostgreSQL 16 with temporary storage and no published ports.
It uses synthetic quotes and simulates Telegram responses. The restart test starts
a fresh JVM against the same temporary database. The Gradle dependency cache
persists between runs.

Running `gradle test` outside the test stack skips the PostgreSQL tests.
They reset the tables before each case and require the dedicated test JDBC URL.

### Dashboard IP blocks

The suspicious requests table uses the live IPv4 and IPv6 all-port drops in inet tickerping_ip_deny, including prefixes. The confirmation covers unique eligible addresses on one page. The current client, successful admin clients in the sampled log, rate-limited admin assets and protected networks are excluded. SSH-only jails are independent.

* Require the inbound drop rules for ip saddr @blocked and ip6 saddr @blocked6 and the boot service loading /etc/tickerping/ip-deny.nft with sets blocked (ipv4_addr) and blocked6 (ipv6_addr), optionally empty. Back up this file before installation.
* Create root-only /etc/tickerping/ban-protected.txt with one trusted administrative IP or CIDR per line, including SSH management addresses. Keep this file outside Git. Missing or empty protection disables the operation.
* Install deploy/web_bans.py and ssh_report.py as root-owned files in /usr/local/lib/tickerping. Install tickerping-web-bans.socket and tickerping-web-bans@.service in /etc/systemd/system with Unix line endings. Run systemctl daemon-reload and systemctl enable --now tickerping-web-bans.socket. Only trusted processes may belong to group tickerping. The socket grants permission to add public IPv4 and IPv6 blocks.
* Apply the exact POST location from deploy/nginx.conf.example, check nginx -t and reload. Keep the application loopback-only. Use HTTPS with a browser sending Sec-Fetch-Site. Rebuild the dashboard and JAR. Verify GET /admin/api/security returns bans on a populated page.
* Blocks are permanent. To undo, remove the address from the persistent elements list and the corresponding live set. The SSH report follows on its next timer tick.
