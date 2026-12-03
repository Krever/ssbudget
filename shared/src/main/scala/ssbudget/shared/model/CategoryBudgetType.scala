package ssbudget.shared.model

import io.circe.Codec
import ssbudget.shared.json.EnumCodec

/** How a category's monthly budget predicts the money still to move before the next paycheck. The monthly figure is applied to one period UNSCALED,
  * which assumes a period is roughly a month long — see [[Period]], which no longer enforces that. Set per category (None = not a budget):
  *   - [[Steady]]: time-based (groceries, restaurants, fuel). Reserve the remaining-time share of the budget; overspending never zeroes it out ("you
  *     still have to eat").
  *   - [[Bill]]: a set number of payments per period (rent: one; a kindergarten billed twice: two). Reserve the full expected amount, and release an
  *     equal 1/N share of it as each payment lands, regardless of its exact amount — so a single-payment Bill is settled by the first one.
  *   - [[Subscription]]: fixed pool (subscriptions). Reserve `budget − spent`; not time-sensitive — pay them all early and nothing more is reserved.
  *
  * All three work in either direction: they are given magnitudes in the budget's own direction, so for a category whose money flows IN — rent from a
  * tenant, a recurring refund, a side income — the very same formulas predict what is still expected to ARRIVE. See [[remaining]].
  */
enum CategoryBudgetType {
  case Steady, Bill, Subscription
}

object CategoryBudgetType {

  def asString(t: CategoryBudgetType): String = t match {
    case Steady       => "steady"
    case Bill         => "bill"
    case Subscription => "subscription"
  }

  def fromString(s: String): Either[String, CategoryBudgetType] = s match {
    case "steady"       => Right(Steady)
    case "bill"         => Right(Bill)
    case "subscription" => Right(Subscription)
    case other          => Left(s"Unknown category budget type: $other")
  }

  /** How much of a budget is still expected to move before the next paycheck. Works in MAGNITUDES only — `budgetCents` and `movedCents` are both
    * counted in the budget's own direction (spent for an expense, received for an income), and the result is what's left in that same direction.
    *
    * Direction is deliberately not this function's business: [[ssbudget.shared.api.CategorySummary]] owns the one rule for which way a category's
    * money flows and converts on the way in and out, so the formulas here read the same for a bill you owe and for rent a tenant owes you.
    *
    * `paymentsMade` (see [[billPaymentsMade]]) and `expectedPayments` only matter to a [[Bill]].
    */
  def remaining(t: CategoryBudgetType, budgetCents: Long, movedCents: Long, elapsed: Double, paymentsMade: Int, expectedPayments: Int): Long = {
    val e      = math.max(0.0, math.min(1.0, elapsed))
    val budget = math.max(0L, budgetCents)
    t match {
      case Steady       => math.max(0L, ((1.0 - e) * budget).toLong) // remaining-time share of the budget; independent of overspend
      case Bill         =>
        val expected = math.max(1, expectedPayments) // stored values are already >= 1; this only keeps a bad row from dividing by zero
        budget * math.max(0, expected - paymentsMade) / expected // each payment releases its share
      case Subscription => math.max(0L, budget - movedCents)         // fixed pool: draw it down to zero
    }
  }

  /** The weight of a new day in the smoothed Steady figure ([[steadyRemaining]]): a change reaches free money over about three days. Chosen by a
    * replay of the recorded periods (December 2026, the five Steady categories): against the plain figure it halved the largest one-day move of free
    * money (27% of the budget to 13%) and cut its total day-to-day movement by a third, for an error against the real spend of the period of 23% of
    * the budget instead of 22%. A tolerance band around the pace, a curved pace from history and a pool all did worse on that balance.
    */
  val SteadySmoothingWeight: Double = 0.3

  /** What a Steady budget still expects, smoothed: the plain figure (the remaining-time share of the budget) moves free money with the day of each
    * shop, up on the days without one and down by the whole shop on the day of it. Here the forecast of the period's total (spent so far + still
    * expected) is smoothed from day to day, so a change reaches free money over a few days. The weight of the new day grows to 1 at the end of the
    * period, so the last day has the plain figure and the period ends where it would have ended.
    *
    * `movedByDay` is what moved in the budget's direction on each day of the period, from its first day to the day of the figure (0 for a day with
    * nothing); `periodDays` is the length of the period to its expected end. The elapsed share of day `i` is `i / periodDays`, as
    * `Period.elapsedFraction` has it.
    */
  def steadyRemaining(budgetCents: Long, movedByDay: List[Long], periodDays: Int): Long = {
    val budget = math.max(0L, budgetCents)
    if movedByDay.isEmpty || periodDays <= 0 then budget
    else {
      val (spent, smoothed) = movedByDay.zipWithIndex.foldLeft((0L, 0.0)) { case ((spentBefore, previous), (moved, i)) =>
        val spent    = spentBefore + moved
        val elapsed  = math.min(1.0, i.toDouble / periodDays)
        val forecast = spent + (1.0 - elapsed) * budget
        val weight   = SteadySmoothingWeight + (1.0 - SteadySmoothingWeight) * math.pow(elapsed, 4)
        (spent, if i == 0 then forecast else previous + weight * (forecast - previous))
      }
      math.max(0L, math.round(smoothed - spent))
    }
  }

  /** How many of a Bill's payments count as made, from the transactions that moved in the budget's direction. A payment only counts once the NET
    * movement is in that direction, so a payment refunded in the same period is no progress; any net movement counts as at least one payment.
    */
  def billPaymentsMade(movedCents: Long, transactionsMoved: Int): Int = if movedCents > 0 then math.max(1, transactionsMoved) else 0

  given Codec[CategoryBudgetType] = EnumCodec(values, asString, "category budget type")
}
