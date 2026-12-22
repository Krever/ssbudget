package ssbudget.e2e

import org.openqa.selenium.support.ui.Select
import org.openqa.selenium.{By, WebElement}

import ssbudget.e2e.TransactionSeed.daysAgo

import java.time.{LocalDate, ZoneOffset}
import scala.jdk.CollectionConverters.*

/** The Subscriptions page: a charge becomes a subscription, and each edit (change, cancel, delete) is made in place. */
class SubscriptionsSpec extends E2ESpec {

  private def card(name: String): WebElement = driver.findElement(By.cssSelector(s"[data-card='$name']"))
  private def list                           = card("subscriptions")
  private def charges                        = card("unlisted-charges")
  private def row(name: String)              = list.findElement(By.cssSelector(s"[data-subscription='$name']"))
  private def form                           = list.findElement(By.cssSelector("[data-subscription-form]"))

  private def fill(key: String, text: String): Unit = {
    val field = form.findElement(By.cssSelector(s"[data-field='$key']"))
    field.clear()
    field.sendKeys(text)
  }

  private def setDate(field: WebElement, day: LocalDate): Unit = {
    val _ = driver
      .asInstanceOf[org.openqa.selenium.JavascriptExecutor]
      .executeScript(
        "arguments[0].value = arguments[1]; arguments[0].dispatchEvent(new Event('input', {bubbles: true}));",
        field,
        day.toString,
      )
  }

  private def today = LocalDate.now(ZoneOffset.UTC)

  private def addTo(charge: String, choice: String): Unit =
    new Select(charges.findElement(By.cssSelector(s"[data-charge='$charge'] select"))).selectByVisibleText(choice)

  private def noCharge(charge: String): Unit =
    eventually(assertAbsent(charges, By.cssSelector(s"[data-charge='$charge']")))

  "Regular payments" should "become subscriptions; a new bank text goes to the same one" in {
    ensurePeriodExists()
    // Two subscriptions with one bank text, and one service whose text and price changed.
    List(65, 35, 5).foreach(n => TransactionSeed.addTransaction("E2E.COM/BILL", -3899, daysAgo(n)))
    List(80, 50, 20).foreach(n => TransactionSeed.addTransaction("E2E.COM/BILL", -9900, daysAgo(n)))
    List(140, 110, 80).foreach(n => TransactionSeed.addTransaction("OLDSTREAM", -2000, daysAgo(n)))
    List(49, 19).foreach(n => TransactionSeed.addTransaction("NEWCO", -2500, daysAgo(n)))

    driver.get(s"$baseUrl/subscriptions")
    waitForPage("Subscriptions")
    textShouldAppear(list, "No subscriptions yet")
    textShouldAppear(charges.findElement(By.cssSelector("[data-charge='E2E.COM/BILL 38.99']")), "monthly")

    addTo("E2E.COM/BILL 38.99", "New subscription")
    form.findElement(By.cssSelector("[data-field='filter-amount']")).getAttribute("value") shouldBe "38.99"
    fill("name", "E2E Cloud")
    click(form, "Save")
    textShouldAppear(row("E2E Cloud"), "38.99")
    textShouldAppear(list, "/ month")
    noCharge("E2E.COM/BILL 38.99")
    charges.findElement(By.cssSelector("[data-charge='E2E.COM/BILL 99.00']")).isDisplayed shouldBe true

    charges.findElement(By.cssSelector("[data-toggle='stopped']")).click()
    addTo("OLDSTREAM 20.00", "New subscription")
    fill("name", "E2E Stream")
    click(form, "Save")
    textShouldAppear(row("E2E Stream"), "not seen")
    addTo("NEWCO 25.00", "To E2E Stream")
    noCharge("NEWCO 25.00")
    textShouldAppear(row("E2E Stream"), "25.00")
    textShouldDisappear(row("E2E Stream"), "not seen")
    row("E2E Stream").click()
    def payments = list.findElement(By.cssSelector("[data-subscription-payments='E2E Stream']"))
    textShouldAppear(payments, "OLDSTREAM or NEWCO")
    // The bank entries themselves, as under an entry of the plan.
    eventually { val _ = payments.findElements(By.cssSelector(".text-truncate")).size shouldBe 5 }
  }

  private def names: List[String] =
    list.findElements(By.cssSelector("[data-subscription]")).asScala.toList.map(_.getAttribute("data-subscription"))

  "The table" should "start with the largest cost of a month and sort by a click on a head" in {
    names shouldBe List("E2E Cloud", "E2E Stream")
    list.findElement(By.cssSelector("[data-sort='PerMonth']")).click()
    eventually { val _ = names shouldBe List("E2E Stream", "E2E Cloud") }
    list.findElement(By.cssSelector("[data-sort='Name']")).click()
    eventually { val _ = names shouldBe List("E2E Cloud", "E2E Stream") }
  }

