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

  "monthly interest (rate / 12 for each payment, whatever the days): the figures of the bank's schedule" in {
    import ssbudget.shared.model.LoanInterestBasis
    val monthly  = LoanMath.Terms(LoanInterestBasis.Monthly, 0L)
    // Mortgage 25178769/2019: 724,580.84 on 23 November 2026 at 5.88%; the instalment of 4 December is 3,550.45 interest, 723,361.13 after it.
    val mortgage = List(pay("2026-11-04", 477016L), pay("2026-12-04", 477016L))
    LoanMath.principalAt(d("2026-12-04"), List(statement("2026-11-23", 72458084L)), List(rate("2019-01-01", 588)), mortgage, monthly) shouldBe
      Some((72336113L, true))
  }

  "a fixed charge for each payment (interest of a payment holiday) lowers no principal and counts as interest" in {
    import ssbudget.shared.model.LoanInterestBasis
    val terms = LoanMath.Terms(LoanInterestBasis.Monthly, 2981L)
    // Loan 51119979/2025: 179,788.97 on 23 November 2026 at 9.99%; 4 December: 1,496.74 interest + 29.81 holiday interest, 178,663.14 after it.
    val p     = List(pay("2026-11-04", 265238L), pay("2026-12-04", 265238L))
    val s     = List(statement("2026-11-23", 17978897L))
    val r     = List(rate("2025-01-01", 999))
    LoanMath.principalAt(d("2026-12-04"), s, r, p, terms) shouldBe Some((17866314L, true))
    LoanMath.split(d("2026-12-01"), d("2026-12-31"), s, r, p, terms) shouldBe LoanMath.Split(112583L, 152655L, 1)
  }

  "two payments of the same amount on the same day, before the first statement, each have their own interval" in {
    // The same money as one payment of 2,000.00 that day: the same principal before it and the same interest.
    val s   = List(statement("2026-03-01", 1000000L))
    val two = List(pay("2026-01-10", 100000L), pay("2026-02-10", 100000L), pay("2026-02-10", 100000L))
    val one = List(pay("2026-01-10", 100000L), pay("2026-02-10", 200000L))
    at("2026-01-31", s, six, two) shouldBe at("2026-01-31", s, six, one)
    LoanMath.split(d("2026-02-01"), d("2026-02-28"), s, six, two).interestCents shouldBe
      LoanMath.split(d("2026-02-01"), d("2026-02-28"), s, six, one).interestCents
  }

  "a final payment above what is owed repays only what was owed, and a payment after it repays nothing" in {
    val s = List(statement("2026-01-01", 100000L))
    val p = List(pay("2026-02-01", 150000L), pay("2026-03-01", 17525L))
    at("2026-03-31", s, List(rate("2020-01-01", 0)), p) shouldBe Some((0L, true))
    LoanMath.split(d("2026-02-01"), d("2026-02-28"), s, List(rate("2020-01-01", 0)), p) shouldBe LoanMath.Split(100000L, 0L, 1)
    LoanMath.split(d("2026-03-01"), d("2026-03-31"), s, List(rate("2020-01-01", 0)), p) shouldBe LoanMath.Split(0L, 0L, 1)
  }

  "counting back, a payment smaller than its interest leaves the principal where it was, as counting forward does" in {
    import ssbudget.shared.model.LoanInterestBasis
    // 24% a year, monthly: 2% of 10,000.00 is 200.00 of interest, and the payment of 4 February is only 100.00.
    val monthly = LoanMath.Terms(LoanInterestBasis.Monthly, 0L)
    val s       = List(statement("2026-02-20", 1000000L))
    val r       = List(rate("2020-01-01", 2400))
    val p       = List(pay("2026-01-04", 100000L), pay("2026-02-04", 10000L))
    LoanMath.principalAt(d("2026-01-04"), s, r, p, monthly) shouldBe Some((1000000L, true))
    LoanMath.split(d("2026-02-01"), d("2026-02-28"), s, r, p, monthly) shouldBe LoanMath.Split(0L, 10000L, 1)
    // Counting forward from the principal of 4 January gives the statement back.
    LoanMath.principalAt(d("2026-02-04"), List(statement("2026-01-04", 1000000L)), r, List(pay("2026-02-04", 10000L)), monthly) shouldBe
      Some((1000000L, true))
  }
}
