package ssbudget.backend.service

import cats.effect.IO
import cats.syntax.all.*
import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.CategoryAmount
import ssbudget.shared.api.CategorySummary
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

/** Period boundaries and currency conversion — primitives that every figure the app reports is built on.
  *
  * They sit here rather than in the route file because three callers now need them: the HTTP handlers, the per-period retrospective, and the daily
  * budget snapshot, which asks the same questions about days long past.
  */
object BudgetQueries {

  /** The primary currency and a converter into it, at the latest rates: `(cents, currency) => cents in primary`. Anything missing a rate is passed
    * through unconverted (rare — the currency isn't enabled), which is the behaviour every caller here already relied on.
    *
    * Four earlier handlers open-code this same preamble; they are left alone deliberately, but new ones should use this.
    */
  def primaryConverter(repos: Repositories): IO[(Currency, (Long, Currency) => Long)] =
    for {
      primaryOpt <- repos.currencySettings.findPrimary
      primary     = primaryOpt.map(_.code).getOrElse(Currency.PLN)
      // The rate of every currency that has one, not only of the enabled currencies: a bank entry can be in any currency.
      rateList   <- repos.exchangeRates.findLatestTo(primary)
    } yield {
      val rates                                       = rateList.map(r => r.fromCurrency -> r).toMap
      // With no rate the amount counts 1 to 1. That is a wrong figure; `DataHealth.warnings` tells the user of each such currency.
      def toPrimary(cents: Long, cur: Currency): Long =
        if cur == primary then cents else rates.get(cur).map(_.convert(Money(cents, cur)).amountCents).getOrElse(cents)
      (primary, toPrimary)
    }

  /** The most recent closed period, i.e. the one that ended when the current period started. */
  def previousClosedPeriod(periods: List[Period]): Option[Period] =
    periods.filter(_.endDate.isDefined).sortBy(_.startDate.toEpochMilli).lastOption

}

/** Per-category spend stats for the CURRENT period, as the Transactions page and the category budgets read them.
  *
  * Lifted out of the route file because [[BudgetSnapshotService]] builds the same [[CategorySummary]] for days in the past. Keeping the shape in one
  * place is what stops "what a budget still expects" from meaning two different things depending on who asked.
  */
class CategorySummaryService(repos: Repositories, clock: AppClock = AppClock.system) {

  import BudgetQueries.*

  /** Per-category spend stats, converted to the primary currency at the latest rates (mixed-currency categories counted in full). Spend is NET
    * (outflows minus inflows) so pure-inflow categories (salary, refunds) aren't reported as 0 and refunds reduce a category's spend:
    *   - `expectedMonthlyCents` = the category's monthly figure, derived from its completed-month net spend the way its own budget method says (see
    *     [[CategoryBudget.expectedMonthly]]); the current partial month is excluded.
    *   - `currentPeriodSpentCents` = net spend since the current period started (from the start of that calendar day).
    *   - `lastPeriodSpentCents` = net spend over the previous (most recent closed) period; 0 if none.
    *   - `currency` = the primary currency.
    *   - `overrideRemainingCents` = the user's manual remaining-amount override for the current period, when set.
    *   - `monthlyHistory` = the recent completed months behind the figure, for the chart under a category's settings.
    *   - `currentPeriodOutflowCount` / `currentPeriodInflowCount` = transactions out / in since the current period started, for a Bill's payments.
    */

  def summaries: IO[List[CategorySummary]] =
    for {
      cats      <- repos.categories.findAll
      periods   <- repos.periods.findAll
      converter <- primaryConverter(repos)
      now       <- clock.today
      result    <- compute(cats, now, periods.find(_.endDate.isEmpty), previousClosedPeriod(periods), upTo = None, converter)
    } yield result

  /** The same figures for a CLOSED period, as of the end of its last day (the Dashboard of that period): the settings of the categories at that
    * boundary (a category that did not exist then is left out), "today" = the last day, the spend of the period's window only, its own overrides, the
    * closed period before it as "previous", and the rates of the last day. Transactions are read as they are now.
    */
  def summariesAt(period: Period): IO[List[CategorySummary]] =
    (PeriodWindow.of(period).until, period.endDate) match {
      case (Some(boundary), Some(end)) =>
        for {
          cats     <- repos.categories.findAll
          periods  <- repos.periods.findAll
          timeline <- repos.settingsHistory.timeline
          rates    <- RateTable.load(repos)
          lastDay   = PeriodWindow.lastLedgerDayBefore(end)
          previous  = previousClosedPeriod(periods.filter(_.startDate.isBefore(period.startDate)))
          converter = (rates.primary, (cents: Long, cur: Currency) => rates.convert(cents, cur, lastDay))
          result   <- compute(cats.flatMap(timeline.categoryAt(_, boundary)), lastDay, Some(period), previous, Some(boundary), converter)
        } yield result
      case _                           => IO.raiseError(new IllegalArgumentException(s"Period ${period.id.value} is not closed"))
    }

