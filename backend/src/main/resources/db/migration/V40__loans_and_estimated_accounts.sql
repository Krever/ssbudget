-- Loans: what is still owed is estimated from statements, rates and the payments (outflows whose text holds payment_text). A loan is never an
-- account: it is in no sum of accounts (net worth, free money, "Saved"). See LoanService.
CREATE TABLE loans (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    currency TEXT NOT NULL,
    payment_text TEXT NOT NULL,
    created_at TEXT NOT NULL,
    closed_at TEXT
);

-- The nominal annual rate from a day on, in basis points (585 = 5.85%).
CREATE TABLE loan_rates (
    loan_id TEXT NOT NULL REFERENCES loans(id),
    valid_from TEXT NOT NULL,
    annual_rate_bp INTEGER NOT NULL,
    PRIMARY KEY (loan_id, valid_from)
);

-- The remaining principal at the end of a day; estimate_before_cents is what the app estimated for that day before the statement came.
CREATE TABLE loan_statements (
    loan_id TEXT NOT NULL REFERENCES loans(id),
    on_date TEXT NOT NULL,
    principal_cents INTEGER NOT NULL,
    note TEXT,
    estimate_before_cents INTEGER,
    recorded_at TEXT NOT NULL,
    PRIMARY KEY (loan_id, on_date)
);

-- An estimated investment account: its balance is its last balance record plus what was moved into it since (BalanceHistory).
ALTER TABLE accounts ADD COLUMN estimated INTEGER NOT NULL DEFAULT 0;
