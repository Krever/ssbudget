package ssbudget.e2e

import io.github.bonigarcia.wdm.WebDriverManager
import org.openqa.selenium.chrome.{ChromeDriver, ChromeOptions}
import org.openqa.selenium.support.ui.{ExpectedConditions, WebDriverWait}
import org.openqa.selenium.{By, JavascriptExecutor, WebDriver, WebElement}
import org.scalatest.concurrent.Eventually
import org.scalatest.flatspec.AnyFlatSpec
import org.scalatest.matchers.should.Matchers
import org.scalatest.time.{Millis, Seconds, Span}
import org.scalatest.{BeforeAndAfterAll, BeforeAndAfterEach}

import java.time.Duration
import scala.jdk.CollectionConverters.*

/** One headless Chrome for the whole run.
  *
  * Launching a browser costs a second or two, which dwarfs most of these tests, so the driver is created once and every spec borrows it. Per-test
  * isolation comes from clearing browser state in `beforeEach` instead of from a fresh process. Specs needing different Chrome options (a download
  * directory, a virtual authenticator) still build their own driver and are responsible for quitting it.
  */
object SharedDriver {

  lazy val instance: WebDriver = {
    WebDriverManager.chromedriver().setup()
    val options = new ChromeOptions()
    // A window of a usual desktop size. The default headless window is about 750 by 400 pixels: a control low on a page is then out of view,
    // the page scrolls to it smoothly, and a click that comes before the scroll ends does not reach the control.
    options.addArguments("--headless", "--no-sandbox", "--disable-dev-shm-usage", "--window-size=1400,1000")
    val driver  = new ChromeDriver(options)
    driver.manage().timeouts().implicitlyWait(E2ESpec.implicitWait)
    Runtime.getRuntime.addShutdownHook(new Thread(() => driver.quit()))
    driver
  }
}

object E2ESpec {

  /** How long element lookups keep retrying. Also the ceiling for [[Eventually]] assertions. */
  val implicitWait: Duration = Duration.ofSeconds(10)
}

trait E2ESpec extends AnyFlatSpec with Matchers with BeforeAndAfterAll with BeforeAndAfterEach with Eventually {

  import scala.compiletime.uninitialized
  protected var driver: WebDriver = uninitialized

  /** Poll rather than sleep: assertions wrapped in `eventually` pass as soon as the UI catches up, so the common case costs one interval instead of a
    * fixed guess. Re-find elements INSIDE the block — a reference captured outside goes stale when the DOM updates and would never recover.
    */
  implicit override val patienceConfig: PatienceConfig =
    PatienceConfig(timeout = Span(E2ESpec.implicitWait.toSeconds, Seconds), interval = Span(100, Millis))

  // If E2E_BASE_URL is set, use it (external servers). Otherwise the first spec to run starts them.
  protected def baseUrl: String =
    sys.env.getOrElse("E2E_BASE_URL", TestServers.frontendUrl)

  override def beforeAll(): Unit = {
    // `startAll` is idempotent, so every spec can ask and only the first one pays: the backend, vite and the temp database are shared by the whole run
    // and torn down by TestServers' shutdown hook. There is deliberately no aggregate Suite — one would make sbt run every spec twice, once on its own
    // and once nested.
    if sys.env.get("E2E_BASE_URL").isEmpty then {
      TestServers.startAll()
      // Each spec starts on the database of a new installation (see `TestServers.resetDatabase`). The page is left too, so that the first test of
      // the spec loads the app again and shows nothing that the page still held of the spec before.
      TestServers.resetDatabase()
      SharedDriver.instance.get("about:blank")
    }
  }

  override def beforeEach(): Unit = {
    driver = SharedDriver.instance
    resetBrowserState()
  }

  override def afterEach(): Unit = () // the shared driver outlives the spec; a shutdown hook quits it

  /** Undo anything a previous test left in the browser. The database is reset once for each spec (in `beforeAll`), not for each test: the tests of
    * one spec build on each other. Persisted UI preferences would otherwise leak between tests.
    */
  private def resetBrowserState(): Unit = {
    // localStorage is per-origin, so we must be on the app before we can clear it. After the first test we already are.
    if !driver.getCurrentUrl.startsWith(baseUrl) then driver.get(baseUrl)
    driver.asInstanceOf[JavascriptExecutor].executeScript("window.localStorage.clear(); window.sessionStorage.clear();")
  }

  protected def waitFor: WebDriverWait = new WebDriverWait(driver, E2ESpec.implicitWait)

  protected def waitForPage(title: String): Unit =
    waitFor.until(ExpectedConditions.textToBePresentInElementLocated(By.tagName("h4"), title))

