-- A period boundary is the end of the day before the boundary's day: one rule for all accounts (BalanceHistory, owner's decision, December 2026).
-- A record taken on the boundary day is thus of the next period.
--
-- A script wrote the balances of a manual account (the market value of an investment) at the instant each period closed, as its end value. Under
-- the day rule those records would fall into the next period. They move to the end of the day before (23:59:59, the milliseconds keep the order of
-- the records of one day), so that they are the end value of the period they were written for, also where that day has a record of its own. A
-- record of a bank account is a sync, and it stays where it is.
UPDATE balance_snapshots
SET recorded_at = date(recorded_at, '-1 day') || 'T23:59:59.' ||
                  printf('%03d', CAST(round((julianday(recorded_at) - julianday(substr(recorded_at, 1, 10))) * 86400) AS INTEGER) * 1000 / 86400) || 'Z'
WHERE account_id IN (SELECT id FROM accounts WHERE balance_source = 'manual')
  AND EXISTS (
    SELECT 1 FROM periods p
    WHERE (substr(p.started_at, 1, 10) = substr(balance_snapshots.recorded_at, 1, 10) AND balance_snapshots.recorded_at <= p.started_at)
       OR (p.ended_at IS NOT NULL AND substr(p.ended_at, 1, 10) = substr(balance_snapshots.recorded_at, 1, 10)
           AND balance_snapshots.recorded_at <= p.ended_at)
  );
