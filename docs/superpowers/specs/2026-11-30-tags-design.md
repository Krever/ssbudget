# Tags, the Dashboard inbox, and the phone layout — design

Date: 2026-11-30. Status: draft for approval.

One batch of three parts, built in this order:

1. **One transaction row and the Dashboard inbox.** Categorizing moves to the Dashboard.
2. **Tags.** A named set of transactions with one total. The assistant does most of the tagging over MCP.
3. **The phone layout.** No page scrolls sideways at a phone width.

Across the parts: every transaction that the server sends carries its amount in the primary currency at the rate of its own day.

After deploy: the backtest events are tagged on production, through MCP (see "Rollout").

## Intent

**Tags.** A tag answers "how much did this cost, from start to end?" for an event that crosses categories, accounts, currencies and
weeks. The uses of now:

- **The Łódź weekend (27–29 Nov 2026).** Its spend is in Rozrywka (EC1), Restauracje (U Kalmana, McDonald's on the A1), Transport (the A1
  toll) and Spożywcze (MOL Działowo), on two cards, in PLN and EUR.
- **Christmas 2026.** Presents and the rest, bought over some weeks, between the usual spend.

Past events serve as a backtest: Crete (Sep 2025, flights paid on 8 Jul 2025), Hurghada (May 2026), Kraków / Energylandia (Aug 2026),
Wrocław (Oct 2026), Christmas 2025.

Categories cannot answer this: one event spreads over many categories, and one category ("Wyjazdy i szkolenia") holds many events.
This reverses the decision of 2026-11-26 ("no tags, none planned"). CLAUDE.md changes with it.

**The inbox.** The user wants the Dashboard to be the main screen for categorizing. Today the triage is the default view of the
Transactions page (category filter "Uncategorized"). It moves to a card on the Dashboard that has the same tools as a row of the
Transactions page, without the filters. The Transactions page becomes the place to browse and search all transactions.

**The phone layout.** At 390px, four pages are wider than the screen and the page scrolls sideways (measured on a copy of the real
data): Transactions 502px (the Categories table), Periods 1049px, Accounts 413px, Banking 491px. The transaction table fits only
with six narrow columns; a Tags column and the "≈ PLN" line would push it over.

## What the data taught about tags

- A date range is NOT a tag. On the days of the Łódź trip, spend at home (Żabka Gdańsk, flowers, Mimosa) sits between the trip's spend.
  Card bookings come some days after the purchase. Prepaid parts (flights, hotel) are months before the event. So a tag is a set of
  transactions that somebody picked, one by one.
- The picking is done mostly by the assistant over MCP, with the user. The UI shows tags and their totals, and lets the user add or
  remove one tag on one transaction.

## Goals

- A tag: make, rename, delete. It has a name only. A transaction can have more than one tag.
- For each tag: the number of transactions, the total, the first and last day of its transactions, the split by category.
- Filter the transaction table by a tag.
- The assistant over MCP: find any transaction (date range, text), make and rename tags, tag and untag transactions.
- The Dashboard inbox: the uncategorized transactions, with the category picker, a rule from the row, the rule badge, the note, the
  tags, and the amount in the primary currency.
- Each transaction shows its amount in the primary currency at the rate of its day, when its currency is another one.
- No page scrolls sideways at 390px.

## Non-goals

