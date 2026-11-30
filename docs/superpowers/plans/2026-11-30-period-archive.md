# The Dashboard of a closed period — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Open any closed period as a read-only Dashboard rebuilt as of the end of its last day, with a new history of budget settings and
account roles so the rebuild uses the settings the period had.

**Architecture:** One day rule for balances at a boundary (`BalanceHistory`). Two history tables written in the same transaction as each
settings change. The services that compute "now" (`CategorySummaryService`, `PeriodService`) get an "as of a closed period" variant on the same
code path; a `PeriodArchiveService` assembles one `PeriodDashboard` bundle. On the frontend the Dashboard reads from a `DataService` it is
given; an `ArchivedDataService` built from the bundle feeds it read-only.

**Tech Stack:** Scala 3.9, cats-effect, doobie + SQLite + Flyway, tapir/http4s, circe, Laminar (Scala.js), ScalaTest, Selenium.

**Spec:** `docs/superpowers/specs/2026-11-30-period-archive-design.md`

## Global Constraints

- Curly braces only. `sbt scalafmtAll e2e/scalafmtAll` before each commit. Zero warnings under `SBT_TPOLECAT_CI=1`.
- ASD-STE100 for comments. Rules in services, `Routes` only wires. One DB transaction per multi-step write, in one repository method.
- Time from `AppClock`; instants in the 24-character UTC form.
- The boundary of a closed period P: `PeriodWindow.of(P).until` (start of the close day) — balances, rates, settings and "today" are all "the end
  of the day before it". `lastDay(P) = PeriodWindow.lastLedgerDayBefore(P.endDate)`.
- "No history row at or before T" = the item did not exist at T. Seed rows have `valid_from = 1970-01-01T00:00:00.000Z`.
- Transactions are read as they are now.
- The live Dashboard, Periods page and daily record must give the same results as before, except for the new balance day rule (Task 1).

## Review Focus

1. **A period that is closed on the day it started** (empty window): the archive shows zero spend and the balances at the end of the day before;
   no crash. → test in Task 4.
2. **An archive of a period that ended before the history start**: `settingsKnown = false` and the strip says so. → tests in Tasks 4 and 5.
3. **A category deleted after the period**: the archive has no line for it and does not fail. → test in Task 4.
4. **An account made after the period, or with no record by its end**: left out of the archive; no baseline needed for it. → test in Task 4.
5. **`/periods/<id>` for the open period or an unknown id**: a clear message on the page, not an empty Dashboard. → tests in Tasks 4 (API) and
   5 (page).

---

### Task 1: One day rule for the balance at a boundary

**Files:** Modify `backend/src/main/scala/ssbudget/backend/service/BalanceHistory.scala`; Test `backend/src/test/scala/ssbudget/backend/BalanceHistorySpec.scala` (and the specs of its users that pin old values).

**Interfaces:** `BalanceHistory.asOf(account: AccountId, at: Instant): Option[Long]` keeps its signature. New rule: `lastDay = lastLedgerDayBefore(at)`;
the last record with `dayOf(recordedAt) <= lastDay`, carried forward by the ledger of the days after its day up to `lastDay`; with no such
record, the first record carried back (as today). The doc comment changes with it.