  "A payment" should "lead to its subscription, and a subscription to its payments" in {
    list.findElement(By.cssSelector("[data-subscription-payments='E2E Stream']")).findElement(By.partialLinkText("open in Transactions")).click()
    waitForPage("Transactions")
    eventually {
      val marks = driver.findElements(By.cssSelector("a[data-subscription]")).asScala.toList.map(_.getAttribute("data-subscription"))
      val _     = marks shouldBe List.fill(5)("E2E Stream")
    }
    driver.getCurrentUrl should include("subscription=")
    // The filter has no control of its own: a chip names it and takes it off.
    textShouldAppear(driver.findElement(By.cssSelector("[data-subscription-filter]")), "E2E Stream")
    driver.findElement(By.cssSelector("[data-subscription-filter] button")).click()
    eventually { val _ = driver.findElement(By.tagName("body")).getText should include("E2E.COM/BILL") }
    withoutImplicitWait(driver.findElements(By.cssSelector("[data-subscription-filter]")).size) shouldBe 0
    driver.getCurrentUrl should not include "subscription="
    driver.findElement(By.cssSelector("a[data-subscription='E2E Stream']")).click()
    waitForPage("Subscriptions")
    textShouldAppear(list.findElement(By.cssSelector("[data-subscription-payments='E2E Stream']")), "NEWCO")
  }

  "A charge that is no subscription" should "be hidden and shown again" in {
    val charge = "E2E.COM/BILL 99.00"
    click(charges.findElement(By.cssSelector(s"[data-charge='$charge']")), "Hide")
    noCharge(charge)
    charges.findElement(By.cssSelector("[data-toggle='hidden']")).click()
    click(charges.findElement(By.cssSelector("[data-hidden-charge]")), "Show again")
    charges.findElement(By.cssSelector(s"[data-charge='$charge']")).isDisplayed shouldBe true
  }

  "The form" should "keep the typed text, refuse a wrong amount, and add and remove filters" in {
    click(list, "+ Add")
    fill("name", "Typed before")
    // The table is drawn again when a row folds; the typed text stays.
    row("E2E Stream").click()
    eventually(assertAbsent(list, By.cssSelector("[data-subscription-payments]")))
    form.findElement(By.cssSelector("[data-field='name']")).getAttribute("value") shouldBe "Typed before"
    click(form, "Cancel")

    click(row("E2E Cloud"), "Edit")
    fill("note", "for the family")
    click(form, "+ filter")
    val added = form.findElements(By.cssSelector("[data-filter='row']")).get(1)
    added.findElement(By.cssSelector("[data-field='filter-text']")).sendKeys("OTHER TEXT")
    added.findElement(By.cssSelector("[data-field='filter-amount']")).sendKeys("x")
    click(form, "Save")
    textShouldAppear(form, "is not an amount")
    added.findElement(By.cssSelector("button")).click()
    click(form, "Save")
    textShouldAppear(row("E2E Cloud"), "for the family")
  }

  "The page" should "have one open form at a time" in {
    click(row("E2E Cloud"), "Ended")
    list.findElement(By.cssSelector("[data-subscription-end='E2E Cloud']")).isDisplayed shouldBe true
    click(row("E2E Stream"), "Edit")
    form.isDisplayed shouldBe true
    assertAbsent(list, By.cssSelector("[data-subscription-end]"))
    click(form, "Cancel")
  }

  "Ended" should "be recorded with its day on any row, and a later charge be flagged on the page, in the strip and on the transaction" in {
    click(row("E2E Cloud"), "Ended")
    val ask = list.findElement(By.cssSelector("[data-subscription-end='E2E Cloud']"))
    setDate(ask.findElement(By.cssSelector("[data-field='end-day']")), today.minusDays(1))
    click(ask, "Save")
    // The last payment was before the end: nothing to flag, and it goes to the folded ones.
    textShouldAppear(list, "1 ended")
    assertAbsent(driver.findElement(By.tagName("body")), By.cssSelector("[data-notice='charged-after-end']"))

    // An ended one can be made active again, and ended again.
    list.findElement(By.cssSelector("[data-toggle='ended']")).click()
    click(row("E2E Cloud"), "Active again")
    eventually(assertAbsent(list, By.cssSelector("[data-toggle='ended']")))
    click(row("E2E Cloud"), "Ended")
    click(list.findElement(By.cssSelector("[data-subscription-end='E2E Cloud']")), "Save")
    textShouldAppear(list, "1 ended")

    click(row("E2E Cloud"), "Edit")
    setDate(form.findElement(By.cssSelector("[data-field='ended-on']")), today.minusDays(15))
    click(form, "Save")
    textShouldAppear(row("E2E Cloud"), "charged after end")
    textShouldAppear(driver.findElement(By.cssSelector("[data-notice='charged-after-end']")), "E2E Cloud ended on")

    openTransactions()
    textShouldAppear(driver.findElement(By.cssSelector("a.text-bg-danger[data-subscription='E2E Cloud']")), "E2E Cloud ended")
    withoutImplicitWait(driver.findElements(By.cssSelector("a.text-bg-danger[data-subscription]")).size) shouldBe 1

    driver.get(s"$baseUrl/subscriptions")
    waitForPage("Subscriptions")
    click(row("E2E Cloud"), "Active again")
    textShouldDisappear(row("E2E Cloud"), "charged after end")
    eventually { val _ = withoutImplicitWait(driver.findElements(By.cssSelector("[data-notice='charged-after-end']")).size) shouldBe 0 }

    click(row("E2E Cloud"), "Edit")
    click(form, "Delete")
    click(form, "Sure?")
    charges.findElement(By.cssSelector("[data-charge='E2E.COM/BILL 38.99']")).isDisplayed shouldBe true
  }
}
