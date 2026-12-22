package ssbudget.backend

import cats.syntax.all.*
import cats.effect.IO
import cats.effect.testing.scalatest.AsyncIOSpec
import doobie.*
import doobie.implicits.*
import org.scalatest.freespec.AsyncFreeSpec
import org.scalatest.matchers.should.Matchers
import ssbudget.backend.db.DoobieMeta.given
import ssbudget.backend.db.{Database, Repositories}
import ssbudget.backend.service.{AppClock, PeriodService, RateTable}
import ssbudget.shared.api.ApiError
import ssbudget.shared.model.*

import java.nio.file.Files
import java.time.{Instant, LocalDate, ZoneOffset}

/** The period lifecycle and the period reports, over a database built to have a knowable answer. */
class PeriodServiceSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers {

  private def withDatabase[A](seed: ConnectionIO[Unit])(test: (PeriodService, Repositories, Transactor[IO]) => IO[A]): IO[A] = {
    val file = Files.createTempFile("ssbudget-period-test-", ".db")
    Files.delete(file)
    Database
      .migrateAndTransactor(s"jdbc:sqlite:${file.toAbsolutePath}")
      .use { xa =>
        val repos = Repositories.fromTransactor(xa)
        seed.transact(xa) *> test(new PeriodService(repos, AppClock.fixed(Instant.parse("2026-06-15T12:00:00Z"))), repos, xa)
      }
      .guarantee(IO.blocking(Files.deleteIfExists(file)).void)
  }

  private def instant(text: String): Instant = Instant.parse(text)

  // ---------------------------------------------------------------------------------------------
  // The reports
  // ---------------------------------------------------------------------------------------------

  private val marchStart = instant("2026-03-01T08:00:00Z")
  private val aprilStart = instant("2026-04-01T08:00:00Z")

