package ssbudget.backend

import cats.effect.IO
import doobie.implicits.*
import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.RepositorySpec
import ssbudget.backend.service.{AppClock, CategorySummaryService, PeriodArchiveService, PeriodService}
import ssbudget.shared.api.{ErrorKind, PeriodDashboard}
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

/** The Dashboard of a closed period, rebuilt as of the end of its last day: the settings of that time, the balances and rates of that day, and the
  * transactions as they are now.
  */
class PeriodArchiveServiceSpec extends RepositorySpec {

  private val clock = AppClock.fixed(Instant.parse("2026-12-15T12:00:00Z"))

  // November: opened on 1 November, closed on 1 December at 07:00. Its last day is 30 November. December is open.
  private val november =
    Period(PeriodId("nov"), Instant.parse("2026-11-01T08:00:00Z"), LocalDate.parse("2026-12-01"), Some(Instant.parse("2026-12-01T07:00:00Z")))
  private val december = Period(PeriodId("dec"), Instant.parse("2026-12-01T07:00:00Z"), LocalDate.parse("2027-01-01"), None)
  // A period closed on the day it opened: its window has no day.
  private val oneDay   =
    Period(PeriodId("one"), Instant.parse("2026-10-01T08:00:00Z"), LocalDate.parse("2026-11-01"), Some(Instant.parse("2026-10-01T20:00:00Z")))

  private val fixed    = CategoryBudget(CategoryBudgetMethod.Fixed, None, Some(100000L))
  private val food     = Category(CategoryId("food"), "Food", None, Some(CategoryBudgetType.Steady), fixed)
  private val savings  = Account(AccountId("sav"), "Savings", Currency.PLN, AccountRole.Savings, 95000L, BalanceSource.Manual, None)
  private val eurSaved = Account(AccountId("eur"), "Euro", Currency.EUR, AccountRole.Savings, 10000L, BalanceSource.Manual, None)

  private def snapshot(id: String, account: Account, cents: Long, at: String) =
    BalanceSnapshot(BalanceSnapshotId(id), account.id, cents, account.currency, Instant.parse(at))

  private def tx(id: String, cents: Long, day: String, category: Option[CategoryId], importedAt: String): BankTransaction =
    BankTransaction(
      BankTransactionId(id),
      BankConnectionId("c"),
      "uid",
      Some(id),
      id,
      cents,
      Currency.PLN,
      TransactionStatus.Booked,
      Instant.parse(s"${day}T00:00:00Z"),
      Some("Shop"),
      None,
      None,
      None,
      category,
      "{}",
      Instant.parse(importedAt),
      false,
      category.map(_ => CategorySource.Manual),
    )

