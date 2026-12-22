package ssbudget.backend.service

import cats.effect.IO
import ssbudget.backend.db.Repositories
import ssbudget.shared.model.*

import java.time.LocalDate

/** Which subscription a charge is of. THE one answer: the mark on a transaction, the filter of the transaction list and the figures of the list all
  * read it. The link is not stored: the filters of the subscriptions decide, so a changed filter moves its entries at once and nothing can be out of
  * step. A refund is of the subscription too. An internal transfer is no charge, so it is of none.
  */
object SubscriptionLinks {

  /** A charge that fits the filters of more than one goes to the first in the order of [[FilterMatcher.rank]], then to the older subscription. */
  def of(subscriptions: List[Subscription]): Charge => Option[Subscription] = {
    val inOrder = subscriptions
      .flatMap(s => FilterMatcher.all(s.filters).map(m => (s, m)))
      .sortBy { case (s, m) => (m.rank, s.createdAt.toEpochMilli, s.id.value) }
    c => inOrder.collectFirst { case (s, m) if m.fits(c) => s }
  }

  /** The mark of a transaction. */
  def mark(subscriptions: List[Subscription]): BankTransaction => Option[SubscriptionLink] = {
    val find = of(subscriptions)
    t =>
      for {
        c <- if subscriptions.isEmpty then None else Charge.of(t)
        s <- find(c)
      } yield SubscriptionLink(s.id, s.name, SubscriptionMath.afterEnd(s, c))
  }

  /** All entries of one subscription. */
  def transactionIds(repos: Repositories, id: SubscriptionId): IO[List[BankTransactionId]] =
    for {
      subs    <- repos.subscriptions.findAll
      charges <- charges(repos)
      find     = of(subs)
    } yield charges.filter(find(_).exists(_.id == id)).map(_.id)

  /** The charges in the bank entries, oldest first: all of them, or those from a day on. */
  def charges(repos: Repositories, from: Option[LocalDate] = None): IO[List[Charge]] =
    repos.bankTransactions.list(None, from.map(PeriodWindow.startOf), None).map(_.reverse.flatMap(Charge.of))
}
