-- Subscriptions that the user named. The price, the payments and the cost are read from the transactions (SubscriptionService); they are not here.
--   filters: JSON list of {text, amountCents}; a payment fits one of them. amountCents null = any amount.
CREATE TABLE subscriptions (
    id TEXT PRIMARY KEY,
    name TEXT NOT NULL,
    filters TEXT NOT NULL,
    cadence TEXT NOT NULL,
    note TEXT,
    ended_on TEXT,
    created_at TEXT NOT NULL
);

CREATE TRIGGER chk_subscriptions_cadence_ins BEFORE INSERT ON subscriptions
WHEN NEW.cadence NOT IN ('monthly', 'yearly')
BEGIN SELECT RAISE(ABORT, 'subscriptions.cadence: not a value of the set'); END;

CREATE TRIGGER chk_subscriptions_cadence_upd BEFORE UPDATE OF cadence ON subscriptions
WHEN NEW.cadence NOT IN ('monthly', 'yearly')
BEGIN SELECT RAISE(ABORT, 'subscriptions.cadence: not a value of the set'); END;
