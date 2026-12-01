package ssbudget.backend.service

import ssbudget.shared.model.Period

import java.time.{Instant, LocalDate, ZoneOffset}

/** Where a period begins and ends, for every reader of the bank ledger and of the balance history. This is the ONE definition; a query, a report or a
  * daily term asks it and does not compute a boundary of its own.
  *
  * A period opens at an instant (the paycheck arrives, some time in a day) and a bank entry has a date and no time. So the ledger cannot be cut at
  * the instant. The rule is: **the day a period opens is of that period, in full**. From that one rule come the three views below.
  *
  *   - **The entries of the period** ([[holds]], [[from]], [[until]]): every entry from the first day up to, and not including, the day the period
  *     was closed (which is the first day of the next period). The period reports and the category figures read this.
  *   - **The balance at a boundary** ([[PeriodWindow.lastLedgerDayBefore]]): the balance at the end of the day BEFORE the boundary, so that
  *     `balance at end − balance at start` is the sum of exactly the entries of the period. `BalanceHistory.asOf` reads this.
  *   - **The movement since the baseline** ([[sinceBaseline]]): the entries from the day AFTER the first day. The free-money terms read this, and not
  *     the first view, because their start point is a balance that was MEASURED on the first day (with the paycheck in it), not the balance of the
  *     day before.
  *
  * The balance is cut by day too (owner's decision, December 2026): a balance that was recorded ON a boundary day, even before the boundary instant,
  * is of the next period, as the entries of that day are. So the end balance and the entries of a period stop at the same point. The cost: a balance
  * typed (or written by a script) for a manual account on the close day, before the close, counts for the next period. To be the end value of the
  * closing period, it must be recorded the day before. V38 moved the records that a script had written at the close instants.
  *
  * @param firstDay
  *   the day the period opened (UTC)
  * @param closedOn
  *   the day the period was closed, which is not a day of this period; None while the period is open
  */
final case class PeriodWindow(firstDay: LocalDate, closedOn: Option[LocalDate]) {

  /** Is `day` a day of the period? */
  def holds(day: LocalDate): Boolean = !day.isBefore(firstDay) && closedOn.forall(day.isBefore)

  /** The same range as instants, `[from, until)`, for a query on `booked_at`. */
  def from: Instant          = PeriodWindow.startOf(firstDay)
  def until: Option[Instant] = closedOn.map(PeriodWindow.startOf)

  /** Is `day` after the baseline day and not after `upTo`? See the third view above. */
  def sinceBaseline(day: LocalDate, upTo: LocalDate): Boolean = day.isAfter(firstDay) && !day.isAfter(upTo)
}

object PeriodWindow {

  def of(p: Period): PeriodWindow = PeriodWindow(p.startDay, p.endDate.map(dayOf))

  /** The last day whose entries are part of the balance at the boundary `at`: the day before. See the second view above. */
  def lastLedgerDayBefore(at: Instant): LocalDate = dayOf(at).minusDays(1)

  def dayOf(instant: Instant): LocalDate = LocalDate.ofInstant(instant, ZoneOffset.UTC)
  def startOf(day: LocalDate): Instant   = day.atStartOfDay(ZoneOffset.UTC).toInstant
}