- No target or plan for a tag. Tags do not touch free money, budgets, category averages, the daily record or any other figure.
- No dates on a tag (decided by the user). The first and last day shown are computed from its transactions.
- No rules that tag automatically (no rule tells the trip's spend from the home spend on the same day).
- No bulk tagging in the UI. The assistant does the bulk work.
- No total of a tag in the transaction table's footer. The total lives in one place: the Tags card.
- No delete of a tag over MCP.
- No colour of a tag. All tag chips look the same.
- No filters on the Dashboard inbox.

## Anti-goals

- A total that is wrong without a sign of it: a EUR line counted 1:1 as PLN, or a transaction counted twice in one tag.
- An inbox that is harder to work through than the triage of today, or that has fewer tools.
- Tags that clutter the transaction rows.

## Decisions — part 1: the transaction row, the inbox, the day-rate amount

### The amount in the primary currency at the day's rate

- `BankTransaction` (shared) gets `primaryAmountCents: Option[Long] = None`: the amount converted at the rate of its booking day
  (`RateTable.convert`, the rule of the closed periods). It is `None` when the currency is the primary one. A currency with no rate
  counts 1:1, as everywhere; `DataHealth` already reports it.
- It is filled on the server for every read that gives transactions to the page or to MCP. It is not stored.
- The row shows it as a small second line under a foreign amount: `≈ -171.70 PLN`.

### One transaction row

- The row of the Transactions page (`TransactionsPage.transactionRow` today) becomes a component in `frontend/components`, with what it
  needs: the category picker (including "new category"), "rule" from the row and the rule badge, the rule modal that both open, the
  note, the tags cell, the day-rate line. The Transactions page and the Dashboard inbox both use it, so the two never drift apart.
- The rule modal moves out of the Rules card into this component (or next to it), because the Dashboard has no Rules card.

### The Dashboard inbox

- The Dashboard has this card already: `TriageCard` ("To categorize", the 6 newest uncategorized transactions, with the category
  picker and "+ rule"; `DashboardTriageSpec`). The inbox is that card, grown: the shared row instead of its own row, and more rows.
  The header keeps its count and its link to the Transactions page.
- It lists the uncategorized transactions, internal transfers left out (the same set as the triage view of today), newest first. It
  uses `GET /api/transactions` with category "Uncategorized" and hide-internal on.
- Each row has the full tools of the shared row. A tag or a note does not take a row out of the inbox; a category does (set by hand,
  or by a rule made from the row). After a category or a rule, the inbox loads again, and so does what the Dashboard computes from
  categories (`DataService.refreshIfStale` sees the write).
- It shows up to 50 rows, then "N more on the Transactions page" with a link to that page filtered to "Uncategorized".
- Empty: the card stays, with one quiet line ("Nothing to categorize"). A card that is always in the same place is more obvious
  than one that comes and goes (the user's decision, 2026-11-30). Today the card removes itself; that changes.

### The Transactions page

- The category filter defaults to "All" (not "Uncategorized"). Hide-internal stays on by default. The special case "a search switches
  the default to All" goes away with it.
- The rest of the page stays: Categories card, Rules card, filters, the table, its footer.

## Decisions — part 2: tags

### Data

- Migration `V37__tags.sql`:
  - `tags(id TEXT PRIMARY KEY, name TEXT NOT NULL, created_at TEXT NOT NULL)`, with a unique index on `name COLLATE NOCASE`.
  - `transaction_tags(transaction_id TEXT NOT NULL REFERENCES bank_transactions(id), tag_id TEXT NOT NULL REFERENCES tags(id),
    tagged_at TEXT NOT NULL, PRIMARY KEY (transaction_id, tag_id))`, with an index on `tag_id`.
  - Instants in the one text form of the project (`DoobieMeta`, 24 characters, UTC with milliseconds).
- The re-import of a bank entry keeps its row id (`ON CONFLICT(eb_account_uid, dedup_key) DO UPDATE`), so its tags stay, as its note
  does. A bank transaction is never deleted, so a link never points to nothing.
- Deleting a tag deletes its links first, then the tag: one transaction, in one repository method.
- `BankTransaction` gets `tagIds: List[TagId] = Nil`. Every read that gives transactions to the page or to MCP fills it.
- The backup (the whole database file) needs no change.

### The total

- **Spent** of a tag = minus the sum of its transactions (net). A refund or a pay-back lowers it.
- In the primary currency, each line at the rate of its own day (the same `primaryAmountCents` rule).
- An internal transfer counts like any other tagged transaction, because somebody tagged it on purpose. The assistant's prompt tells it
  not to tag internal transfers.
- "By category" = the same net, grouped by category ("Uncategorized" for none), ordered by net spent, largest first.
- The figures are computed on the server, in `TagService`, with tests. The page only shows them.

### API (tapir, shared endpoints; the logic is in `TagService`, `Routes.scala` only connects)

- `GET /api/tags` → a list of `TagSummary(id, name, count, spentCents, firstDay, lastDay, byCategory: List[TagCategoryAmount])`.
  Order: the tags with no transaction first (they were just made), then by `lastDay`, newest first.
- `POST /api/tags {name}`, `PUT /api/tags/{id} {name}`, `DELETE /api/tags/{id}`.
- `POST /api/transactions/{id}/tags/{tagId}` and `DELETE /api/transactions/{id}/tags/{tagId}`: one link. To add a link that exists, or to
  remove one that does not, is not an error.
- `GET /api/transactions` gets a `tag` filter (a tag id), also on the search path.
- Rules of `TagService`: a name is trimmed, not empty, at most 60 characters, and unique without regard to case (refused as "invalid"
  with a text). An unknown tag or transaction id is "not found".

### UI

Based on the mockups that the user accepted (`.superpowers/brainstorm/…/tags-v1.html`, mockups 1 and 2, without the dates, the
"to check" list and the footer total).

- **Tags card** on the Transactions page, under the Rules card. It folds like the Categories and Rules cards, and its folded state is
  kept in the same way (`localStorage`). The header shows the count of tags.
  - One row per tag: the name (a chip), the days (`27–29 Nov 2026`, from `firstDay` / `lastDay`, empty when it has no transaction),
    the count, **Spent** in the primary currency, and a thin stacked bar of the split by category with a short legend.
  - The bar shows the categories with a positive net only, each in proportion to their sum, in the category's colour. The legend shows
    the 3 largest, then "other" = Spent minus those 3 (it can be negative). So the legend always adds up to Spent.
  - A click on a row sets the Tag filter of the table to this tag (no other filter changes) and brings the table into view, and opens
    a strip under the row: the name (edit in place) and "Delete tag". Delete asks for confirmation in the page, not with a browser
    dialog.
  - The footer has a name field and "+ Add".
- **Tags cell** of the shared row (on both pages): the tags of the row as chips; "×" on a chip removes the tag. "+ tag" opens a small
  list of the tags, with a text field to filter it and "+ New tag "<text>"" at the end, which makes the tag and puts it on the row.
  "+ tag" shows on hover, and always on a row that has tags, so the column stays quiet. On a touch screen (no hover) it always shows.
- **Tag filter** in the filters row of the Transactions page, next to Category. It is part of the page's URL state, as the other
  filters are.
- After a tag change on a row, the Tags card loads its summaries again.

### MCP

The user granted two new powers (2026-11-30): a token can **read any transaction**, and **write tags** (create, rename, tag, untag).
There is no limit on the date range of a read. This is the decision on the security model that CLAUDE.md asks for; it goes into
CLAUDE.md and `docs/mcp.md`.

New tools, in a new class `TaggingTools` next to `CategorizationTools` (the server lists both):

| Tool | Writes | Function |
|---|---|---|
| `find_transactions` | no | Transactions by `from` / `to` day (both optional), `query` (the same text search as the page, exact tier only), optional `accountUid` and `includeInternal` (default false). Newest first, `limit` up to 200, with `offset`, and the total count. Each row: id, day, account name, amount, currency, amount in the primary currency, description, category name, tag names, note. |
| `list_tags` | no | The tag summaries, as `GET /api/tags`. |
| `create_tag` | yes | A new tag (name only). |
| `rename_tag` | yes | A new name for a tag. |
| `tag_transactions` | yes | One tag on up to 100 transactions; all or none. |
| `untag_transactions` | yes | Takes one tag off up to 100 transactions; all or none. |

New prompt `tag_transactions` (`TaggingGuide`), the procedure for the assistant, in outline:

1. Ask what the event is and when it was, unless the user said it. Look for a tag of that name (`list_tags`); make one only when the
   user agrees.
2. Read the transactions of that time. Card bookings often come some days late, so read past the end too.
3. Sort them in two groups for the user: "on the trip" and "probably not" (the home town, subscriptions, regular bills). Say why for
   the unclear ones, and ask when unsure. Learn the home town from the history, not from a guess. Do not tag internal transfers.
4. Search for the parts that were paid before or after: flights, hotels, tickets, insurance (by text, with no date range), and ask.
5. Apply only what the user confirmed, in batches of up to 100. Then give the total from `list_tags`.
6. For an event with no fixed days (Christmas), go by category and text over the weeks the user names, and confirm in the same way.

The writes go through `TagService`, as the REST routes do.

### Analytics (small)

`R__analytics_views.sql` gets a view `v_transaction_tags` (one row per tag and transaction: tag name, transaction id, day, amount,
currency, category), so Metabase can read tags. The canonical dashboard does not change.

## Decisions — part 3: the phone layout

- The rule: at 390px, no page is wider than the screen (`scrollWidth` = `clientWidth`).
- First, hide the columns that matter less below Bootstrap's `md` width (`d-none d-md-table-cell`): on the transaction row the
  Account and Status columns (the account can go into the description's second line); on Accounts the "Updated" column; on Periods the
  figures that are not the main ones (the builder picks them, keeping start, net and saved); on Banking what is not the account, its
  balance and "Counts as".
- Where a table is still too wide, it scrolls inside its card (`table-responsive`), never the page.
- The Dashboard inbox and the Tags card are built to this rule from the start.
- A browser test opens every page at 390px and checks the rule, so a new column cannot break it again.

## Approaches that were considered

- **A — tags in a card on the Transactions page (chosen).** It reuses the table, search, filters and drill-down. One place for tags.
- **B — a separate Tags page.** A second transaction table that copies search, category editing and notes. Not chosen.
- **C — tagging rules.** Dropped: no rule can separate the trip's spend from the home spend of the same day.
- Dates on a tag with a "to check" list: in the first mockup; the user removed it, because the assistant does the picking.
- Inbox: **uncategorized only (chosen)** versus the recent transactions with the uncategorized marked. The inbox empties and is a clear
  task; the Transactions page is there for the rest.
- Phone layout: hide columns, then scroll inside the card (chosen), versus a separate card layout of each row on a phone (more code,
  a second look to keep in step).

## Tests and verification

- `TagServiceSpec`: the total with EUR lines at the rate of their day, a refund that lowers it, a transaction with two tags counted in
  both, the split by category, the rules of a name, deletion with links, idempotent link and unlink, all-or-none batches, rename.
- The day-rate amount: a service test (a EUR transaction on a day with a rate, on a weekend, with no rate at all).
- MCP: the six tools through `McpRoutesSpec` (or a spec next to it): a read with a date range and a text, a batch with one unknown id
  that changes nothing, rename.
- A test in `frontend/src/test` for each figure or format that the page computes itself (the days label, the legend's top 3 and
  "other").
- Browser specs (`e2e`): the inbox (categorize a row and it leaves; a rule from a row; a tag on a row and it stays), the Tags card
  (make, tag from the row, the card's count and total, the filter, untag, rename, delete), the Transactions page default of "All", the
  390px rule on every page.
- `sbt unitTests`, `sbt e2e/test`, `SBT_TPOLECAT_CI=1 sbt Test/compile`, `sbt scalafmtAll e2e/scalafmtAll`.
- **Backtest on real data**: run the app on a copy of the production database, with test mode, and connect the assistant to its MCP
  endpoint. Tag the Łódź weekend, Crete, Hurghada and Christmas 2025 through the MCP procedure. Give the user the totals and the rows
  that were unclear. Nothing is written to production in this step.

## Rollout

- Deploy from main (the usual build and `fly deploy`).
- If the backtest went well, the user makes an MCP token in Settings and runs the `claude mcp add` command that the app gives. Then
  the assistant runs the same procedure on production, with the user confirming each proposal: the Łódź weekend, Christmas 2026 so
  far, and the past events of the backtest.

## Documentation that changes

- CLAUDE.md: replace "Transactions have no tags, and none are planned" with a short Tags section (what a tag is, the total rule, no
  effect on any budget figure). The MCP section: the tools are categorization plus tagging, and the read covers all transactions
  (decision of 2026-11-30). The UI principles: the Dashboard inbox is the place to categorize; the 390px rule.
- `docs/mcp.md`: the new prompt, the tools, the security model (what a token can read and write).
- `docs/audit-2026-11.md`: the V18 item ("promises tags") is closed: tags exist.
- `.gitignore`: add `.superpowers/`.

## Left to the builder

- The names of the Scala types and files, beyond those above.
- How the repository fills `tagIds` (a join with `group_concat`, or a second query by ids).
- The exact look of the chip, the "+ tag" list, the bar and the inbox card, within the mockups and `app.css` (a fixed style is a class
  in `app.css`; a computed value, such as the width of a bar segment, is the only `styleAttr`).
- Which secondary columns each page hides on a phone, within the rule of part 3.
