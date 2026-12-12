# Backlog

## Deferred — Use the previous official close for MOEX in `/top`

- Compare the latest available quote with the previous trading day's official close (`PREVLEGALCLOSEPRICE` from MOEX ISS). Update the ranking heading to describe the comparison.
- Keep rolling weekly and monthly rankings and automatic alerts unchanged.
- Verify weekends, holidays, missing closes and delayed quotes. Compare results at the same quote timestamp.
- Regression case for ASTR on 12 December 2026: 174.65 RUB at the previous official close and 175.70 RUB at the time of the broker screenshot give +0.60%. The final trade on 11 December was 175.05 RUB.