  /** A closed period (March) and the open one after it. Three accounts, one of each role, all in the primary currency.
    *
    * In March, by the bank ledger of the spending account: 8,000 of pay came in, 2,000 went to groceries, 300 came back from the broker (the
    * investment account), and 600 went to the savings account as an internal transfer. The savings account grew by 600. The investment went from
    * 10,000 to 9,000: 300 of that was the withdrawal, so the market took 700.
    */
  private val reportSeed: ConnectionIO[Unit] = {
    def account(id: String, role: String, cents: Long, source: String)                        =
      sql"""INSERT INTO accounts (id, name, currency, role, balance_cents, balance_source, balance_updated_at)
            VALUES ($id, $id, 'PLN', $role, $cents, $source, ${instant("2026-04-10T10:00:00Z")})""".update.run
    def balance(id: String, account: String, cents: Long, at: String)                         =
      sql"INSERT INTO balance_snapshots (id, account_id, amount, currency, recorded_at) VALUES ($id, $account, $cents, 'PLN', ${instant(at)})".update.run
    def tx(id: String, cents: Long, day: String, internal: Boolean, category: Option[String]) =
      sql"""INSERT INTO bank_transactions
              (id, connection_id, eb_account_uid, dedup_key, amount_cents, currency, status, booked_at, raw_json, imported_at, is_internal, category_id)
            VALUES ($id, 'conn1', 'uid-spend', $id, $cents, 'PLN', 'booked', ${instant(s"${day}T00:00:00Z")}, '{}', $aprilStart,
                    ${if internal then 1 else 0}, $category)""".update.run
    for {
      _ <- account("spend", "spending", 140000, "bank")
      _ <- account("sav", "savings", 580000, "manual")
      _ <- account("inv", "investment", 950000, "manual")
      // Pay that waits for the next period: 800 at the end of March, 700 now.
      _ <- account("hold", "holding", 70000, "manual")
      _ <- sql"INSERT INTO periods (id, started_at, expected_end, ended_at) VALUES ('march', $marchStart, '2026-04-01', $aprilStart)".update.run
      _ <- sql"INSERT INTO periods (id, started_at, expected_end, ended_at) VALUES ('april', $aprilStart, '2026-05-01', NULL)".update.run
      _ <- sql"""INSERT INTO bank_connections (id, aspsp_name, aspsp_country, status, created_at)
                 VALUES ('conn1', 'Test Bank', 'PL', 'active', $marchStart)""".update.run
      _ <- sql"""INSERT INTO bank_account_links (id, connection_id, eb_account_uid, link_target_kind, link_target_id)
                 VALUES ('link1', 'conn1', 'uid-spend', 'account', 'spend')""".update.run
      _ <- sql"INSERT INTO categories (id, name, color) VALUES ('groc', 'Groceries', '#888')".update.run
      _ <- sql"INSERT INTO categories (id, name, color, transfer_account_id) VALUES ('brk', 'Broker', '#888', 'inv')".update.run
      // Recorded balances at the two boundaries: each on the day before the boundary's day, because a boundary is the end of that day (a record of
      // the boundary's own day is of the next period).
      _ <- balance("b1", "spend", 100000, "2026-02-28T08:00:00Z")
      _ <- balance("b2", "spend", 150000, "2026-03-31T07:00:00Z")
      _ <- balance("b3", "sav", 500000, "2026-02-28T07:00:00Z")
      _ <- balance("b4", "sav", 560000, "2026-03-31T12:00:00Z")
      _ <- balance("b5", "inv", 1000000, "2026-02-28T08:00:00Z")
      _ <- balance("b6", "inv", 900000, "2026-03-31T08:00:00Z")
      _ <- balance("b7", "hold", 80000, "2026-03-30T10:00:00Z")
      _ <- tx("pay", 800000, "2026-03-05", internal = false, None)
      _ <- tx("food", -200000, "2026-03-10", internal = false, Some("groc"))
      _ <- tx("from-broker", 30000, "2026-03-15", internal = false, Some("brk"))
      _ <- tx("to-savings", -60000, "2026-03-20", internal = true, None)
      // April: more groceries, and a deposit of 400 to the broker.
      _ <- tx("food-april", -5000, "2026-04-02", internal = false, Some("groc"))
      _ <- tx("to-broker", -40000, "2026-04-03", internal = false, Some("brk"))
    } yield ()
  }

  "The summary of a closed period" - {
    "has the cash flow of the bank ledger, without transfers" in {
      withDatabase(reportSeed) { (service, _, _) =>
        service.summaries(None).asserting { all =>
          val march = all.find(_.period.id == PeriodId("march")).get
          // The withdrawal from the broker and the transfer to savings are money that moved between own accounts: neither income nor spend.
          march.inflowCents shouldBe 800000L
          march.outflowCents shouldBe 200000L
          march.days shouldBe 31
          march.topCategories.map(c => c.category.name -> c.spentCents) shouldBe List("Groceries" -> 200000L)
        }
      }
    }

    "splits the change of an investment into what was moved and what the market did" in {
      withDatabase(reportSeed) { (service, _, _) =>
        service.summaries(None).asserting { all =>
          val march = all.find(_.period.id == PeriodId("march")).get
          march.savingsChangeCents shouldBe 60000L
          march.savingsEndCents shouldBe Some(560000L)
          march.investmentChangeCents shouldBe -100000L
          // 300 arrived at the bank from the broker: that much was taken out of the investment.
          march.investmentMovedCents shouldBe -30000L
          march.marketResultCents shouldBe -70000L
          march.investmentEndCents shouldBe Some(900000L)
          // Saved: the savings accounts grew by 600, and 300 was taken out of the investment.
          march.savedCents shouldBe 30000L
          march.endBalanceCents shouldBe Some(150000L)
          // Money on hold is a balance of its own: it is not in the spending balance, and it is not in the savings figures.
          march.holdingEndCents shouldBe Some(80000L)
        }
      }
    }

    "lists the periods newest first, and the open one ends at the live balances" in {
      withDatabase(reportSeed) { (service, _, _) =>
        service.summaries(None).asserting { all =>
          all.map(_.period.id.value) shouldBe List("april", "march")
          val april = all.head
          april.endBalanceCents shouldBe Some(140000L)
          april.savingsEndCents shouldBe Some(580000L)
          april.savingsChangeCents shouldBe 20000L
          // The investment went from 9,000 to 9,500, and 400 of that was a deposit.
          april.investmentChangeCents shouldBe 50000L
          april.investmentMovedCents shouldBe 40000L
          april.marketResultCents shouldBe 10000L
        }
      }
    }
  }

