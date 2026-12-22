package ssbudget.backend.db.repository

import cats.data.NonEmptyList
import cats.effect.IO
import cats.implicits.*
import doobie.*
import doobie.implicits.*
import ssbudget.backend.db.DoobieMeta.given
import ssbudget.shared.api.CategoryFilter
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate, ZoneOffset}

/** The non-text filters every transaction listing shares. A case class rather than six positional parameters: three consecutive `Option[String]` and
  * two `Option[Instant]` are an arg-swap that compiles cleanly and returns the wrong rows on one code path only.
  */
final case class TransactionFilter(
    accountUid: Option[String] = None,
    month: Option[String] = None,
    from: Option[Instant] = None,
    to: Option[Instant] = None,
    category: Option[String] = None,
    hideInternal: Boolean = false,
    tag: Option[TagId] = None,
    ids: Option[List[BankTransactionId]] = None, // only these
)

/** One candidate row for the search scan: [[text]] is every searchable field concatenated, still unfolded (the matcher folds it), and the rest is
  * what ranking and the totals row need without paying to deserialise the full transaction — `raw_json` alone averages 860 bytes a row.
  */
final case class TransactionSearchRow(
    id: BankTransactionId,
    text: String,
    amountCents: Long,
    currency: Currency,
    bookedAt: Instant,
)

/** The non-internal entries of one bank account on one day, in one category (None = no category): what came in and what went out, both as positive
  * amounts in the currency of the entries.
  */
final case class DailyFlow(day: LocalDate, accountUid: String, currency: Currency, category: Option[CategoryId], inflow: Long, outflow: Long) {
  def net: Long = inflow - outflow
}

/** The net of one bank account on one day, in one category: a row of `dailyNetByAccountAndCategory`.
  *
  * @param withHolding
  *   the other side of these entries is a holding account of the user (see `AccountRole.Holding`)
  */
final case class AccountMovement(
    accountUid: String,
    currency: Currency,
    day: String, // 'YYYY-MM-DD'
    category: Option[CategoryId],
    internal: Boolean,
    withHolding: Boolean,
    cents: Long,
)

trait BankTransactionRepository {

  /** Insert a transaction, or if one with the same (ebAccountUid, dedupKey) already exists, refresh its bank-derived fields from the latest parse (so
    * parser improvements propagate on re-import) while preserving its id, manual `category_id`, and `is_internal`. Returns true iff newly inserted.
    */
  def insertNew(tx: BankTransaction): IO[Boolean]
  def findById(id: BankTransactionId): IO[Option[BankTransaction]]
  def list(accountUid: Option[String], from: Option[Instant], to: Option[Instant]): IO[List[BankTransaction]]

  /** Server-side filtered/sorted/capped view for the Transactions page (the browser can't hold thousands of rows).
    *
    *   - `month` filters on the YYYY-MM of `booked_at`.
    *   - `from`/`to` bound `booked_at` (`>= from`, `< to`) — used for the "current period" filter; combine freely with the other filters.
    *   - `category`: `None`/"all" = no filter; "uncategorized" = no category AND not internal (triage view); otherwise a specific category id.
    *   - `hideInternal` drops own-account transfers.
    *   - `sort` is "amount" (signed cents) or "date" (booked_at); `asc` flips the direction (default newest/largest first).
    *   - `limit` caps the returned rows; `total` is the full match count before the cap.
    *
    * Returns `(rows, total, sums)` where `sums` is the net signed `amount_cents` per currency over the FULL match (ignoring the cap), so the UI can
    * show a reliable total even when rows are truncated.
    */
  def query(
      filter: TransactionFilter,
      sort: String,
      asc: Boolean,
      limit: Option[Int],
  ): IO[(List[BankTransaction], Int, List[(Currency, Long)])]

  /** How many rows match the filters. */
  def count(filter: TransactionFilter): IO[Int]

  /** Every row matching the non-text filters (same interpretation as [[query]]), projected down to what the search scan needs: the concatenated raw
    * text, and the fields it sorts and totals by. The free-text match itself runs in the JVM rather than in SQL — it is diacritic-folded and typo
    * tolerant, neither of which SQLite's `LIKE` can express — so this hands the matcher its candidate set.
    */
  def searchCandidates(filter: TransactionFilter): IO[List[TransactionSearchRow]]

