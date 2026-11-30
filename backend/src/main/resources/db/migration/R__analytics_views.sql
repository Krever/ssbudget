-- Reporting views for Metabase — a REPEATABLE migration.
--
-- These are derived artifacts, not state: they must always match the current schema. Flyway re-runs a
-- repeatable migration whenever its checksum changes, so editing this file is enough to update them —
-- unlike a versioned migration, which would leave the views stale until someone remembered to write
-- the next one. (V20 created them originally and also created analytics_state, which IS state and so
-- stays versioned.)
--
-- The app schema is optimised for the app: money is integer cents, timestamps are ISO strings, and
-- everything interesting needs a join. These views are the semantic layer Metabase explores instead:
-- major-unit amounts, resolved names, ISO dates.
--
-- Two things are deliberate:
--   * amounts are multiplied by 1.0 so Metabase's value-based type inference sees a float even when
--     a column happens to be all zeros in the sample it reads;
--   * dates stay ISO-8601 text (SQLite has no date type). Metabase syncs them as text and the
--     provisioner applies a `Coercion/ISO8601->Date` to each, which is what makes time-series
--     grouping and date filters work.

-- V33 drops these views before it makes two tables again; this file then makes them again.

DROP VIEW IF EXISTS v_transactions;
CREATE VIEW v_transactions AS
SELECT
  t.id                                    AS id,
  date(t.booked_at)                       AS booked_on,
  strftime('%Y-%m', t.booked_at)          AS month,
  t.amount_cents * 1.0 / 100              AS amount,
  CASE WHEN t.amount_cents < 0 THEN -t.amount_cents * 1.0 / 100 ELSE 0.0 END AS outflow,
  CASE WHEN t.amount_cents > 0 THEN  t.amount_cents * 1.0 / 100 ELSE 0.0 END AS inflow,
  t.currency                              AS currency,
  COALESCE(c.name, 'Uncategorized')       AS category,
  t.counterparty_name                     AS counterparty,
  t.remittance                            AS description,
  CASE WHEN t.is_internal = 1 THEN 'yes' ELSE 'no' END AS internal_transfer,
  COALESCE(t.category_source, 'none')     AS category_source,
  t.status                                AS status,
  t.note                                  AS note
FROM bank_transactions t
LEFT JOIN categories c ON c.id = t.category_id;

DROP VIEW IF EXISTS v_transaction_tags;
CREATE VIEW v_transaction_tags AS
SELECT
  g.name                                  AS tag,
  t.id                                    AS transaction_id,
  date(t.booked_at)                       AS booked_on,
  t.amount_cents * 1.0 / 100              AS amount,
  t.currency                              AS currency,
  COALESCE(c.name, 'Uncategorized')       AS category,
  t.counterparty_name                     AS counterparty,
  t.remittance                            AS description
FROM transaction_tags tt
JOIN tags g ON g.id = tt.tag_id
JOIN bank_transactions t ON t.id = tt.transaction_id
LEFT JOIN categories c ON c.id = t.category_id;

DROP VIEW IF EXISTS v_monthly_category_spend;
CREATE VIEW v_monthly_category_spend AS
SELECT
  month,
  category,
  ROUND(SUM(outflow), 2) AS spend,
  COUNT(*)               AS transactions
FROM v_transactions
WHERE internal_transfer = 'no' AND outflow > 0
GROUP BY month, category;

DROP VIEW IF EXISTS v_accounts;
CREATE VIEW v_accounts AS
SELECT
  a.name                    AS name,
  a.role                    AS role,
  a.currency                AS currency,
  a.balance_cents * 1.0 / 100 AS balance,
  a.balance_source          AS balance_source,
  a.balance_updated_at      AS balance_updated_at
FROM accounts a;

DROP VIEW IF EXISTS v_daily_budget;
CREATE VIEW v_daily_budget AS
-- Free money is computed ONCE, in the inner select, and everything derived from it reads the alias — SQLite can't
-- reference an output alias in the same SELECT, which is the only reason for the nesting. It is deliberately not a
-- stored column: the terms are the record, so a dip can always be traced to the term that caused it.
-- BudgetSnapshotServiceSpec holds this expression to the Scala one in DailyBudgetSnapshot, so the two cannot drift.
SELECT
  b.*,
  CASE WHEN b.days_remaining > 0 THEN b.free_money / b.days_remaining END AS daily_budget
FROM (
  SELECT
    s.on_date                                    AS on_date,
    strftime('%Y-%m', s.on_date)                 AS month,
    s.currency                                   AS currency,
    s.spendable_cents          * 1.0 / 100       AS spendable,
    s.planned_to_pay_cents     * 1.0 / 100       AS planned_to_pay,
    s.planned_to_receive_cents * 1.0 / 100       AS planned_to_receive,
    s.budgets_to_spend_cents   * 1.0 / 100       AS budgets_to_spend,
    s.budgets_to_receive_cents * 1.0 / 100       AS budgets_to_receive,
    (s.planned_to_pay_cents     + s.budgets_to_spend_cents)   * 1.0 / 100 AS still_to_pay,
    (s.planned_to_receive_cents + s.budgets_to_receive_cents) * 1.0 / 100 AS still_to_receive,
    -- What the period's planned saving takes from free money on the day (see V27): the part not yet moved to savings, or, when negative, the
    -- excess above the plan that waits in savings for bills.
    s.saving_reserve_cents * 1.0 / 100           AS saving_reserve,
    (s.spendable_cents
       + s.planned_to_receive_cents + s.budgets_to_receive_cents
       - s.planned_to_pay_cents     - s.budgets_to_spend_cents
       - s.saving_reserve_cents) * 1.0 / 100 AS free_money,
    s.savings_cents * 1.0 / 100                  AS savings,
    -- Since the period's first day, by the bank ledger (see V26): what the spending accounts moved in all, and the part of it that came from
    -- outside the plan. NULL-safe, because rows from before V26 have these empty until the app fills them.
    COALESCE(s.ledger_cents, 0)           * 1.0 / 100 AS ledger,
    COALESCE(s.from_savings_cents, 0)     * 1.0 / 100 AS from_savings,
    COALESCE(s.unplanned_income_cents, 0) * 1.0 / 100 AS unplanned_income,
    -- Derived, not read from the stored `days_remaining` column: a period's expected end is editable, and a chart that kept the figure captured on
    -- the day would disagree with the Dashboard the moment a date was corrected. NULL with no period, exactly as the stored column was.
    CAST(julianday(p.expected_end) - julianday(s.on_date) AS INTEGER) AS days_remaining,
    s.source                                     AS source,
    date(p.started_at)                           AS period_start,
    p.expected_end                               AS period_expected_end
  FROM daily_budget_snapshots s
  LEFT JOIN periods p ON p.id = s.period_id
) b;