  "A role change after a period" - {
    "does not move that period's figures: the Periods page reads the role of each period's end" in {
      // The savings account of March became a spending account in May. March still saved 600 on it (30000 with the broker withdrawal).
      val seed = for {
        _ <- reportSeed
        _ <- sql"""INSERT INTO account_role_history (account_id, valid_from, role) VALUES
                    ('sav', '1970-01-01T00:00:00.000Z', 'savings'), ('sav', '2026-05-01T10:00:00.000Z', 'spending')""".update.run
        _ <- sql"UPDATE accounts SET role = 'spending' WHERE id = 'sav'".update.run
      } yield ()
      withDatabase(seed) { (service, _, _) =>
        service.summaries(None).asserting { all =>
          val march = all.find(_.period.id == PeriodId("march")).get
          march.savingsEndCents shouldBe Some(560000L)
          march.savedCents shouldBe 30000L
        }
      }
    }
  }

  "The loans of a period" - {
    "are in its row at its end, and not in net worth or the savings figures" in {
      val seed = for {
        _ <- reportSeed
        _ <-
          sql"""INSERT INTO loans (id, name, currency, payment_text, created_at) VALUES ('l', 'Plot', 'PLN', 'KREDYT-X', '2026-04-10T00:00:00.000Z')""".update.run
        _ <- sql"""INSERT INTO loan_rates (loan_id, valid_from, annual_rate_bp) VALUES ('l', '2026-02-28', 0)""".update.run
        _ <- sql"""INSERT INTO loan_statements (loan_id, on_date, principal_cents, recorded_at)
                   VALUES ('l', '2026-02-28', 500000, '2026-04-10T00:00:00.000Z')""".update.run
        _ <- sql"""INSERT INTO bank_transactions
                     (id, connection_id, eb_account_uid, dedup_key, amount_cents, currency, status, booked_at, raw_json, imported_at, is_internal,
                      remittance)
                   VALUES ('lp', 'conn1', 'uid-other', 'lp', -50000, 'PLN', 'booked', '2026-03-12T00:00:00.000Z', '{}', $aprilStart, 0, 'KREDYT-X')""".update.run
      } yield ()
      for {
        withLoan <- withDatabase(seed)((service, _, _) => service.summaries(None))
        without  <- withDatabase(reportSeed)((service, _, _) => service.summaries(None))
      } yield {
        val march  = withLoan.find(_.period.id == PeriodId("march")).get
        march.loansOwedEndCents shouldBe Some(450000L)
        march.loansRepaidCents shouldBe 50000L
        march.loansInterestCents shouldBe 0L
        val before = without.find(_.period.id == PeriodId("march")).get
        (march.savedCents, march.endBalanceCents, march.savingsEndCents) shouldBe ((
          before.savedCents,
          before.endBalanceCents,
          before.savingsEndCents,
        ))
      }
    }
  }

  "The baselines of the open period" - {
    "give the balance at its start for savings and investment accounts, and what was moved for an investment only" in {
      withDatabase(reportSeed) { (service, _, _) =>
        service.baselines.asserting { baselines =>
          baselines.map(b => (b.accountId.value, b.baseline.amountCents, b.currencyEffectCents, b.movedCents)).toSet shouldBe Set(
            ("sav", 560000L, 0L, 0L),
            ("inv", 900000L, 0L, 40000L),
          )
        }
      }
    }
  }