  /** How many transactions each category has, over all time. Categories with none are not in the result. */
  def countByCategory: IO[List[(CategoryId, Int)]]

  /** Full rows for an explicit id set, for the page the search scan settled on. Order is unspecified — the caller already knows the order it wants.
    */
  def findByIds(ids: List[BankTransactionId]): IO[List[BankTransaction]]

  /** Distinct YYYY-MM buckets present in the data, newest first — for the month filter dropdown. */
  def distinctMonths(): IO[List[String]]

  /** Spend (positive cents) per (category, currency) over `[from, to)`, categorized + non-internal. `includeInflows=false` counts only debits (gross
    * outflow); `true` sums the NET (`SUM(-amount_cents)`, so inflows/refunds subtract) — the latter powers category budgets so pure-inflow categories
    * (salary, refunds) aren't reported as 0 and refunds reduce a category's spend.
    */
  def spendByCategoryBetween(from: Instant, to: Option[Instant], includeInflows: Boolean = false): IO[List[CategoryAmount]]

  /** Each currency that has a bank entry. */
  def currenciesInUse: IO[List[Currency]]

  /** The day of the oldest entry; None with no entry. */
  def firstBookedDay: IO[Option[LocalDate]]

  /** The non-internal money in and out from `from` on, for each (day, bank account, currency, category). It is the one read behind the period
    * reports: the figures of every period are sums of these rows over the days of the period, so a page of periods costs one query and not a set of
    * queries for each period.
    */
  def dailyFlowsSince(from: Instant): IO[List[DailyFlow]]

  /** Spend per (category, currency, YYYY-MM) over `[from, to)`, categorized + non-internal — a per-month breakdown. `includeInflows` as in
    * [[spendByCategoryBetween]] (false = gross outflow, e.g. for the analytics chart; true = net, for the budget statistic).
    */
  def monthlySpendByCategory(from: Instant, to: Instant, includeInflows: Boolean = false): IO[List[MonthlyCategoryAmount]]

  /** Net spend per (category, currency, day) over `[from, to]` INCLUSIVE, categorized + non-internal, inflows subtracting — the daily grain of
    * [[spendByCategoryBetween]] with `includeInflows = true`. Each row also counts the transactions that went out / came in, for a Bill expecting
    * several payments: `(category, currency, day, netCents, outflows, inflows)`.
    *
    * One query instead of one per day: rebuilding a category's period-to-date spend for every day of a backfill otherwise costs hundreds of round
    * trips.
    */
  def dailyNetSpendByCategory(from: Instant, to: Instant): IO[List[DailyCategoryNet]]

  /** How many transactions went out / came in per category over `[from, to)`, categorized + non-internal: `(category, outflows, inflows)`. The
    * payment count a Bill expecting several payments per period counts off; `to = None` is open-ended, as in [[spendByCategoryBetween]].
    */
  def paymentCountsByCategoryBetween(from: Instant, to: Option[Instant]): IO[List[PaymentCounts]]

  /** Signed net movement per (bank account uid, currency, day) over `[from, to]` INCLUSIVE of both days — credits positive, debits negative, internal
    * transfers included (a transfer really does move one account's balance).
    *
    * This is what carries a balance forward between snapshots: the app only records balances when it syncs, but the ledger is continuous, so a day
    * with no snapshot still has a knowable balance. Days are `YYYY-MM-DD` keys, since `booked_at` is date-granular anyway.
    */
  def dailyNetByAccount(from: Instant, to: Instant): IO[List[DailyAccountNet]]

  /** [[dailyNetByAccount]] split further by category and by whether the movement is an internal transfer:
    * `(bank account uid, currency, day, category, internal, signed net)`. This is what tells money that the plan moved from money that reached it
    * from outside — see [[ssbudget.shared.model.DailyBudgetSnapshot.fromSavingsCents]].
    */
  def dailyNetByAccountAndCategory(from: Instant, to: Instant): IO[List[AccountMovement]]

  /** Most recent booked_at for an account, for incremental imports (None when the account has no transactions yet). */
  def latestBookedAt(ebAccountUid: String): IO[Option[Instant]]

  /** Assign/clear a category as a manual action: stamps `category_source = 'manual'` (or NULL when clearing) so the rule engine never overwrites it.
    */
  def setCategory(id: BankTransactionId, categoryId: Option[CategoryId]): IO[Unit]

