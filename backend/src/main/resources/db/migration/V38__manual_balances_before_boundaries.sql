-- A period boundary is the end of the day before the boundary's day: one rule for all accounts (BalanceHistory, owner's decision, December 2026).
-- A record taken on the boundary day is thus of the next period.
--
-- A script wrote the balances of a manual account (the market value of an investment) at the instant each period closed, as its end value. Under
-- the day rule those records would fall into the next period. They move into the last minute of the day before, so that they are the end value of
-- the period they were written for, also where that day has a record of its own. The time of day t (whole seconds, at most 86399) maps to
-- t × 60000 / 86400 milliseconds of that minute: the records of one day keep their order (two records less than 1.44 s apart could meet), and the
-- result is never 24:00.
--
-- The accounts are those that are manual NOW. An account that was linked to a bank before and is manual now would have its old syncs of a boundary
-- day moved too, to the end of the day before; on the production data of December 2026 only the 18 script records of one account match.
UPDATE balance_snapshots
SET recorded_at = date(recorded_at, '-1 day') || 'T23:59:' ||
                  printf('%02d.%03d',
                         (min(CAST(round((julianday(recorded_at) - julianday(substr(recorded_at, 1, 10))) * 86400) AS INTEGER), 86399) * 25 / 36) / 1000,
                         (min(CAST(round((julianday(recorded_at) - julianday(substr(recorded_at, 1, 10))) * 86400) AS INTEGER), 86399) * 25 / 36) % 1000)
                  || 'Z'
WHERE account_id IN (SELECT id FROM accounts WHERE balance_source = 'manual')
  AND EXISTS (
    SELECT 1 FROM periods p
    WHERE (substr(p.started_at, 1, 10) = substr(balance_snapshots.recorded_at, 1, 10) AND balance_snapshots.recorded_at <= p.started_at)
       OR (p.ended_at IS NOT NULL AND substr(p.ended_at, 1, 10) = substr(balance_snapshots.recorded_at, 1, 10)
           AND balance_snapshots.recorded_at <= p.ended_at)
  );