  /** The report seed, and a savings account in EUR. It held 1,000 EUR when March opened and 1,050 EUR when it closed, and holds 1,100 EUR now.
    *
    * The rates: 4.00 on Friday 27 February (the balance at the start of March is that of the end of Saturday 28 February, a day with no rate), 4.20
    * on 31 March, and 4.50 on 12 June, the last rate before today. A rate before and one between them must not be taken.
    */
  private val foreignSeed: ConnectionIO[Unit] = {
    def rate(day: String, rate: Long) =
      sql"""INSERT INTO exchange_rates (from_currency, to_currency, on_date, rate, fetched_at)
            VALUES ('EUR', 'PLN', $day, $rate, ${instant("2026-06-15T10:00:00Z")})""".update.run
    for {
      _ <- reportSeed
      _ <- sql"""INSERT INTO accounts (id, name, currency, role, balance_cents, balance_source, balance_updated_at)
                 VALUES ('eur', 'eur', 'EUR', 'savings', 110000, 'manual', ${instant("2026-06-10T10:00:00Z")})""".update.run
      _ <- sql"""INSERT INTO balance_snapshots (id, account_id, amount, currency, recorded_at)
                 VALUES ('e1', 'eur', 100000, 'EUR', ${instant("2026-02-28T07:00:00Z")})""".update.run
      _ <- sql"""INSERT INTO balance_snapshots (id, account_id, amount, currency, recorded_at)
                 VALUES ('e2', 'eur', 105000, 'EUR', ${instant("2026-03-31T12:00:00Z")})""".update.run
      _ <- rate("2026-01-15", 39000)
      _ <- rate("2026-02-27", 40000)
      _ <- rate("2026-03-31", 42000)
      _ <- rate("2026-04-15", 43000)
      _ <- rate("2026-06-12", 45000)
    } yield ()
  }

  "A foreign account" - {
    "is valued at the rate of each boundary, and what the rate did is market result, not saving" in {
      withDatabase(foreignSeed) { (service, _, _) =>
        service.summaries(None).asserting { all =>
          val march = all.find(_.period.id == PeriodId("march")).get
          // The flow: 50 EUR at the end rate of 4.20. The currency effect: the 1,000 EUR of the start, at 4.20 and not at 4.00.
          march.savingsChangeCents shouldBe 60000L + 21000L
          march.savingsCurrencyEffectCents shouldBe 20000L
          march.savingsEndCents shouldBe Some(560000L + 441000L)
          march.savedCents shouldBe 30000L + 21000L
          march.marketResultCents shouldBe -70000L + 20000L
          // The open period: from 1,050 EUR at 4.20 to 1,100 EUR at 4.50, the rate of the last day with one.
          val april = all.find(_.period.id == PeriodId("april")).get
          april.savingsChangeCents shouldBe 20000L + 22500L
          april.savingsCurrencyEffectCents shouldBe 31500L
          april.savingsEndCents shouldBe Some(580000L + 495000L)
          april.marketResultCents shouldBe 10000L + 31500L
        }
      }
    }

    "has with its baseline what the rate did to it since the period's start" in {
      withDatabase(foreignSeed) { (service, _, _) =>
        service.baselines.asserting { baselines =>
          // 1,050 EUR at 4.50 now, against 4.20 at the start.
          baselines.find(_.accountId == AccountId("eur")).map(b => (b.baseline, b.currencyEffectCents)) shouldBe
            Some((Money(105000L, Currency.EUR), 31500L))
        }
      }
    }
  }