  /** Set (or clear, when None) a transaction's free-text note. */
  def setNote(id: BankTransactionId, note: Option[String]): IO[Unit]

  /** Move every transaction of a re-authorized account onto its new connection + account uid. Enable Banking mints a fresh account uid on each
    * consent renewal, so a reconnect would otherwise orphan the old history and re-import it as duplicates; re-keying it here preserves the history
    * and lets future imports dedupe against it. Safe only when the new uid has no transactions yet (true at callback time, before any import).
    */
  def repointAccount(oldUid: String, newConnectionId: BankConnectionId, newUid: String): IO[Unit]

  /** Apply the rule engine's decisions in one transaction: each tuple sets a row's (category_id, category_source). Only changed rows should be
    * passed.
    */
  def applyCategoryUpdates(updates: List[(BankTransactionId, Option[CategoryId], Option[CategorySource])]): IO[Unit]

  /** Built-in rule: flag a transaction as an internal transfer when its counterparty IBAN is one of the user's own linked accounts, OR it is the
    * other side of a transaction that names the IBAN of its account (the opposite amount, some days apart at most), OR its remittance matches a known
    * own-movement descriptor (card repayment / auto-save, which carry no counterparty IBAN). Recomputes all rows; idempotent.
    */
  def markInternalTransfers(): IO[Unit]
}

class BankTransactionRepositoryImpl(xa: Transactor[IO]) extends BankTransactionRepository {

  import BankTransactionRepositoryImpl.StoredColumns

  // A read gives the stored columns only. The tags and the amount in the primary currency are not columns: `TransactionDetails` fills them.
  private given Read[BankTransaction] = Read[StoredColumns].map(_.toModel)

  // What a read gives. The payload of the bank (`raw_json`) is NOT read: it is kept in the table as the record of what the bank sent, and
  // no code uses it after the import. It is most of the size of a row (about 5 MB for 6,000 rows), and the rule engine, the rule preview and
  // the transaction list each read many rows, some of them on each rule change. A row that was read thus has an empty `rawJson`.
  private val columns =
    fr"id, connection_id, eb_account_uid, entry_reference, dedup_key, amount_cents, currency, status, booked_at, counterparty_name, counterparty_account, remittance, bank_transaction_code, category_id, '' AS raw_json, imported_at, is_internal, category_source, note"

  override def insertNew(tx: BankTransaction): IO[Boolean] = {
    val program = for {
      existed <- sql"SELECT EXISTS(SELECT 1 FROM bank_transactions WHERE eb_account_uid = ${tx.ebAccountUid} AND dedup_key = ${tx.dedupKey})"
                   .query[Boolean]
                   .unique
      _       <- sql"""
        INSERT INTO bank_transactions
          (id, connection_id, eb_account_uid, entry_reference, dedup_key, amount_cents, currency, status, booked_at,
           counterparty_name, counterparty_account, remittance, bank_transaction_code, category_id, raw_json, imported_at, is_internal, category_source, note)
        VALUES (${tx.id}, ${tx.connectionId}, ${tx.ebAccountUid}, ${tx.entryReference}, ${tx.dedupKey}, ${tx.amountCents}, ${tx.currency},
                ${tx.status}, ${tx.bookedAt}, ${tx.counterpartyName}, ${tx.counterpartyAccount}, ${tx.remittance},
                ${tx.bankTransactionCode}, ${tx.categoryId}, ${tx.rawJson}, ${tx.importedAt}, ${tx.internal}, ${tx.categorySource}, ${tx.note})
        ON CONFLICT(eb_account_uid, dedup_key) DO UPDATE SET
          connection_id = excluded.connection_id, entry_reference = excluded.entry_reference, amount_cents = excluded.amount_cents,
          currency = excluded.currency, status = excluded.status, booked_at = excluded.booked_at,
          counterparty_name = excluded.counterparty_name, counterparty_account = excluded.counterparty_account,
          remittance = excluded.remittance, bank_transaction_code = excluded.bank_transaction_code, raw_json = excluded.raw_json
      """.update.run
    } yield !existed
    program.transact(xa)
  }

