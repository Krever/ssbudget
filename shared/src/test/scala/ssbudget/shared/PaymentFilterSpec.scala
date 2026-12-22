package ssbudget.shared

import io.circe.parser.decode
import io.circe.syntax.*
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import ssbudget.shared.model.*

import java.time.LocalDate

class PaymentFilterSpec extends AnyFreeSpec with Matchers {

  private def f(text: String, amount: Long*) = PaymentFilter(text, amount.headOption)

  "filters are trimmed, an empty line is left out, and the same one counts once" in {
    PaymentFilters.of(List(f(" abc ", 5L), f("abc", 5L), f(" "))).map(_.toList) shouldBe Right(List(f("abc", 5L)))
  }

  "no filter, a short text, an amount with no text and an amount of zero are refused, also from JSON" in {
    val bad = List(Nil, List(f(" ")), List(f("ab")), List(f("", 5L)), List(f("abc", 0L)))
    bad.map(PaymentFilters.of(_).isLeft) shouldBe bad.map(_ => true)
    bad.map(b => decode[PaymentFilters](b.asJson.noSpaces).isLeft) shouldBe bad.map(_ => true)
  }

  "the JSON is the list of filters" in {
    val filters = PaymentFilters.of(List(f("abc", 5L), f("def"))).toOption.get
    filters.asJson shouldBe List(f("abc", 5L), f("def")).asJson
    decode[PaymentFilters](filters.asJson.noSpaces) shouldBe Right(filters)
  }

  "a regular row has a narrow limit, and a late payment a wider one" in {
    import SubscriptionCadence.*
    val from           = LocalDate.parse("2026-11-14")
    def day(s: String) = LocalDate.parse(s)
    Monthly.follows(from, day("2026-12-09")) shouldBe true
    Monthly.follows(from, day("2026-12-08")) shouldBe false
    Monthly.follows(from, day("2026-12-19")) shouldBe true
    Monthly.follows(from, day("2026-12-20")) shouldBe false
    Monthly.isLate(from, day("2026-12-21")) shouldBe false
    Monthly.isLate(from, day("2026-12-22")) shouldBe true
    Yearly.follows(from, day("2027-10-30")) shouldBe true
    Yearly.follows(from, day("2027-11-30")) shouldBe false
  }
}
