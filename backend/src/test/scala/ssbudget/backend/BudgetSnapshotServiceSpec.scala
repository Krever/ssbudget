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
import ssbudget.backend.service.{AppClock, BudgetSnapshotService, CategorySummaryService}
import ssbudget.shared.model.*

import java.nio.file.Files
import java.time.{Instant, LocalDate, ZoneOffset}

/** The daily free-money components, over a database built to have a knowable answer on each day.
  *
  * The fixture is a single period with one spending account, one category budget drawn down part-way through, and a bank ledger that moves the
  * balance on days no snapshot was taken — which is the situation the reconstruction exists for.
  */
class BudgetSnapshotServiceSpec extends AsyncFreeSpec with AsyncIOSpec with Matchers {

  // A fixed day, not the day of the test run. Before, the fixture was built around the current date, so the same test ran on other data
  // each day (a month boundary inside the period on some days and not on others). The service gets a clock that stands at 15:00 of it.
  private val today       = LocalDate.parse("2026-06-15")
  private val periodStart = today.minusDays(10)
  // The period states its own expected end; nothing derives one from a payday.
  private val periodEnd   = periodStart.plusDays(30)

  private def at(day: LocalDate, hour: Int = 12): Instant = day.atStartOfDay(ZoneOffset.UTC).plusHours(hour).toInstant

  private def withFixture[A](test: (BudgetSnapshotService, Repositories, Transactor[IO]) => IO[A]): IO[A] = {
    val file = Files.createTempFile("ssbudget-snapshot-test-", ".db")
    Files.delete(file)
    Database
      .migrateAndTransactor(s"jdbc:sqlite:${file.toAbsolutePath}")
      .use { xa =>
        val repos = Repositories.fromTransactor(xa)
        seed(xa) *> test(new BudgetSnapshotService(repos, AppClock.fixed(at(today, 15))), repos, xa)
      }
      .guarantee(IO.blocking(Files.deleteIfExists(file)).void)
  }

  /** 1,000 PLN on the account, a 1,000 PLN budget that 100 EUR of spend draws down on day 2, and 150 PLN of card spend on day 7 that no balance
    * snapshot ever saw.
    */
  private def seed(xa: Transactor[IO]): IO[Unit] = {
    val insert = for {
      _ <- sql"""INSERT INTO accounts (id, name, currency, role, balance_cents, balance_source, balance_updated_at)
                 VALUES ('acc1', 'Main', 'PLN', 'spending', 85000, 'bank', ${at(today)})""".update.run
      _ <- sql"""INSERT INTO periods (id, started_at, expected_end, ended_at) VALUES ('per1', ${at(periodStart, 9)}, $periodEnd, NULL)""".update.run
      // 4 PLN/EUR on the books: 100 EUR of spend must count as 400 PLN, not as 100.
      _ <- sql"""INSERT INTO exchange_rates (from_currency, to_currency, on_date, rate, fetched_at)
                 VALUES ('EUR', 'PLN', $periodStart, 40000, ${at(periodStart, 1)})""".update.run
      // The only balance ever recorded: 1,000 PLN on the day the period opened.
      _ <- sql"""INSERT INTO balance_snapshots (id, account_id, amount, currency, recorded_at)
                 VALUES ('snap1', 'acc1', 100000, 'PLN', ${at(periodStart, 9)})""".update.run
      // A bank ledger for that account, so days after the snapshot are knowable rather than flat.
      _ <- sql"""INSERT INTO bank_connections (id, aspsp_name, aspsp_country, status, created_at)
                 VALUES ('conn1', 'Test Bank', 'PL', 'active', ${at(periodStart)})""".update.run
      _ <- sql"""INSERT INTO bank_account_links (id, connection_id, eb_account_uid, link_target_kind, link_target_id)
                 VALUES ('link1', 'conn1', 'uid1', 'account', 'acc1')""".update.run
      _ <- sql"""INSERT INTO bank_transactions
                   (id, connection_id, eb_account_uid, dedup_key, amount_cents, currency, status, booked_at, raw_json, imported_at, is_internal)
                 VALUES ('tx1', 'conn1', 'uid1', 'd1', -15000, 'PLN', 'booked', ${at(periodStart.plusDays(7), 0)}, '{}', ${at(
               today,
             )}, 0)""".update.run
      // A 1,000 PLN subscription-style budget, drawn down by 100 EUR of spend on day 2. The spend sits on an unlinked bank account so it moves
      // the category's budget without also moving a balance.
      _ <- sql"""INSERT INTO categories (id, name, color, budget_type, budget_method, budget_fixed_cents)
                 VALUES ('cat1', 'Travel', '#888', 'subscription', 'fixed', 100000)""".update.run
      _ <- sql"""INSERT INTO bank_transactions
                   (id, connection_id, eb_account_uid, dedup_key, amount_cents, currency, status, booked_at, raw_json, imported_at,
                    is_internal, category_id)
                 VALUES ('tx2', 'conn1', 'uid2', 'd2', -10000, 'EUR', 'booked', ${at(periodStart.plusDays(2), 0)}, '{}', ${at(
               today,
             )}, 0, 'cat1')""".update.run
    } yield ()
    insert.transact(xa).void
  }

