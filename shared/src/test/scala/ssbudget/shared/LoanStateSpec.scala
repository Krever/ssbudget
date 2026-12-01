package ssbudget.shared

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import ssbudget.shared.model.*

import java.time.Instant

/** The part of a loan that is still owed, as a percent of the full credit amount: the short figure of the folded row. */
class LoanStateSpec extends AnyFreeSpec with Matchers {

  private def state(owed: Option[Long], amount: Option[Long]): LoanState =
    LoanState(
      Loan(LoanId("l"), "L", Currency.PLN, "TEXT", Instant.EPOCH, None, amountCents = amount),
      owed,
      estimated = true,
      statement = None,
      rateBp = None,
      lastPaymentCents = None,
      repaidCents = 0L,
      interestCents = 0L,
      paymentsSinceStatement = 0,
      paidOff = false,
    )

  "what is still owed, as a whole percent of the full credit amount" in {
    state(Some(72458084L), Some(78995250L)).leftPercent shouldBe Some(92)
    state(Some(9932877L), Some(12000000L)).leftPercent shouldBe Some(83)
    state(Some(0L), Some(12000000L)).leftPercent shouldBe Some(0)
  }

  "no percent with no full amount or no figure" in {
    state(Some(100L), None).leftPercent shouldBe None
    state(None, Some(100L)).leftPercent shouldBe None
    state(Some(100L), Some(0L)).leftPercent shouldBe None
  }
}
