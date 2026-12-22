package ssbudget.shared.api

import io.circe.Codec
import ssbudget.shared.model.*

import java.time.LocalDate

/** The list; the figures are in the primary currency. */
final case class SubscriptionList(primary: Currency, subscriptions: List[SubscriptionState]) derives Codec.AsObject {

  /** The cost of a month: the subscriptions that count (see [[SubscriptionStatus.counts]]). */
  def monthlyCents: Long = subscriptions.map(_.countedCents).sum
}

/** The day a subscription ended; None = it did not end. Only this changes, so an edit made in another place stays. */
final case class SetSubscriptionEnd(endedOn: Option[LocalDate]) derives Codec.AsObject

/** "This is no subscription": the text and the filters of an [[UnlistedCharge]]. */
final case class HideCharge(text: String, filters: PaymentFilters) derives Codec.AsObject