  override def findById(id: BankTransactionId): IO[Option[BankTransaction]] =
    (fr"SELECT" ++ columns ++ fr"FROM bank_transactions WHERE id = $id").query[BankTransaction].option.transact(xa)

  override def list(accountUid: Option[String], from: Option[Instant], to: Option[Instant]): IO[List[BankTransaction]] = {
    val conds = List(
      accountUid.map(u => fr"eb_account_uid = $u"),
      from.map(f => fr"booked_at >= $f"),
      to.map(t => fr"booked_at <= $t"),
    ).flatten
    val where = if conds.isEmpty then Fragment.empty else fr"WHERE" ++ conds.reduce(_ ++ fr"AND" ++ _)
    (fr"SELECT" ++ columns ++ fr"FROM bank_transactions" ++ where ++ fr"ORDER BY booked_at DESC").query[BankTransaction].to[List].transact(xa)
  }

  override def query(
      filter: TransactionFilter,
      sort: String,
      asc: Boolean,
      limit: Option[Int],
  ): IO[(List[BankTransaction], Int, List[(Currency, Long)])] = {
    val where    = filterClause(filter)
    val orderCol = if sort == "amount" then fr"ORDER BY amount_cents" else fr"ORDER BY booked_at"
    val orderDir = if asc then fr"ASC" else fr"DESC"
    val limitFr  = limit.fold(Fragment.empty)(n => fr"LIMIT $n")
    val itemsQ   = (fr"SELECT" ++ columns ++ fr"FROM bank_transactions" ++ where ++ orderCol ++ orderDir ++ limitFr).query[BankTransaction].to[List]
    // Net signed sum per currency over the FULL match (independent of the display cap) — powers the table's total row.
    val sumsQ    = (fr"SELECT currency, SUM(amount_cents) FROM bank_transactions" ++ where ++ fr"GROUP BY currency").query[(Currency, Long)].to[List]
    (itemsQ, countOf(filter), sumsQ).tupled.transact(xa)
  }

  override def count(filter: TransactionFilter): IO[Int] = countOf(filter).transact(xa)

  private def countOf(filter: TransactionFilter): ConnectionIO[Int] =
    (fr"SELECT COUNT(*) FROM bank_transactions" ++ filterClause(filter)).query[Int].unique

  /** The non-text filters, shared by [[query]] and [[searchCandidates]] so the search scan and the plain list can never drift on what "uncategorized"
    * or "hide internal" mean.
    */
  private def filterClause(filter: TransactionFilter): Fragment = {
    val conds = List(
      filter.accountUid.map(u => fr"eb_account_uid = $u"),
      filter.month.map(m => fr"substr(booked_at, 1, 7) = $m"),
      filter.from.map(f => fr"booked_at >= $f"),
      filter.to.map(t => fr"booked_at < $t"),
      filter.category.filterNot(_ == CategoryFilter.All).map {
        case CategoryFilter.Uncategorized => fr"category_id IS NULL AND is_internal = 0"
        case cid                          => fr"category_id = ${CategoryId(cid)}"
      },
      Option.when(filter.hideInternal)(fr"is_internal = 0"),
      filter.ids.map(ids => NonEmptyList.fromList(ids).fold(fr"0 = 1")(Fragments.in(fr"id", _))),
      filter.tag.map(t => fr"EXISTS (SELECT 1 FROM transaction_tags tt WHERE tt.transaction_id = bank_transactions.id AND tt.tag_id = $t)"),
    ).flatten
    if conds.isEmpty then Fragment.empty else fr"WHERE" ++ conds.reduce(_ ++ fr"AND" ++ _)
  }

  override def searchCandidates(filter: TransactionFilter): IO[List[TransactionSearchRow]] = {
    // Everything a user might recognise a transaction by. `raw_json` is deliberately left out: at 860 bytes a row it is mostly structure, and it
    // would make every query match every row.
    val text = fr"""coalesce(counterparty_name, '') || ' ' || coalesce(remittance, '') || ' ' ||
                    coalesce(bank_transaction_code, '') || ' ' || coalesce(counterparty_account, '') || ' ' || coalesce(note, '')"""
    (fr"SELECT id," ++ text ++ fr""", amount_cents, currency, booked_at FROM bank_transactions""" ++
      filterClause(filter)).query[TransactionSearchRow].to[List].transact(xa)
  }

