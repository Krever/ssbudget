package ssbudget.backend.service

import cats.effect.IO
import ssbudget.backend.db.Repositories
import ssbudget.shared.model.Account

/** The accounts with their live balances. The stored balance is the answer for every account but an ESTIMATED one: that one's balance is its last
  * statement plus what was moved into it since, to the end of today ([[BalanceHistory]]). Every reader of a live balance asks here.
  */
final class AccountReads(repos: Repositories, clock: AppClock) {

  def all: IO[List[Account]] =
    repos.accounts.findAll.flatMap { accounts =>
      if !accounts.exists(_.isEstimated) then IO.pure(accounts)
      else
        for {
          history   <- BalanceHistory.load(repos, accounts.filter(_.isEstimated), clock)
          today     <- clock.today
          endOfToday = PeriodWindow.startOf(today.plusDays(1))
        } yield accounts.map(a => if a.isEstimated then history.asOf(a.id, endOfToday).fold(a)(b => a.copy(balanceCents = b)) else a)
    }
}
