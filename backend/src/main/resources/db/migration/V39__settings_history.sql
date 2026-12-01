-- The history of the settings that change the figures of a past Dashboard (the Dashboard of a closed period): the budget settings of a category
-- and the role of an account. One row each time the value changes, with the whole value from that moment on. The value at an instant is the row
-- with the greatest valid_from at or before it; no row then means that the item did not exist then.
--
-- The rows are written in the same transaction as the change (CategoryRepository, AccountRepository). The seed rows below have the epoch as
-- valid_from: what exists now counts as it is now for all the time before the history started.
CREATE TABLE category_settings_history (
    category_id TEXT NOT NULL REFERENCES categories(id),
    valid_from TEXT NOT NULL,
    budget_type TEXT,
    budget_method TEXT NOT NULL,
    budget_lookback_months INTEGER,
    budget_fixed_cents INTEGER,
    bill_payments INTEGER NOT NULL,
    transfer_account_id TEXT,
    PRIMARY KEY (category_id, valid_from)
);

CREATE TABLE account_role_history (
    account_id TEXT NOT NULL REFERENCES accounts(id),
    valid_from TEXT NOT NULL,
    role TEXT NOT NULL,
    PRIMARY KEY (account_id, valid_from)
);

-- The moment the history started. A period that ended before it was rebuilt with the oldest settings known, and its page says so.
CREATE TABLE settings_history_start (
    started_at TEXT NOT NULL
);
INSERT INTO settings_history_start (started_at) VALUES (strftime('%Y-%m-%dT%H:%M:%fZ', 'now'));

INSERT INTO category_settings_history
    (category_id, valid_from, budget_type, budget_method, budget_lookback_months, budget_fixed_cents, bill_payments, transfer_account_id)
SELECT id, '1970-01-01T00:00:00.000Z', budget_type, budget_method, budget_lookback_months, budget_fixed_cents, bill_payments, transfer_account_id
FROM categories;

INSERT INTO account_role_history (account_id, valid_from, role)
SELECT id, '1970-01-01T00:00:00.000Z', role FROM accounts;

-- Columns of a fixed set (V34): the same lists as the columns they copy.
CREATE TRIGGER chk_account_role_history_role_ins BEFORE INSERT ON account_role_history
WHEN NEW.role NOT IN ('spending', 'holding', 'savings', 'investment')
BEGIN SELECT RAISE(ABORT, 'account_role_history.role: not a value of the set'); END;

CREATE TRIGGER chk_account_role_history_role_upd BEFORE UPDATE OF role ON account_role_history
WHEN NEW.role NOT IN ('spending', 'holding', 'savings', 'investment')
BEGIN SELECT RAISE(ABORT, 'account_role_history.role: not a value of the set'); END;

CREATE TRIGGER chk_category_settings_history_budget_type_ins BEFORE INSERT ON category_settings_history
WHEN NEW.budget_type IS NOT NULL AND NEW.budget_type NOT IN ('steady', 'bill', 'subscription')
BEGIN SELECT RAISE(ABORT, 'category_settings_history.budget_type: not a value of the set'); END;

CREATE TRIGGER chk_category_settings_history_budget_type_upd BEFORE UPDATE OF budget_type ON category_settings_history
WHEN NEW.budget_type IS NOT NULL AND NEW.budget_type NOT IN ('steady', 'bill', 'subscription')
BEGIN SELECT RAISE(ABORT, 'category_settings_history.budget_type: not a value of the set'); END;

CREATE TRIGGER chk_category_settings_history_budget_method_ins BEFORE INSERT ON category_settings_history
WHEN NEW.budget_method NOT IN ('average', 'median', 'fixed')
BEGIN SELECT RAISE(ABORT, 'category_settings_history.budget_method: not a value of the set'); END;

CREATE TRIGGER chk_category_settings_history_budget_method_upd BEFORE UPDATE OF budget_method ON category_settings_history
WHEN NEW.budget_method NOT IN ('average', 'median', 'fixed')
BEGIN SELECT RAISE(ABORT, 'category_settings_history.budget_method: not a value of the set'); END;
