package ssbudget.e2e

import org.openqa.selenium.{By, JavascriptExecutor, WebElement}

import java.time.{LocalDate, ZoneOffset}
import scala.jdk.CollectionConverters.*

class PeriodsPageSpec extends E2ESpec {

  private def openPeriods(): Unit = {
    driver.get(s"$baseUrl/periods")
    waitForPage("Periods")
  }

  /** The history rows, once the retrospective has actually loaded. It's fetched per visit, so a count taken too early would see the placeholder row
    * and every comparison against it would be off by one.
    */
  private def loadedHistoryRows(): List[WebElement] = {
    eventually(findCardByDiv("Period History").getText should not include "Loading period history")
    rows(findCardByDiv("Period History"))
  }

  "Periods page" should "load and show period cards" in {
    openPeriods()

    val cardTexts = driver.findElements(By.cssSelector(".card")).asScala.map(_.getText).toList
    cardTexts.exists(_.contains("Current Period")) shouldBe true
    cardTexts.exists(_.contains("Period History")) shouldBe true
  }

  it should "start new period when none exists" in {
    openPeriods()

    val card = findCardByDiv("Current Period")

    // If no period, start one
    if card.getText.contains("No active period") then {
      click(card, "Start New Period")
      eventually(findCardByDiv("Current Period").getText should not include "No active period")
    }

    // Now should have an active period with progress bar
    val progressBar = card.findElement(By.cssSelector(".progress-bar"))
    progressBar.getDomAttribute("style") should include("width:")
  }

  it should "let the expected end be corrected, and count the days left from it" in {
    ensurePeriodExists()
    openPeriods()

    val newEnd = LocalDate.now(ZoneOffset.UTC).plusDays(5)
    setExpectedEnd(newEnd.toString)

    // Days left follows the date that was typed, not any payday inferred from the calendar.
    eventually(statValue("Days left") shouldBe "5")

    // And it survives a reload, so the correction is stored on the period rather than held in the page.
    openPeriods()
    eventually(expectedEndInput().getDomProperty("value") shouldBe newEnd.toString)
  }

  it should "show progress bar for current period" in {
    ensurePeriodExists()
    openPeriods()

    val card        = findCardByDiv("Current Period")
    val progressBar = card.findElement(By.cssSelector(".progress-bar"))
    progressBar.getDomAttribute("style") should include("width:")
  }

  it should "show at least one period in history when period exists" in {
    ensurePeriodExists()
    openPeriods()

    loadedHistoryRows().size should be >= 1

    val card = findCardByDiv("Period History")
    card.findElements(By.cssSelector("[data-period='open']")).size() shouldBe 1
  }

  it should "report what happened in each period" in {
    ensurePeriodExists()
    openPeriods()

    // The retrospective's columns: bank cash flow, savings movement, closing balance.
    val card = findCardByDiv("Period History")
    List("In", "Out", "Net", "Saved", "Market", "End balance").foreach(header => card.getText should include(header))
  }

  it should "expand a period row into its spend breakdown" in {
    ensurePeriodExists()
    openPeriods()

    val row = loadedHistoryRows().head
    row.getText should include("▸")
    row.click()

    eventually {
      val card = findCardByDiv("Period History")
      card.getText should include("▾")
      card.getText should include("WHERE THE MONEY WENT") // text-uppercase, and getText reports what's rendered
    }
  }

  it should "keep a note on the open period, and show it in the history after the period is closed" in {
    ensurePeriodExists()
    openPeriods()

    writeNote(findCardByDiv("Current Period"), "Wedding in Lublin")
    eventually(noteIn(findCardByDiv("Current Period")).getText should include("Wedding in Lublin"))
    eventually(findCardByDiv("Period History").findElement(By.cssSelector("[data-note-line]")).getText shouldBe "Wedding in Lublin")

    // Stored, and it stays with the period that it was written for.
    openPeriods()
    eventually(noteIn(findCardByDiv("Current Period")).getText should include("Wedding in Lublin"))
    click(findCardByDiv("Current Period"), "End Period & Start New")
    eventually(noteIn(findCardByDiv("Current Period")).getText should include("＋ note"))
    eventually(loadedHistoryRows().size should be >= 2)

    // The closed period: its row has the note, and the expanded row edits it.
    val closedRow = "tbody tr.clickable:not(.table-active)"
    eventually(driver.findElement(By.cssSelector(s"$closedRow [data-note-line]")).getText shouldBe "Wedding in Lublin")
    driver.findElement(By.cssSelector(closedRow)).click()
    eventually(noteIn(findCardByDiv("Period History")).getText should include("Wedding in Lublin"))
    writeNote(findCardByDiv("Period History"), " and a new boiler")
    eventually(driver.findElement(By.cssSelector(s"$closedRow [data-note-line]")).getText shouldBe "Wedding in Lublin and a new boiler")
  }

  it should "close current period and start new one" in {
    ensurePeriodExists()
    openPeriods()

    val initialCount = loadedHistoryRows().size
    val currentCard  = findCardByDiv("Current Period")

    click(currentCard, "End Period & Start New")

    eventually {
      val history = findCardByDiv("Period History")
      history.getText should not include "Loading period history"
      rows(history).size shouldBe (initialCount + 1)
      history.findElements(By.cssSelector("[data-period='open']")).size() shouldBe 1
    }
  }

  private def noteIn(card: WebElement): WebElement = card.findElement(By.cssSelector("[data-period-note]"))

  /** Opens the note of the card, types at the end of it, and saves with Enter. */
  private def writeNote(card: WebElement, text: String): Unit = {
    noteIn(card).findElement(By.cssSelector("a, .note-text")).click()
    noteIn(card).findElement(By.tagName("textarea")).sendKeys(text, org.openqa.selenium.Keys.ENTER)
  }

  private def expectedEndInput(): WebElement =
    findCardByDiv("Current Period").findElement(By.cssSelector("input[type='date']"))

  /** Date inputs are typed segment-by-segment in a locale-dependent order, so `sendKeys` is unreliable. Set the value and fire the event Laminar
    * actually listens for.
    */
  private def setExpectedEnd(isoDate: String): Unit =
    driver
      .asInstanceOf[JavascriptExecutor]
      .executeScript(
        "arguments[0].value = arguments[1]; arguments[0].dispatchEvent(new Event('change', { bubbles: true }));",
        expectedEndInput(),
        isoDate,
      )

  private def statValue(label: String): String =
    findCardByDiv("Current Period").findElement(By.xpath(s".//div[text()='$label']/following-sibling::div")).getText
}