  override def countByCategory: IO[List[(CategoryId, Int)]] =
    sql"SELECT category_id, COUNT(*) FROM bank_transactions WHERE category_id IS NOT NULL GROUP BY category_id"
      .query[(CategoryId, Int)]
      .to[List]
      .transact(xa)

  override def findByIds(ids: List[BankTransactionId]): IO[List[BankTransaction]] =
    ids.toNel match {
      case None           => IO.pure(Nil)
      case Some(nonEmpty) =>
        (fr"SELECT" ++ columns ++ fr"FROM bank_transactions WHERE" ++ Fragments.in(fr"id", nonEmpty)).query[BankTransaction].to[List].transact(xa)
    }

  override def distinctMonths(): IO[List[String]] =
    sql"SELECT DISTINCT substr(booked_at, 1, 7) AS m FROM bank_transactions ORDER BY m DESC".query[String].to[List].transact(xa)

  override def spendByCategoryBetween(from: Instant, to: Option[Instant], includeInflows: Boolean): IO[List[CategoryAmount]] = {
    val upper = to.fold(Fragment.empty)(t => fr"AND booked_at <" ++ fr"$t")
    val debit = if includeInflows then Fragment.empty else fr"AND amount_cents < 0"
    (fr"""SELECT category_id, currency, SUM(-amount_cents)
          FROM bank_transactions
          WHERE category_id IS NOT NULL AND is_internal = 0""" ++ debit ++ fr"AND booked_at >= $from" ++ upper ++
      fr"GROUP BY category_id, currency").query[CategoryAmount].to[List].transact(xa)
  }

  override def currenciesInUse: IO[List[Currency]] =
    sql"SELECT DISTINCT currency FROM bank_transactions".query[Currency].to[List].transact(xa)

  // MIN of the column itself is one step on its index; the day is cut here.
  override def firstBookedDay: IO[Option[LocalDate]] =
    sql"SELECT MIN(booked_at) FROM bank_transactions".query[Option[Instant]].unique.transact(xa).map(_.map(LocalDate.ofInstant(_, ZoneOffset.UTC)))

  override def dailyFlowsSince(from: Instant): IO[List[DailyFlow]] =
    sql"""SELECT substr(booked_at, 1, 10) AS d, eb_account_uid, currency, category_id,
                 COALESCE(SUM(CASE WHEN amount_cents > 0 THEN amount_cents ELSE 0 END), 0),
                 COALESCE(SUM(CASE WHEN amount_cents < 0 THEN -amount_cents ELSE 0 END), 0)
          FROM bank_transactions
          WHERE is_internal = 0 AND booked_at >= $from
          GROUP BY d, eb_account_uid, currency, category_id"""
      .query[(LocalDate, String, Currency, Option[CategoryId], Long, Long)]
      .map(DailyFlow.apply.tupled)
      .to[List]
      .transact(xa)

  override def monthlySpendByCategory(from: Instant, to: Instant, includeInflows: Boolean): IO[List[MonthlyCategoryAmount]] = {
    val debit = if includeInflows then Fragment.empty else fr"AND amount_cents < 0"
    (fr"""SELECT category_id, currency, substr(booked_at, 1, 7) AS ym, SUM(-amount_cents)
          FROM bank_transactions
          WHERE category_id IS NOT NULL AND is_internal = 0""" ++ debit ++ fr"AND booked_at >= $from AND booked_at < $to" ++
      fr"GROUP BY category_id, currency, ym").query[MonthlyCategoryAmount].to[List].transact(xa)
  }

  /** Transactions out / in, as two SELECT columns — shared by the queries that count a Bill's payments. */
  private val paymentCounts = fr"SUM(CASE WHEN amount_cents < 0 THEN 1 ELSE 0 END), SUM(CASE WHEN amount_cents > 0 THEN 1 ELSE 0 END)"

  override def dailyNetSpendByCategory(from: Instant, to: Instant): IO[List[DailyCategoryNet]] =
    (fr"SELECT category_id, currency, substr(booked_at, 1, 10) AS d, SUM(-amount_cents)," ++ paymentCounts ++
      fr"""FROM bank_transactions
          WHERE category_id IS NOT NULL AND is_internal = 0 AND booked_at >= $from AND booked_at <= $to
          GROUP BY category_id, currency, d""")
      .query[DailyCategoryNet]
      .to[List]
      .transact(xa)