  private def tx(
      id: String,
      uid: String,
      cents: Long,
      currency: String,
      day: LocalDate,
      internal: Boolean,
      category: Option[String],
  ): ConnectionIO[Int] =
    sql"""INSERT INTO bank_transactions
            (id, connection_id, eb_account_uid, dedup_key, amount_cents, currency, status, booked_at, raw_json, imported_at, is_internal, category_id)
          VALUES ($id, 'conn1', $uid, $id, $cents, $currency, 'booked', ${at(day, 0)}, '{}', ${at(
        today,
      )}, ${if internal then 1 else 0}, $category)""".update.run

  private def freeOn(service: BudgetSnapshotService, day: LocalDate): IO[DailyBudgetSnapshot] =
    service.componentsAsOf(day).map(_.getOrElse(fail(s"no components for $day")))

  "A day's components" - {
    "hold zero in the two terms of the removed planned items" in {
      withFixture { (service, _, _) =>
        freeOn(service, periodStart.plusDays(1)).asserting { s =>
          s.spendableCents shouldBe 100000L
          s.plannedToPayCents shouldBe 0L
          s.plannedToReceiveCents shouldBe 0L
          s.currency shouldBe Currency.PLN
          s.source shouldBe SnapshotSource.Reconstructed
        }
      }
    }

    "carry the balance through transactions on days no snapshot was taken" in {
      withFixture { (service, _, _) =>
        for {
          before <- freeOn(service, periodStart.plusDays(6))
          after  <- freeOn(service, periodStart.plusDays(8))
        } yield {
          before.spendableCents shouldBe 100000L // the snapshot, unmoved
          after.spendableCents shouldBe 85000L   // less the 150 PLN booked on day 7
        }
      }
    }

    "draw a category budget down by foreign spend converted to the primary currency" in {
      withFixture { (service, _, _) =>
        for {
          before <- freeOn(service, periodStart.plusDays(1))
          after  <- freeOn(service, periodStart.plusDays(3))
        } yield {
          // 1,000 PLN budget, untouched, then drawn down by 100 EUR at 4.0 — 600 PLN left, not the 900 that counting
          // the EUR cents raw would give.
          before.budgetsToSpendCents shouldBe 100000L
          after.budgetsToSpendCents shouldBe 60000L
        }
      }
    }

    "count today from the account's live balance, and say so" in {
      withFixture { (service, _, _) =>
        freeOn(service, today).asserting { s =>
          s.spendableCents shouldBe 85000L
          s.source shouldBe SnapshotSource.Live
          s.daysRemaining shouldBe Some(20) // the period opened 10 days ago and runs 30 days
        }
      }
    }
  }

  "A Steady budget, smoothed over the days of the period" - {
    // The fixture's budget as Steady: 1,000 PLN for the 30 days, 400 PLN (100 EUR) spent on day 2.
    def steady(xa: Transactor[IO]): IO[Unit] = sql"UPDATE categories SET budget_type = 'steady' WHERE id = 'cat1'".update.run.transact(xa).void

    "in the daily record: what it still expects on a day is the smoothed figure of the days up to it" in {
      withFixture { (service, _, xa) =>
        (steady(xa) *> freeOn(service, periodStart.plusDays(3))).asserting { s =>
          s.budgetsToSpendCents shouldBe CategoryBudgetType.steadyRemaining(100000L, List(0L, 0L, 40000L, 0L), 30)
          s.budgetsToSpendCents should not be 90000L // the plain figure: the remaining-time share, 27 of 30 days
        }
      }
    }

    "in the summaries of the Dashboard: the days of the period up to today, and the length of the period" in {
      withFixture { (_, repos, xa) =>
        (steady(xa) *> new CategorySummaryService(repos, AppClock.fixed(at(today, 15))).summaries).asserting { all =>
          val s = all.find(_.category.id == CategoryId("cat1")).get
          s.periodDays shouldBe 30
          s.periodDailyCents shouldBe List(0L, 0L, 40000L) ++ List.fill(8)(0L)
          s.remainingCents(10.0 / 30) shouldBe CategoryBudgetType.steadyRemaining(100000L, s.periodDailyCents, 30)
        }
      }
    }
  }

