# Subscriptions: design

**Why.** The category for subscriptions gives one sum. It does not say which subscriptions there are, what each one costs, which one is new,
and which one stopped. One bank text (`APPLE.COM/BILL`) stands for several subscriptions and for single purchases.

**Decided by the owner (2026-12-22).** A saved list; the same edits in the app and over MCP (make, change, cancel, delete).

**Approaches.** (1) An MCP prompt only: it forgets the names. (2) Automatic detection only: it cannot name the charges of one text.
(3) A saved list with figures from the ledger, as for loans. Selected: 3, with the detection of 2 as the source of proposals.

**What is stored.** A name, a list of filters, monthly or yearly, a note, and the day it ended. Price, last payment, next payment, start and cost
are read from the transactions.

**Rules.**
- A payment is an outflow that is not internal and that fits one filter: a bank text, with an exact amount when the text is shared. The category
  and the card do not matter. A card payment in another currency is read at the price of the merchant ("30.00 PLN"), not at what the account paid.
- A payment is of one subscription only: a filter with an amount goes before one without, then the longer text.
- "Not seen": the next payment is more than 7 days late (monthly) or 21 days (yearly). It is then not in the total for a month.
- "Charged after end": a payment more than 3 days after the end. It is flagged on the page, in the warning strip and on the transaction.

**Changed after the first preview (2026-12-22).** "Ended" on every row, with its day; the flag outside the page; detection in all categories;
a list of filters in place of a list of texts and a list of amounts.

**Detection.** The proposal of the owner was "2 out of 3 of source, amount and title". On the real data that alone gave 333 to 590 groups, because each shop
fits. With regular days (a month or a year apart) it gives about 30. Titles that share a word count as equal, so a changed bank text stays one item.

**Not in it.** No effect on free money, the budgets or the daily record. The budget of the category stays as it is; a budget from the list
can be a later step.

**Added after the second preview (2026-12-22).** A sortable table with the cost of a month, largest first. The link to the bank entries: an unfolded row
shows them, a transaction names its subscription, and the transaction list has a filter for it (from that link only, no control of its own); the link is derived from the filters and not stored.
"Hide" for a proposal that is no subscription.

**Model review (2026-12-22).** Filters are one type that cannot be empty (`PaymentFilters`), for a subscription, a proposal and a hidden payment. The
days of a cadence are defined in one place. The reasons not to propose a charge have names (`ChargeOwner`). An edit of one field writes one field.
