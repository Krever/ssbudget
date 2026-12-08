package ssbudget.e2e

import cats.effect.unsafe.implicits.global
import org.openqa.selenium.interactions.Actions
import org.openqa.selenium.{By, Keys, WebElement}

/** Tags in the app: the Tags card, the tags cell of a row (on the Transactions page and in the Dashboard inbox), and the tag filter. The tests build
  * on each other: they share one database.
  */
class TagsSpec extends E2ESpec {

  private def tagsCard: WebElement = driver.findElement(By.cssSelector("[data-card='tags']"))

  private def triageCard: WebElement = findCard("Recent transactions")

  private def txRow(scope: WebElement, text: String): WebElement =
    scope.findElement(By.xpath(s".//tbody/tr[contains(.,'$text')]"))

  private def tagRow(name: String): WebElement =
    tagsCard.findElement(By.xpath(s".//tbody/tr[.//span[contains(@class,'tag-chip') and contains(.,'$name')]]"))

  /** "+ tag" shows when the pointer is over the row: move there first, as a person does. */
  private def openPicker(row: WebElement): WebElement = {
    new Actions(driver).moveToElement(row).perform()
    row.findElement(By.xpath(".//button[contains(.,'+ tag')]")).click()
    row.findElement(By.cssSelector("input[placeholder='Tag…']"))
  }

  "The Tags card" should "make a tag, and a row can get it" in {
    TransactionSeed.addTransaction("TAGS LODZ HOTEL", -45000)
    openTransactions()

    val nameInput = tagsCard.findElement(By.cssSelector("input[placeholder='New tag name']"))
    nameInput.sendKeys("Łódź E2E")
    click(tagsCard, "+ Add")
    textShouldAppear(tagsCard, "Łódź E2E")

    openPicker(txRow(txTable, "TAGS LODZ HOTEL"))
    click(txRow(txTable, "TAGS LODZ HOTEL"), "Łódź E2E")

    eventually(txRow(txTable, "TAGS LODZ HOTEL").findElements(By.cssSelector(".tag-chip")).size shouldBe 1)
    textShouldAppear(tagRow("Łódź E2E"), "450.00")
  }

  it should "filter the table to the tag that is clicked" in {
    TransactionSeed.addTransaction("TAGS OTHER SHOP", -1500)
    openTransactions()
    rowShouldExist(txTable, "TAGS OTHER SHOP")

    tagRow("Łódź E2E").findElement(By.cssSelector(".tag-chip")).click()

    rowShouldNotExist(txTable, "TAGS OTHER SHOP")
    rowShouldExist(txTable, "TAGS LODZ HOTEL")
    eventually(driver.getCurrentUrl should include("tag="))
  }

  it should "make a new tag from the list of a row" in {
    openTransactions()

    val search = openPicker(txRow(txTable, "TAGS OTHER SHOP"))
    search.sendKeys("Christmas E2E")
    click(txRow(txTable, "TAGS OTHER SHOP"), "+ New tag")

    eventually(txRow(txTable, "TAGS OTHER SHOP").getText should include("Christmas E2E"))
    textShouldAppear(tagsCard, "Christmas E2E")
  }

  "The Dashboard inbox" should "put a tag on a row, and keep the row" in {
    ensurePeriodExists()
    TransactionSeed.addTransaction("TAGS INBOX ROW", -2500)
    openDashboard()

    openPicker(txRow(triageCard, "TAGS INBOX ROW"))
    click(txRow(triageCard, "TAGS INBOX ROW"), "Łódź E2E")

    eventually(txRow(triageCard, "TAGS INBOX ROW").getText should include("Łódź E2E"))
    rowShouldExist(triageCard, "TAGS INBOX ROW")
  }

  "A tag" should "come off a row with ×, take a new name, and go when deleted" in {
    openTransactions()

    // × on the chip of one row.
    txRow(txTable, "TAGS LODZ HOTEL").findElement(By.cssSelector(".tag-chip button")).click()
    eventually(txRow(txTable, "TAGS LODZ HOTEL").findElements(By.cssSelector(".tag-chip")).size shouldBe 0)

    // A rename in the strip of the card, seen on the chips of the table.
    tagRow("Łódź E2E").findElement(By.cssSelector(".tag-chip")).click()
    val name = tagsCard.findElement(By.cssSelector("input[aria-label='Tag name']"))
    // Select the old name, as a double click would; the select-all keys differ between systems.
    val _    = driver.asInstanceOf[org.openqa.selenium.JavascriptExecutor].executeScript("arguments[0].select()", name)
    name.sendKeys("Łódź 2026 E2E")
    name.sendKeys(Keys.ENTER)
    eventually(tagRow("Łódź 2026 E2E").findElement(By.cssSelector(".tag-chip")).getText shouldBe "Łódź 2026 E2E")
    textShouldAppear(txTable, "Łódź 2026 E2E")

    // A delete asks in the page, not in a browser dialog.
    click(tagsCard, "Delete tag")
    click(tagsCard, "Delete")
    textShouldDisappear(tagsCard, "Łódź 2026 E2E")
  }

  it should "show the new split when a tagged row gets a category" in {
    val _   = TransactionSeed.addCategory("Tags Split Food E2E")
    val tx  = TransactionSeed.addTransaction("TAGS SPLIT ROW", -3300)
    val tag = ssbudget.shared.model.Tag(ssbudget.shared.model.TagId("split-e2e"), "Split E2E", java.time.Instant.now())
    TestServers.repos.tags.create(tag).unsafeRunSync()
    TestServers.repos.tags.link(tag.id, List(tx.id), java.time.Instant.now()).unsafeRunSync()
    openTransactions()
    textShouldAppear(tagRow("Split E2E"), "Uncategorized")

    pickCategory(txRow(txTable, "TAGS SPLIT ROW"), "Tags Split Food E2E")

    textShouldAppear(tagRow("Split E2E"), "Tags Split Food E2E")
  }
}