  override def paymentCountsByCategoryBetween(from: Instant, to: Option[Instant]): IO[List[PaymentCounts]] = {
    val upper = to.fold(Fragment.empty)(t => fr"AND booked_at < $t")
    (fr"SELECT category_id," ++ paymentCounts ++
      fr"FROM bank_transactions WHERE category_id IS NOT NULL AND is_internal = 0 AND booked_at >= $from" ++ upper ++
      fr"GROUP BY category_id").query[PaymentCounts].to[List].transact(xa)
  }

  override def dailyNetByAccount(from: Instant, to: Instant): IO[List[DailyAccountNet]] =
    // `<= to` rather than `< to`: the caller names the last day it wants, and booked_at is midnight of that day.
    sql"""SELECT eb_account_uid, currency, substr(booked_at, 1, 10) AS d, SUM(amount_cents)
          FROM bank_transactions
          WHERE booked_at >= $from AND booked_at <= $to
          GROUP BY eb_account_uid, currency, d"""
      .query[DailyAccountNet]
      .to[List]
      .transact(xa)

  override def dailyNetByAccountAndCategory(from: Instant, to: Instant): IO[List[AccountMovement]] =
    // `with_holding`: the other side of the entry is a holding account of the user. It is known by the IBAN of the counterparty, which is the
    // IBAN of a bank account that is linked to an account with that role.
    sql"""SELECT eb_account_uid, currency, substr(booked_at, 1, 10) AS d, category_id, is_internal,
                 CASE WHEN counterparty_account IS NOT NULL AND REPLACE(UPPER(counterparty_account), ' ', '') IN (
                        SELECT REPLACE(UPPER(l.iban), ' ', '')
                        FROM bank_account_links l JOIN accounts a ON a.id = l.link_target_id
                        WHERE l.link_target_kind = 'account' AND a.role = 'holding' AND l.iban IS NOT NULL)
                      THEN 1 ELSE 0 END AS with_holding,
                 SUM(amount_cents)
          FROM bank_transactions
          WHERE booked_at >= $from AND booked_at <= $to
          GROUP BY eb_account_uid, currency, d, category_id, is_internal, with_holding"""
      .query[(String, Currency, String, Option[CategoryId], Int, Int, Long)]
      .map { case (uid, currency, day, category, internal, withHolding, cents) =>
        AccountMovement(uid, currency, day, category, internal != 0, withHolding != 0, cents)
      }
      .to[List]
      .transact(xa)

  override def latestBookedAt(ebAccountUid: String): IO[Option[Instant]] =
    sql"SELECT MAX(booked_at) FROM bank_transactions WHERE eb_account_uid = $ebAccountUid".query[Option[Instant]].unique.transact(xa)

  override def setCategory(id: BankTransactionId, categoryId: Option[CategoryId]): IO[Unit] = {
    val source: Option[CategorySource] = categoryId.map(_ => CategorySource.Manual)
    sql"UPDATE bank_transactions SET category_id = $categoryId, category_source = $source WHERE id = $id".update.run.transact(xa).void
  }

  override def setNote(id: BankTransactionId, note: Option[String]): IO[Unit] =
    sql"UPDATE bank_transactions SET note = $note WHERE id = $id".update.run.transact(xa).void

  override def applyCategoryUpdates(updates: List[(BankTransactionId, Option[CategoryId], Option[CategorySource])]): IO[Unit] =
    if updates.isEmpty then IO.unit
    else {
      val sql  = "UPDATE bank_transactions SET category_id = ?, category_source = ? WHERE id = ?"
      val rows = updates.map { case (id, cat, src) => (cat, src, id) }
      Update[(Option[CategoryId], Option[CategorySource], BankTransactionId)](sql).updateMany(rows).transact(xa).void
    }

  override def repointAccount(oldUid: String, newConnectionId: BankConnectionId, newUid: String): IO[Unit] =
    sql"""UPDATE bank_transactions SET connection_id = $newConnectionId, eb_account_uid = $newUid
          WHERE eb_account_uid = $oldUid""".update.run.transact(xa).void

