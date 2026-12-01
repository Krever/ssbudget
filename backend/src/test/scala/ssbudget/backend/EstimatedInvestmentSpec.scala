package ssbudget.backend

import cats.effect.IO
import cats.syntax.all.*
import doobie.implicits.*
import ssbudget.backend.db.DoobieMeta.given
import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.RepositorySpec
import ssbudget.backend.service.{AccountReads, AccountService, AppClock, PeriodService}
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

/** An estimated investment account: its balance is its last statement plus what was moved into it since (the net of its transfer categories). */
class EstimatedInvestmentSpec extends RepositorySpec {

  private val clock = AppClock.fixed(Instant.parse("2026-03-10T12:00:00Z"))
  private val ikze  = CategoryId("ikze")

  private def deposit(id: String, day: String): BankTransaction =
    BankTransaction(
      BankTransactionId(id),
      BankConnectionId("c"),
      "uid-spend",
      Some(id),
      id,
      -50000L,
      Currency.PLN,
      TransactionStatus.Booked,
      Instant.parse(s"${day}T00:00:00Z"),
      Some("Emerytura 2045 IKZE"),
      None,
      None,
      None,
      Some(ikze),
      "{}",
      Instant.parse("2026-03-01T00:00:00Z"),
      false,
      Some(CategorySource.Manual),
    )

