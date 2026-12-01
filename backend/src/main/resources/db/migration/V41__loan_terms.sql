-- How a loan's interest is counted for each payment, and a fixed amount of each payment that lowers no principal (V40 counted days only).
--   interest_basis: 'daily' = principal x rate x days / 365; 'monthly' = principal x rate / 12 for each payment (the rule of mBank's schedules).
--   charge_per_payment_cents: for example the interest of a payment holiday, paid off in equal parts with each instalment.
--   amount_cents: the full credit amount (what was lent), for the part that is still owed; NULL when not known.
ALTER TABLE loans ADD COLUMN interest_basis TEXT NOT NULL DEFAULT 'daily';
ALTER TABLE loans ADD COLUMN charge_per_payment_cents INTEGER NOT NULL DEFAULT 0;
ALTER TABLE loans ADD COLUMN amount_cents INTEGER;

CREATE TRIGGER chk_loans_interest_basis_ins BEFORE INSERT ON loans
WHEN NEW.interest_basis NOT IN ('daily', 'monthly')
BEGIN SELECT RAISE(ABORT, 'loans.interest_basis: not a value of the set'); END;

CREATE TRIGGER chk_loans_interest_basis_upd BEFORE UPDATE OF interest_basis ON loans
WHEN NEW.interest_basis NOT IN ('daily', 'monthly')
BEGIN SELECT RAISE(ABORT, 'loans.interest_basis: not a value of the set'); END;
