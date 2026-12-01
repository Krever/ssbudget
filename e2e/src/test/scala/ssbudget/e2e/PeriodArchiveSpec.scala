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

  private def seed(): Unit = {
    val repos  = TestServers.repos
    repos.periods.create(closedP).unsafeRunSync()
    repos.periods.create(openP).unsafeRunSync()
    val budget = CategoryBudget(CategoryBudgetMethod.Fixed, None, Some(100000L))
    val food   = Category(CategoryId("archive-food"), "Archive Food E2E", None, Some(CategoryBudgetType.Steady), budget)
    repos.categories.create(food, java.time.Instant.EPOCH).unsafeRunSync()
    TransactionSeed.addTransaction("ARCHIVE SHOP", -30000, bookedAt = closed.minus(10, ChronoUnit.DAYS), categoryId = Some(food.id))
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
    driver.findElement(By.cssSelector("[data-period-dashboard='archive-closed']")).click()

    val strip = driver.findElement(By.cssSelector("[data-archive='archive-closed']"))
    textShouldAppear(strip, "as at the end of the period")
    // The history started after this period ended (when the test database was made), so the page says that the settings are the oldest known.
    textShouldAppear(strip, "oldest known settings")
    val plan  = findCard("Plan")
    textShouldAppear(plan, "Archive Food E2E")
    textShouldAppear(plan, "300.00 / 1,000.00")
    withoutImplicitWait {
      driver.findElements(By.xpath("//button[contains(.,'Edit Balances')]")).size shouldBe 0
      driver.findElements(By.xpath("//span[text()='To categorize']")).size shouldBe 0
    }
  }

  it should "say that the open period is the Dashboard itself" in {
    driver.get(s"$baseUrl/periods/archive-open")
    textShouldAppear(driver.findElement(By.cssSelector("[data-archive-error]")), "The open period is the Dashboard itself")
  }
}
