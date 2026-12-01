# Loans and estimated investments — Implementation Plan

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Loans (remaining principal estimated from statements, rates and matched payments) shown on the Dashboard, in the closed-period archive
and on the Periods page; manual investment accounts that carry their balance forward from transfers; MCP tools and a prompt to configure both.

**Architecture:** A `LoanService` with a pure `LoanMath` computes a loan's state for any day and period window from three small tables. Loans are
never accounts. An "estimated" investment account gets its balance from `BalanceHistory`, whose ledger for such an account is the net of its
transfer categories; one `AccountReads` gives every reader the live balances. MCP `LoansTools` + `LoansGuide` write through the services.

**Tech Stack:** Scala 3.9, doobie + SQLite + Flyway, tapir/http4s, circe, Laminar, ScalaTest, Selenium.

**Spec:** `docs/superpowers/specs/2026-12-01-loans-and-estimated-investments-design.md`

## Global Constraints

- Curly braces; `sbt scalafmtAll e2e/scalafmtAll`; zero warnings under `SBT_TPOLECAT_CI=1`; ASD-STE100 comments; rules in services, Routes wires.
- Time from `AppClock`; instants 24 characters; a multi-step write is one transaction in one repository method.
- Loans are in no sum of accounts: not net worth, free money, "Saved", budgets, daily record.
- A day of a transaction: `PeriodWindow.dayOf(bookedAt)`. A period window: `PeriodWindow.of(p)`.
- Payment text match: `TransactionSearch.fold(text).contains(TransactionSearch.fold(paymentText))`, outflows only, not internal.
- Interest: actual/365, the rate in force on each day, rounded to the cent at each payment (`Math.round`); principal never below 0.
- Every estimated figure carries `estimated = true` and is shown with "est.".

## Review Focus

1. **A payment text that also matches an incoming transfer** (a refund mentioning the contract): only outflows count. → `LoanMathSpec` / `LoanServiceSpec`.
2. **A statement dated on a payment day**: the statement is the end of that day, so that payment is in it and is not applied again. → `LoanMathSpec`.
3. **A rate change between two payments**: each day's interest uses that day's rate. → `LoanMathSpec`.
4. **A second statement for the same day** replaces the first (and keeps the estimate it replaced). → `LoanServiceSpec`.
5. **`set_investment_estimated` on a bank-fed account, a non-investment, or one with no transfer category**: refused with a text. → `EstimatedInvestmentSpec`.

---

### Task 1: Loan data and computation

**Files:** Create `V40__loans_and_estimated_accounts.sql` (tables `loans`, `loan_rates`, `loan_statements` per spec, with `loan_statements.estimate_before_cents INTEGER NULL`; and `ALTER TABLE accounts ADD COLUMN estimated INTEGER NOT NULL DEFAULT 0`), `shared/.../model/Loan.scala`, `backend/.../db/repository/LoanRepository.scala` (+ `Repositories.loans`), `backend/.../service/LoanMath.scala`, `backend/.../service/LoanService.scala`. Tests: `LoanMathSpec` (pure), `LoanServiceSpec` (RepositorySpec).

**Interfaces (produces):**
- shared: `LoanId` (StringId); `Loan(id, name, currency, paymentText, createdAt: Instant, closedAt: Option[Instant])`; `LoanRate(validFrom: LocalDate, annualRateBp: Int)`;
  `LoanStatement(onDate: LocalDate, principalCents: Long, note: Option[String], estimateBeforeCents: Option[Long])`;
  `LoanState(loan: Loan, principalCents: Option[Long], estimated: Boolean, statement: Option[LoanStatement], rateBp: Option[Int], lastPaymentCents: Option[Long], repaidCents: Long, interestCents: Long, paymentsSinceStatement: Int, paidOff: Boolean)` — all `derives Codec.AsObject`.