  /** The data of the spec, with the history started on 1 January 2026. */
  private def setup(): IO[(Repositories, PeriodArchiveService)] = {
    val repos = Repositories.fromTransactor(xa)
    for {
      _ <- sql"UPDATE settings_history_start SET started_at = '2026-01-01T00:00:00.000Z'".update.run.transact(xa)
      _ <- repos.periods.create(oneDay)
      _ <- repos.periods.create(november)
      _ <- repos.periods.create(december)
      _ <- repos.categories.create(food, java.time.Instant.EPOCH)
      // After November: the budget doubles, a new category is made, and a new account.
      _ <- repos.categories.update(food.copy(budget = fixed.copy(fixedCents = Some(200000L))), Instant.parse("2026-12-05T10:00:00Z"))
      _ <- repos.categories.create(
             Category(CategoryId("late"), "Late", None, Some(CategoryBudgetType.Steady), fixed),
             Instant.parse("2026-12-05T10:00:00Z"),
           )
      _ <- repos.accounts.createWithOpeningBalance(savings.copy(id = AccountId("new"), name = "New"), Instant.parse("2026-12-05T10:00:00Z"))
      _ <- repos.accounts.create(savings, java.time.Instant.EPOCH)
      _ <- repos.accounts.create(eurSaved, java.time.Instant.EPOCH)
      _ <- repos.balanceSnapshots.create(snapshot("s1", savings, 50000L, "2026-10-31T20:00:00Z"))
      _ <- repos.balanceSnapshots.create(snapshot("s2", savings, 80000L, "2026-11-30T20:00:00Z"))
      // A sync on the morning of the close day: of December.
      _ <- repos.balanceSnapshots.create(snapshot("s3", savings, 90000L, "2026-12-01T06:00:00Z"))
      _ <- repos.balanceSnapshots.create(snapshot("e1", eurSaved, 10000L, "2026-10-31T20:00:00Z"))
      // 300.00 of food on 20 November, imported only on 3 December: transactions count as they are now.
      _ <- repos.bankTransactions.insertNew(tx("t1", -30000L, "2026-11-20", Some(food.id), "2026-12-03T09:00:00Z"))
      _ <- repos.exchangeRates.upsertAll(
             List(
               ExchangeRate(Currency.EUR, Currency.PLN, 43000L, LocalDate.parse("2026-11-30"), Instant.parse("2026-11-30T16:00:00Z")),
               ExchangeRate(Currency.EUR, Currency.PLN, 45000L, LocalDate.parse("2026-12-10"), Instant.parse("2026-12-10T16:00:00Z")),
             ),
           )
    } yield (repos, new PeriodArchiveService(repos, new CategorySummaryService(repos, clock), new PeriodService(repos, clock), clock))
  }

