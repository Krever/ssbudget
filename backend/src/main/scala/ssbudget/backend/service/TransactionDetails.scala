package ssbudget.backend.service

import cats.effect.IO
import ssbudget.backend.db.Repositories
import ssbudget.shared.model.BankTransaction

/** Fills the two fields of a transaction that are not columns: its tags, and its amount in the primary currency at the rate of its own day. Every
  * read that gives transactions to the page or to MCP goes through it.
  */
final class TransactionDetails(repos: Repositories) {

  def enrich(txs: List[BankTransaction]): IO[List[BankTransaction]] =
    if txs.isEmpty then IO.pure(Nil)
    else
      for {
        tags  <- repos.tags.tagIdsFor(txs.map(_.id))
        rates <- RateTable.load(repos)
      } yield txs.map { t =>
        val primaryAmount =
          Option.when(t.currency != rates.primary)(rates.convert(t.amountCents, t.currency, PeriodWindow.dayOf(t.bookedAt)))
        t.copy(tagIds = tags.getOrElse(t.id, Nil), primaryAmountCents = primaryAmount)
      }

  def enrichOne(tx: BankTransaction): IO[BankTransaction] = enrich(List(tx)).map(_.headOption.getOrElse(tx))
}
