package ssbudget.backend.service

import ssbudget.shared.model.*

import java.time.LocalDate

/** The state of a subscription today, from its charges. Pure: `today` and the charges come from the caller. */
object SubscriptionMath {

  private val EndGraceDays = 3L

  /** A payment that came after the end of its subscription. A payment of the last days before the end can be booked some days after it. */
  def afterEnd(s: Subscription, c: Charge): Boolean = !c.refund && s.endedOn.exists(end => c.day.isAfter(end.plusDays(EndGraceDays)))

  /** The payments in these charges, newest first; a refund is none. */
  def payments(charges: List[Charge], rates: RateTable): List[SubscriptionPayment] =
    newestFirst(charges).map(payment(_, rates))

  private def payment(c: Charge, rates: RateTable): SubscriptionPayment =
    SubscriptionPayment(c.id, c.day, c.amountCents, c.currency, c.primaryCents(rates), c.text)

  /** @param own
    *   the charges of this subscription
    */
  def state(s: Subscription, own: List[Charge], rates: RateTable, today: LocalDate): SubscriptionState = {
    val paid    = newestFirst(own)
    val last    = paid.headOption
    val yearAgo = today.minusDays(365)
    val status  = (s.endedOn, last) match {
      case (Some(_), Some(c)) if afterEnd(s, c)              => SubscriptionStatus.ChargedAfterEnd
      case (Some(_), _)                                      => SubscriptionStatus.Ended
      case (None, None)                                      => SubscriptionStatus.NoPayments
      case (None, Some(c)) if s.cadence.isLate(c.day, today) => SubscriptionStatus.NotSeen
      case (None, Some(_))                                   => SubscriptionStatus.Active
    }
    SubscriptionState(
      subscription = s,
      status = status,
      last = last.map(payment(_, rates)),
      since = paid.lastOption.map(_.day),
      paymentCount = paid.size,
      nextOn = if s.endedOn.isDefined then None else last.map(c => s.cadence.next(c.day)),
      perMonthCents = last.fold(0L)(c => s.cadence.perMonth(c.primaryCents(rates))),
      yearPaidCents = own.filter(_.day.isAfter(yearAgo)).map(c => if c.refund then -c.primaryCents(rates) else c.primaryCents(rates)).sum,
    )
  }

  /** The payments only: a refund is none. */
  def newestFirst(charges: List[Charge]): List[Charge] = charges.filterNot(_.refund).sortBy(-_.day.toEpochDay)
}
