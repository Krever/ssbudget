package ssbudget.frontend.util

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

class SubscriptionTextSpec extends AnyFreeSpec with Matchers {

  "an amount is read with a comma or a dot; empty is no amount" in {
    SubscriptionText.parseAmount("38.99") shouldBe Right(Some(3899L))
    SubscriptionText.parseAmount(" 34,9 ") shouldBe Right(Some(3490L))
    SubscriptionText.parseAmount("  ") shouldBe Right(None)
    SubscriptionText.parseAmount("abc") shouldBe Left("abc")
    SubscriptionText.parseAmount("1.234") shouldBe Left("1.234")
  }

  "a day of another year has its year" in {
    val today = LocalDate.parse("2026-12-22")
    Formatting.formatDay(LocalDate.parse("2026-12-05"), today) shouldBe "Dec 5"
    Formatting.formatDay(LocalDate.parse("2027-01-05"), today) shouldBe "Jan 5, 2027"
  }

  "the list sorts by each column; what has no value there is last in both directions" in {
    def state(name: String, perMonth: Long, price: Long, last: Option[String]) = {
      val paid = last.map(d => SubscriptionPayment(BankTransactionId(d), LocalDate.parse(d), price, Currency.PLN, price, name))
      SubscriptionState(
        Subscription(
          SubscriptionId(name),
          SubscriptionSettings(name, PaymentFilters.of(List(PaymentFilter(name, None))).toOption.get, SubscriptionCadence.Monthly, None, None),
          Instant.EPOCH,
        ),
        SubscriptionStatus.Active,
        paid,
        paid.map(_.day),
        paid.size,
        paid.map(_.day.plusMonths(1)),
        perMonth,
        price,
      )
    }
    import SubscriptionText.Column
    val all                                                                    = List(
      state("never", 0L, 0L, None),
      state("Yearly", 1000L, 12000L, Some("2026-08-02")),
      state("small", 500L, 500L, Some("2026-12-10")),
      state("big", 9000L, 9000L, Some("2026-12-01")),
    )
    def by(column: Column, ascending: Boolean)                                 = SubscriptionText.sorted(all, column, ascending).map(_.subscription.name)
    by(Column.PerMonth, ascending = false) shouldBe List("big", "Yearly", "small", "never")
    by(Column.PerMonth, ascending = true) shouldBe List("small", "Yearly", "big", "never")
    by(Column.Price, ascending = false) shouldBe List("Yearly", "big", "small", "never")
    by(Column.Last, ascending = false) shouldBe List("small", "big", "Yearly", "never")
    by(Column.Next, ascending = true) shouldBe List("Yearly", "big", "small", "never")
    by(Column.Name, ascending = true) shouldBe List("big", "never", "small", "Yearly")
  }
}
