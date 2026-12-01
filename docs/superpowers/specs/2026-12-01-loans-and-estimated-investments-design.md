# Loans and estimated investments — design

Date: 2026-12-01. Status: draft for the owner's review.

## Intent

The owner wants a more complete view of the family finances in the app, and the state of the loans without opening the banking apps. Two kinds
of money have no bank feed: the loans (what is still owed) and an investment that only receives monthly transfers (an IKZE fund). Both can be
configured once and then carried forward from the bank transactions, with a correction from a statement now and then.

The owner will not configure anything by hand: they give the assistant a statement, and the assistant writes the settings over MCP after the
owner confirms them.

## The owner's data (production, 2026-12-01)

- Mortgage, contract `UG 25178769/2019`: about 4,770 PLN on the 4th of each month; the amount changes (variable rate: 4,783.20 → 4,770.16 in Oct).
- Plot loan, contract `UG 51119979/2025`: 2,652.38 PLN on the 4th, fixed. (The owner's spouse sends 2,000 PLN "RATA DZIAŁKA" each month toward
  it; that pays toward the instalment and does not change the debt.)
- Credit Agricole instalments (a mower): 175.25 PLN a month, probably 0%.
- All three are in the category "Raty", a Subscription budget: they are in "Still to pay" today.
- IKZE: transfers to "Gotowe strategie … Emerytura 2045 IKZE": 200 PLN a month from July 2025, 2,000 PLN on 2025-12-27, 500 PLN a month from
  June 2026. Category "Inwestycje i oszczedzanie", not a budget, so they count as spend today. That category also holds money coming in (the
  spouse's "RATA DZIAŁKA", round-ups, interest) and a standing order to a person, so it cannot be the IKZE's transfer category.

## Goals

- **Loans**: each loan shows what is still owed (remaining principal), estimated from its last statement, its interest rate and its payments.
  Details on unfold: instalment, rate, repaid principal and interest this period, last statement and how far the estimate was from it.
- **Estimated investments**: a manual investment account can be marked "estimated": its balance is its last statement plus what was moved in
  since. A new statement corrects it; the difference is market result (as today for a typed value).
- **AI-first configuration**: MCP tools and an MCP prompt to set up loans and estimated investments from a statement, to record later statements
  and rate changes. The UI shows; it does not configure (except delete, below).

## Non-goals

- Loans are **not** in net worth (the properties that secure them are not tracked either), not in free money, not in "Saved", not in the budgets.
- No property values.
- No payment schedules, no payoff projection, no co-payer accounting (the spouse's transfer stays ordinary income).
- No change to how loan payments are budgeted: "Raty" stays a budget.

## Anti-goals

- A loan that changes net worth, free money or "Saved" by accident.
- An estimate that looks measured: an estimated figure is always marked as such, with the date of its statement.
- An MCP write that the owner did not confirm (the prompt's rule, as for categories and tags).

## Approaches

- **A. Loans as a new account type.** The ledger, the archive and the role history would carry them, but every place that sums accounts would have
  to learn to leave them out; one miss puts the mortgage into net worth with no sign. Not chosen.
- **B. Loans as their own small feature; the IKZE as an estimated investment account.** Chosen by the owner. Nothing that sums accounts sees a
  loan. The IKZE reuses the investment account and its transfer category.
- **C. Like B, but the server stores computed balances.** A stored figure goes stale with a late payment or a corrected rate, and the app has no
  scheduler. Not chosen: the figures are computed when read (a few dozen payments).

## Decisions — loans

### Data (new tables)

- `loans(id, name, currency, payment_text, created_at, closed_at NULL)` — `payment_text` recognises its payments (below). `closed_at` hides a
  paid-off loan.
- `loan_rates(loan_id, valid_from DATE, annual_rate_bp INTEGER, PRIMARY KEY (loan_id, valid_from))` — the nominal annual rate in basis points
  (585 = 5.85%), from a day on. A rate change is a new row.
- `loan_statements(loan_id, on_date DATE, principal_cents INTEGER, note TEXT NULL, recorded_at, PRIMARY KEY (loan_id, on_date))` — the remaining
  principal from a statement or the bank's app, at the end of that day.
- References on, children deleted before the loan, in one transaction. Instants in the 24-character form.

### Payments

- A loan's payments are the outflows (amount < 0) whose text (counterparty, remittance, as the search reads it, folded for case and diacritics)
  contains `payment_text`, for example `25178769`. Internal transfers are not payments. The amount is the payment.
- A payment in another currency than the loan's is converted at the rate of its day (`RateTable`). (All three of the owner's loans are PLN.)
- An MCP tool previews which transactions a `payment_text` matches, so the assistant checks it before it writes.

### The estimate (remaining principal)

From the latest statement on or before the day asked for, going forward day by day through the payments after the statement's day:

- interest accrues on the remaining principal: `principal × rate × days / 365` (actual/365), with the rate in force on each day;
- at each payment: interest part = the accrued interest since the last payment or statement (at most the payment), principal part = payment −
  interest part; the remaining principal goes down by the principal part; the accrued interest goes back to zero;
- an overpayment needs no setting: the principal part is simply larger;
- the result is never below zero; at zero the loan shows "paid off".

A loan with no statement has no figure ("no statement yet"). Before its first statement the principal is carried BACK through the payments and
the rates (`before = (after + payment) / (1 + rate × days / 365)` at each payment), marked "est."; before its first matched payment there is no
figure (the loan is not shown for that time). (The owner asked for loans in past periods, 2026-12-01; this replaces the first draft's "no carrying
back".)

`LoanService` holds this computation and the rules; the figures are tested with the owner's kind of data (a variable-rate mortgage, a fixed
loan, a 0% instalment plan).

### What is shown

- **Dashboard, Accounts card**: a group "Loans" below Investments, marked "not in net worth". One row per open loan: name and the remaining
  principal; "est." with the statement date when the figure is carried forward. No change column.
- **Unfold** (click the row): the last payment (the instalment), the rate in force, repaid principal and interest in the current period (the
  payments of the period window, `PeriodWindow`), the last statement (date and amount) and how far the estimate was from it when it was recorded,
  the number of payments since, and "Delete loan" with an in-page confirmation.
- The group's heading row has the total owed. It is not added to anything.

### Past periods (owner's request, 2026-12-01)

- **The Dashboard of a closed period** (the archive) has the Loans group too: each loan's principal at the end of the period's last day, and the
  unfold with that period's repaid principal and interest. A loan with no figure then is not shown.
- **The Periods page**: the expanded row of a period shows the loans at its end: total owed, and repaid principal and interest in the period
  (one line; details per loan in the archive). Not a column, not in net worth or its chart.
- The same computation as the live figure, asked for another day and another period window.

### Correcting

A statement is the correction: the assistant records the principal of a day (`add_loan_statement`). When a statement is recorded, the service
keeps the estimate it replaced for that day, so the unfold can show how far off it was (a check that the rate and the payment text are right).
A rate change is a new `loan_rates` row from its day.

## Decisions — estimated investments

- `accounts.estimated BOOLEAN NOT NULL DEFAULT 0`, allowed only for a manual account of role investment that has a transfer category (the
  service refuses otherwise).
- Balance of an estimated account at an instant = its last balance record on or before that day (the statement), plus what was moved into it
  after the record's day (the net of its transfer categories, with the sign of "moved": a deposit on a spending account adds), up to that day.
  The live balance is the same, up to today.
- Before its first record: the first record carried BACK through what was moved (the rule of `BalanceHistory.carriedBack` for a bank account),
  marked "est." like every figure of such an account (my call, from the builder check: the open period then has a start value, and its market
  result is zero until a statement arrives). The account is made with its first value and date (`create_investment_account` takes them), so it has
  no opening zero record.
- A statement is a balance record (the existing `balance_snapshots`), written by the assistant (`add_investment_statement`) with the day of the
  statement. The market result of a period is then its change less what was moved: zero between statements, and the statement's correction when
  one arrives — as for a typed value today.
- One function computes it (`EstimatedBalances` or an extension of `BalanceHistory`, builder's choice), and every reader of a live or past
  balance of an account goes through it: the accounts list, the daily record, the Periods page, the archive. (Today these read
  `repos.accounts.findAll` in Routes, BudgetSnapshotService, PeriodService and PeriodArchiveService.) The Dashboard marks the balance of an
  estimated account "est." with the statement date.
- The owner's IKZE: an investment account "IKZE" (manual, PLN, estimated), and a NEW category "IKZE" with a rule on the fund's name, as its
  transfer category (my call, from the builder check: "Inwestycje i oszczedzanie" holds other money). The rule applies to all past transfers too
  (since July 2025): they count as moved to savings, not as spend, in the open period. Closed periods keep their figures on the Periods page and
  in the archive, because the category and its link did not exist at their end (settings history).
- No guard in the service against a bad transfer category (one with money coming in, or to other counterparties): the prompt tells the assistant
  to check the category's transactions with `find_transactions` and show them before it proposes the link (my call).

## Decisions — MCP

The owner grants (2026-12-01, "all of that configuring should be AI friendly… use mcp"; the transfer link confirmed separately) these new
powers to a token:

| Tool | Writes | Function |
|---|---|---|
| `list_loans` | no | Loans with settings, rates, statements and the computed state. |
| `preview_loan_payments` | no | The transactions a `payment_text` matches, with dates and amounts. |
| `create_loan` | yes | Name, currency, payment text, first rate, first statement. |
| `update_loan` | yes | Name, payment text, close/open. |
| `set_loan_rate` | yes | A rate from a day on. |
| `add_loan_statement` | yes | The principal at the end of a day. |
| `set_investment_estimated` | yes | Mark a manual investment account estimated (or not). |
| `add_investment_statement` | yes | The value of a manual investment account at the end of a day. |
| `create_investment_account` | yes | A manual investment account with its first value and date (no opening zero). |
| `link_transfer_category` | yes | Makes a category the transfer category of an INVESTMENT account (or removes the link), with a preview of its effect first. Granted by the owner (2026-12-01): investment accounts only. |

Existing tools that the procedure also uses: `find_transactions`, `list_categories`, `create_category`, `create_rule`. No tool deletes a loan or
an account, or touches a bank-fed balance.

New MCP prompt `set_up_from_statement` (`LoansGuide`): read the statement the user gives; find the payments (`preview_loan_payments`); propose the
settings or the new statement as a table; write only what the user confirmed; report the new figures. The same Safety block as the other prompts.

CLAUDE.md (MCP section) and `docs/mcp.md` record the new powers.

## Effects on the rest

- Free money, budgets, daily record, archive: loans none. The IKZE transfers move from spend (a category with no budget) to moved-to-savings:
  free money is unchanged on the day of a transfer (the balance already fell), the plan's own line no longer counts them as unplanned spend, and
  "Saved" grows by 500 a month (the planned saving counts it).
- Net worth and the Periods page: the IKZE is in them (an investment); loans are not.
- Analytics: a view `v_loans` (name, remaining principal, rate) is a builder's option, not required.

## Left to the builder

- Where the loan code lives (`LoanService`, `LoanRepository`, `backend/loans`), the API shape for the Dashboard, the exact MCP schemas.
- How the estimated-investment function plugs into `BalanceHistory`, as long as there is one function.
- The layout of the unfold within the page rules of CLAUDE.md (390 px rule included).
