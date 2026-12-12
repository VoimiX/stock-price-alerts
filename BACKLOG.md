# Backlog

## Deferred — Use the previous official close for MOEX in `/top`

- Compare the latest available quote with the previous trading day's official close (`PREVLEGALCLOSEPRICE` from MOEX ISS). Update the ranking heading to describe the comparison.
- Keep rolling weekly and monthly rankings and automatic alerts unchanged.
- Verify weekends, holidays, missing closes and delayed quotes. Compare results at the same quote timestamp.
- Regression case for ASTR on 12 December 2026: 174.65 RUB at the previous official close and 175.70 RUB at the time of the broker screenshot give +0.60%. The final trade on 11 December was 175.05 RUB.

## Log gateway circuit breaker transitions and JVM requests

- Log each transition between `CLOSED`, `OPEN` and `HALF_OPEN` with its timestamp, reason, consecutive failure count and next probe time.
- Track forwarded updates, recovery probes and requests served directly by the fallback separately. Exclude rate-limited requests and local admin commands from JVM call counts.
- Show the current state and per-incident counts in the admin-only `/incidents` report. Keep tokens, message text and user IDs out of logs.
- Test a sustained outage and recovery under concurrent requests. Verify counts against calls observed by a mock JVM, including late responses and a gateway restart.
