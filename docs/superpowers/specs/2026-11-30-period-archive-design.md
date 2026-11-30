# The Dashboard of a closed period — design

Date: 2026-11-30. Status: approved by the owner, 2026-11-30.

## Intent

When a period is closed, the Dashboard moves to the new period, and the owner has no way to see the old one as it was just before the close:
what was spent against each budget, the accounts at the end, free money and its projection chart. The Periods page has a summary row and the
free-money chart of each period, but not the Plan card or the accounts ledger.

The owner wants to open a closed period and see **the Dashboard as it was at the end of the period** ("the Dashboard before clicking the close button"), read-only.

## Goals

- From the Periods page, open any closed period as a Dashboard: the headline, the Free money card with its chart and projection, the Accounts
  ledger (balances at the end, the change of the period, saved, market result, net worth) and the Plan card (each budget: expected, spent,
  remaining).
- The figures are rebuilt when the page opens, as of **the end of the period's last day** (the end of the day before the close day).
- From now on the app keeps a history of the settings that change these figures, so that a rebuild uses the settings the period had, not the
  settings of today.

## Non-goals

- No frozen copy of the Dashboard (the owner chose a rebuild; see Approaches).
- Transactions count **as they are now** (owner's decision): a card payment booked after the period ended but dated in the period counts, and so does
  a later category correction. No history of transaction categories or of import times.
- No edits in the archive: no balance edit, no "Paid"/override, no planned-saving edit, no category change, no inbox.
- No archive of the open period: the live Dashboard is that.
- No history of the names or colours of categories, or of account names: the archive shows today's names.

## Anti-goals

- An archive that silently uses today's settings for a period from before the history began. When a period ends before the history starts,
  the page says so.
- Any control in the archive that writes to the current period.
- A second copy of the Dashboard's page code that drifts from the live one.

## Approaches

- **A. Save the Dashboard at the close.** Exact, but only for periods closed after the change. Not chosen.
- **B. Rebuild on demand, with a history of the settings.** Chosen by the owner, with transactions as they are now. Works for every closed
  period. Exact for the settings from the day the history starts; older periods use the oldest settings known, and the page says so.
- **C. Both.** The most work; not chosen.

## Decisions

### 1. The history of the settings (new tables, V38)

Two settings change the figures of a past Dashboard and today exist only as their current value:

- **The budget settings of a category**: `budget_type`, `budget_method`, `budget_lookback_months`, `budget_fixed_cents`, `bill_payments`,
  `transfer_account_id`. They decide which categories are budgets, their monthly figure and how it is spread over the period.
- **The role of an account** (spending / holding / savings / investment). It decides the group of an account in the ledger, and so the
  figures of each group (spendable, saved, moved, market result).

Tables (one row each time the value changes; the row holds the whole value, from that moment on):

- `category_settings_history(category_id REFERENCES categories(id), valid_from TEXT, budget_type, budget_method, budget_lookback_months,
  budget_fixed_cents, bill_payments, transfer_account_id, PRIMARY KEY (category_id, valid_from))`
- `account_role_history(account_id REFERENCES accounts(id), valid_from TEXT, role, PRIMARY KEY (account_id, valid_from))`

Rules:

- The migration writes one row per existing category and account, with `valid_from` = `1970-01-01T00:00:00.000Z` (the seed). It also records
  the moment the history starts (`analytics_state`-like key, or a one-row table: builder's choice) — the "history start".
- Every write that changes one of these values (category create / update / budget settings, the transfer link, the "make ordinary" of
  transfer categories when an account is deleted or changes role, account create / update) writes the new history row **in the same database
  transaction** as the change, in the repository method (CLAUDE.md: a write of more than one step is one transaction). A write that does not
  change the value writes no row.
- The value at an instant T = the row with the greatest `valid_from` ≤ T. **No row at or before T means the item did not exist at T** (my
  call, from the builder check): a category made after the period ended is not a budget in that archive, and an account made after the period ended is left
  out of it, even when its bank ledger could carry a balance back. The seed rows (`valid_from` = epoch) make every item that exists at the
  migration count as existing in all earlier periods.
- Deleting a category or an account deletes its history rows first (foreign keys are on).
- The role column of `account_role_history` is a column of a fixed set: it gets the two triggers of V34, and `EnumColumnsSpec` covers it. The
  same for `budget_type` / `budget_method` if those columns have triggers in `categories`.
- Instants in the 24-character UTC text form (`DoobieMeta`).

### 2. The moment of the rebuild

"As of" = **the end of the period's last day**: the boundary that `PeriodWindow` already defines (the day a period is closed belongs to the
next period). The owner chose this over the instant of the close: balances and transactions then stop at the same point, and the archive agrees
with the Periods page. Everything the live Dashboard reads from "now" reads that boundary instead:

- **Today** (days left, day N, elapsed fraction, which months are complete for a budget's statistic) = the period's last day.
- **Balances** = the balance at the end of the last day, by the rule the Periods page already uses for a period's end balance
  (`BalanceHistory`, `PeriodWindow`). A paycheck or a payment on the close day is not in it: it belongs to the next period. An account with no
  record and no ledger by then is left out.
- **Rates** = the rate of the last day (`RateTable`), not the latest.
- **Settings** = the history at the boundary (section 1). A settings change made on the close day, before the close, is of the next period.
- **The period's own data** as stored: planned saving, expected end, the manual overrides of that period, the daily free-money record of that
  period (closed periods keep what they were recorded with).
- **Transactions** as they are now (non-goal above), in the window of that period (`PeriodWindow`).

### 2a. One boundary rule for balances (owner's decision, 2026-11-30)

`BalanceHistory.asOf(account, at)` is the one function for the balance at a period boundary (Periods page, baselines, daily record, and now
the archive). Today its rule is mixed: a balance recorded on the boundary day before the instant `at` is used as it is, while the ledger part
stops at the end of the day before. A sync on the close morning thus puts that morning's bookings into the old period's end balance.

It becomes a pure day rule: **the balance at the end of day D (= the day before the boundary instant) is the last record taken on or before
day D, carried forward by the ledger of the later days up to D; with no such record, the first record carried back by the ledger** (as today).
A record taken on the boundary day is not used for the old period's end. Every boundary is then "the end of the last day".

Effects, accepted by the owner: a morning sync on the close day no longer refines an end balance; the end balances of past periods whose close
day had an early record, and the baseline of the open period, can move a little. The recorded days of closed periods (`daily_budget_snapshots`)
do not change. `BalanceHistorySpec` and the tests of its users are updated to the new rule; a new test pins it (a record on the boundary day
before the instant is not used).

### 3. Server: one read

`GET /api/periods/{id}/dashboard` → `PeriodDashboard`, the inputs the Dashboard needs, in the shapes the live Dashboard already uses:

- the period; the primary currency; the rates of the period's last day;
- the accounts as of the end of the period (balance, currency, role from the history; names as now);
- the period baselines (`AccountPeriodBaseline`: start balance, moved, currency effect) for that period;
- the category summaries (`CategorySummary`) as of the end of the period: budget figure from the settings at the end and the months complete on the last day,
  spend in the period window, overrides of the period, previous period = the closed period before it;
- the free-money points of the period (`FreeMoneyPoint`), and anything else the Free money card reads for its chart and projection;
- `settingsKnown: Boolean` — false when the period ended before the history start.

A request for the open period, or an unknown id, is refused (`invalid` / `notFound`).

The logic is in the services, not in `Routes`: today's `CategorySummaryService.summaries` (in `BudgetQueries.scala`) and
`PeriodService.baselines` are built around "the current period and now". They get one parameter — the period and the instant to compute for —
and the live paths call them with the current period and now. One code path for both; the live results must not change (the existing tests
stay green). A new `PeriodArchiveService` assembles the bundle.

### 3a. The Periods page agrees with the archive (my call, from the builder check)

`PeriodService.summaries` (the Periods page rows and the net-worth chart) reads today's account roles and transfer links. It changes to read
them from the history at each period's end, by the same look-up as the archive, so that "Saved", "moved" and the market result of one period
are the same on both pages. Both use the same boundary (section 2), so the figures are equal.

### 4. Frontend: the same Dashboard, read-only

- The Dashboard page and its cards (`DashboardPage`, `PlanCard`, the accounts card, `FreeMoneyChart`) read from a `DataService` that they are
  given, not from `DataService.instance` directly. The live page gives the instance; the archive gives an `ArchivedDataService` built from one
  `PeriodDashboard`: its signals are constant, its "today" is the period's last day, and its writes fail (they are never reached: see below).
- The derived figures (`final` members of `DataService`: free money, saved, market result, still to pay, …) then work unchanged on the archived
  inputs.
- New page `Page.PeriodDashboard(id)`, route `/periods/{id}`. Entry: a link on each closed period of the Periods page (in its expanded row:
  "Dashboard at the close →").
- In the archive: a strip at the top — the period's dates, "closed <date>, as at the end of the period", a link back to the live Dashboard; and, when
  `settingsKnown` is false, "Budget settings before <history start> are not known; today's oldest settings are used."
- Hidden in the archive: Edit Balances, Refresh / Sync, the planned-saving edit, the Plan card's Paid/override controls, the inbox (To
  categorize), the share buttons, any link that would change data. Links to the Transactions page (category drill-down) stay: they open the
  period's window as today.

### 5. Tests

- Repository: each settings write adds its history row in the same transaction; no row when the value did not change; delete removes the rows.
- Migration on data (`MigrationOnDataSpec`): the seed rows exist for existing categories and accounts.
- Service: a category or an account made after the period ended is not in the archive; the Periods row of a period reads the roles at its end;
  an archived period keeps the budget figure of its settings after a later settings change; a role change after the period ended does not move
  an account between groups in the archive; a transaction booked after the period ended but dated in the period counts; the live summaries and
  baselines are as before.
- Browser: close a period, change a budget's settings, open the archive → the old budget figure, no write controls, the strip.

## Left to the builder

- Where the history start is stored; the exact names of the new types and the parameter shape ("as of" value).
- The layout of the strip, within the page frame rules of CLAUDE.md.
- Whether the archive loads one bundle or several reads, as long as the logic stays in services.

## CLAUDE.md changes (with the work)

- Core Concepts: the settings history (what is kept, from when) and the archive (rebuilt as of the end of the period, transactions as now).
- Database rules: the history rows are written in the same transaction as the change.