  "A fixed budget, which stands for a one-off item" - {
    // A one-off income of 2,000 PLN and a one-off bill of 300 PLN, each a category with a fixed budget.
    def seedOneOffs(xa: Transactor[IO]): IO[Unit] =
      (for {
        _ <- sql"""INSERT INTO categories (id, name, color, budget_type, budget_method, budget_fixed_cents)
                   VALUES ('bonus', 'Bonus', '#888', 'subscription', 'fixed', -200000)""".update.run
        _ <- sql"""INSERT INTO categories (id, name, color, budget_type, budget_method, budget_fixed_cents)
                   VALUES ('repair', 'Repair', '#888', 'subscription', 'fixed', 30000)""".update.run
        // Day 3: the income arrives on the spending account.
        _ <- tx("b1", "uid1", 200000, "PLN", periodStart.plusDays(3), internal = false, Some("bonus"))
      } yield ()).transact(xa)

    "is still to receive until the income arrives, and the arrival does not move free money" in {
      withFixture { (service, _, xa) =>
        for {
          _      <- seedOneOffs(xa)
          before <- freeOn(service, periodStart.plusDays(2))
          after  <- freeOn(service, periodStart.plusDays(3))
        } yield {
          before.budgetsToReceiveCents shouldBe 200000L
          before.stillToReceiveCents shouldBe 200000L
          after.budgetsToReceiveCents shouldBe 0L
          // The plan expected this income, so it is not unplanned income, and the balance rises by what the plan no longer expects.
          after.unplannedIncomeCents shouldBe 0L
          after.spendableCents shouldBe before.spendableCents + 200000L
          after.freeMoneyCents shouldBe before.freeMoneyCents
          after.planLineCents shouldBe before.planLineCents
        }
      }
    }

    "is still to pay until a manual override closes it, from the day the override was typed" in {
      withFixture { (service, _, xa) =>
        val typedOn = periodStart.plusDays(5)
        for {
          _      <- seedOneOffs(xa)
          _      <- sql"""INSERT INTO category_budget_overrides (period_id, category_id, remaining_cents, updated_at)
                          VALUES ('per1', 'repair', 0, ${at(typedOn, 10)})""".update.run.transact(xa)
          before <- freeOn(service, typedOn.minusDays(1))
          after  <- freeOn(service, typedOn)
        } yield {
          // 300 PLN of the bill, and the 600 PLN that the budget of the fixture still expects.
          before.budgetsToSpendCents shouldBe 30000L + 60000L
          after.budgetsToSpendCents shouldBe 60000L
          after.freeMoneyCents shouldBe before.freeMoneyCents + 30000L
        }
      }
    }
  }

  "A balance in a foreign currency" - {
    "is carried through its transactions and converted once" in {
      withFixture { (service, _, xa) =>
        val setup = for {
          _ <- sql"""INSERT INTO accounts (id, name, currency, role, balance_cents, balance_source, balance_updated_at)
                     VALUES ('eur', 'Euro', 'EUR', 'spending', 30000, 'bank', ${at(today)})""".update.run
          _ <- sql"""INSERT INTO bank_account_links (id, connection_id, eb_account_uid, link_target_kind, link_target_id)
                     VALUES ('link-eur', 'conn1', 'uid-eur', 'account', 'eur')""".update.run
          _ <- sql"""INSERT INTO balance_snapshots (id, account_id, amount, currency, recorded_at)
                     VALUES ('snap-eur', 'eur', 10000, 'EUR', ${at(periodStart, 9)})""".update.run
          _ <- tx("eur-in", "uid-eur", 20000, "EUR", periodStart.plusDays(3), internal = true, None)
        } yield ()
        for {
          _      <- setup.transact(xa)
          before <- freeOn(service, periodStart.plusDays(2))
          after  <- freeOn(service, periodStart.plusDays(3))
        } yield {
          before.spendableCents shouldBe 100000L + 40000L // 100 EUR at 4.0
          // 300 EUR at 4.0. Converting the 200 EUR movement before it is added to the EUR balance would count it at 16 PLN/EUR.
          after.spendableCents shouldBe 100000L + 120000L
        }
      }
    }
  }

