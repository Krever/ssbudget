package ssbudget.shared.model

import io.circe.Codec
import ssbudget.shared.json.{EnumCodec, StringId}

import java.time.{Instant, LocalDate}

final case class SubscriptionId(value: String) extends AnyVal

object SubscriptionId extends StringId[SubscriptionId]

/** What the user says about a subscription: only what the bank cannot say.
  *
  * @param filters
  *   which bank entries are its payments
  * @param endedOn
  *   the day it ended (the user cancelled it); a payment after it is shown as a fault
  */
final case class SubscriptionSettings(
    name: String,
    filters: PaymentFilters,
    cadence: SubscriptionCadence,
    note: Option[String],
    endedOn: Option[LocalDate],
) derives Codec.AsObject

/** A subscription that the user named. The price, the last payment and the cost are read from the transactions. It has no effect on free money or on
  * the budgets.
  */
final case class Subscription(id: SubscriptionId, settings: SubscriptionSettings, createdAt: Instant) derives Codec.AsObject {
  export settings.{cadence, endedOn, filters, name, note}
}

/** How often a subscription is paid. The days are not exact (a weekend, a retry of the card, a late booking), and two questions need two limits.
  *
  * @param slackDays
  *   how far from the exact day a payment can be and still show a regular row. It is narrow: with some days more, the visits to a shop look monthly
  * @param patienceDays
  *   how late the next payment of a known subscription can be before it counts as not seen. It is wider, because the row is known to be regular
  */
enum SubscriptionCadence(slackDays: Long, patienceDays: Long) {
  case Monthly extends SubscriptionCadence(slackDays = 5, patienceDays = 7)
  case Yearly  extends SubscriptionCadence(slackDays = 15, patienceDays = 21)

  def next(day: LocalDate): LocalDate = this match {
    case Monthly => day.plusMonths(1)
    case Yearly  => day.plusYears(1)
  }

  /** The part of one payment that is of one month. */
  def perMonth(cents: Long): Long = this match {
    case Monthly => cents
    case Yearly  => math.round(cents / 12.0)
  }

  /** On `today`, the payment after `last` is later than a small delay explains. */
  def isLate(last: LocalDate, today: LocalDate): Boolean = today.isAfter(next(last).plusDays(patienceDays))

  /** `to` can be the payment that follows `from` in a regular row. */
  def follows(from: LocalDate, to: LocalDate): Boolean = {
    val exact = next(from)
    !to.isBefore(exact.minusDays(slackDays)) && !to.isAfter(exact.plusDays(slackDays))
  }
}

object SubscriptionCadence {
  def asString(c: SubscriptionCadence): String = c match {
    case Monthly => "monthly"
    case Yearly  => "yearly"
  }

  def fromString(s: String): Either[String, SubscriptionCadence] =
    values.find(asString(_) == s).toRight(s"Unknown cadence: $s (monthly or yearly)")

  given Codec[SubscriptionCadence] = EnumCodec(values, asString, "cadence")
}

enum SubscriptionStatus {

  /** Paid, and the next payment is not late. */
  case Active

  /** The next payment is late: it was probably ended, or its price or text changed. */
  case NotSeen
  case Ended

  /** Ended by the user, and paid again after that. */
  case ChargedAfterEnd

  /** No transaction matches. */
  case NoPayments

  /** It is in the cost of a month. */
  def counts: Boolean = this == Active || this == ChargedAfterEnd
}

object SubscriptionStatus {
  def asString(s: SubscriptionStatus): String = s match {
    case Active          => "active"
    case NotSeen         => "not_seen"
    case Ended           => "ended"
    case ChargedAfterEnd => "charged_after_end"
    case NoPayments      => "no_payments"
  }

  given Codec[SubscriptionStatus] = EnumCodec(values, asString, "subscription status")
}

/** One payment: the price of the merchant in its own currency, and what it cost in the primary currency at the rate of its day. */
final case class SubscriptionPayment(
    id: BankTransactionId,
    day: LocalDate,
    amountCents: Long,
    currency: Currency,
    primaryCents: Long,
    text: String,
) derives Codec.AsObject

/** The subscription that a bank entry is of, as the entry shows it.
  *
  * @param afterEnd
  *   the subscription ended before this payment: a fault
  */
final case class SubscriptionLink(id: SubscriptionId, name: String, afterEnd: Boolean) derives Codec.AsObject

final case class HiddenChargeId(value: String) extends AnyVal

object HiddenChargeId extends StringId[HiddenChargeId]

/** A regular payment that the user said is no subscription: what fits its filters is not proposed for the list. */
final case class HiddenCharge(id: HiddenChargeId, text: String, filters: PaymentFilters, createdAt: Instant) derives Codec.AsObject

/** A subscription with its figures of today.
  *
  * @param last
  *   the newest payment
  * @param since
  *   the day of the oldest payment
  * @param nextOn
  *   when the next payment is expected; None when it is ended or was never paid
  * @param perMonthCents
  *   the last payment as a cost of one month, in the primary currency, in every state
  * @param yearPaidCents
  *   what was paid in the last 365 days less the refunds, in the primary currency
  */
final case class SubscriptionState(
    subscription: Subscription,
    status: SubscriptionStatus,
    last: Option[SubscriptionPayment],
    since: Option[LocalDate],
    paymentCount: Int,
    nextOn: Option[LocalDate],
    perMonthCents: Long,
    yearPaidCents: Long,
) derives Codec.AsObject {

  /** What of `perMonthCents` is in the total of the list. */
  def countedCents: Long = if status.counts then perMonthCents else 0L
}

/** Regular payments that no subscription holds: a proposal for the list.
  *
  * @param text
  *   the bank text of the last payment, without the parts that change
  * @param filters
  *   what a new subscription needs to hold these payments
  * @param pricesCents
  *   newest first; more than one when the price changed
  * @param days
  *   newest first
  */
final case class UnlistedCharge(
    text: String,
    filters: PaymentFilters,
    pricesCents: List[Long],
    currency: Currency,
    days: List[LocalDate],
    cadence: SubscriptionCadence,
) derives Codec.AsObject {

  /** Two payments can be regular by chance; three are not. */
  def proved: Boolean = days.size > 2

  /** The next payment is late: it probably ended. */
  def stopped(today: LocalDate): Boolean = days.headOption.exists(cadence.isLate(_, today))
}
