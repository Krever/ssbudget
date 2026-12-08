package ssbudget.e2e

import cats.effect.unsafe.implicits.global
import org.openqa.selenium.By
import ssbudget.shared.model.{BankTransactionId, CategoryId}

/** The Dashboard's "Recent transactions": the newest transactions, up to fifty, with the tools of the Transactions page. Its switch "Uncategorized
  * only" shows the backlog.
  */
class DashboardTriageSpec extends E2ESpec {

  private def triageCard = findCard("Recent transactions")

  /** Turn the switch to `on`, and wait for the rows of that state: the label is there in both, so wait for the card to show `expect`. */
  private def uncategorizedOnly(on: Boolean, expect: String): Unit = {
    val switch = triageCard.findElement(By.id("onlyUncategorized"))
    if switch.isSelected != on then switch.click()
    textShouldAppear(triageCard, expect)
  }

  private def pageBody = driver.findElement(By.tagName("body"))

  /** Assert the category actually reached the server. Read there rather than from another page: navigating away cancels the in-flight write, so a
    * second page is a race, not a check.
    */
  private def categoryShouldBe(txId: BankTransactionId, categoryId: CategoryId): Unit =
    eventually(TestServers.repos.bankTransactions.findById(txId).unsafeRunSync().flatMap(_.categoryId) shouldBe Some(categoryId))

  "The Dashboard" should "list uncategorized transactions and categorize one in place" in {
    ensurePeriodExists()
    val categoryId = TransactionSeed.addCategory("Triage Food E2E")
    val tx         = TransactionSeed.addTransaction("Kebab Triage E2E", -3500)

    openDashboard()
    uncategorizedOnly(on = true, "Kebab Triage E2E")
    rowShouldExist(triageCard, "Kebab Triage E2E")

    // Pick a category from the row's combobox — the row leaves the backlog, so it leaves the card.
    pickCategory(triageCard.findElement(By.xpath(".//tr[contains(.,'Kebab Triage E2E')]")), "Triage Food E2E")

    textShouldDisappear(triageCard, "Kebab Triage E2E")
    categoryShouldBe(tx.id, categoryId)
  }

  it should "show categorized transactions too, keep a row that gets a category, and hide them with the switch" in {
    ensurePeriodExists()
    val categoryId = TransactionSeed.addCategory("Recent Shop E2E")
    TransactionSeed.addTransaction(
      "Bakery Recent E2E",
      -900,
      categoryId = Some(categoryId),
      categorySource = Some(ssbudget.shared.model.CategorySource.Manual),
    )
    val open       = TransactionSeed.addTransaction("Kiosk Recent E2E", -400)

    openDashboard()
    // Off: the newest of all categories, the categorized one too.
    rowShouldExist(triageCard, "Bakery Recent E2E")
    rowShouldExist(triageCard, "Kiosk Recent E2E")

    // A category does not take the row away while the switch is off.
    pickCategory(triageCard.findElement(By.xpath(".//tr[contains(.,'Kiosk Recent E2E')]")), "Recent Shop E2E")
    categoryShouldBe(open.id, categoryId)
    rowShouldExist(triageCard, "Kiosk Recent E2E")

    // On: only the backlog, so both rows go.
    TransactionSeed.addTransaction("Waiting Recent E2E", -300)
    driver.navigate().refresh()
    uncategorizedOnly(on = true, "Waiting Recent E2E")
    textShouldDisappear(triageCard, "Bakery Recent E2E")
    textShouldDisappear(triageCard, "Kiosk Recent E2E")
  }