  "Money from outside the plan" - {
    // 'cat1' is a budget; 'pay' is a category with no budget.
    def seedOutside(xa: Transactor[IO]): IO[Unit] =
      (for {
        _ <- sql"INSERT INTO categories (id, name, color) VALUES ('pay', 'Pay', '#888')".update.run
        // The first day of the period is the baseline: the paycheck that opened it is not a surprise.
        _ <- tx("o0", "uid1", 500000, "PLN", periodStart, internal = false, Some("pay"))
        // Day 3: 200 PLN arrives from an account that is not a spending account.
        _ <- tx("o1", "uid1", 20000, "PLN", periodStart.plusDays(3), internal = true, None)
        // Day 4: an unplanned 700 PLN income, and a 50 PLN refund in a category that otherwise only spends.
        _ <- tx("o2", "uid1", 70000, "PLN", periodStart.plusDays(4), internal = false, Some("pay"))
        _ <- tx("o3", "uid1", -9000, "PLN", periodStart.plusDays(4), internal = false, None)
        _ <- tx("o4", "uid1", 5000, "PLN", periodStart.plusDays(4), internal = false, None)
        // Day 6: 300 PLN goes to savings.
        _ <- tx("o5", "uid1", -30000, "PLN", periodStart.plusDays(6), internal = true, None)
      } yield ()).transact(xa)

    "counts pay that was on hold as income when it arrives, and not as money from savings" in {
      // A second account of the user, with a bank link and an IBAN. On day 4 it sends 2,000 PLN to the spending account: an internal transfer that
      // names that IBAN. On day 5 a 100 PLN bill of the budgeted category is paid directly from it.
      def seedOther(xa: Transactor[IO], role: String): IO[Unit] =
        (for {
          _ <- sql"""INSERT INTO accounts (id, name, currency, role, balance_cents, balance_source, balance_updated_at)
                     VALUES ('other', 'Other', 'PLN', $role, 500000, 'bank', ${at(today)})""".update.run
          _ <- sql"""INSERT INTO bank_account_links (id, connection_id, eb_account_uid, link_target_kind, link_target_id, iban)
                     VALUES ('link-o', 'conn1', 'uid-o', 'account', 'other', 'PL99 0000 0000 HOLD')""".update.run
          // The bank writes the IBAN of the other side with no spaces and in lower case: the match must not depend on the form.
          _ <- sql"""INSERT INTO bank_transactions
                       (id, connection_id, eb_account_uid, dedup_key, amount_cents, currency, status, booked_at, raw_json, imported_at,
                        is_internal, counterparty_account)
                     VALUES ('h1', 'conn1', 'uid1', 'h1', 200000, 'PLN', 'booked', ${at(periodStart.plusDays(4), 0)}, '{}', ${at(today)},
                             1, 'pl9900000000hold')""".update.run
          _ <- tx("h2", "uid-o", -10000, "PLN", periodStart.plusDays(5), internal = false, Some("cat1"))
        } yield ()).transact(xa)

      for {
        asSavings <- withFixture((service, _, xa) => seedOther(xa, "savings") *> freeOn(service, periodStart.plusDays(5)))
        onHold    <- withFixture((service, _, xa) => seedOther(xa, "holding") *> freeOn(service, periodStart.plusDays(5)))
      } yield {
        // From a savings account, both are money from savings: the transfer, and the bill that savings paid.
        asSavings.unplannedIncomeCents shouldBe 0L
        // From a holding account, the same two amounts are income that arrived. Nothing was taken from savings.
        onHold.unplannedIncomeCents shouldBe 210000L
        onHold.fromSavingsCents shouldBe asSavings.fromSavingsCents - 210000L
        // The plan's own line leaves the money out in both cases, and the ledger of the spending account is the same.
        onHold.planLineCents shouldBe asSavings.planLineCents
        onHold.ledgerCents shouldBe asSavings.ledgerCents
      }
    }

    "counts a withdrawal from an investment account as money from savings, not as unplanned income" in {
      // The investment account has no bank ledger. Its withdrawal is seen only as an arrival on the spending account, in its transfer category.
      def seedInvestment(xa: Transactor[IO], linked: Boolean): IO[Unit] =
        (for {
          _ <- sql"""INSERT INTO accounts (id, name, currency, role, balance_cents, balance_source, balance_updated_at)
                     VALUES ('inv1', 'Broker', 'PLN', 'investment', 900000, 'manual', ${at(today)})""".update.run
          _ <- sql"""INSERT INTO categories (id, name, color, transfer_account_id)
                     VALUES ('brk', 'From broker', '#888', ${Option.when(linked)("inv1")})""".update.run
          _ <- tx("i1", "uid1", 20000, "PLN", periodStart.plusDays(4), internal = false, Some("brk"))
        } yield ()).transact(xa)

      for {
        plain  <- withFixture((service, _, xa) => seedInvestment(xa, linked = false) *> freeOn(service, periodStart.plusDays(4)))
        linked <- withFixture((service, _, xa) => seedInvestment(xa, linked = true) *> freeOn(service, periodStart.plusDays(4)))
      } yield {
        // An ordinary category with no budget: its positive net is unplanned income.
        plain.unplannedIncomeCents shouldBe 20000L
        // A transfer category: the same 200 PLN is money from savings. The plan's own line leaves it out in both cases.
        linked.unplannedIncomeCents shouldBe 0L
        linked.fromSavingsCents shouldBe plain.fromSavingsCents + 20000L
        linked.ledgerCents shouldBe plain.ledgerCents
        linked.planLineCents shouldBe plain.planLineCents
        // The investment account is not spendable, and it is not in the savings balance.
        linked.spendableCents shouldBe plain.spendableCents
        linked.savingsCents shouldBe 0L
      }
    }

    "counts transfers in and out of the spending accounts, from the day after the period opened" in {
      withFixture { (service, _, xa) =>
        for {
          _    <- seedOutside(xa)
          day1 <- freeOn(service, periodStart.plusDays(1))
          day3 <- freeOn(service, periodStart.plusDays(3))
          day6 <- freeOn(service, periodStart.plusDays(6))
        } yield {
          day1.fromSavingsCents shouldBe 0L
          // The 200 PLN transfer, plus the 100 EUR budgeted spend of day 2 that was paid from an account outside the spending accounts.
          day3.fromSavingsCents shouldBe 20000L + 40000L
          day6.fromSavingsCents shouldBe 20000L + 40000L - 30000L
        }
      }
    }

    "counts as unplanned income only a category without a budget that brought in more than it took out" in {
      withFixture { (service, _, xa) =>
        for {
          _    <- seedOutside(xa)
          day3 <- freeOn(service, periodStart.plusDays(3))
          day4 <- freeOn(service, periodStart.plusDays(4))
        } yield {
          day3.unplannedIncomeCents shouldBe 0L     // the paycheck of the first day is not counted
          day4.unplannedIncomeCents shouldBe 70000L // the refund only makes the uncategorised spend smaller
          // By day 4 the ledger moved +200 +700 -90 +50 = 860 PLN. Without the 200 PLN transfer, the 400 PLN bill that savings paid and the 700 PLN
          // income, the plan's own money moved -440 PLN: that bill, and the net 40 PLN of spend that no budget covers.
          day4.ledgerCents shouldBe 86000L
          day4.planLineCents shouldBe -44000L + day4.stillToReceiveCents - day4.stillToPayCents
        }
      }
    }

    "is given to a row that was stored without it, and the row's measurement is kept" in {
      withFixture { (service, repos, xa) =>
        val day = periodStart.plusDays(4)
        for {
          _        <- seedOutside(xa)
          measured <- freeOn(service, day).map(_.copy(source = SnapshotSource.Live, spendableCents = 123456L))
          _        <- repos.dailyBudgetSnapshots.record(measured)
          _        <- sql"UPDATE daily_budget_snapshots SET ledger_cents = NULL, from_savings_cents = NULL, unplanned_income_cents = NULL".update.run
                        .transact(xa)
          _        <- service.ensureUpToDate
          stored   <- repos.dailyBudgetSnapshots.findByDate(day)
        } yield stored.map(s => (s.spendableCents, s.ledgerCents, s.fromSavingsCents, s.unplannedIncomeCents, s.source)) shouldBe
          Some((123456L, 86000L, 60000L, 70000L, SnapshotSource.Live))
      }
    }
  }