  /** The one path of both: `now` is the day the figures are of, `current` the period whose spend is counted (up to `upTo`, open-ended with None). */
  private def compute(
      cats: List[Category],
      now: LocalDate,
      currentOpt: Option[Period],
      prevOpt: Option[Period],
      upTo: Option[Instant],
      converter: (Currency, (Long, Currency) => Long),
  ): IO[List[CategorySummary]] = {
    val firstOfMonth = now.withDayOfMonth(1)
    val currentMonth = firstOfMonth.atStartOfDay(java.time.ZoneOffset.UTC).toInstant
    val periodStart  = currentOpt.map(PeriodWindow.of(_).from).getOrElse(currentMonth)
    for {
      // NET spend (inflows subtract). All completed-month spend (current partial month excluded by `< currentMonth`), per (cat, currency, YYYY-MM).
      histRows  <- repos.bankTransactions.monthlySpendByCategory(java.time.Instant.EPOCH, currentMonth, includeInflows = true)
      curRows   <- repos.bankTransactions.spendByCategoryBetween(periodStart, upTo, includeInflows = true)
      curCounts <- repos.bankTransactions.paymentCountsByCategoryBetween(periodStart, upTo)
      prevRows  <- prevOpt match {
                     case Some(p) =>
                       val window     = PeriodWindow.of(p)
                       val (from, to) = (window.from, window.until)
                       repos.bankTransactions.spendByCategoryBetween(from, to, includeInflows = true)
                     case None    => IO.pure(List.empty[CategoryAmount])
                   }
      // The days of the current period, for the smoothed Steady figure: from its first day to the day of the figures.
      dayRows   <- repos.bankTransactions.dailyNetSpendByCategory(periodStart, upTo.getOrElse(PeriodWindow.startOf(now.plusDays(1))))
      // Manual remaining-amount overrides apply to the current period only.
      overrides <- currentOpt.traverse(p => repos.categoryBudgetOverrides.findByPeriod(p.id)).map(_.getOrElse(Map.empty))
    } yield {
      // The month every lookback window ends on: `currentMonth` is the in-progress one, and the history stops just short of it.
      val lastCompleteMonth    = CategoryBudget.lastCompleteMonthIndex(now)
      val (primary, toPrimary) = converter

      // category -> (YYYY-MM -> primary-currency net spend, summed across currencies); only months that had activity are present.
      val byCatMonth                                                  = histRows
        .groupBy(_.category)
        .view
        .mapValues(rows => rows.groupBy(_.month).view.mapValues(_.map(r => toPrimary(r.cents, r.currency)).sum).toMap)
        .toMap
      def sumByCat(rows: List[CategoryAmount]): Map[CategoryId, Long] =
        rows.groupBy(_.category).view.mapValues(_.map(r => toPrimary(r.cents, r.currency)).sum).toMap
      val curByCat                                                    = sumByCat(curRows)
      val prevByCat                                                   = sumByCat(prevRows)
      val countsByCat                                                 = curCounts.map(c => c.category -> c).toMap
      val firstDay                                                    = PeriodWindow.dayOf(periodStart)
      val periodDays                                                  = currentOpt.fold(0)(p => java.time.temporal.ChronoUnit.DAYS.between(p.startDay, p.expectedEnd).toInt)
      val dayByCat                                                    = dayRows
        .groupBy(_.category)
        .view
        .mapValues(_.groupMapReduce(r => java.time.LocalDate.parse(r.day))(r => toPrimary(r.netCents, r.currency))(_ + _))
        .toMap
      val periodDayList                                               =
        Iterator.iterate(firstDay)(_.plusDays(1)).takeWhile(!_.isAfter(now)).toList
      cats.map { cat =>
        val monthMap = byCatMonth.getOrElse(cat.id, Map.empty[String, Long])
        CategorySummary(
          cat,
          expectedMonthlyCents = cat.budget.expectedMonthly(monthMap, lastCompleteMonth),
          currentPeriodSpentCents = curByCat.getOrElse(cat.id, 0L),
          lastPeriodSpentCents = prevByCat.getOrElse(cat.id, 0L),
          currency = primary,
          overrideRemainingCents = overrides.get(cat.id),
          // The same months the statistic ran over, each already flagged with whether its window counted it.
          monthlyHistory = cat.budget.chartSeries(monthMap, lastCompleteMonth),
          currentPeriodOutflowCount = countsByCat.get(cat.id).fold(0)(_.outflows),
          currentPeriodInflowCount = countsByCat.get(cat.id).fold(0)(_.inflows),
          periodDailyCents = if currentOpt.isEmpty then Nil else periodDayList.map(d => dayByCat.get(cat.id).flatMap(_.get(d)).getOrElse(0L)),
          periodDays = periodDays,
        )
      }
    }
  }
}
