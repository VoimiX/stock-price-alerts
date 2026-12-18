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

## Explain dividend gaps in MOEX rankings

- In `/top`, `/top_week` and `/top_month`, show the ex-dividend date and gross dividend per share when the comparison crosses a confirmed ex-dividend event. Keep the price change, ranking order, RSI and EMA unchanged.
- Show a separate return including dividends before taxes, without reinvestment. Use `(end price + sum of dividends - start price) / start price × 100`. Count each event once, after the reference quote and up to and including the latest quote.
- Label the dividend amount separately from the observed price gap. Skip the annotation when dividend data is unavailable. Test date boundaries and multiple dividends.
- Verify X5 for 7–14 December 2026. A move from 2,253.50 to 2,001.50 RUB gives −11.18%. Including the 204 RUB dividend on 11 December gives −2.13%.