  "Keeping the table up to date" - {
    "writes every day from the first period to today, once" in {
      withFixture { (service, repos, _) =>
        for {
          _     <- service.ensureUpToDate
          rows  <- repos.dailyBudgetSnapshots.findAll
          _     <- service.ensureUpToDate
          again <- repos.dailyBudgetSnapshots.findAll
        } yield {
          rows.map(_.onDate) shouldBe (0 to 10).map(periodStart.plusDays(_)).toList
          rows.count(_.source == SnapshotSource.Live) shouldBe 1
          again.size shouldBe rows.size
        }
      }
    }

    "never lets a reconstructed row replace a measurement" in {
      withFixture { (service, repos, _) =>
        val day = periodStart.plusDays(2)
        for {
          measured <- freeOn(service, day).map(_.copy(source = SnapshotSource.Live, spendableCents = 123456L))
          _        <- repos.dailyBudgetSnapshots.record(measured)
          _        <- service.ensureUpToDate
          stored   <- repos.dailyBudgetSnapshots.findByDate(day)
        } yield stored.map(_.spendableCents) shouldBe Some(123456L)
      }
    }
  }

  "A change of the plan in the open period" - {
    "moves each earlier day of the period, and keeps what was measured on it" in {
      withFixture { (service, repos, xa) =>
        val measuredDay = periodStart.plusDays(4)
        for {
          _        <- service.ensureUpToDate
          measured <- freeOn(service, measuredDay).map(_.copy(source = SnapshotSource.Live, spendableCents = 123456L))
          _        <- repos.dailyBudgetSnapshots.record(measured)
          before   <- repos.dailyBudgetSnapshots.findAll
          // The budget goes from 1,000 to 1,500.
          _        <- sql"UPDATE categories SET budget_fixed_cents = 150000 WHERE id = 'cat1'".update.run.transact(xa)
          _        <- service.ensureUpToDate
          after    <- repos.dailyBudgetSnapshots.findAll
        } yield {
          after.map(_.budgetsToSpendCents) shouldBe before.map(_.budgetsToSpendCents + 50000)
          // Only the plan moved: each day's free money is lower by the same amount, so the line keeps its shape.
          after.map(_.freeMoneyCents) shouldBe before.map(_.freeMoneyCents - 50000)
          val row = after.find(_.onDate == measuredDay)
          row.map(_.spendableCents) shouldBe Some(123456L)
          row.map(_.source) shouldBe Some(SnapshotSource.Live)
        }
      }
    }

    "moves a late transaction to the day it was booked on" in {
      withFixture { (service, repos, xa) =>
        val booked = periodStart.plusDays(3)
        for {
          _      <- service.ensureUpToDate
          before <- repos.dailyBudgetSnapshots.findAll
          // 40 PLN of spend that the bank sends only now, booked on day 3.
          _      <- tx("late", "uid1", -4000, "PLN", booked, internal = false, category = None).transact(xa)
          _      <- service.ensureUpToDate
          after  <- repos.dailyBudgetSnapshots.findAll
        } yield after.map(_.ledgerCents) shouldBe before.map(r => if r.onDate.isBefore(booked) then r.ledgerCents else r.ledgerCents - 4000)
      }
    }

    "does not grow backwards when an earlier period is added" in {
      withFixture { (service, repos, xa) =>
        val earlier = periodStart.minusDays(30)
        for {
          _      <- service.ensureUpToDate
          before <- repos.dailyBudgetSnapshots.findAll
          // A period for the time before the record began, as a backfill of the period history makes it.
          _      <- sql"""INSERT INTO periods (id, started_at, expected_end, ended_at)
                          VALUES ('per0', ${at(earlier, 9)}, $periodStart, ${at(periodStart, 9)})""".update.run.transact(xa)
          _      <- service.ensureUpToDate
          after  <- repos.dailyBudgetSnapshots.findAll
        } yield {
          after.map(_.onDate) shouldBe before.map(_.onDate)
          after.map(_.onDate).min shouldBe periodStart
        }
      }
    }

    "does not reach a period that is closed" in {
      withFixture { (service, repos, xa) =>
        val closedOn = periodStart.plusDays(6)
        for {
          _      <- service.ensureUpToDate
          before <- repos.dailyBudgetSnapshots.findAll
          // The period ends on day 6, and a new one opens at that moment.
          _      <- sql"UPDATE periods SET ended_at = ${at(closedOn, 9)} WHERE id = 'per1'".update.run.transact(xa)
          _      <- sql"""INSERT INTO periods (id, started_at, expected_end, ended_at)
                          VALUES ('per2', ${at(closedOn, 9)}, ${closedOn.plusDays(30)}, NULL)""".update.run.transact(xa)
          _      <- sql"UPDATE categories SET budget_fixed_cents = 150000 WHERE id = 'cat1'".update.run.transact(xa)
          _      <- service.ensureUpToDate
          after  <- repos.dailyBudgetSnapshots.findAll
        } yield {
          def closed(rows: List[DailyBudgetSnapshot]) = rows.filter(_.onDate.isBefore(closedOn)).map(_.budgetsToSpendCents)
          closed(after) shouldBe closed(before)
        }
      }
    }
  }

