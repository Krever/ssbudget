package ssbudget.backend

import cats.effect.IO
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
}
