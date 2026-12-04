package ssbudget.backend.service

import ssbudget.shared.model.{LoanInterestBasis, LoanRate, LoanStatement}

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** The remaining principal of a loan, from its statements, its rates and its payments.
  *
  * Interest accrues on the remaining principal at the rate in force on each day: principal × rate × days / 365 (actual/365). At each payment the
  * interest since the last payment is paid first (rounded to the cent); the rest of the payment lowers the principal (an overpayment needs nothing
  * more). A statement corrects the principal but does not cut that interval: the bank charges the next payment the interest of the whole interval
  * since the payment before it. Only when no payment is before it does the interval start at the statement. A statement is the principal at the END
  * of its day: it holds the payments of that day. Before the first statement the principal is carried BACK through the payments: before = (after +
  * payment) / (1 + rate × days / 365). There is no figure before the first payment, and none with no statement. The principal is never below zero.
  *
  * [[Terms]] change two parts of the rule for one loan: the interest of a payment can be principal × rate / 12, whatever the days (`Monthly`, the
  * rule of the schedules of mBank), and a fixed charge of each payment can lower no principal (it counts as interest).
  *
  * A payment repays at most what is owed: the rest of a final overpayment is neither repaid nor interest. A payment that does not cover its interest
  * is interest only, in both directions: the principal neither falls nor grows across it.
  */
object LoanMath {

  final case class Payment(day: LocalDate, cents: Long)

  final case class Split(repaidCents: Long, interestCents: Long, count: Int)

  /** How the interest of a payment is counted, and the part of each payment that lowers no principal. */
  final case class Terms(basis: LoanInterestBasis, chargeCents: Long)

  object Terms {
    val Daily: Terms = Terms(LoanInterestBasis.Daily, 0L)
  }

  /** One step of the timeline: the principal at the end of `day`, after a payment or a statement of that day. */
  final private case class Step(
      day: LocalDate,
      payment: Option[Payment],
      interestCents: Long,
      principalCents: Long,
      estimated: Boolean,
      // What the payment lowered the principal by: at most what was owed, so a final overpayment and a payment after the loan is paid off do
      // not count as repaid above it.
      repaidCents: Long = 0L,
  )

  /** The days of an interval when the first payment has no payment before it. */
  private val firstInterval = 30

  def principalAt(
      day: LocalDate,
      statements: List[LoanStatement],
      rates: List[LoanRate],
      payments: List[Payment],
      terms: Terms = Terms.Daily,
  ): Option[(Long, Boolean)] =
    timeline(statements, rates, payments, terms)._1.filterNot(_.day.isAfter(day)).lastOption.map(s => (s.principalCents, s.estimated))

  def split(
      from: LocalDate,
      to: LocalDate,
      statements: List[LoanStatement],
      rates: List[LoanRate],
      payments: List[Payment],
      terms: Terms = Terms.Daily,
  ): Split = {
    val steps = timeline(statements, rates, payments, terms)._2.filter(s => !s.day.isBefore(from) && !s.day.isAfter(to))
    Split(steps.map(_.repaidCents).sum, steps.map(_.interestCents).sum, steps.size)
  }

  /** The interest of the interval from `from` (excluded) to `to` (included) as a part of the principal. Daily: the sum of rate / 365 over its days,
    * with the rate of each day. Monthly: rate / 12, with the mean rate of its days (one payment is one month). An empty interval has none.
    */
  private def factor(from: LocalDate, to: LocalDate, rates: List[LoanRate], basis: LoanInterestBasis): Double = {
    val sorted                    = rates.sortBy(_.validFrom.toEpochDay)
    def rateOn(d: LocalDate): Int = sorted.filterNot(_.validFrom.isAfter(d)).lastOption.orElse(sorted.headOption).fold(0)(_.annualRateBp)
    val daily                     = Iterator.iterate(from.plusDays(1))(_.plusDays(1)).takeWhile(!_.isAfter(to)).map(d => rateOn(d) / 10000.0).toList
    basis match {
      case LoanInterestBasis.Daily   => daily.map(_ / 365.0).sum
      case LoanInterestBasis.Monthly => if daily.isEmpty then 0.0 else daily.sum / daily.size / 12.0
    }
  }

  /** The principal at the end of each day that has a step, and the steps of all payments (for the split; a payment on the day of the first statement
    * is in the second list only, because that day's principal is the statement).
    */
  private def timeline(statements: List[LoanStatement], rates: List[LoanRate], payments: List[Payment], terms: Terms): (List[Step], List[Step]) =
    statements.sortBy(_.onDate.toEpochDay) match {
      case Nil                 => (Nil, Nil)
      case sorted @ first :: _ =>
        val pays      = payments.sortBy(_.day.toEpochDay)
        val upToFirst = pays.filterNot(_.day.isAfter(first.onDate))
        // Before the first statement: back from it, through the payments of its day and of the days before. The payment before each one is found
        // by its place in the list, not by its value: two equal payments on one day are two payments.
        val back      = upToFirst.zipWithIndex.reverse
          .foldLeft((first.principalCents, List.empty[Step])) { case ((after, acc), (p, i)) =>
            val from    = if i == 0 then p.day.minusDays(firstInterval) else upToFirst(i - 1).day
            val f       = factor(from, p.day, rates, terms.basis)
            // after = before × (1 + factor) − (payment − charge), so before = (after + payment − charge) / (1 + factor). But a payment that does
            // not cover its interest leaves the principal where it was (counting forward caps the interest at the payment), so then before = after.
            val covered = math.round(after * f) + terms.chargeCents < p.cents
            val before  = if covered then math.round((after + p.cents - terms.chargeCents) / (1 + f)) else after
            val repaid  = before - after
            // The step of the day BEFORE this payment's day holds `before`; the payment's own day holds `after`.
            (before, Step(p.day, Some(p), p.cents - repaid, after, estimated = true, repaidCents = repaid) :: acc)
          }
          ._2
        // A step of each payment day before the statement holds the principal after that payment; the statement's day itself is the statement.
        val backSteps = back.filter(_.day.isBefore(first.onDate))
        // From the first statement on: the payments and the statements in the order of their days (a statement after the payments of its day).
        val events    = (pays.filter(_.day.isAfter(first.onDate)).map(Left(_)) ++ sorted.drop(1).map(Right(_)))
          .sortBy(e => (e.fold(_.day, _.onDate).toEpochDay, e.isRight))
        val start     = Step(first.onDate, None, 0L, first.principalCents, estimated = false)
        // The day the interest of the next payment counts from: the last payment on or before the first statement, else the statement.
        val lastPaid  = pays.filterNot(_.day.isAfter(first.onDate)).lastOption.fold(first.onDate)(_.day)
        val forward   = events
          .foldLeft((List(start), lastPaid)) { case ((acc, paidOn), e) =>
            val last = acc.head
            e match {
              case Right(s) => (Step(s.onDate, None, 0L, s.principalCents, estimated = false) :: acc, paidOn)
              case Left(p)  =>
                val interest =
                  math.min(math.round(last.principalCents * factor(paidOn, p.day, rates, terms.basis)) + terms.chargeCents, p.cents)
                val after    = math.max(0L, last.principalCents - (p.cents - interest))
                (Step(p.day, Some(p), interest, after, estimated = true, repaidCents = last.principalCents - after) :: acc, p.day)
            }
          }
          ._1
          .reverse
        (backSteps ++ forward, back ++ forward.filter(_.payment.isDefined))
    }

  /** Days between two days (for tests and readers). */
  def daysBetween(from: LocalDate, to: LocalDate): Long = ChronoUnit.DAYS.between(from, to)
}
