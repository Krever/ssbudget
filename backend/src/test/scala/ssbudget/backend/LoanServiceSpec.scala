package ssbudget.backend

import cats.effect.IO
import cats.implicits.*
import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.RepositorySpec
import ssbudget.backend.service.{AppClock, LoanService, PeriodService, PeriodWindow}
import ssbudget.shared.api.ErrorKind
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

/** Loans: their payments, statements and state, and that they are in no sum of accounts. */
class LoanServiceSpec extends RepositorySpec {

  private val clock = AppClock.fixed(Instant.parse("2026-03-10T12:00:00Z"))

  private def tx(id: String, cents: Long, day: String, text: String, internal: Boolean = false): BankTransaction =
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
      None,
      None,
      Some(text),
      None,
      None,
      "{}",
      Instant.parse("2026-03-01T00:00:00Z"),
      internal,
      None,
    )

  private def setup(txs: BankTransaction*): IO[(Repositories, LoanService)] = {
    val repos = Repositories.fromTransactor(xa)
    txs.toList.traverse_(repos.bankTransactions.insertNew).as((repos, new LoanService(repos, clock)))
  }

  private def created(service: LoanService): IO[Loan] =
    service
      .create("Mortgage", Currency.PLN, "25178769", 600, LocalDate.parse("2026-01-04"), 10000000L)
      .flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e.message))))

  private val window = PeriodWindow(LocalDate.parse("2026-02-01"), Some(LocalDate.parse("2026-03-01")))

  "payments are the outflows whose text holds the payment text; incoming and internal ones are not" in {
    (for {
      (_, s) <- setup(
                  tx("p1", -100000L, "2026-02-04", "UG 25178769/2019 KREDYT - SPŁATA RATY"),
                  tx("in", 5000L, "2026-02-10", "ZWROT 25178769"),
                  tx("own", -7000L, "2026-02-11", "25178769 przelew własny", internal = true),
                  tx("other", -3000L, "2026-02-12", "UG 51119979/2025"),
                )
      loan   <- created(s)
      pays   <- s.payments(loan)
    } yield pays).asserting(_.map(_.cents) shouldBe List(100000L))
  }

  "the state of a day and a window: principal, repaid and interest of the window, rate and last payment" in {
    (for {
      (_, s) <- setup(tx("p1", -100000L, "2026-02-04", "UG 25178769/2019"))
      _      <- created(s)
      states <- s.states(LocalDate.parse("2026-02-28"), window)
    } yield states).asserting { states =>
      val st = states.head
      st.principalCents shouldBe Some(9950959L)
      st.estimated shouldBe true
      st.repaidCents shouldBe 49041L
      st.interestCents shouldBe 50959L
      st.rateBp shouldBe Some(600)
      st.lastPaymentCents shouldBe Some(100000L)
      st.paymentsSinceStatement shouldBe 1
    }
  }

  "a second statement of a day replaces the first and keeps the estimate it replaced" in {
    (for {
      (_, s) <- setup(tx("p1", -100000L, "2026-02-04", "UG 25178769/2019"))
      loan   <- created(s)
      first  <- s.addStatement(loan.id, LocalDate.parse("2026-02-20"), 9960000L, None)
      second <- s.addStatement(loan.id, LocalDate.parse("2026-02-20"), 9955000L, Some("app"))
      states <- s.states(LocalDate.parse("2026-02-25"), window)
    } yield (first, second, states.head)).asserting { case (first, second, st) =>
      first.map(_.estimateBeforeCents) shouldBe Right(Some(9950959L))
      // The estimate it replaced is the estimate from the payments, not the first statement of the day.
      second.map(_.estimateBeforeCents) shouldBe Right(Some(9950959L))
      st.principalCents shouldBe Some(9955000L)
      st.estimated shouldBe false
    }
  }

  "a closed loan and a loan with no figure on the day are not listed; a bad request is refused" in {
    (for {
      (_, s)  <- setup()
      loan    <- created(s)
      before  <- s.states(LocalDate.parse("2026-01-01"), window)
      _       <- s.update(loan.id, None, None, Some(true))
      after   <- s.states(LocalDate.parse("2026-02-28"), window)
      bad     <- s.create("", Currency.PLN, "1", -5, LocalDate.parse("2026-01-04"), 100L)
      unknown <- s.setRate(LoanId("nope"), LocalDate.parse("2026-01-01"), 500)
    } yield (before, after, bad.left.map(_.kind), unknown.left.map(_.kind))).asserting {
      _ shouldBe ((Nil, Nil, Left(ErrorKind.Invalid), Left(ErrorKind.NotFound)))
    }
  }

  "a loan is in no sum of accounts: the period figures are the same with and without it" in {
    val repos = Repositories.fromTransactor(xa)
    val p     = Period(PeriodId("p"), Instant.parse("2026-02-01T08:00:00Z"), LocalDate.parse("2026-03-01"), None)
    for {
      _      <- repos.periods.create(p)
      _      <-
        repos.accounts.create(Account(AccountId("a"), "Main", Currency.PLN, AccountRole.Spending, 500000L, BalanceSource.Manual, None), Instant.EPOCH)
      before <- new PeriodService(repos, clock).summaries(None)
      s       = new LoanService(repos, clock)
      _      <- created(s)
      after  <- new PeriodService(repos, clock).summaries(None)
      accts  <- repos.accounts.findAll
    } yield {
      // Every figure of the period is the same; only its loan line (which is outside net worth) is new.
      after.map(_.copy(loansOwedEndCents = None, loansRepaidCents = 0L, loansInterestCents = 0L)) shouldBe before
      accts.map(_.id.value) shouldBe List("a")
    }
  }

  "a deleted loan goes with its rates and statements" in {
    (for {
      (repos, s) <- setup()
      loan       <- created(s)
      deleted    <- s.delete(loan.id)
      loans      <- repos.loans.findAll
      rates      <- repos.loans.rates(loan.id)
    } yield (deleted, loans, rates)).asserting(_ shouldBe ((Right(()), Nil, Nil)))
  }
}
