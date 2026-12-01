package ssbudget.e2e

import cats.effect.unsafe.implicits.global
import org.openqa.selenium.By
import ssbudget.shared.model.*

import java.time.temporal.ChronoUnit
import java.time.{Instant, LocalDate, ZoneOffset}

/** Loans on the Dashboard: a card of their own under the accounts, outside net worth, each with what is still owed and its details on unfold. */
class LoansSpec extends E2ESpec {

  private def accounts = findCard("Accounts")

  private def loans = findCard("Loans")

  private def summary = driver.findElement(By.cssSelector(".ledger-summary"))

  "A loan" should "show what is still owed, outside net worth, with its details on unfold, and be changed and deleted on the Accounts page" in {
    ensurePeriodExists()
    openDashboard()
    val netWorthBefore = summary.getText

    // 100,000.00 at 6% on the statement day, 30 days ago; a payment of 1,000.00 ten days ago: 20 days of interest (328.77), so 671.23 off.
    val today = LocalDate.now(ZoneOffset.UTC)
    // The full credit amount is 120,000.00: 99,328.77 of it is 83%.
    val loan  = Loan(LoanId("e2e-loan"), "E2E Mortgage", Currency.PLN, "E2ELOAN123", Instant.now(), None, amountCents = Some(12000000L))
    TestServers.repos.loans
      .create(loan, LoanRate(today.minusDays(30), 600), LoanStatement(today.minusDays(30), 10000000L, None, None), Instant.now())
      .unsafeRunSync()
    TransactionSeed.addTransaction("BANK E2ELOAN123 RATA", -100000, bookedAt = Instant.now().minus(10, ChronoUnit.DAYS))

    driver.navigate().refresh()
    waitForPage("Dashboard")
    // A card of its own, under the accounts: the total owed in its header.
    textShouldAppear(loans, "99,328.77")
    withoutImplicitWait(accounts.findElements(By.cssSelector("[data-loan]")).size) shouldBe 0
    val row = loans.findElement(By.cssSelector("[data-loan='e2e-loan']"))
    textShouldAppear(row, "99,328.77")
    textShouldAppear(row, "est.")
    textShouldAppear(row, "83% left")
    summary.getText shouldBe netWorthBefore

    row.click()
    val details = loans.findElement(By.cssSelector("[data-loan-details='e2e-loan']"))
    textShouldAppear(details, "1,000.00")
    textShouldAppear(details, "6.00%")

// The Dashboard only shows a loan: it is changed and deleted on the Accounts page.
    withoutImplicitWait(details.findElements(By.xpath(".//button")).size) shouldBe 0

    driver.get(s"$baseUrl/accounts")
    waitForPage("Accounts")
    val card   = driver.findElement(By.cssSelector("[data-card='loans']"))
    textShouldAppear(card, "99,328.77")
    click(card.findElement(By.cssSelector("[data-loan='e2e-loan']")), "Edit")
    val edit   = card.findElement(By.cssSelector("[data-loan-edit='e2e-loan']"))
    val name   = edit.findElement(By.cssSelector("[data-field='name']"))
    name.clear()
    name.sendKeys("E2E Home Loan")
    val amount = edit.findElement(By.cssSelector("[data-field='amount']"))
    amount.clear()
    amount.sendKeys("200000")
    click(edit, "Save")
    textShouldAppear(card, "E2E Home Loan")
    textShouldAppear(card, "50% left")

    click(card.findElement(By.cssSelector("[data-loan='e2e-loan']")), "Edit")
    val editAgain = card.findElement(By.cssSelector("[data-loan-edit='e2e-loan']"))
    click(editAgain, "Del")
    click(editAgain, "Sure?")
    // The edit row hides the plain row, so wait for the card itself: with no loan left, it goes.
    eventually(withoutImplicitWait(driver.findElements(By.cssSelector("[data-card='loans']")).size) shouldBe 0)
    withoutImplicitWait(driver.findElements(By.cssSelector("[data-loan='e2e-loan'], [data-loan-edit='e2e-loan']")).size) shouldBe 0
  }
}