  protected def findCard(headerText: String): WebElement =
    driver.findElement(By.xpath(s"//span[text()='$headerText']/ancestor::div[contains(@class,'card')]"))

  /** The one card of the Accounts page: a ledger with a heading row for each account type. Found again on each call. */
  protected def accountsCard: WebElement = driver.findElement(By.cssSelector("[data-card='accounts']"))

  /** The heading row of an account type on the Accounts page ("spending", "holding", "savings", "investment"). Its "+ Add" opens the row for a new
    * account of that type.
    */
  protected def accountsGroup(group: String): WebElement = accountsCard.findElement(By.cssSelector(s"tr[data-group='$group']"))

  /** The open row for a new account on the Accounts page. */
  protected def accountAddRow: WebElement = accountsCard.findElement(By.cssSelector("tbody tr.table-primary"))

  /** Opens the row for a new account of a type ("spending", "holding", "savings", "investment"). A type with no account has no heading row, so the
    * row is opened from the spending group, which is always there, and the type is set in the row.
    */
  protected def openAccountAddRow(accountType: String): WebElement = {
    click(accountsGroup("spending"), "+ Add")
    accountAddRow.findElement(By.cssSelector(s"select[data-field='type'] option[value='$accountType']")).click()
    accountAddRow
  }

  protected def findCardByDiv(headerText: String): WebElement =
    driver.findElement(By.xpath(s"//div[text()='$headerText']/ancestor::div[contains(@class,'card')]"))

  protected def findCardByH5(headerText: String): WebElement =
    driver.findElement(By.xpath(s"//h5[text()='$headerText']/ancestor::div[contains(@class,'card')]"))

  /** The rows of a table, as they are at this moment. An empty table is a normal answer, so there is no implicit wait: a caller that expects rows to
    * arrive polls with `eventually`.
    */
  protected def rows(parent: WebElement): List[WebElement] =
    withoutImplicitWait(parent.findElements(By.cssSelector("tbody tr")).asScala.toList)

  /** The transaction table on the Transactions page. Scoped by a header only it has — the categories card's table shares its CSS classes and comes
    * first in the DOM.
    */
  protected def txTable: WebElement =
    driver.findElement(By.xpath("//table[.//th[text()='Description']]"))

  /** The Categories card on the Transactions page. One locator with four owners — its header text has already been renamed once, and four private
    * copies is four edits.
    */
  protected def categoriesCard: WebElement =
    findCard("Categories & monthly budgets")

  /** The open rule modal (create or edit). One locator with two owners — the Transactions page and the Dashboard's triage card both open it. */
  protected def ruleModal: WebElement =
    driver.findElement(By.cssSelector(".modal.show, .modal.d-block"))

  /** Choose a category in a [[CategoryCombobox]] anywhere under `scope`: type enough to filter, then click the suggestion. Works for every placement
    * of the combobox (transaction row, triage row, rule modal), which is why it matches the placeholder loosely.
    */
  protected def pickCategory(scope: WebElement, name: String): Unit = {
    scope.findElement(By.xpath(".//input[contains(@placeholder,'ategory')]")).sendKeys(name)
    click(scope, name)
  }

  /** Visible text of every selected `<option>` under `parent` — for asserting which filters a page landed on. */
  protected def selectedOptionTexts(parent: WebElement): List[String] =
    parent.findElements(By.cssSelector("option")).asScala.toList.filter(_.isSelected).map(_.getText)

  /** Sets a date field. Typed keys depend on the language of the browser, so the value is set and the events of a typed one are sent. */
  protected def setDate(field: WebElement, day: java.time.LocalDate): Unit = {
    val _ = driver
      .asInstanceOf[org.openqa.selenium.JavascriptExecutor]
      .executeScript(
        "arguments[0].value = arguments[1];" +
          "['input', 'change'].forEach(e => arguments[0].dispatchEvent(new Event(e, {bubbles: true})));",
        field,
        day.toString,
      )
  }

  /** Assert nothing under `parent` matches `locator`.
    *
    * Do NOT write this as a bare `findElements(...) shouldBe empty`: with an implicit wait set, Selenium keeps retrying until the timeout before
    * conceding that a set is empty, so every negative assertion would cost the full 10 seconds.
    */
  protected def assertAbsent(parent: WebElement, locator: By): Unit =
    withoutImplicitWait(parent.findElements(locator).asScala shouldBe empty)

  /** Runs `body` with no implicit wait. For a question whose usual answer is "none": with the implicit wait, `findElements` waits the full timeout
    * before it gives an empty list.
    */
  protected def withoutImplicitWait[A](body: => A): A = {
    driver.manage().timeouts().implicitlyWait(Duration.ZERO)
    try body
    finally driver.manage().timeouts().implicitlyWait(E2ESpec.implicitWait)
  }