  "The amounts of the removed planned items, in the rows of a closed period" - {
    "stay as they were recorded, and stay in free money" in {
      withFixture { (service, repos, xa) =>
        val closedOn = periodStart.plusDays(6)
        for {
          _      <- service.ensureUpToDate
          // The period ends on day 6, and a new one opens at that moment. The rows of the closed period hold amounts from the time of the planned
          // items: 700 PLN still to pay and 100 PLN still to receive.
          _      <- sql"UPDATE periods SET ended_at = ${at(closedOn, 9)} WHERE id = 'per1'".update.run.transact(xa)
          _      <- sql"""INSERT INTO periods (id, started_at, expected_end, ended_at)
                          VALUES ('per2', ${at(closedOn, 9)}, ${closedOn.plusDays(30)}, NULL)""".update.run.transact(xa)
          _      <- sql"""UPDATE daily_budget_snapshots SET planned_to_pay_cents = 70000, planned_to_receive_cents = 10000
                          WHERE on_date < $closedOn""".update.run.transact(xa)
          before <- repos.dailyBudgetSnapshots.findAll
          _      <- service.ensureUpToDate
          after  <- repos.dailyBudgetSnapshots.findAll
          fromDb <- viewFreeMoney(xa)
        } yield {
          val (closed, open) = after.partition(_.onDate.isBefore(closedOn))
          closed shouldBe before.filter(_.onDate.isBefore(closedOn))
          closed.map(r => (r.plannedToPayCents, r.plannedToReceiveCents)).distinct shouldBe List((70000L, 10000L))
          closed.foreach { r =>
            r.stillToPayCents shouldBe r.budgetsToSpendCents + 70000L
            r.freeMoneyCents shouldBe r.spendableCents + r.budgetsToReceiveCents + 10000L - r.budgetsToSpendCents - 70000L - r.savingReserveCents
          }
          open should not be empty
          open.map(r => (r.plannedToPayCents, r.plannedToReceiveCents)).distinct shouldBe List((0L, 0L))
          fromDb.toMap shouldBe after.map(r => r.onDate.toString -> r.freeMoneyCents).toMap
        }
      }
    }
  }

