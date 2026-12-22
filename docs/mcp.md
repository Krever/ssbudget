# MCP server: categorization, tags, loans, investments, budgets and subscriptions

The backend has an MCP endpoint at `/mcp`. An assistant (Claude Code, for example) uses it to categorize bank transactions with you:
it reads a batch of uncategorized transactions, proposes rules and manual categories, waits for your confirmation, applies them, and
repeats. It also puts tags on the transactions of one event (a trip, Christmas), so that the app can show what the event cost.

The endpoint refuses all requests until you make an access token.

## Set-up

1. Open **Settings → MCP access** in the app. Give the token a name (for example the computer), confirm with your password or passkey,
   and select **Create token**.
2. The page shows a command of this form, with the real address and token. Copy it and run it in a terminal:

   ```bash
   claude mcp add --transport http --scope user ssbudget https://ssbudget.fly.dev/mcp \
     --header "Authorization: Bearer ssb_mcp_..."
   ```

   The token is shown this one time. If you lose it, revoke it and make a new one.
3. In Claude Code, start the procedure with the prompt `/mcp__ssbudget__categorize_transactions`, or ask "categorize my ssbudget
   transactions". For tags: `/mcp__ssbudget__tag_transactions`, or ask "tag the transactions of my trip to Łódź".

The table in **MCP access** lists each token with its name, the date it was made and when it was last used. **Revoke** removes it; the
client that uses it loses access with its next request. Make one token for each client, so that you can revoke one and keep the others.

## What the server gives

Five prompts: `categorize_transactions` (`CategorizationGuide`), `tag_transactions` (`TaggingGuide`), `set_up_from_statement` (`LoansGuide`:
set up or update loans and estimated investments from a statement that you give), `set_up_budget` (`BudgetGuide`: a planned spend or a
planned income) and `review_subscriptions` (`SubscriptionsGuide`: name the regular charges, find what stopped or changed its price). The server is put together in `McpGuide`.

| Tool                 | Writes | Function                                                                                   |
|----------------------|--------|--------------------------------------------------------------------------------------------|
| `list_uncategorized` | no     | One batch, the total that remain, and counts by counterparty for all that remain            |
| `list_categories`    | no     | Categories with ids and transaction counts                                                  |
| `list_rules`         | no     | Rules in evaluation order; `query` / `categoryId` select the related ones                   |
| `preview_rule`       | no     | The effect of a new, changed or deleted rule on ALL transactions, before it is applied      |
| `create_rule`        | yes    | New rule, optionally at a `position`; all rules are applied again                           |
| `update_rule`        | yes    | Change a rule; fields that are not given keep their value                                   |
| `delete_rule`        | yes    | Remove a rule                                                                               |
| `set_categories`     | yes    | Manual category for up to 100 transactions; all or none                                     |
| `create_category`    | yes    | New category (name only)                                                                    |
| `find_transactions`  | no     | Transactions of ANY time by days (`from`, `to`), text, account; internal transfers optional |
| `list_tags`          | no     | Tags with their totals, first and last day, and the split by category                       |
| `create_tag`         | yes    | New tag (name only)                                                                         |
| `rename_tag`         | yes    | New name for a tag                                                                          |
| `tag_transactions`   | yes    | One tag on up to 100 transactions; all or none                                              |
| `untag_transactions` | yes    | Takes one tag off up to 100 transactions; all or none                                       |
| `list_loans`         | no     | The open loans: what is still owed (estimated), rate, last statement, this period's split   |
| `preview_loan_payments` | no  | The outflows that a payment text matches                                                    |
| `list_accounts`      | no     | All accounts: id, name, currency, type, live balance, source, estimated                     |
| `create_loan`        | yes    | A loan from a statement: principal and date, rate, payment text                             |
| `update_loan`        | yes    | Name, payment text, closed                                                                  |
| `set_loan_rate`      | yes    | A rate from a day on                                                                        |
| `add_loan_statement` | yes    | The remaining principal at the end of a day                                                 |
| `create_investment_account` | yes | A manual investment account with its first value and date                             |
| `set_investment_estimated` | yes | Its balance = last statement + what was moved into it since                            |
| `add_investment_statement` | yes | The value of a manual investment account at the end of a day                          |
| `list_budgets`       | no     | Each category's budget settings, and this period's figures of a budget                      |
| `set_category_budget` | yes   | Type (steady, bill, subscription, none), method (average, median, fixed amount + direction)  |
| `set_budget_remaining` | yes  | What a budget still expects in the current period, by hand (0 = "Paid" / "Received")       |
| `list_subscriptions` | no     | The named subscriptions: price, last and next payment, state, and the cost of a month        |
| `list_unlisted_charges` | no  | Regular payments of no subscription, any category, with the filters to add them            |
| `preview_subscription_payments` | no | The payments that some filters match                                                  |
| `create_subscription` | yes   | Name, filters (bank text, exact amount for a shared text), monthly or yearly, note, ended on |
| `update_subscription` | yes   | Any of these; `endedOn` marks it ended, null makes it active again                           |
| `delete_subscription` | yes   | Removes the entry of the list; the transactions stay                                        |
| `hide_unlisted_charge` | yes  | A regular payment that is no subscription is not proposed again                             |
| `unhide_charge`       | yes   | Takes that back                                                                             |
| `link_transfer_category` | yes | A category as the transfer category of an INVESTMENT account (`preview: true` writes nothing; `since` backdates the link and the account) |

