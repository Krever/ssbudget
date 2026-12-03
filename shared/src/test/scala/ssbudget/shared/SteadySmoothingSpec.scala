package ssbudget.shared

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import ssbudget.shared.api.CategorySummary
import ssbudget.shared.model.*

/** A Steady budget, smoothed: what it still expects moves over about three days, not at once, so free money does not jump with the day of a shop. */
class SteadySmoothingSpec extends AnyFreeSpec with Matchers {

  private val budget = 50000L // 500.00 for the period
  private val days   = 30

  /** The plain Steady figure: the remaining-time share of the budget, whatever was spent. */
  private def plain(day: Int): Long = ((1.0 - day.toDouble / days) * budget).toLong

  /** The forecast total of the category on each day (spent so far + still expected): its whole effect on free money. */
  private def forecasts(moved: List[Long]): List[Long] =
    moved.indices.toList.map { i =>
      val upTo = moved.take(i + 1)
      upTo.sum + CategoryBudgetType.steadyRemaining(budget, upTo, days)
    }

  "four days without shopping, then one 500.00 shop: free money takes about a third of the drop on that day, the rest over the next days" in {
    val moved     = List(0L, 0L, 0L, 0L, 50000L) ++ List.fill(10)(0L)
    val smoothed  = forecasts(moved)
    val plainF    = moved.indices.toList.map(i => moved.take(i + 1).sum + plain(i))
    val dropShop  = smoothed(4) - smoothed(3)
    val plainDrop = plainF(4) - plainF(3)
    dropShop.toDouble / plainDrop should (be > 0.2 and be < 0.45)
    // On the days without shopping the forecast moves less than the plain one does.
    (smoothed(1) - smoothed(0)).abs should be < (plainF(1) - plainF(0)).abs
  }

  "on the last day of the period it is exactly the plain figure, so the period ends where it would have ended" in {
    val moved = List.tabulate(days + 1)(i => if i % 7 == 3 then 15000L else 0L)
    CategoryBudgetType.steadyRemaining(budget, moved, days) shouldBe plain(days)
    CategoryBudgetType.steadyRemaining(budget, List.fill(days + 1)(0L), days) shouldBe 0L
  }

  "with no spending it starts at the whole budget and comes down a little slower than the plain figure" in {
    CategoryBudgetType.steadyRemaining(budget, List(0L), days) shouldBe budget
    val tenDays = List.fill(11)(0L)
    CategoryBudgetType.steadyRemaining(budget, tenDays, days) should be > plain(10)
    CategoryBudgetType.steadyRemaining(budget, tenDays, days) should be <= budget
  }

  "it is never below zero" in {
    CategoryBudgetType.steadyRemaining(budget, List(200000L, 0L, 0L), days) should be >= 0L
  }

  "CategorySummary: a Steady budget with the days of the period is smoothed; with no days, a Bill, or an override it is as before" in {
    def summary(t: CategoryBudgetType, daily: List[Long], over: Option[Long] = None) =
      CategorySummary(
        category = Category(CategoryId("c"), "C", None, Some(t)),
        expectedMonthlyCents = budget,
        currentPeriodSpentCents = daily.sum,
        lastPeriodSpentCents = 0L,
        currency = Currency.PLN,
        overrideRemainingCents = over,
        periodDailyCents = daily,
        periodDays = days,
      )
    val moved                                                                        = List(0L, 0L, 0L, 0L, 50000L)
    val e                                                                            = 4.0 / days
    summary(CategoryBudgetType.Steady, moved).remainingCents(e) shouldBe CategoryBudgetType.steadyRemaining(budget, moved, days)
    summary(CategoryBudgetType.Steady, moved).remainingCents(e) should not be plain(4)
    summary(CategoryBudgetType.Steady, Nil).remainingCents(e) shouldBe plain(4)
    summary(CategoryBudgetType.Bill, moved).remainingCents(e) shouldBe 0L
    summary(CategoryBudgetType.Steady, moved, over = Some(1234L)).remainingCents(e) shouldBe 1234L
    // An income: the days come in negative, the remaining amount is negative.
    summary(CategoryBudgetType.Steady, moved.map(-_)).copy(expectedMonthlyCents = -budget).remainingCents(e) shouldBe
      -CategoryBudgetType.steadyRemaining(budget, moved, days)
  }
}
