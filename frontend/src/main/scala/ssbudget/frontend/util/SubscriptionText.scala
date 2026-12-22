package ssbudget.frontend.util

import ssbudget.shared.model.*

/** The words and the order of the Subscriptions page. */
object SubscriptionText {

  def every(c: SubscriptionCadence): String = c match {
    case SubscriptionCadence.Monthly => "month"
    case SubscriptionCadence.Yearly  => "year"
  }

  /** A filter in one line: the text, and its amount when it has one. */
  def filter(f: PaymentFilter): String = f.text + f.amountCents.fold("")(c => s" at ${MoneyFormatter.formatBare(c)}")

  def filters(all: PaymentFilters): String = all.toList.map(filter).mkString(" or ")

  /** The mark of a state that needs a look, with its colour. An active subscription has none. */
  def mark(s: SubscriptionState): Option[(String, String)] = s.status match {
    case SubscriptionStatus.Active          => None
    case SubscriptionStatus.NotSeen         => Some(("not seen", "text-bg-warning"))
    case SubscriptionStatus.ChargedAfterEnd => Some(("charged after end", "text-bg-danger"))
    case SubscriptionStatus.NoPayments      => Some(("no payments", "text-bg-warning"))
    case SubscriptionStatus.Ended           => Some(("ended", "text-bg-light border"))
  }

  /** A column that the list can be sorted by. */
  enum Column {
    case Name, Price, PerMonth, Last, Next, Year

    /** The direction of the first click: names from A, days from the nearest, amounts from the largest. */
    def startsAscending: Boolean = this == Name || this == Next
  }

  /** The list in the order of one column; equal ones by name. A subscription with no value there (no payment, no next one) is last in both
    * directions. An amount is compared in the primary currency.
    */
  def sorted(states: List[SubscriptionState], by: Column, ascending: Boolean): List[SubscriptionState] = {
    val byName = states.sortBy(_.subscription.name.toLowerCase)

    def ordered(key: SubscriptionState => Option[Long]): List[SubscriptionState] = {
      val (known, unknown) = byName.partition(key(_).isDefined)
      known.sortBy(s => key(s).map(k => if ascending then k else -k)) ++ unknown
    }

    by match {
      case Column.Name     => if ascending then byName else byName.reverse
      case Column.Price    => ordered(_.last.map(_.primaryCents))
      case Column.PerMonth => ordered(s => s.last.map(_ => s.perMonthCents))
      case Column.Last     => ordered(_.last.map(_.day.toEpochDay))
      case Column.Next     => ordered(_.nextOn.map(_.toEpochDay))
      case Column.Year     => ordered(s => Some(s.yearPaidCents))
    }
  }

  /** How often a proposal comes; "?" = only two payments, so it can be chance. */
  def cadence(c: UnlistedCharge): String = SubscriptionCadence.asString(c.cadence) + (if c.proved then "" else "?")

  /** One amount in major units, a comma or a dot for the decimals; empty = no amount. Left = the text is not an amount. */
  def parseAmount(text: String): Either[String, Option[Long]] = {
    val t = text.trim
    if t.isEmpty then Right(None)
    else if t.matches("\\d+([.,]\\d{1,2})?") then Right(Some((BigDecimal(t.replace(',', '.')) * 100).toLong))
    else Left(t)
  }
}
