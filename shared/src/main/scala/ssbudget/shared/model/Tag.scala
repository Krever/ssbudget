package ssbudget.shared.model

import io.circe.Codec
import ssbudget.shared.json.StringId

import java.time.{Instant, LocalDate}

final case class TagId(value: String) extends AnyVal

object TagId extends StringId[TagId]

/** A set of bank transactions that somebody picked (a trip, Christmas), to see what it cost in all. It has no dates and no rule. */
final case class Tag(id: TagId, name: String, createdAt: Instant) derives Codec.AsObject

/** The part of the spend of a tag that is in one category (None = no category). Positive = spent; a refund makes it smaller, and it can be negative.
  */
final case class TagCategoryAmount(categoryId: Option[CategoryId], spentCents: Long) derives Codec.AsObject

/** A tag with its figures. `spentCents` is minus the net of its transactions, in the primary currency, each one at the rate of its own day.
  * `firstDay` and `lastDay` are the days of its first and last transaction (None when it has none). `byCategory` is largest first.
  */
final case class TagSummary(
    id: TagId,
    name: String,
    count: Int,
    spentCents: Long,
    firstDay: Option[LocalDate],
    lastDay: Option[LocalDate],
    byCategory: List[TagCategoryAmount],
) derives Codec.AsObject