  private def dashboard(service: PeriodArchiveService, id: String): IO[PeriodDashboard] =
    service.dashboard(PeriodId(id)).flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e.message))))

  "The budget figure uses the settings of the period's end; spend counts a transaction imported after the close" in {
    setup().flatMap { case (_, s) => dashboard(s, "nov") }.asserting { d =>
      val line = d.categories.find(_.category.id == food.id).get
      line.expectedMonthlyCents shouldBe 100000L
      line.currentPeriodSpentCents shouldBe 30000L
      d.lastDay shouldBe LocalDate.parse("2026-11-30")
    }
  }

  "Balances are those of the end of the last day: a record of the close day is not used" in {
    setup().flatMap { case (_, s) => dashboard(s, "nov") }.asserting { d =>
      d.accounts.find(_.id == savings.id).map(_.balanceCents) shouldBe Some(80000L)
      d.baselines.find(_.accountId == savings.id).map(_.baseline.amountCents) shouldBe Some(50000L)
    }
  }

  "Rates are those of the last day" in {
    setup().flatMap { case (_, s) => dashboard(s, "nov") }.asserting(_.rates.get("EUR") shouldBe Some(4.3))
  }

  "A category or an account made after the period is not in it" in {
    setup().flatMap { case (_, s) => dashboard(s, "nov") }.asserting { d =>
      d.categories.map(_.category.id.value) should not contain "late"
      d.accounts.map(_.id.value) should not contain "new"
    }
  }

  "A deleted category is not in it" in {
    (for {
      (repos, s) <- setup()
      _          <- repos.categories.deleteWithDependents(food.id)
      d          <- dashboard(s, "nov")
    } yield d).asserting(_.categories.map(_.category.id) should not contain food.id)
  }

  "A period closed on the day it opened has no spend, and works" in {
    setup().flatMap { case (_, s) => dashboard(s, "one") }.asserting { d =>
      d.categories.map(_.currentPeriodSpentCents).sum shouldBe 0L
      d.lastDay shouldBe LocalDate.parse("2026-09-30")
    }
  }

  "settingsKnown is false for a period that ended before the history started" in {
    for {
      (_, s)  <- setup()
      known   <- dashboard(s, "nov")
      _       <- sql"UPDATE settings_history_start SET started_at = '2026-12-10T00:00:00.000Z'".update.run.transact(xa)
      unknown <- dashboard(s, "nov")
    } yield {
      known.settingsKnown shouldBe true
      unknown.settingsKnown shouldBe false
    }
  }

  "The open period is refused; an unknown id is not found" in {
    (for {
      (_, s)  <- setup()
      open    <- s.dashboard(december.id)
      unknown <- s.dashboard(PeriodId("nope"))
    } yield (open.left.map(_.kind), unknown.left.map(_.kind))).asserting(_ shouldBe ((Left(ErrorKind.Invalid), Left(ErrorKind.NotFound))))
  }

  "A role change after the period leaves the account in its old group" in {
    (for {
      (repos, s) <- setup()
      _          <- repos.accounts.update(savings.copy(role = AccountRole.Spending), Instant.parse("2026-12-05T10:00:00Z"))
      d          <- dashboard(s, "nov")
    } yield d).asserting(_.accounts.find(_.id == savings.id).map(_.role) shouldBe Some(AccountRole.Savings))
  }

  "The savings figures of the archive are those of the period's row on the Periods page" in {
    (for {
      (repos, s) <- setup()
      d          <- dashboard(s, "nov")
      rows       <- new PeriodService(repos, clock).summaries(None)
    } yield (d, rows.find(_.period.id == november.id).get)).asserting { case (d, row) =>
      val held                               = d.accounts.filter(_.role == AccountRole.Savings)
      def pln(a: Account, cents: Long): Long = if a.currency == Currency.PLN then cents else math.round(cents * d.rates(a.currency.code))
      val baselines                          = d.baselines.map(b => b.accountId -> b.baseline.amountCents).toMap
      // The end: 800.00 PLN and 100.00 EUR at 4.30. The change: 300.00 PLN on the PLN account, none on the EUR one.
      held.map(a => pln(a, a.balanceCents)).sum shouldBe row.savingsEndCents.get
      held.map(a => pln(a, a.balanceCents - baselines(a.id))).sum shouldBe row.savingsChangeCents
    }
  }

  "The chart reads the daily record of the period only" in {
    def row(day: String, period: Period) =
      DailyBudgetSnapshot(
        LocalDate.parse(day),
        Instant.parse(s"${day}T20:00:00Z"),
        Some(period.id),
        Currency.PLN,
        100000L,
        0L,
        0L,
        0L,
        0L,
        0L,
        0L,
        0L,
        0L,
        0L,
        Some(1),
        SnapshotSource.Live,
      )
    (for {
      (repos, s) <- setup()
      _          <- repos.dailyBudgetSnapshots.recordAll(List(row("2026-11-29", november), row("2026-11-30", november), row("2026-12-02", december)))
      d          <- dashboard(s, "nov")
    } yield d.freeMoney.snapshots.map(_.onDate.toString)).asserting(_ shouldBe List("2026-11-29", "2026-11-30"))
  }

  "The archive has the loans at the end of the period's last day, with the period's repaid and interest" in {
    (for {
      (repos, s) <- setup()
      // 10,000.00 at 0% on 31 October; a payment of 1,000.00 on 15 November (in November) and one on 4 December (after it).
      _          <- repos.loans.create(
                      Loan(LoanId("l"), "Plot loan", Currency.PLN, "51119979", Instant.parse("2026-12-10T00:00:00Z"), None),
                      LoanRate(LocalDate.parse("2026-10-31"), 0),
                      LoanStatement(LocalDate.parse("2026-10-31"), 1000000L, None, None),
                      Instant.parse("2026-12-10T00:00:00Z"),
                    )
      _          <- repos.bankTransactions.insertNew(tx("l1", -100000L, "2026-11-15", None, "2026-11-16T09:00:00Z").copy(remittance = Some("UG 51119979")))
      _          <- repos.bankTransactions.insertNew(tx("l2", -100000L, "2026-12-04", None, "2026-12-05T09:00:00Z").copy(remittance = Some("UG 51119979")))
      d          <- dashboard(s, "nov")
    } yield d.loans).asserting { loans =>
      loans.map(l => (l.loan.name, l.principalCents, l.repaidCents, l.interestCents)) shouldBe List(("Plot loan", Some(900000L), 100000L, 0L))
    }
  }
}
