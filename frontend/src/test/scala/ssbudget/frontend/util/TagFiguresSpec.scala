package ssbudget.frontend.util

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import ssbudget.shared.model.{CategoryId, TagCategoryAmount}

import java.time.LocalDate

/** The figures that the Tags card shows: the days of a tag, the legend of its split by category, and the shares of its bar. */
class TagFiguresSpec extends AnyFreeSpec with Matchers {

  private def d(text: String) = Some(LocalDate.parse(text))

  "the days of a tag" - {
    "are empty for a tag with no transaction" in {
      TagFigures.daysLabel(None, None) shouldBe ""
    }
    "are one day" in {
      TagFigures.daysLabel(d("2026-11-28"), d("2026-11-28")) shouldBe "28 Nov 2026"
    }
    "share the month" in {
      TagFigures.daysLabel(d("2026-11-27"), d("2026-11-29")) shouldBe "27–29 Nov 2026"
    }
    "share the year" in {
      TagFigures.daysLabel(d("2026-11-30"), d("2026-12-02")) shouldBe "30 Nov – 2 Dec 2026"
    }
    "span two years" in {
      TagFigures.daysLabel(d("2025-12-28"), d("2026-01-03")) shouldBe "28 Dec 2025 – 3 Jan 2026"
    }
  }

  private def c(id: String, cents: Long) = TagCategoryAmount(Some(CategoryId(id)), cents)

  "the legend" - {
    "shows the three largest and puts the rest in other, so that it adds up to Spent" in {
      val split        = List(c("Rozrywka", 59838), c("Restauracje", 35400), c("Transport", 2990), c("Oplaty", 80), c("Spozywcze", 4095))
      val (top, other) = TagFigures.legend(split, spentCents = 102403)
      top.map(_.categoryId.map(_.value)) shouldBe List(Some("Rozrywka"), Some("Restauracje"), Some("Spozywcze"))
      other shouldBe Some(3070L)
      top.map(_.spentCents).sum + other.get shouldBe 102403L
    }

    "never puts a refund in the top, and other can be negative" in {
      val split        = List(c("Hotel", 50000), c("Food", 8000), c("Fuel", 3000), c("Refund", -5000), c("Tickets", 1000))
      val (top, other) = TagFigures.legend(split, spentCents = 57000)
      top.map(_.categoryId.map(_.value)) shouldBe List(Some("Hotel"), Some("Food"), Some("Fuel"))
      other shouldBe Some(-4000L)
    }

    "has no other when there are three categories or fewer" in {
      val (top, other) = TagFigures.legend(List(c("Hotel", 50000), c("Food", 8000)), spentCents = 58000)
      top.size shouldBe 2
      other shouldBe None
    }
  }

  "the bar" - {
    "drops the categories that are not positive, and its shares add up to 1" in {
      val shares = TagFigures.barShares(List(c("Hotel", 3000), c("Refund", -500), c("Food", 1000), c("Zero", 0)))
      shares.map(_._1.map(_.value)) shouldBe List(Some("Hotel"), Some("Food"))
      shares.map(_._2).sum shouldBe 1.0 +- 1e-9
      shares.head._2 shouldBe 0.75 +- 1e-9
    }

    "is empty when nothing is positive" in {
      TagFigures.barShares(List(c("Refund", -500))) shouldBe Nil
    }
  }

  "the colours of the split" - {
    "keep the colour of a category, give the others a colour of the palette in order, and Uncategorized the neutral colour" in {
      val split   = List(c("Hotel", 3000), c("Food", 1000), TagCategoryAmount(None, 500), c("Fuel", 200))
      val colours = TagFigures.colours(split, own = Map(CategoryId("Food") -> "#123456"))
      colours(Some(CategoryId("Food"))) shouldBe "#123456"
      colours(Some(CategoryId("Hotel"))) shouldBe TagFigures.Palette(0)
      colours(Some(CategoryId("Fuel"))) shouldBe TagFigures.Palette(1)
      colours(None) shouldBe TagFigures.Neutral
    }

    "give two categories with no colour of their own two different colours" in {
      val colours = TagFigures.colours(List(c("A", 3), c("B", 2), c("C", 1)), own = Map.empty)
      colours.values.toSet.size shouldBe 3
    }
  }
}
