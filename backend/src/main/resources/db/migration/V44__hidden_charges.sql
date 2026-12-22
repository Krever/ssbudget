-- Regular payments that the user said are no subscription: the Subscriptions page does not propose them again.
--   filters: JSON list of {text, amountCents}, as in subscriptions; a payment that fits one of them is not proposed.
CREATE TABLE hidden_charges (
    id TEXT PRIMARY KEY,
    text TEXT NOT NULL,
    filters TEXT NOT NULL,
    created_at TEXT NOT NULL
);