  "A planned saving" - {
    def plan(xa: Transactor[IO], cents: Long): IO[Unit] =
      sql"UPDATE periods SET planned_saving_cents = $cents WHERE id = 'per1'".update.run.transact(xa).void

    // A savings account in EUR with 1,000 EUR when the period opened. The bank account 'uid2' of the fixture is its ledger: on day 2 it paid the
    // budgeted bill of 100 EUR (400 PLN). On day 6, 700 PLN goes from the spending account to it and arrives as 175 EUR. The balance is thus
    // 900 EUR from day 2 and 1,075 EUR from day 6: saved by day 6 is 75 EUR, which is 300 PLN.
    def moveToSavings(xa: Transactor[IO]): IO[Unit] =
      (for {
        _ <- sql"""INSERT INTO accounts (id, name, currency, role, balance_cents, balance_source, balance_updated_at)
                   VALUES ('sav1', 'Savings', 'EUR', 'savings', 107500, 'bank', ${at(today)})""".update.run
        _ <- sql"""INSERT INTO balance_snapshots (id, account_id, amount, currency, recorded_at)
                   VALUES ('snap-s', 'sav1', 100000, 'EUR', ${at(periodStart, 9)})""".update.run
        _ <- sql"""INSERT INTO bank_account_links (id, connection_id, eb_account_uid, link_target_kind, link_target_id)
                   VALUES ('link-s', 'conn1', 'uid2', 'account', 'sav1')""".update.run
        _ <- tx("sv1", "uid1", -70000, "PLN", periodStart.plusDays(6), internal = true, None)
        _ <- tx("sv2", "uid2", 17500, "EUR", periodStart.plusDays(6), internal = true, None)
      } yield ()).transact(xa)

    "is counted down the same way in the stored record, also in a pass that writes no new day" in {
      withFixture { (service, repos, xa) =>
        for {
          _      <- moveToSavings(xa)
          _      <- plan(xa, 50000)
          // The first pass writes every day. The second has no new day to write: it only computes the open period again.
          _      <- service.ensureUpToDate
          _      <- service.ensureUpToDate
          stored <- repos.dailyBudgetSnapshots.findAll
          day7   <- freeOn(service, periodStart.plusDays(7))
        } yield {
          val byDay = stored.map(r => r.onDate -> r.savingReserveCents).toMap
          // Nothing was saved before day 6 (savings paid a bill), and 300 PLN from day 6: the balance of a past day comes through the ledger.
          byDay(periodStart.plusDays(5)) shouldBe 50000L
          byDay(periodStart.plusDays(7)) shouldBe 20000L
          byDay(today) shouldBe 20000L
          day7.savingReserveCents shouldBe 20000L
        }
      }
    }

    "counts pay that arrives directly on a savings account, and not what the market did to an investment" in {
      withFixture { (service, _, xa) =>
        for {
          _      <- moveToSavings(xa)
          _      <- plan(xa, 50000)
          before <- freeOn(service, periodStart.plusDays(8))
          // Day 8: 100 EUR (400 PLN) of pay arrives on the savings account and stays there. It never passes a spending account.
          _      <- tx("pay", "uid2", 10000, "EUR", periodStart.plusDays(8), internal = false, None).transact(xa)
          after  <- freeOn(service, periodStart.plusDays(8))
          // An investment account that lost 1,000 PLN of value in the period, with nothing moved in or out.
          _      <- (sql"""INSERT INTO accounts (id, name, currency, role, balance_cents, balance_source, balance_updated_at)
                           VALUES ('inv1', 'Broker', 'PLN', 'investment', 400000, 'manual', ${at(today)})""".update.run *>
                      sql"""INSERT INTO balance_snapshots (id, account_id, amount, currency, recorded_at)
                            VALUES ('snap-i', 'inv1', 500000, 'PLN', ${at(periodStart, 9)})""".update.run).transact(xa)
          market <- freeOn(service, periodStart.plusDays(8))
        } yield {
          // 300 PLN was saved by day 6, so 200 PLN of the plan was still to save.
          before.savingReserveCents shouldBe 20000L
          // The pay made the saving 700 PLN: the plan of 500 is met. The 200 PLN above it waits for the bills still to pay.
          after.savingReserveCents shouldBe -20000L
          // The pay did not touch a spending account, so the term of the plan's own line did not move.
          after.fromSavingsCents shouldBe before.fromSavingsCents
          // The fall of the investment changes nothing: it is not money that must be saved again.
          market.savingReserveCents shouldBe after.savingReserveCents
        }
      }
    }

    "is reserved until it is moved to savings, and does not move the plan's own line" in {
      withFixture { (service, _, xa) =>
        for {
          _     <- moveToSavings(xa)
          base5 <- freeOn(service, periodStart.plusDays(5))
          base6 <- freeOn(service, periodStart.plusDays(6))
          _     <- plan(xa, 50000)
          day5  <- freeOn(service, periodStart.plusDays(5))
          day6  <- freeOn(service, periodStart.plusDays(6))
        } yield {
          base5.savingReserveCents shouldBe 0L
          // Money that savings paid out does not make the plan larger: the full 500 PLN and no more.
          day5.savingReserveCents shouldBe 50000L
          day6.savingReserveCents shouldBe 20000L
          day5.freeMoneyCents shouldBe base5.freeMoneyCents - 50000L
          day6.freeMoneyCents shouldBe base6.freeMoneyCents - 20000L
          List(day5, day6).map(_.planLineCents) shouldBe List(base5, base6).map(_.planLineCents)
        }
      }
    }

    "is free again when the plan is made smaller than what was saved" in {
      withFixture { (service, _, xa) =>
        for {
          _    <- moveToSavings(xa)
          _    <- plan(xa, 30000)
          day6 <- freeOn(service, periodStart.plusDays(6))
        } yield day6.savingReserveCents shouldBe 0L
      }
    }

    "counts what was moved above the plan as money for the bills still to pay" in {
      withFixture { (service, _, xa) =>
        for {
          _    <- moveToSavings(xa)
          // The plan is 100 PLN and 300 PLN was saved: 200 PLN waits in savings, and more than that is still to pay.
          _    <- plan(xa, 10000)
          day6 <- freeOn(service, periodStart.plusDays(6))
          none <- plan(xa, 0) *> freeOn(service, periodStart.plusDays(6))
        } yield {
          day6.stillToPayCents should be > 20000L
          day6.savingReserveCents shouldBe -20000L
          // With no plan, all that is moved to savings is saving.
          none.savingReserveCents shouldBe 0L
        }
      }
    }

    "reaches the earlier days of the open period when it is changed" in {
      withFixture { (service, repos, xa) =>
        for {
          _      <- service.ensureUpToDate
          before <- repos.dailyBudgetSnapshots.findAll
          _      <- plan(xa, 50000)
          _      <- service.ensureUpToDate
          after  <- repos.dailyBudgetSnapshots.findAll
          fromDb <- viewFreeMoney(xa)
        } yield {
          after.map(_.savingReserveCents) shouldBe before.map(_ => 50000L)
          after.map(_.freeMoneyCents) shouldBe before.map(_.freeMoneyCents - 50000L)
          fromDb.toMap shouldBe after.map(r => r.onDate.toString -> r.freeMoneyCents).toMap
        }
      }
    }
  }