  // ---- Polling assertions ----
  // The UI updates asynchronously after an action, so these READ BY POLLING. `parent` is by-name on purpose: a Laminar re-render replaces the rows it
  // returns, so anything captured before the action would go stale mid-assertion. Never assert on a snapshot taken before a click.

  protected def textShouldAppear(parent: => WebElement, text: String): Unit =
    eventually(parent.getText should include(text))

  protected def textShouldDisappear(parent: => WebElement, text: String): Unit =
    eventually(parent.getText should not include text)

  protected def rowShouldExist(parent: => WebElement, text: String): Unit =
    eventually(rows(parent).exists(_.getText.contains(text)) shouldBe true)

  protected def rowShouldNotExist(parent: => WebElement, text: String): Unit =
    eventually(rows(parent).exists(_.getText.contains(text)) shouldBe false)

  protected def click(parent: WebElement, buttonText: String): Unit = {
    // Use . instead of text() to match text in child elements (like spans)
    parent.findElement(By.xpath(s".//button[contains(.,'$buttonText')]")).click()
  }

  protected def clickIfExists(parent: WebElement, buttonText: String): Boolean = {
    // Use . instead of text() to match text in child elements (like spans)
    // Without the implicit wait: "no such button" is a normal answer here, and with the wait it would take the full timeout.
    val buttons = withoutImplicitWait(parent.findElements(By.xpath(s".//button[contains(.,'$buttonText')]")).asScala)
    if buttons.nonEmpty then {
      buttons.head.click()
      true
    } else false
  }

  // ============ Setup Helpers ============

  /** Open the Dashboard — the app's single working surface, home to the summary, accounts and category budgets. */
  protected def openDashboard(): Unit = {
    driver.get(baseUrl)
    waitForPage("Dashboard")
  }

  /** Open the Transactions page — the categories card, the rules card and the transaction table. */
  protected def openTransactions(): Unit = {
    driver.get(s"$baseUrl/transactions")
    waitForPage("Transactions")
  }

  /** Ensure there's a current period, starting one if needed */
  protected def ensurePeriodExists(): Unit = {
    driver.get(s"$baseUrl/periods")
    waitForPage("Periods")

    val currentPeriodCard = findCardByDiv("Current Period")
    // Check if "No active period" message is shown - only then click button
    val cardText          = currentPeriodCard.getText
    if cardText.contains("No active period") then {
      click(currentPeriodCard, "Start New Period")
      eventually(findCardByDiv("Current Period").getText should not include "No active period")
      // Refresh to see updated state
      driver.get(s"$baseUrl/periods")
      waitForPage("Periods")
    }
    // Otherwise period already exists, nothing to do
  }

  /** Add a bank account and return to the specified page */
  protected def addBankAccount(name: String, currency: String = "PLN"): Unit = {
    driver.get(s"$baseUrl/accounts")
    waitForPage("Accounts")

    click(accountsGroup("spending"), "+ Add")

    val addRow = accountAddRow
    addRow.findElement(By.cssSelector("input[type='text']")).sendKeys(name)
    // Select currency if not PLN
    if currency != "PLN" then {
      val select = addRow.findElement(By.cssSelector("select"))
      select.findElement(By.xpath(s".//option[text()='$currency']")).click()
    }
    click(addRow, "Add")
    eventually(accountsCard.getText should include(name))
  }

  /** Add a savings account */
  protected def addSavingsAccount(name: String): Unit = {
    driver.get(s"$baseUrl/accounts")
    waitForPage("Accounts")

    val addRow = openAccountAddRow("savings")
    addRow.findElement(By.cssSelector("input[type='text']")).sendKeys(name)
    click(addRow, "Add")
    eventually(accountsCard.getText should include(name))
  }

  /** One entry of the Dashboard's Plan, found by name: the block holding its bar, state line and buttons. Re-found on each call, because Laminar
    * replaces the block on every update and a captured reference would go stale.
    */
  protected def planEntry(name: String): WebElement =
    driver.findElement(By.xpath(s"//span[contains(@class,'fw-semibold') and contains(.,'$name')]/ancestor::div[contains(@class,'mb-3')][1]"))

  /** The name line of a Plan entry. It is also the drill-down toggle. */
  protected def planEntryName(name: String): WebElement =
    driver.findElement(By.xpath(s"//span[contains(@class,'fw-semibold') and contains(.,'$name')]"))

  /** Turn off the Plan's "Hide done" switch, which otherwise hides the budgets with nothing left. Idempotent. */
  protected def showDonePlanEntries(): Unit = {
    val toggle = driver.findElement(By.id("hideDone"))
    if toggle.isSelected then {
      toggle.click()
      eventually(driver.findElement(By.id("hideDone")).isSelected shouldBe false)
    }
  }
}