  override def markInternalTransfers(): IO[Unit] = {
    // A transaction is internal when EITHER its counterparty is one of our own accounts (by IBAN), OR its remittance is one of the bank's own-movement
    // descriptors that carry no counterparty IBAN (credit-card repayments landing on the card, auto-savings sweeps).
    val ownIbanMatch    =
      fr"""(counterparty_account IS NOT NULL AND REPLACE(UPPER(counterparty_account), ' ', '') IN
            (SELECT REPLACE(UPPER(iban), ' ', '') FROM bank_account_links WHERE iban IS NOT NULL))"""
    val descriptorMatch = BankTransactionRepositoryImpl.internalRemittancePatterns.map(p => fr"remittance LIKE ${s"%$p%"}")
    // The other side of a transfer that names this account. Some banks send a transfer from a clearing IBAN that is not the IBAN of the sender
    // (an express transfer from Revolut comes from an IBAN of Santander). The sending side names our IBAN, so we find the receiving side by it:
    // the opposite amount in the same currency, on this account, some days apart at most.
    val pairedSide      =
      fr"""id IN (
            SELECT t.id FROM bank_transactions t
            JOIN bank_account_links l ON l.eb_account_uid = t.eb_account_uid AND l.iban IS NOT NULL
            JOIN bank_transactions o ON o.eb_account_uid <> t.eb_account_uid
              AND o.amount_cents = -t.amount_cents AND o.currency = t.currency
              AND o.counterparty_account IS NOT NULL
              AND REPLACE(UPPER(o.counterparty_account), ' ', '') = REPLACE(UPPER(l.iban), ' ', '')
              AND ABS(julianday(date(o.booked_at)) - julianday(date(t.booked_at))) <= ${BankTransactionRepositoryImpl.transferMaxDaysApart})"""
    val isInternal      = (ownIbanMatch :: pairedSide :: descriptorMatch).reduce(_ ++ fr" OR " ++ _)
    // Only the rows whose answer changed are written. This runs at each start and after each import; before, it wrote every row each time,
    // and the whole table went through the write-ahead log for nothing.
    (fr"UPDATE bank_transactions SET is_internal = 1 - is_internal WHERE is_internal <> CASE WHEN (" ++ isInternal ++ fr") THEN 1 ELSE 0 END").update.run
      .transact(xa)
      .void
  }
}

object BankTransactionRepositoryImpl {

  /** The columns of a bank transaction, in the order of the SELECT. */
  final private case class StoredColumns(
      id: BankTransactionId,
      connectionId: BankConnectionId,
      ebAccountUid: String,
      entryReference: Option[String],
      dedupKey: String,
      amountCents: Long,
      currency: Currency,
      status: TransactionStatus,
      bookedAt: Instant,
      counterpartyName: Option[String],
      counterpartyAccount: Option[String],
      remittance: Option[String],
      bankTransactionCode: Option[String],
      categoryId: Option[CategoryId],
      rawJson: String,
      importedAt: Instant,
      internal: Boolean,
      categorySource: Option[CategorySource],
      note: Option[String],
  ) {
    def toModel: BankTransaction =
      BankTransaction(
        id,
        connectionId,
        ebAccountUid,
        entryReference,
        dedupKey,
        amountCents,
        currency,
        status,
        bookedAt,
        counterpartyName,
        counterpartyAccount,
        remittance,
        bankTransactionCode,
        categoryId,
        rawJson,
        importedAt,
        internal,
        categorySource,
        note,
      )
  }

  /** The maximum number of days between the two sides of one transfer between own accounts. A transfer sent on a Friday can be booked on the next
    * Monday or Tuesday.
    */
  val transferMaxDaysApart: Int = 4

  /** Bank descriptors that mark an internal money movement even when no counterparty IBAN is reported (PKO). Stored remittances are upper-case; LIKE
    * is case-insensitive for the ASCII parts and matches the Polish letters as-is. Extend as new patterns surface.
    */
  val internalRemittancePatterns: List[String] = List(
    "SPŁATA NALEŻNOŚCI", // credit-card repayment received (lands on the card account)
    "AUTOOSZCZĘDZANIE",  // automatic savings sweep
    "AUTOSAVER",
    // A currency exchange inside one bank (Revolut): the money leaves the account of one currency and arrives on the account of the other.
    // Neither entry names a counterparty, so without this both count as income and as spend.
    "Exchanged to ",
  )
}