  "The causes of a day's change" - {
    // A category with no budget that earns and spends, spend with no category, a transfer to savings, and spend above the budget of 'cat1'.
    def seedCauses(xa: Transactor[IO]): IO[Unit] =
      (for {
        _ <- sql"INSERT INTO categories (id, name, color) VALUES ('pay', 'Pay', '#888')".update.run
        _ <- tx("c1", "uid1", 70000, "PLN", periodStart.plusDays(3), internal = false, Some("pay"))
        _ <- tx("c2", "uid1", -9000, "PLN", periodStart.plusDays(4), internal = false, None)
        _ <- tx("c3", "uid1", -80000, "PLN", periodStart.plusDays(6), internal = false, Some("pay"))
        _ <- tx("c4", "uid1", -30000, "PLN", periodStart.plusDays(6), internal = true, None)
        _ <- tx("c5", "uid1", -90000, "PLN", periodStart.plusDays(8), internal = false, Some("cat1"))
      } yield ()).transact(xa)

    "add up to the change of the plan's own line, on each day of the open period" in {
      withFixture { (service, _, xa) =>
        for {
          _      <- seedCauses(xa)
          causes <- service.ensureUpToDateWithCauses
          days   <- (0 to 10).toList.traverse(i => freeOn(service, periodStart.plusDays(i)))
        } yield {
          val changes = days.zip(days.drop(1)).map { case (before, after) => after.onDate -> (after.planLineCents - before.planLineCents) }
          causes.map(c => c.day -> c.causes.map(_.cents).sum) shouldBe changes
          // The test is empty when nothing moves: at least the day of the spend above the budget must show a loss.
          changes.toMap.apply(periodStart.plusDays(8)) should be < 0L
        }
      }
    }

    "name the category, largest first, and leave transfers out" in {
      withFixture { (service, _, xa) =>
        for {
          _      <- seedCauses(xa)
          causes <- service.ensureUpToDateWithCauses
        } yield {
          val byDay = causes.map(c => c.day -> c.causes).toMap
          // Day 4: 90 PLN with no category. Day 6: the group 'Pay' was 700 PLN up and spends 800 PLN, so 100 PLN of it is a loss; the 300 PLN
          // transfer to savings is not a cause.
          byDay(periodStart.plusDays(4)) shouldBe List(LineCause("No category", -9000))
          byDay(periodStart.plusDays(6)) shouldBe List(LineCause("Pay", -10000))
          byDay(periodStart.plusDays(8)).headOption.map(_.label) shouldBe Some("Travel")
        }
      }
    }
  }

  "The SQL view and the Scala formula" - {
    "agree on free money for every stored row" in {
      withFixture { (service, repos, xa) =>
        for {
          _      <- service.ensureUpToDate
          rows   <- repos.dailyBudgetSnapshots.findAll
          fromDb <- viewFreeMoney(xa)
        } yield {
          fromDb should not be empty
          fromDb.toMap shouldBe rows.map(r => r.onDate.toString -> r.freeMoneyCents).toMap
        }
      }
    }
  }

  /** `v_daily_budget.free_money` is in major units; read it back as cents so it compares to the Scala figure exactly. */
  private def viewFreeMoney(xa: Transactor[IO]): IO[List[(String, Long)]] =
    sql"SELECT on_date, CAST(ROUND(free_money * 100) AS INTEGER) FROM v_daily_budget".query[(String, Long)].to[List].transact(xa)
}