- [ ] **Step 1: Failing test** `"a record on the boundary day, before the instant, is not used"`: records 100.00 on 2026-11-29T19:00Z and 150.00 on
  2026-11-30T06:00Z; ledger +20.00 on 2026-11-29 (after the record: carried as part of the record's day, so not added) and +50.00 on
  2026-11-30; `asOf(acc, 2026-11-30T07:17Z) == Some(10000)`. And `"a record of the day before is carried forward by nothing on its own day"`.
- [ ] **Step 2:** `sbt "backend/testOnly *BalanceHistorySpec"` — FAIL (returns 15000).
- [ ] **Step 3:** Implement the rule.
- [ ] **Step 4:** `sbt backend/test` — fix the expectations of specs that pinned the old mixed rule, each with a one-line reason in the test.
- [ ] **Step 5:** Commit `"one day rule for the balance at a boundary"`.

### Task 2: The history of budget settings and account roles

**Files:**
- Create `backend/src/main/resources/db/migration/V38__settings_history.sql`: tables `category_settings_history`, `account_role_history` (spec §1),
  seed rows (epoch), a one-row table `settings_history_start(started_at TEXT NOT NULL)` with the migration time
  (`strftime('%Y-%m-%dT%H:%M:%fZ','now')` gives the 24-character form), and the two role triggers for `account_role_history.role` (as V34) and
  for `budget_type` / `budget_method` of `category_settings_history`.
- Create `backend/src/main/scala/ssbudget/backend/db/repository/SettingsHistoryRepository.scala`; add `settingsHistory` to `Repositories`.
- Modify `CategoryRepository` (`create`, `update`, `clearTransferAccount`, `deleteWithDependents`, `insert` used by `ClassificationRuleRepository.importAll`),
  `AccountRepository` (`create`, `createWithOpeningBalance`, `update`, `deleteWithHistory`, `delete`), and their callers
  (`CategoryService`, `AccountService`, `CategorizationTools.createCategory`, the rule import in `CategorizationService`) to pass `at: Instant`
  from their `AppClock` (`CategorizationTools` gets the clock through `McpGuide.server`).
- Modify `EnumColumnsSpec` lists if it enumerates trigger columns; `MigrationOnDataSpec` checks the seed rows.
- Test `backend/src/test/scala/ssbudget/backend/db/repository/SettingsHistoryRepositorySpec.scala`.

**Interfaces:**
- `final case class CategorySettings(budgetType: Option[CategoryBudgetType], budget: CategoryBudget, billPayments: Int, transferAccount: Option[AccountId])`
  with `object CategorySettings { def of(c: Category): CategorySettings }` and `def applyTo(c: Category): Category` (backend, `LedgerRows.scala` style file next to the repository).
- `trait SettingsHistoryRepository { def categorySettingsAt(at: Instant): IO[Map[CategoryId, CategorySettings]]; def accountRolesAt(at: Instant): IO[Map[AccountId, AccountRole]]; def startedAt: IO[Instant] }`
  — maps hold only items with a row at or before `at`.
- Writes: a history row is added in the same transaction when the new value differs from the latest row (or there is none). Signatures gain
  `at: Instant`: `create(category, at)`, `update(category, at)`, `clearTransferAccount(account, at)`, `create(account, at)`, `update(account, at)`.
  Deletes remove the history rows first.

- [ ] **Step 1: Failing tests** (`SettingsHistoryRepositorySpec`): `"a create writes the first row"`, `"an update of a setting writes a row; an update of the name only does not"`,
  `"the value at an instant is the latest row at or before it; an item with no row then is not in the map"`, `"clearTransferAccount writes a row for each changed category"`,
  `"delete removes the rows"`, `"the role of an account: create and a change of role"`, `"the seed: existing items count from the epoch; startedAt is the migration time"` (via `MigrationOnDataSpec`).
- [ ] **Step 2:** `sbt "backend/testOnly *SettingsHistoryRepositorySpec"` — FAIL (compile).
- [ ] **Step 3:** Migration, repository, writes, callers.
- [ ] **Step 4:** `sbt "backend/testOnly *SettingsHistoryRepositorySpec *MigrationOnDataSpec *EnumColumnsSpec *DatabaseRulesSpec"`, then `sbt unitTests` — PASS.
- [ ] **Step 5:** Commit `"a history of budget settings and account roles"`.

### Task 3: The Periods page reads roles and transfer links of each period's end

**Files:** Modify `backend/src/main/scala/ssbudget/backend/service/PeriodService.scala` (`summaries` and what it uses); Test `PeriodServiceSpec`.

**Interfaces:** for each period P, accounts take `accountRolesAt(boundary(P))` (an account with no role then is left out) and categories take
`categorySettingsAt(boundary(P))` for `transferAccount`; the open period uses the history at now (= current values).

- [ ] **Step 1: Failing test** `"a role change after a period does not move its saved figure"`: a savings account saves 500.00 in a closed period; then
  it becomes spending (role history row after the period); that period's `savedCents` is still 50000.
- [ ] **Step 2:** run — FAIL. **Step 3:** implement. **Step 4:** `sbt backend/test` — PASS. **Step 5:** Commit `"the periods page reads the roles of each period's end"`.

### Task 4: The archive bundle on the server

**Files:**
- Modify `backend/src/main/scala/ssbudget/backend/service/BudgetQueries.scala` (`CategorySummaryService`), `PeriodService.scala` (`baselines`).
- Create `backend/src/main/scala/ssbudget/backend/service/PeriodArchiveService.scala`.
- Modify `shared/.../api/PeriodDto.scala` (`PeriodDashboard`), `Endpoints.scala` (server + client `periods.dashboard`), `TapirSchemas.scala`, `Routes.scala`.
- Test `backend/src/test/scala/ssbudget/backend/PeriodArchiveServiceSpec.scala`.

**Interfaces:**
- `CategorySummaryService.summaries: IO[List[CategorySummary]]` (live, unchanged results) and `summariesAt(period: Period): IO[List[CategorySummary]]`
  — both on one private path given: today, the period as "current", the closed period before it as "previous", the spend window
  (`PeriodWindow.of(period)`, upper bound `until`), the overrides of that period, and the categories (for the archive: the categories with a
  settings row at the boundary, with `CategorySettings.applyTo`).
- `PeriodService.baselines: IO[List[AccountPeriodBaseline]]` (live) and `baselinesAt(period: Period, accounts: List[Account]): IO[List[AccountPeriodBaseline]]` on one path.
- `final case class PeriodDashboard(period: Period, lastDay: LocalDate, primary: Currency, rates: Map[String, Double], accounts: List[Account],
  baselines: List[AccountPeriodBaseline], categories: List[CategorySummary], freeMoney: List[FreeMoneyPoint], settingsKnown: Boolean) derives Codec.AsObject`
  (`rates`: currency code → rate to primary on `lastDay`, the same shape the frontend's `exchangeRates` uses; `accounts`: balance at the boundary
  (`BalanceHistory.asOf`), role from history, names as now; accounts without a role row or without a balance then are left out).
- `PeriodArchiveService(repos, categorySummaries, periods, clock).dashboard(id: PeriodId): IO[Either[ApiError, PeriodDashboard]]` —
  unknown id → `notFound`; open period → `invalid` ("The open period is the Dashboard itself").
- Endpoint `GET /api/periods/{id}/dashboard` → `PeriodDashboard`, `route(...)`.

- [ ] **Step 1: Failing tests** (`PeriodArchiveServiceSpec`, fixed clock): `"the budget figure uses the settings of the period's end"` (Fixed 1,000.00 at the end,
  changed to 2,000.00 after → archive 100000); `"spend counts transactions as they are now, also one imported after the close"`;
  `"balances are those of the end of the last day: a record on the close day is not used"`; `"rates are those of the last day"`;
  `"a category made after the period, a deleted category, an account made after it: not in the archive"`; `"a period closed on its first day"`;
  `"settingsKnown is false for a period that ended before the history start"`; `"the open period is refused, an unknown id is notFound"`;
  and `"the live summaries and baselines are as before"` (existing `CategorySummary`/baseline specs stay green).
- [ ] **Step 2:** run — FAIL. **Step 3:** implement services, DTO, endpoint, wiring. **Step 4:** `sbt backend/test`, `sbt unitTests` — PASS.
- [ ] **Step 5:** Commit `"the dashboard of a closed period: the server"`.

### Task 5: The Dashboard of a closed period on the page

**Files:**
- Modify `frontend/.../services/DataService.scala`: `def today: LocalDate` on the trait (default today in UTC; the `final` members use it instead
  of `DataService.today`).
- Create `frontend/.../services/ArchivedDataService.scala` (from a `PeriodDashboard`: constant signals; `currentPeriod = Some(period)`;
  `today = lastDay`; writes `Future.failed(...)`).
- Modify `DashboardPage.scala` → the page body takes `(dataService: DataService, archive: Option[PeriodDashboard])`; `PlanCard(dataService, readOnly)`.
  Live: `DashboardPage()` passes `DataService.instance` and `None`.
- Create `frontend/.../pages/PeriodDashboardPage.scala` (loads `periods.dashboard(id)`; shows the error text on failure).
- Modify `Page.scala` (`case class PeriodDashboard(id: String)`), `Router.scala` (`/periods/<id>`), `Main.scala` (render), `PeriodsPage.scala`
  (a link "Dashboard at the end →" in the expanded row of a closed period), `ApiClient.scala` (`periods.dashboard`).
- Test `e2e/src/test/scala/ssbudget/e2e/PeriodArchiveSpec.scala`.

**Interfaces:** archive strip text: `"<start> – <last day>, closed <close day> · as at the end of the period"`, a link `"← back to now"`, and when
`!settingsKnown`: `"Budget settings from before <history start> are not known: the oldest known settings are used."` Hidden in the archive:
Copy Summary, WhatsApp, Edit Balances, the planned-saving control, the Plan card's Paid / override / remaining edit, the inbox.

- [ ] **Step 1: Failing e2e** (`PeriodArchiveSpec`): seed a closed period with a Fixed budget (1,000.00), spend 300.00 in it, a savings account; close; change
  the budget to 2,000.00; open the period from the Periods page → the Plan line shows 1,000.00 expected and 300.00 spent, the strip is there,
  no "Edit Balances", no "To categorize"; `/periods/<open id>` shows the refusal text.
- [ ] **Step 2:** `sbt "e2e/testOnly *PeriodArchiveSpec"` — FAIL. **Step 3:** implement. **Step 4:** `sbt unitTests`, `sbt "e2e/testOnly *PeriodArchiveSpec *Dashboard* *Periods*"` — PASS.
- [ ] **Step 5:** Commit `"the dashboard of a closed period: the page"`.

### Task 6: Docs, full check, review

- [ ] CLAUDE.md: Core Concepts (settings history; archive as of the end of the last day; transactions as now), Period boundary (the balance day rule),
  Database rules (history rows in the same transaction).
- [ ] `sbt scalafmtAll e2e/scalafmtAll`, strict compile, `sbt unitTests`, `sbt e2e/test` — all PASS. Commit.
- [ ] Final whole-branch review (fresh reviewer); fix Critical/Important with a failing test first.
- [ ] Ask the owner before deploying (the USD-change commit `123a912` goes with it).
