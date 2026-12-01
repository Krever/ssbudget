package ssbudget.backend.service

import cats.effect.IO
import ssbudget.backend.db.Repositories
import ssbudget.shared.api.{ApiError, FreeMoneyHistory, PeriodDashboard}
import ssbudget.shared.model.*

/** The Dashboard of a closed period, rebuilt when it is asked for, as of the end of the period's last day (the boundary of [[PeriodWindow]]):
  *   - the settings of the categories and the roles of the accounts at that boundary (the settings history); what did not exist then is left out;
  *   - the balances at the end of the last day ([[BalanceHistory]]) and the rates of that day ([[RateTable]]);
  *   - the transactions as they are now (a late booking or a later category correction counts);
  *   - the period's own data as stored: planned saving, overrides, the daily record.
  *
  * The figures come from the same code as the live Dashboard (`CategorySummaryService.summariesAt`, `PeriodService.baselinesAt`).
  */
final class PeriodArchiveService(repos: Repositories, summaries: CategorySummaryService, periods: PeriodService, clock: AppClock) {

  private type Result[A] = IO[Either[ApiError, A]]

  def dashboard(id: PeriodId): Result[PeriodDashboard] =
    repos.periods.findById(id).flatMap {
      case None                                        => IO.pure(Left(ApiError.notFound(s"Period not found: ${id.value}")))
      case Some(p) if p.endDate.isEmpty                => IO.pure(Left(ApiError.invalid("The open period is the Dashboard itself")))
      case Some(p) if PeriodWindow.of(p).until.isEmpty => IO.pure(Left(ApiError.invalid("The open period is the Dashboard itself")))
      case Some(p)                                     => build(p).map(Right(_))
    }

  private def build(p: Period): IO[PeriodDashboard] = {
    val boundary = PeriodWindow.of(p).until.get
    val lastDay  = PeriodWindow.lastLedgerDayBefore(p.endDate.get)
    for {
      allAccounts <- repos.accounts.findAll
      cats        <- repos.categories.findAll
      timeline    <- repos.settingsHistory.timeline
      startedAt   <- repos.settingsHistory.startedAt
      rates       <- RateTable.load(repos)
      history     <- BalanceHistory.load(repos, allAccounts, clock)
      snapshots   <- repos.dailyBudgetSnapshots.findAll
      lines       <- summaries.summariesAt(p)
      // The accounts that existed then, with their roles then and their balances at the end of the last day. One with no balance then is left out.
      accounts     = allAccounts.flatMap(timeline.accountAt(_, boundary)).flatMap(a => history.asOf(a.id, boundary).map(b => a.copy(balanceCents = b)))
      baselines   <- periods.baselinesAt(p, accounts, cats.flatMap(timeline.categoryAt(_, boundary)))
    } yield PeriodDashboard(
      period = p,
      lastDay = lastDay,
      primary = rates.primary,
      rates = rateMap(rates, lastDay, accounts),
      accounts = accounts,
      baselines = baselines,
      categories = lines,
      freeMoney = FreeMoneyHistory(snapshots.filter(_.periodId.contains(p.id)), Nil),
      settingsKnown = !boundary.isBefore(startedAt),
      historyStartedAt = startedAt,
    )
  }

  /** The rate of each currency that has a rate, on `day`, in the form the page reads (code -> rate to the primary currency). */
  private def rateMap(rates: RateTable, day: java.time.LocalDate, accounts: List[Account]): Map[String, Double] =
    (rates.days.keySet ++ accounts.map(_.currency))
      .filter(_ != rates.primary)
      .toList
      .flatMap { cur =>
        rates.days.get(cur).filter(_.nonEmpty).map(_ => cur.code -> rates.convert(1_000_000L, cur, day) / 1_000_000.0)
      }
      .toMap
}