  it should "seed a categorization rule from a row" in {
    ensurePeriodExists()
    val categoryId = TransactionSeed.addCategory("Triage Fuel E2E")
    val tx         = TransactionSeed.addTransaction("Orlen Triage E2E", -18000)

    openDashboard()
    uncategorizedOnly(on = true, "Orlen Triage E2E")
    click(triageCard.findElement(By.xpath(".//tr[contains(.,'Orlen Triage E2E')]")), "+ rule")

    // The modal opens seeded from the row; give it a category and save — the rule categorizes the transaction it came from.
    textShouldAppear(ruleModal, "New rule")
    pickCategory(ruleModal, "Triage Fuel E2E")
    click(ruleModal, "Save rule")

    categoryShouldBe(tx.id, categoryId)
    textShouldDisappear(pageBody, "Orlen Triage E2E")
  }

  it should "link out to the full transactions list" in {
    ensurePeriodExists()
    TransactionSeed.addTransaction("Linkout Triage E2E", -1200)

    openDashboard()
    textShouldAppear(triageCard, "Linkout Triage E2E")
    triageCard.findElement(By.xpath(".//a[contains(.,'all transactions')]")).click()
    waitForPage("Transactions")
  }

  it should "keep a row after a note" in {
    ensurePeriodExists()
    val tx = TransactionSeed.addTransaction("Notebook Triage E2E", -2200)

    openDashboard()
    val row   = triageCard.findElement(By.xpath(".//tr[contains(.,'Notebook Triage E2E')]"))
    row.findElement(By.xpath(".//a[contains(.,'note')]")).click()
    val input = triageCard.findElement(By.cssSelector("input[placeholder='Note…']"))
    input.sendKeys("for the trip")
    input.sendKeys(org.openqa.selenium.Keys.ENTER)

    textShouldAppear(triageCard, "for the trip")
    rowShouldExist(triageCard, "Notebook Triage E2E")
    eventually(TestServers.repos.bankTransactions.findById(tx.id).unsafeRunSync().flatMap(_.note) shouldBe Some("for the trip"))
  }

  it should "show more than six rows" in {
    ensurePeriodExists()
    (1 to 8).foreach(i => TransactionSeed.addTransaction(s"Many Triage E2E $i", -100L * i))

    openDashboard()
    (1 to 8).foreach(i => rowShouldExist(triageCard, s"Many Triage E2E $i"))
  }

  it should "link to the rest when there are more than fifty" in {
    ensurePeriodExists()
    val backlog = TestServers.repos.bankTransactions
      .query(
        ssbudget.backend.db.repository.TransactionFilter(category = Some(ssbudget.shared.api.CategoryFilter.Uncategorized)),
        "date",
        false,
        Some(0),
      )
      .unsafeRunSync()
      ._2
    (backlog + 1 to 51).foreach(i => TransactionSeed.addTransaction(s"Flood Triage E2E $i", -1000))

    openDashboard()
    uncategorizedOnly(on = true, "1 more on the Transactions page")
    // Fifty rows make a long page. Bootstrap scrolls smoothly, so the scroll that a click makes is not done when the click comes: scroll at once
    // to the link first.
    eventually {
      val link = triageCard.findElement(By.xpath(".//a[contains(.,'more on the Transactions page')]"))
      val _    = driver
        .asInstanceOf[org.openqa.selenium.JavascriptExecutor]
        .executeScript("arguments[0].scrollIntoView({block: 'center', behavior: 'instant'})", link)
      link.click()
    }
    waitForPage("Transactions")
    eventually(selectedOptionTexts(driver.findElement(By.id("tx-filters"))) should contain("Uncategorized"))
  }

  it should "stay when empty" in {
    ensurePeriodExists()
    val categoryId = TransactionSeed.addCategory("Triage Sweep E2E")
    val repos      = TestServers.repos
    val backlog    = repos.bankTransactions
      .query(
        ssbudget.backend.db.repository.TransactionFilter(category = Some(ssbudget.shared.api.CategoryFilter.Uncategorized)),
        "date",
        false,
        None,
      )
      .unsafeRunSync()
      ._1
    backlog.foreach(t => repos.bankTransactions.setCategory(t.id, Some(categoryId)).unsafeRunSync())

    openDashboard()
    uncategorizedOnly(on = true, "Nothing to categorize")
  }
}
