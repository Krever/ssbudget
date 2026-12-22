package ssbudget.shared.api

import ssbudget.shared.model.{SubscriptionId, TagId}
import sttp.tapir.*

/** Which transactions to list, in which order. The filters are ANDed; `None` = no filter.
  *
  * @param month
  *   a `YYYY-MM`, or one of the periods of [[MonthFilter]]
  * @param category
  *   "all", "uncategorized" (see [[CategoryFilter]]), or a category id
  * @param sort
  *   "date" or "amount" (with its sign)
  * @param limit
  *   the most rows to give; `None` = the limit of the server
  * @param q
  *   free text: without regard to diacritics, tolerant of typing errors, ANDed across its words
  * @param subscription
  *   only the entries of this subscription
  */
final case class TransactionQuery(
    accountUid: Option[String] = None,
    month: Option[String] = None,
    category: Option[String] = None,
    hideInternal: Boolean = false,
    sort: String = "date",
    asc: Boolean = false,
    limit: Option[Int] = None,
    q: Option[String] = None,
    tag: Option[TagId] = None,
    subscription: Option[SubscriptionId] = None,
)

object TransactionQuery {

  /** The query string of the endpoint, for the server and for the client. */
  val input: EndpointInput[TransactionQuery] =
    query[Option[String]]("accountUid")
      .and(query[Option[String]]("month"))
      .and(query[Option[String]]("category"))
      .and(query[Boolean]("hideInternal").default(false))
      .and(query[String]("sort").default("date"))
      .and(query[Boolean]("asc").default(false))
      .and(query[Option[Int]]("limit"))
      .and(query[Option[String]]("q"))
      .and(query[Option[TagId]]("tag"))
      .and(query[Option[SubscriptionId]]("subscription"))
      .mapTo[TransactionQuery]
}