- `LoanMath`: `final case class Payment(day: LocalDate, cents: Long)`; `def principalAt(day: LocalDate, statements: List[LoanStatement], rates: List[LoanRate], payments: List[Payment]): Option[(Long, Boolean)]` (principal, estimated) — forward from the latest statement ≤ day; before the first statement carried back; None before the first payment (when there is no statement on or before) or with no statement; `def split(from: LocalDate, to: LocalDate, ...): (repaid: Long, interest: Long, count: Int)` for the payments in `[from, to]`.
- `LoanRepository`: `findAll`, `findById`, `create(loan, rate, statement)` (one transaction), `update(loan)`, `setRate(id, rate)` (upsert), `addStatement(id, statement)` (upsert by day), `deleteWithChildren(id)`, `rates(id)`, `statements(id)`.
- `LoanService(repos, clock)`: `def states(day: LocalDate, window: PeriodWindow): IO[List[LoanState]]` (open loans with a figure on `day`); `def live: IO[List[LoanState]]` (today; current period window, or the month when none); writes `create`, `update`, `setRate`, `addStatement` (stores `estimateBeforeCents` = the estimate for that day before the write), `delete` — `IO[Either[ApiError, _]]`; `def payments(loan): IO[List[LoanMath.Payment]]` and `def preview(paymentText: String): IO[List[BankTransaction-like row]]` for MCP.

- [ ] **Step 1: Failing tests** — `LoanMathSpec`: "a 0% loan goes down by each payment"; "a fixed-rate loan: interest is principal × rate × days / 365 since the last payment, the rest is principal" (100,000.00 at 6.00%, statement 2026-01-04, payment 1,000.00 on 2026-02-04 (31 days): interest = round(10,000,000 × 600 × 31 / (10,000 × 365)) = 50,959 cents, principal 490.41 → 99,509.59; interest is rounded to the cent at each payment); "a payment on the statement day is in the statement"; "a rate change between payments splits the interest by day"; "an overpayment lowers the principal by all but the interest"; "carried back before the first statement: (after + payment) / (1 + r·d/365)"; "no figure before the first payment"; "never below zero; paid off at zero". `LoanServiceSpec`: "payments are the outflows whose text holds the payment text; incoming and internal ones are not"; "a second statement of a day replaces the first and keeps the estimate it replaced"; "states of a past day and window give that period's repaid and interest"; "a loan is in no account sum" (accounts list and net worth figures unchanged — assert `repos.accounts.findAll` untouched and `PeriodService.summaries` same before/after a loan).
- [ ] **Step 2:** `sbt "backend/testOnly *LoanMathSpec *LoanServiceSpec"` — FAIL (compile).
- [ ] **Step 3:** Implement. Tapir schemas for the new shared types.
- [ ] **Step 4:** run them, `sbt "backend/testOnly *MigrationOnDataSpec *DatabaseRulesSpec"`, `sbt unitTests` — PASS.
- [ ] **Step 5:** Commit `"loans: tables, computation, service"`.

### Task 2: Loans on the Dashboard

**Files:** Endpoints (`loans.list: Secured[Unit, List[LoanState]]` GET `/api/loans`; `loans.delete: Secured[LoanId, Unit]`), Routes, ApiClient, `DataService` (`def loans: Signal[List[LoanState]]`; `ApiDataService` loads it with the rest; `ArchivedDataService` from the bundle in Task 5 — `Nil` until then), `DashboardPage` accounts card (group "Loans" below Investments: heading with total owed and "not in net worth"; row: name, principal, "est. <statement date>"; click unfolds details per spec; "Delete loan" with in-page confirm, live only), `app.css` if needed. Test: `e2e/.../LoansSpec.scala`.

- [ ] **Step 1: Failing e2e** — seed a loan via `TestServers.repos.loans.create` (rate 6%, statement 30 days ago 100,000.00) and a matching payment → the Accounts card shows "Loans", the loan's principal and "est."; unfolding shows the instalment and the rate; net worth text unchanged from before the seed (read it first); delete with confirm removes the row.
- [ ] **Step 2:** run — FAIL. **Step 3:** implement. **Step 4:** `sbt unitTests`, `sbt "e2e/testOnly *LoansSpec *Dashboard* *PhoneWidthSpec"` — PASS. **Step 5:** Commit `"loans on the dashboard"`.

### Task 3: Estimated investment accounts

**Files:** `Account` gets `estimated: Boolean = false` (repository columns), `BalanceHistory.load` adds, for each estimated account, the daily net of the transactions of its transfer categories (sign of "moved": minus the amount) to its ledger; create `backend/.../service/AccountReads.scala` (`all: IO[List[Account]]` — accounts with the balance of an estimated account replaced by `history.asOf(id, startOf(today + 1))`); use it in Routes `accounts.list`, `BudgetSnapshotService`, `PeriodService` (both reads), `PeriodArchiveService` keeps `BalanceHistory`. `AccountService.setEstimated(id, on: Boolean)` (refuses: not manual, not investment, no transfer category when turning on), `AccountService.createInvestment(name, currency, value, day)` (manual investment with a first record at the end of `day`, no zero record), `AccountService.addStatement(id, value, day)` (manual investment only; record at the end of `day`, i.e. `startOf(day+1) − 1 ms`). Dashboard: "est. <date of last record>" under an estimated account's balance. Tests: `backend/.../EstimatedInvestmentSpec.scala`.