  "The change of one account" - {
    "is the flow at the end rate and the effect of the rate on the start balance, and the two add up to the change of value" in {
      val rates  = RateTable(
        Currency.PLN,
        List(
          ExchangeRate(Currency.EUR, Currency.PLN, 40000L, LocalDate.parse("2026-03-01"), instant("2026-03-01T17:00:00Z")),
          ExchangeRate(Currency.EUR, Currency.PLN, 42000L, LocalDate.parse("2026-04-01"), instant("2026-04-01T17:00:00Z")),
        ),
      )
      val change =
        PeriodService.HeldChange.of(100000L, 90000L, Currency.EUR, LocalDate.parse("2026-03-01"), LocalDate.parse("2026-04-01"), rates)
      change.flowCents shouldBe -42000L
      change.currencyEffectCents shouldBe 20000L
      change.totalCents shouldBe 378000L - 400000L
      // An account in the primary currency has no currency effect.
      PeriodService.HeldChange.of(100L, 150L, Currency.PLN, LocalDate.parse("2026-03-01"), LocalDate.parse("2026-04-01"), rates) shouldBe
        PeriodService.HeldChange(50L, 50L)
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The lifecycle
  // ---------------------------------------------------------------------------------------------

  // A fixed day, not the day of the test run: the rules below are then checked on the same date each time. The service gets a clock that
  // stands at noon of it.
  private val today     = LocalDate.parse("2026-06-15")
  private val openStart = today.minusDays(10)

  private def at(day: LocalDate, hour: Int): Instant = day.atStartOfDay(ZoneOffset.UTC).plusHours(hour.toLong).toInstant

  /** One open period that started 10 days ago with a plan to save 500, and a daily record for the last three days. */
  private val lifecycleSeed: ConnectionIO[Unit] = {
    def day(d: LocalDate) =
      sql"""INSERT INTO daily_budget_snapshots
              (on_date, captured_at, period_id, currency, spendable_cents, planned_to_pay_cents, planned_to_receive_cents, budgets_to_spend_cents,
               budgets_to_receive_cents, savings_cents, days_remaining, source)
            VALUES ($d, ${at(d, 12)}, 'open', 'PLN', 100000, 0, 0, 0, 0, 0, 99, 'live')""".update.run
    for {
      _ <- sql"""INSERT INTO periods (id, started_at, expected_end, ended_at, planned_saving_cents)
                 VALUES ('open', ${at(openStart, 9)}, ${openStart.plusDays(30)}, NULL, 50000)""".update.run
      _ <- List(3, 2, 1).traverse_(n => day(today.minusDays(n.toLong)))
    } yield ()
  }

  private def recordedPeriods(xa: Transactor[IO]): IO[List[(String, Option[String], Int)]] =
    sql"SELECT on_date, period_id, days_remaining FROM daily_budget_snapshots ORDER BY on_date"
      .query[(String, Option[String], Int)]
      .to[List]
      .transact(xa)

  "The note of a period" - {
    "is stored trimmed, a blank text removes it, and an unknown period is refused" in {
      withDatabase(lifecycleSeed) { (service, repos, _) =>
        val id = PeriodId("open")
        for {
          set     <- service.setNote(id, Some("  Wedding in Lublin,\ncar repair "))
          stored  <- repos.periods.findById(id)
          cleared <- service.setNote(id, Some("   "))
          after   <- repos.periods.findById(id)
          unknown <- service.setNote(PeriodId("nope"), Some("x"))
        } yield {
          set.toOption.flatMap(_.note) shouldBe Some("Wedding in Lublin,\ncar repair")
          stored shouldBe set.toOption
          cleared.toOption.map(_.note) shouldBe Some(None)
          after.flatMap(_.note) shouldBe None
          unknown.left.toOption shouldBe Some(ApiError.notFound("Period not found: nope"))
        }
      }
    }

    "stays with its period when the next one starts" in {
      withDatabase(lifecycleSeed) { (service, repos, _) =>
        for {
          _       <- service.setNote(PeriodId("open"), Some("Wedding"))
          started <- service.startNew(None)
          old     <- repos.periods.findById(PeriodId("open"))
        } yield {
          started.toOption.map(_.note) shouldBe Some(None)
          old.flatMap(_.note) shouldBe Some("Wedding")
        }
      }
    }
  }

  "Starting a new period" - {
    "closes the open period at the same instant, and carries the planned saving" in {
      withDatabase(lifecycleSeed) { (service, repos, _) =>
        for {
          started <- service.startNew(None)
          all     <- repos.periods.findAll
        } yield {
          val next = started.toOption.get
          all.count(_.endDate.isEmpty) shouldBe 1
          all.find(_.id == PeriodId("open")).flatMap(_.endDate) shouldBe Some(next.startDate)
          next.plannedSavingCents shouldBe 50000L
          next.startDay shouldBe today
        }
      }
    }

    "as of an earlier day, starts at the beginning of that day and takes the days that were recorded since" in {
      withDatabase(lifecycleSeed) { (service, repos, xa) =>
        val day = today.minusDays(2)
        for {
          started <- service.startNew(Some(day))
          all     <- repos.periods.findAll
          rows    <- recordedPeriods(xa)
        } yield {
          val next = started.toOption.get
          next.startDate shouldBe at(day, 0)
          all.find(_.id == PeriodId("open")).flatMap(_.endDate) shouldBe Some(at(day, 0))
          // The day before stays with the old period. The two days from the start on are of the new one, counted to its expected end.
          rows shouldBe List(
            (today.minusDays(3).toString, Some("open"), 99),
            (today.minusDays(2).toString, Some(next.id.value), next.daysRemaining(today.minusDays(2))),
            (today.minusDays(1).toString, Some(next.id.value), next.daysRemaining(today.minusDays(1))),
          )
        }
      }
    }

    "refuses a day in the future, and a day that is not after the start of the open period" in {
      withDatabase(lifecycleSeed) { (service, repos, _) =>
        for {
          future <- service.startNew(Some(today.plusDays(1)))
          early  <- service.startNew(Some(openStart))
          all    <- repos.periods.findAll
        } yield {
          future.isLeft shouldBe true
          early.isLeft shouldBe true
          all.map(_.id.value) shouldBe List("open")
        }
      }
    }

    "works with no period yet" in {
      withDatabase(().pure[ConnectionIO]) { (service, repos, _) =>
        for {
          started <- service.startNew(None)
          all     <- repos.periods.findAll
        } yield {
          started.isRight shouldBe true
          all.map(_.endDate) shouldBe List(None)
        }
      }
    }
  }

  "The database" - {
    "does not accept a second open period" in {
      withDatabase(lifecycleSeed) { (_, _, xa) =>
        sql"INSERT INTO periods (id, started_at, expected_end, ended_at) VALUES ('second', ${at(today, 1)}, ${today.plusDays(30)}, NULL)".update.run
          .transact(xa)
          .attempt
          .asserting(_.isLeft shouldBe true)
      }
    }
  }

  "The instant a period starts at" - {
    val now  = instant("2026-11-19T14:30:00Z")
    val open = Period(PeriodId("p"), instant("2026-11-01T09:00:00Z"), LocalDate.parse("2026-12-01"), None, 0L)

    "is now, with no day or with today" in {
      PeriodService.startInstant(None, now, Some(open)) shouldBe Right(now)
      PeriodService.startInstant(Some(LocalDate.parse("2026-11-19")), now, Some(open)) shouldBe Right(now)
    }

    "is the beginning of an earlier day" in {
      PeriodService.startInstant(Some(LocalDate.parse("2026-11-17")), now, Some(open)) shouldBe Right(instant("2026-11-17T00:00:00Z"))
      PeriodService.startInstant(Some(LocalDate.parse("2026-11-17")), now, None) shouldBe Right(instant("2026-11-17T00:00:00Z"))
    }

    "is refused for tomorrow and for the day the open period started" in {
      PeriodService.startInstant(Some(LocalDate.parse("2026-11-20")), now, Some(open)).isLeft shouldBe true
      PeriodService.startInstant(Some(LocalDate.parse("2026-11-01")), now, Some(open)).isLeft shouldBe true
      PeriodService.startInstant(Some(LocalDate.parse("2026-11-02")), now, Some(open)).isRight shouldBe true
    }
  }
}