  /** An open period from 1 January; the account "IKZE" made with 5,000.00 on 1 January; deposits of 500.00 on 5 January and 4 February. */
  private def setup(): IO[(Repositories, AccountService, Account)] = {
    val repos    = Repositories.fromTransactor(xa)
    val accounts = new AccountService(repos, clock)
    for {
      _   <- repos.periods.create(Period(PeriodId("p"), Instant.parse("2026-01-01T08:00:00Z"), LocalDate.parse("2026-04-01"), None))
      acc <- accounts
               .createInvestment("IKZE", Currency.PLN, 500000L, LocalDate.parse("2026-01-01"))
               .flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e.message))))
      _   <- repos.categories.create(Category(ikze, "IKZE", None, transferAccount = Some(acc.id)), Instant.EPOCH)
      _   <- repos.bankTransactions.insertNew(deposit("d1", "2026-01-05"))
      _   <- repos.bankTransactions.insertNew(deposit("d2", "2026-02-04"))
      on  <- accounts.setEstimated(acc.id, on = true)
    } yield {
      on.isRight shouldBe true
      (repos, accounts, acc)
    }
  }

  private def live(repos: Repositories, id: AccountId): IO[Long] =
    new AccountReads(repos, clock).all.map(_.find(_.id == id).get.balanceCents)

  "the balance is the last statement plus what was moved in since" in {
    setup().flatMap { case (repos, _, acc) => live(repos, acc.id) }.asserting(_ shouldBe 600000L)
  }

  "createInvestment writes no opening zero: its one record is the first value" in {
    setup().flatMap { case (repos, _, acc) => repos.balanceSnapshots.findByAccount(acc.id) }.asserting(_.map(_.amount) shouldBe List(500000L))
  }

  "a later statement corrects it, and before the first statement it is carried back through the transfers" in {
    (for {
      (repos, accounts, acc) <- setup()
      _                      <- accounts.addStatement(acc.id, 630000L, LocalDate.parse("2026-02-10"))
      now                    <- live(repos, acc.id)
    } yield now).asserting(_ shouldBe 630000L)
  }

  "the market result is zero between statements, and the correction when a statement arrives" in {
    (for {
      (repos, accounts, acc) <- setup()
      periods                 = new PeriodService(repos, clock)
      before                 <- periods.summaries(None)
      _                      <- accounts.addStatement(acc.id, 630000L, LocalDate.parse("2026-02-10"))
      after                  <- periods.summaries(None)
    } yield (before.head, after.head)).asserting { case (before, after) =>
      before.investmentMovedCents shouldBe 100000L
      before.marketResultCents shouldBe 0L
      after.marketResultCents shouldBe 30000L
    }
  }

  "setEstimated refuses a bank-fed account, a non-investment and an account with no transfer category" in {
    val repos    = Repositories.fromTransactor(xa)
    val accounts = new AccountService(repos, clock)
    val bank     = Account(AccountId("bank"), "Bank", Currency.PLN, AccountRole.Investment, 0L, BalanceSource.Bank, None)
    val savings  = Account(AccountId("sav"), "Savings", Currency.PLN, AccountRole.Savings, 0L, BalanceSource.Manual, None)
    val bare     = Account(AccountId("bare"), "Bare", Currency.PLN, AccountRole.Investment, 0L, BalanceSource.Manual, None)
    for {
      _ <- repos.accounts.create(bank, Instant.EPOCH)
      _ <- repos.accounts.create(savings, Instant.EPOCH)
      _ <- repos.accounts.create(bare, Instant.EPOCH)
      a <- accounts.setEstimated(bank.id, on = true)
      b <- accounts.setEstimated(savings.id, on = true)
      c <- accounts.setEstimated(bare.id, on = true)
    } yield List(a, b, c).map(_.isLeft) shouldBe List(true, true, true)
  }

  "an account is estimated only while it is manual and an investment" in {
    val acc = Account(AccountId("a"), "A", Currency.PLN, AccountRole.Investment, 0L, BalanceSource.Manual, None, estimated = true)
    acc.isEstimated shouldBe true
    acc.copy(role = AccountRole.Savings).isEstimated shouldBe false
    acc.copy(balanceSource = BalanceSource.Bank).isEstimated shouldBe false
  }

  "an estimated account with a ledger of its own: its own entries count, and a transfer seen on its own ledger is not counted twice" in {
    (for {
      (repos, _, acc) <- setup()
      _               <- (sql"""INSERT INTO bank_connections (id, aspsp_name, aspsp_country, status, created_at)
                                VALUES ('c', 'Broker', 'PL', 'active', '2026-01-01T00:00:00.000Z')""".update.run *>
                           sql"""INSERT INTO bank_account_links (id, connection_id, eb_account_uid, link_target_kind, link_target_id)
                                 VALUES ('l', 'c', 'uid-ikze', 'account', ${acc.id})""".update.run).transact(xa)
      // A payout into the account, on its own ledger, and a deposit that the account's own ledger also sees (category of the transfer).
      _               <- repos.bankTransactions.insertNew(deposit("own", "2026-02-20").copy(ebAccountUid = "uid-ikze", amountCents = 20000L, categoryId = None))
      _               <- repos.bankTransactions.insertNew(deposit("own2", "2026-02-25").copy(ebAccountUid = "uid-ikze", amountCents = 50000L))
      now             <- live(repos, acc.id)
      summary         <- new PeriodService(repos, clock).summaries(None)
    } yield (now, summary.head)).asserting { case (now, summary) =>
      now shouldBe 670000L
      summary.marketResultCents shouldBe 0L
    }
  }

  "a statement of an earlier day goes into the history and leaves the current balance; a day after today is refused" in {
    val repos    = Repositories.fromTransactor(xa)
    val accounts = new AccountService(repos, clock)
    (for {
      acc    <- accounts.createInvestment("Fund", Currency.PLN, 700000L, LocalDate.parse("2026-02-28")).map(_.toOption.get)
      _      <- accounts.addStatement(acc.id, 600000L, LocalDate.parse("2026-01-31"))
      future <- accounts.addStatement(acc.id, 800000L, LocalDate.parse("2026-03-11"))
      stored <- repos.accounts.findById(acc.id)
      snaps  <- repos.balanceSnapshots.findByAccount(acc.id)
    } yield (future, stored, snaps)).asserting { case (future, stored, snaps) =>
      future.isLeft shouldBe true
      stored.map(_.balanceCents) shouldBe Some(700000L)
      snaps.map(_.amount).sorted shouldBe List(600000L, 700000L)
    }
  }

  "an investment set up now with an earlier first value is in no period that closed before it was set up" in {
    // A closed period of January, the open one from 1 February. The category of the deposits is made now, as on the day of the setup: the periods
    // before it read their transfer links as they were, so the account must not be in them either, or its deposits would be a market result.
    val repos    = Repositories.fromTransactor(xa)
    val accounts = new AccountService(repos, clock)
    val now      = Instant.parse("2026-03-10T12:00:00Z")
    (for {
      _       <-
        repos.periods.create(
          Period(PeriodId("jan"), Instant.parse("2026-01-01T08:00:00Z"), LocalDate.parse("2026-02-01"), Some(Instant.parse("2026-02-01T08:00:00Z"))),
        )
      _       <- repos.periods.create(Period(PeriodId("feb"), Instant.parse("2026-02-01T08:00:00Z"), LocalDate.parse("2026-03-01"), None))
      acc     <- accounts.createInvestment("IKZE", Currency.PLN, 0L, LocalDate.parse("2025-12-31")).map(_.toOption.get)
      _       <- repos.categories.create(Category(ikze, "IKZE", None, transferAccount = Some(acc.id)), now)
      _       <- repos.bankTransactions.insertNew(deposit("d1", "2026-01-05"))
      _       <- repos.bankTransactions.insertNew(deposit("d2", "2026-02-04"))
      _       <- accounts.setEstimated(acc.id, on = true)
      _       <- accounts.addStatement(acc.id, 110000L, LocalDate.parse("2026-03-01"))
      summary <- new PeriodService(repos, clock).summaries(None)
    } yield summary.map(s => s.period.id.value -> s).toMap).asserting { byId =>
      val jan = byId("jan")
      // No investment account at all in January.
      (jan.investmentEndCents, jan.investmentMovedCents, jan.marketResultCents) shouldBe ((None, 0L, 0L))
      // The open period: from the first value (0.00) and the deposit of January, 500.00 at its start; 500.00 moved in; 100.00 of market result.
      val feb = byId("feb")
      (feb.investmentEndCents, feb.investmentMovedCents, feb.marketResultCents) shouldBe ((Some(110000L), 50000L, 10000L))
    }
  }

  "linked with a since date: the account and the link are in the periods after it, so a deposit there is moved money, not a market result" in {
    val repos    = Repositories.fromTransactor(xa)
    val accounts = new AccountService(repos, clock)
    val now      = Instant.parse("2026-03-10T12:00:00Z")
    (for {
      _       <-
        repos.periods.create(
          Period(PeriodId("jan"), Instant.parse("2026-01-01T08:00:00Z"), LocalDate.parse("2026-02-01"), Some(Instant.parse("2026-02-01T08:00:00Z"))),
        )
      _       <- repos.periods.create(Period(PeriodId("feb"), Instant.parse("2026-02-01T08:00:00Z"), LocalDate.parse("2026-03-01"), None))
      acc     <- accounts.createInvestment("IKZE", Currency.PLN, 0L, LocalDate.parse("2025-12-31")).map(_.toOption.get)
      // A category with a budget, made now (as on the day of the setup); the link clears the budget, in the history too.
      _       <- repos.categories.create(Category(ikze, "IKZE", None, budgetType = Some(CategoryBudgetType.Steady)), now)
      _       <- repos.bankTransactions.insertNew(deposit("d1", "2026-01-05"))
      _       <- repos.bankTransactions.insertNew(deposit("d2", "2026-02-04"))
      linked  <- accounts.linkTransfer(ikze, Some(acc.id), Some(LocalDate.parse("2025-12-31")))
      _       <- accounts.setEstimated(acc.id, on = true)
      _       <- accounts.addStatement(acc.id, 110000L, LocalDate.parse("2026-03-01"))
      summary <- new PeriodService(repos, clock).summaries(None)
      history <- repos.settingsHistory.timeline
    } yield (linked, summary.map(s => s.period.id.value -> s).toMap, history)).asserting { case (linked, byId, history) =>
      linked.isRight shouldBe true
      val jan = byId("jan")
      (jan.investmentEndCents, jan.investmentMovedCents, jan.marketResultCents) shouldBe ((Some(50000L), 50000L, 0L))
      val feb = byId("feb")
      (feb.investmentEndCents, feb.investmentMovedCents, feb.marketResultCents) shouldBe ((Some(110000L), 50000L, 10000L))
      // Every row of the category from the since date has the link and no budget.
      history.categories(ikze).map(_._2).map(s => (s.transferAccount.isDefined, s.budgetType)) should contain only ((true, None))
    }
  }

  "a since date before the account's first value, or after today, is refused" in {
    val repos    = Repositories.fromTransactor(xa)
    val accounts = new AccountService(repos, clock)
    (for {
      acc    <- accounts.createInvestment("IKZE", Currency.PLN, 0L, LocalDate.parse("2025-12-31")).map(_.toOption.get)
      _      <- repos.categories.create(Category(ikze, "IKZE", None), Instant.parse("2026-03-10T12:00:00Z"))
      early  <- accounts.linkTransfer(ikze, Some(acc.id), Some(LocalDate.parse("2025-12-30")))
      future <- accounts.linkTransfer(ikze, Some(acc.id), Some(LocalDate.parse("2026-03-11")))
      cat    <- repos.categories.findById(ikze)
    } yield (early, future, cat)).asserting { case (early, future, cat) =>
      early.left.map(_.message.contains("first value")) shouldBe Left(true)
      future.isLeft shouldBe true
      cat.flatMap(_.transferAccount) shouldBe None
    }
  }
}
