package ssbudget.e2e

import cats.effect.unsafe.implicits.global
import org.openqa.selenium.By
import ssbudget.shared.model.*

import java.time.temporal.ChronoUnit
import java.time.{Instant, LocalDate, ZoneOffset}

/** The Dashboard of a closed period: rebuilt as of the end of its last day, with the budget settings of that time, and read-only. */
class PeriodArchiveSpec extends E2ESpec {

  private val now     = Instant.now().truncatedTo(ChronoUnit.SECONDS)
  private val opened  = now.minus(40, ChronoUnit.DAYS)
  private val closed  = now.minus(5, ChronoUnit.DAYS)
  private val closedP = Period(PeriodId("archive-closed"), opened, LocalDate.ofInstant(closed, ZoneOffset.UTC), Some(closed))
  private val openP   = Period(PeriodId("archive-open"), closed, LocalDate.ofInstant(now.plus(25, ChronoUnit.DAYS), ZoneOffset.UTC), None)

  /** Bootstrap scrolls smoothly, so the scroll of a click is not done when the click comes: scroll to the element at once, then click. */
  private def clickInView(element: org.openqa.selenium.WebElement): Unit = {
    val _ = driver
      .asInstanceOf[org.openqa.selenium.JavascriptExecutor]
      .executeScript("arguments[0].scrollIntoView({block: 'center', behavior: 'instant'})", element)
    element.click()
  }

  private def seed(): Unit = {
    val repos  = TestServers.repos
    repos.periods.create(closedP).unsafeRunSync()
    repos.periods.create(openP).unsafeRunSync()
    val budget = CategoryBudget(CategoryBudgetMethod.Fixed, None, Some(100000L))
    val food   = Category(CategoryId("archive-food"), "Archive Food E2E", None, Some(CategoryBudgetType.Steady), budget)
    repos.categories.create(food, java.time.Instant.EPOCH).unsafeRunSync()
    TransactionSeed.addTransaction("ARCHIVE SHOP", -30000, bookedAt = closed.minus(10, ChronoUnit.DAYS), categoryId = Some(food.id))
    // A loan: 20,000.00 at 0% on the day the period opened, and a payment of 2,000.00 inside it.
    repos.loans
      .create(
        Loan(LoanId("archive-loan"), "Archive Loan E2E", Currency.PLN, "ARCHLOAN77", Instant.now(), None),
        LoanRate(LocalDate.ofInstant(opened, ZoneOffset.UTC), 0),
        LoanStatement(LocalDate.ofInstant(opened, ZoneOffset.UTC), 2000000L, None, None),
        Instant.now(),
      )
      .unsafeRunSync()
    TransactionSeed.addTransaction("ARCHLOAN77 RATA", -200000, bookedAt = closed.minus(15, ChronoUnit.DAYS))
    // After the period: the budget doubles. The archive keeps the figure of its time.
    repos.categories.update(food.copy(budget = budget.copy(fixedCents = Some(200000L))), Instant.now()).unsafeRunSync()
  }

  "A closed period" should "open from the Periods page as the Dashboard it was, read-only" in {
    seed()
    driver.get(s"$baseUrl/periods")
    waitForPage("Periods")
    // The closed period is the row that is not the open one; its expanded row has the link.
    eventually(driver.findElements(By.cssSelector("tbody tr.clickable:not(.table-active)")).size should be > 0)
    driver.findElement(By.cssSelector("tbody tr.clickable:not(.table-active)")).click()
    // The expanded row has the loans at the period's end.
    textShouldAppear(driver.findElement(By.cssSelector("[data-loans-end]")), "18,000.00 owed · 2,000.00 repaid")
    clickInView(driver.findElement(By.cssSelector("[data-period-dashboard='archive-closed']")))

    val strip = driver.findElement(By.cssSelector("[data-archive='archive-closed']"))
    textShouldAppear(strip, "as at the end of the period")
    // The history started after this period ended (when the test database was made), so the page says that the settings are the oldest known.
    textShouldAppear(strip, "oldest known settings")
    val plan  = findCard("Plan")
    textShouldAppear(plan, "Archive Food E2E")
    textShouldAppear(plan, "300.00 / 1,000.00")
    // The loans at the end of the period, outside net worth, with no delete.
    val loan  = driver.findElement(By.cssSelector("[data-loan='archive-loan']"))
    textShouldAppear(loan, "18,000.00")
    clickInView(loan)
    textShouldAppear(driver.findElement(By.cssSelector("[data-loan-details='archive-loan']")), "2,000.00 repaid")
    withoutImplicitWait(driver.findElements(By.xpath("//button[contains(.,'Delete loan')]")).size) shouldBe 0
    withoutImplicitWait {
      driver.findElements(By.xpath("//button[contains(.,'Edit Balances')]")).size shouldBe 0
      driver.findElements(By.xpath("//span[text()='Recent transactions']")).size shouldBe 0
    }
  }

  it should "say that the open period is the Dashboard itself" in {
    driver.get(s"$baseUrl/periods/archive-open")
    textShouldAppear(driver.findElement(By.cssSelector("[data-archive-error]")), "The open period is the Dashboard itself")
  }
}
