package ssbudget.frontend.services

import com.raquo.airstream.core.Signal
import com.raquo.airstream.ownership.ManualOwner
import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import ssbudget.shared.api.{AccountPeriodBaseline, CategorySummary, FreeMoneyHistory, PeriodDashboard}
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

/** The data of the Dashboard of a closed period: the figures that the page computes ([[DataService]]'s `final` members) from one `PeriodDashboard`,
  * with "today" = the period's last day. It runs on Node, as JavaScript.
  */
class ArchivedDataServiceSpec extends AnyFreeSpec with Matchers {

  private val PLN = Currency.PLN
  private val EUR = Currency.EUR

  private def account(id: String, role: AccountRole, cents: Long, currency: Currency = PLN) =
    Account(AccountId(id), id, currency, role, cents, BalanceSource.Manual, None)

  private def line(id: String, budgetType: Option[CategoryBudgetType]) =
    CategorySummary(Category(CategoryId(id), id, None, budgetType = budgetType), 100000L, 30000L, 0L, PLN)

  // November, closed on 1 December; its last day is 30 November. One EUR was 4.30 PLN on that day.
  private val period =
    Period(PeriodId("nov"), Instant.parse("2026-11-01T08:00:00Z"), LocalDate.parse("2026-12-01"), Some(Instant.parse("2026-12-01T07:00:00Z")))

  private val data = PeriodDashboard(
    period = period,
    lastDay = LocalDate.parse("2026-11-30"),
    primary = PLN,
    rates = Map("EUR" -> 4.3),
    accounts = List(account("spend", AccountRole.Spending, 120000L), account("sav", AccountRole.Savings, 10000L, EUR)),
    baselines = List(AccountPeriodBaseline(AccountId("sav"), Money(5000L, EUR), currencyEffectCents = 0L)),
    categories = List(line("food", Some(CategoryBudgetType.Steady)), line("misc", None)),
    freeMoney = FreeMoneyHistory(Nil, Nil),
    settingsKnown = true,
    historyStartedAt = Instant.parse("2026-01-01T00:00:00Z"),
  )

  private val service                      = new ArchivedDataService(data)
  private val owner                        = new ManualOwner
  private def now[A](signal: Signal[A]): A = signal.observe(using owner).now()

  "today is the period's last day, and the period is the current one" in {
    service.today shouldBe LocalDate.parse("2026-11-30")
    now(service.currentPeriod) shouldBe Some(period)
    now(service.daysRemainingInPeriod) shouldBe period.daysRemaining(LocalDate.parse("2026-11-30"))
  }

  "the rates are those of the last day, by currency" in {
    now(service.exchangeRates) shouldBe Map(EUR -> 4.3)
  }

  "accounts are grouped by their role of that time; the spending balance is the spending accounts only" in {
    now(service.savingsAccounts).map(_.id.value) shouldBe List("sav")
    now(service.bankAccountBalance) shouldBe Money(120000L, PLN)
  }

  "the savings change of the period is the balance less the baseline, in the primary currency" in {
    // 100.00 EUR at the end, 50.00 EUR at the start: 50.00 EUR at 4.30.
    now(service.savingsPeriodChange) shouldBe Money(21500L, PLN)
  }

  "only the categories that are budgets are budget lines" in {
    now(service.budgetedCategories).map(_.category.id.value) shouldBe List("food")
  }

  "a write fails" in {
    service.setCategoryBudgetOverride(CategoryId("food"), 0L).value.flatMap(_.toOption) shouldBe None
  }
}