- [ ] **Step 1: Failing tests** — "the balance is the last statement plus what was moved in since" (statement 5,000.00 on day 1, transfers −500.00 on spending accounts in its transfer category on days 5 and 35 → 6,000.00 live); "before the first statement it is carried back through the transfers"; "the market result is zero between statements, and the correction when a statement arrives" (PeriodService open period figures); "setEstimated refuses a bank-fed account, a non-investment, and one with no transfer category"; "createInvestment writes no zero record".
- [ ] **Step 2:** run — FAIL. **Step 3:** implement. **Step 4:** `sbt backend/test`, `sbt unitTests` — PASS. **Step 5:** Commit `"estimated investment accounts"`.

### Task 4: MCP tools and the prompt

**Files:** Create `backend/.../mcp/LoansTools.scala`, `backend/.../mcp/LoansGuide.scala`; modify `McpGuide.scala` (tools, prompt, instructions name the third prompt), `docs/mcp.md`, CLAUDE.md MCP section. Test: `backend/.../mcp/LoansToolsSpec.scala` (helpers as in `TaggingToolsSpec`).

**Interfaces:** tools of the spec's table: `list_loans`, `preview_loan_payments(paymentText)`, `create_loan(name, currency, paymentText, annualRatePercent, statementDate, principal)`, `update_loan(loanId, name?, paymentText?, closed?)`, `set_loan_rate(loanId, from, annualRatePercent)`, `add_loan_statement(loanId, date, principal, note?)`, `create_investment_account(name, currency, value, date)`, `set_investment_estimated(accountId, estimated)`, `add_investment_statement(accountId, date, value)`, `link_transfer_category(categoryId, accountId | null)` — investment accounts only, through `CategoryService` (history kept); `preview` flag returns the transactions of the category and what would change (count, net) without writing. Amounts as decimal strings like the other tools. Prompt `set_up_from_statement` (spec's procedure + Safety block).

- [ ] **Step 1: Failing tests** — tools/list has the ten (and no delete); create → list shows principal; preview_loan_payments lists the matching outflows only; link_transfer_category refuses a non-investment account and writes nothing with `preview: true`; set_investment_estimated refusal text; prompts/list has the three prompts.
- [ ] **Step 2:** run — FAIL. **Step 3:** implement. **Step 4:** `sbt "backend/testOnly *LoansToolsSpec *McpRoutesSpec *TaggingToolsSpec"` — PASS (update McpRoutesSpec's tool list). **Step 5:** docs; commit `"MCP: loans and estimated investments"`.

### Task 5: Loans in past periods

**Files:** `PeriodDashboard.loans: List[LoanState]` (`PeriodArchiveService` asks `LoanService.states(lastDay, PeriodWindow.of(p))`); `ArchivedDataService.loans`; archived Dashboard shows the group read-only (no delete). `PeriodSummary` gets `loansOwedEndCents: Option[Long]`, `loansRepaidCents: Long`, `loansInterestCents: Long` (PeriodService asks LoanService for each period: day = last day, or today for the open one; window = the period's); Periods page expanded row: one line "Loans at the end: X owed · Y repaid · Z interest" when owed is defined. Tests: `PeriodArchiveServiceSpec` ("the archive has the loans at the period's end"), `PeriodServiceSpec` ("a period row has the loans at its end; net worth unchanged"), e2e in `PeriodArchiveSpec` (the group in the archive).

- [ ] **Step 1: Failing tests** as listed. **Step 2:** run — FAIL. **Step 3:** implement. **Step 4:** `sbt unitTests`, `sbt "e2e/testOnly *PeriodArchiveSpec *Period*"` — PASS. **Step 5:** Commit `"loans in past periods"`.

### Task 6: Docs, full check, review

- [ ] CLAUDE.md: Core Concepts "Loans" and "Estimated investment accounts" (what is counted where; carried back; statements), Data Model.
- [ ] Full check: format, strict compile, `sbt unitTests`, `sbt e2e/test`.
- [ ] Final whole-branch review (fresh reviewer); fix Critical/Important test-first.
- [ ] Ask the owner before deploying; then set up the owner's loans and IKZE over MCP from their statements, with their confirmation.