The category writes go through `CategorizationService`, and the tag writes through `TagService`: the same code as the web UI. A tag
cannot be deleted over MCP; that is done in the app.

## Security model

The endpoint is a second door into an internet-facing app, so it is built to be small and separate.

- **Its own credentials.** Access tokens that the server makes. A session cookie does not open `/mcp`, and a token does not open
  `/api`. `SSBUDGET_TEST_MODE` does not open it either. There is no token in the environment or in the configuration.
- **Closed by default.** With no token in the table, no request passes.
- **Token handling.** A token is 256 random bits with the prefix `ssb_mcp_`. It leaves the server one time, in the answer to the
  request that makes it. The database holds only its SHA-256 digest, so a backup or the database export does not give access. The
  token is read only from the `Authorization` header (never a cookie or the URL) and is never logged. Two `Authorization` headers
  are refused.
- **Making a token needs a proof of identity.** The session alone is not sufficient: the request must hold the current password or a
  fresh passkey assertion, as for a password change. A stolen session cookie thus cannot be turned into a token that does not
  expire. Listing and revoking need only the session. At most 10 tokens exist at a time.
- **Revocation.** Immediate, per token, in Settings. `last used` shows if a token is in use.
- **Nothing before authentication.** A request without the token gets 401 for each method and each body. Refused requests are logged,
  one line a minute at most, with the client address.
- **No browser access.** A request with an `Origin` header is refused (the DNS-rebinding guard of the MCP specification), and there are
  no CORS headers. Because cookies are not read, a web page cannot use your login against this endpoint.
- **Least privilege.** The token gives the tools above and nothing else: no bank-fed balances, no periods, no database export or
  import, no reset, no category, tag, loan or account delete. The raw bank payload of a transaction (`rawJson`) is not returned.
- **What a token can read and write** (the owner's decision of 2026-11-30, when tags came): it reads ANY transaction, of any date, with
  no limit on the range; it writes categories, rules and tags. The tags have no effect on the budgets or on free money.
- **Loans and investments** (the owner's decision of 2026-12-01: "all of that configuring should be AI friendly"; the transfer link confirmed
  separately; reading all accounts on 2026-12-01): a token reads all accounts, makes and changes loans, their rates and statements; makes manual investment accounts, marks them estimated and records
  their statements; and links a category to an investment account. Loans are in no account sum. It cannot delete a loan or an account, or set a
  bank-fed balance.
- **Budgets** (the owner's decision of 2026-12-02: "add missing tools to mcp", for a planned income): a token reads and sets the budget
  settings of a category, and sets the remaining amount of a budget in the current period. It cannot delete a category.
- **Subscriptions** (the owner's decision of 2026-12-22: "the same edits should be possible in app and through mcp"): a token reads, makes, changes and
  deletes the entries of the list of subscriptions. They are names on top of the transactions, with no effect on a budget or on free money.
- **Database import.** An imported database brings its own `mcp_tokens` table: tokens of the imported file work, and the tokens
  that existed before are gone.
- **Limits.** POST only, one JSON-RPC message per request, body at most 256 kB, at most 100 assignments or tag links per call, at most
  200 rows from one `find_transactions` call, rule criteria are
  validated (a blank text criterion, which matches everything, is refused).
- **Audit.** Each write tool call is logged with the name of the token and the arguments (`[mcp] token 'laptop': create_rule {...}`).
- **Transport.** `force_https = true` in `fly.toml`; never use the token on a plain `http://` URL other than localhost.

What the server cannot do for you:

- **Confirmation is done by the client.** The procedure tells the assistant to ask before each write, and the write tools are marked
  as such so that the client asks for permission. The server cannot know that a person agreed. Do not put the write tools of this
  server on an always-allow list.
- **Prompt injection.** A counterparty name or a transfer title is text from other people. The procedure and the server instructions
  tell the assistant to treat it as data, and the tools limit the damage to wrong categories and tags, which you can correct. They cannot move
  money or read other data.
- **The token on your machine** is as safe as the place where you keep it. `claude mcp add` writes it to the Claude Code
  configuration file in your home directory. Tokens do not expire: revoke the ones you do not use.

Static bearer tokens work with Claude Code and with other clients that can send a header. Custom connectors in the claude.ai web app
require OAuth, which this server does not have.

## Protocol notes

Streamable HTTP, stateless: `POST /mcp` with one JSON-RPC message, `application/json` answer, 202 for notifications. There is no event
stream (`GET` is 405) and no session id. Revisions `2025-06-18` and `2025-03-26`. The protocol is written by hand in `McpServer` (about
100 lines) so that the endpoint has no new dependency.
