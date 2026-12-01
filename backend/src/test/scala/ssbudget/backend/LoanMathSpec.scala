package ssbudget.backend

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import ssbudget.backend.service.LoanMath
import ssbudget.backend.service.LoanMath.Payment
import ssbudget.shared.model.{LoanRate, LoanStatement}

import java.time.LocalDate

/** The remaining principal of a loan from its statements, its rates and its payments: interest on each day at the rate of the day (actual/365), the
  * rest of a payment lowers the principal.
  */
class LoanMathSpec extends AnyFreeSpec with Matchers {

  private def d(text: String)                                                              = LocalDate.parse(text)
  private def statement(day: String, cents: Long)                                          = LoanStatement(d(day), cents, None, None)
  private def rate(from: String, bp: Int)                                                  = LoanRate(d(from), bp)
  private def pay(day: String, cents: Long)                                                = Payment(d(day), cents)
  private val six                                                                          = List(rate("2020-01-01", 600))
  private def at(day: String, s: List[LoanStatement], r: List[LoanRate], p: List[Payment]) =
    LoanMath.principalAt(d(day), s, r, p)

  "a 0% loan goes down by each payment" in {
    val p = List(pay("2026-02-01", 17525), pay("2026-03-01", 17525))
    at("2026-03-15", List(statement("2026-01-15", 210300)), List(rate("2020-01-01", 0)), p) shouldBe Some((175250L, true))
  }

  "a fixed rate: interest is principal × rate × days / 365 since the statement or the last payment, the rest is principal" in {
    // 100,000.00 at 6%: 31 days of interest is 509.59 (rounded to the cent), so 490.41 of the payment of 1,000.00 is principal.
    at("2026-02-04", List(statement("2026-01-04", 10000000L)), six, List(pay("2026-02-04", 100000L))) shouldBe Some((9950959L, true))
  }

  "the statement's own day holds the payments of that day" in {
    val p = List(pay("2026-01-04", 100000L), pay("2026-02-04", 100000L))
    // The payment of 4 January is in the statement of that day: it is not taken off again.
    at("2026-01-04", List(statement("2026-01-04", 10000000L)), six, p) shouldBe Some((10000000L, false))
    at("2026-02-04", List(statement("2026-01-04", 10000000L)), six, p) shouldBe Some((9950959L, true))
  }

  "a rate change between two payments splits the interest by day" in {
    // 15 days at 6% (5–19 January) and 16 days at 12% (20 January – 4 February): 772.60 of interest.
    val rates = List(rate("2020-01-01", 600), rate("2026-01-20", 1200))
    at("2026-02-04", List(statement("2026-01-04", 10000000L)), rates, List(pay("2026-02-04", 100000L))) shouldBe Some((9977260L, true))
  }

  "an overpayment lowers the principal by all but the interest" in {
    at("2026-02-04", List(statement("2026-01-04", 10000000L)), six, List(pay("2026-02-04", 2100000L))) shouldBe Some((7950959L, true))
  }

  "before the first statement it is carried back through the payments" in {
    val p = List(pay("2026-01-04", 100000L), pay("2026-02-04", 100000L))
    // The statement of 4 February comes after its payment: before it, (after + payment) / (1 + rate × 31 / 365).
    val s = List(statement("2026-02-04", 9950959L))
    at("2026-02-03", s, six, p) shouldBe Some((10000000L, true))
    at("2026-01-04", s, six, p) shouldBe Some((10000000L, true))
  }

  "there is no figure before the first payment, and none with no statement" in {
    val p = List(pay("2026-01-04", 100000L), pay("2026-02-04", 100000L))
    at("2026-01-03", List(statement("2026-02-04", 9950959L)), six, p) shouldBe None
    at("2026-02-10", Nil, six, p) shouldBe None
  }

  "the principal is never below zero" in {
    at("2026-02-04", List(statement("2026-01-04", 50000L)), List(rate("2020-01-01", 0)), List(pay("2026-02-04", 80000L))) shouldBe Some((0L, true))
  }

  "a later statement replaces the estimate from its day on" in {
    val p = List(pay("2026-02-04", 100000L), pay("2026-03-04", 100000L))
    val s = List(statement("2026-01-04", 10000000L), statement("2026-02-20", 9900000L))
    at("2026-02-25", s, List(rate("2020-01-01", 0)), p) shouldBe Some((9900000L, false))
    at("2026-03-04", s, List(rate("2020-01-01", 0)), p) shouldBe Some((9800000L, true))
  }

  "the split of a window: repaid principal, interest and the number of payments" in {
    val split = LoanMath.split(d("2026-02-01"), d("2026-02-28"), List(statement("2026-01-04", 10000000L)), six, List(pay("2026-02-04", 100000L)))
    split shouldBe LoanMath.Split(repaidCents = 49041L, interestCents = 50959L, count = 1)
  }

  "after a statement between two payments, the next payment pays the interest since the last payment, not since the statement" in {
    // 400,000.00 at 6%, paid on the 4th. 31 days of interest from 4 December is 2,038.36; the statement of 31 December does not cut that interval.
    val p = List(pay("2026-12-04", 477000L), pay("2027-01-04", 477000L))
    at("2027-01-04", List(statement("2026-12-31", 40000000L)), six, p) shouldBe Some((39726836L, true))
    // The same when the statement of 31 December is a later statement.
    at("2027-01-04", List(statement("2026-11-04", 40500000L), statement("2026-12-31", 40000000L)), six, p) shouldBe Some((39726836L, true))
  }
}
