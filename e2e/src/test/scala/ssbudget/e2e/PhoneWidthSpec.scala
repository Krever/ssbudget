package ssbudget.e2e

import cats.effect.unsafe.implicits.global
import org.openqa.selenium.chrome.ChromeDriver
import ssbudget.shared.model.{
  Account,
  AccountId,
  AccountRole,
  BalanceSource,
  Currency,
  Loan,
  LoanId,
  LoanRate,
  LoanStatement,
  PaymentFilter,
  PaymentFilters,
  Subscription,
  SubscriptionCadence,
  SubscriptionId,
  SubscriptionSettings,
  Tag,
  TagId,
}

import java.time.{Instant, LocalDate, ZoneOffset}
import scala.jdk.CollectionConverters.*

/** No page scrolls sideways at the width of a phone (390 px, an iPhone of 2024). A table that is too wide hides its secondary columns there, or
  * scrolls inside its card; the page itself never does.
  */
class PhoneWidthSpec extends E2ESpec {

  private def cdp(command: String, params: Map[String, Any]): Unit = {
    val _ = driver.asInstanceOf[ChromeDriver].executeCdpCommand(command, params.map { case (k, v) => k -> v.asInstanceOf[AnyRef] }.asJava)
  }

  // The driver is shared by all specs: give it back at its usual size. (It is set for each test, so it can be null here.)
  override def afterAll(): Unit = {
    if driver != null then cdp("Emulation.clearDeviceMetricsOverride", Map.empty)
    super.afterAll()
  }

  private def overflow: (Long, Long) = {
    val js = driver.asInstanceOf[org.openqa.selenium.JavascriptExecutor]
    val sw = js.executeScript("return document.documentElement.scrollWidth").asInstanceOf[Long]
    val cw = js.executeScript("return document.documentElement.clientWidth").asInstanceOf[Long]
    (sw, cw)
  }

  private def seed(): Unit = {
    ensurePeriodExists()
    addBankAccount("Phone Width Main Account")
    val categoryId = TransactionSeed.addCategory("Phone Width Groceries")
    TransactionSeed.addTransaction("JMP S.A. BIEDRONKA 4629 WARSZAWA UL. DLUGA 12", -14230, categoryId = Some(categoryId))
    TransactionSeed.addTransaction("UNCATEGORIZED SHOP WITH A RATHER LONG NAME", -2500)
    // A regular charge with no subscription, and a subscription that needs a look (its row has a mark and both buttons).
    List(65, 35, 5).foreach { n =>
      val day = TransactionSeed.daysAgo(n)
      TransactionSeed.addTransaction("PAYPAL *A REGULAR CHARGE WITH A LONG NAME", -4999, bookedAt = day, categoryId = Some(categoryId))
    }
    TransactionSeed.addTransaction("STREAMING SERVICE", -123456, bookedAt = TransactionSeed.daysAgo(60), categoryId = Some(categoryId))
    TestServers.repos.subscriptions
      .create(
        Subscription(
          SubscriptionId("phone-sub"),
          SubscriptionSettings(
            "Streaming for the whole family",
            PaymentFilters.of(List(PaymentFilter("STREAMING SERVICE", None))).toOption.get,
            SubscriptionCadence.Monthly,
            Some("Paid from the shared card"),
            None,
          ),
          Instant.now(),
        ),
      )
      .unsafeRunSync()
    TransactionSeed.addRate(Currency.EUR, LocalDate.now(ZoneOffset.UTC).minusDays(10), 44679)
    val eur        = TransactionSeed.addTransaction("EC1 LODZ MIASTO KULTURY", -3843, currency = Currency.EUR)
    val tag        = Tag(TagId("phone-tag"), "Łódź weekend", Instant.now())
    TestServers.repos.tags.create(tag).unsafeRunSync()
    TestServers.repos.tags.link(tag.id, List(eur.id), Instant.now()).unsafeRunSync()
    seedWideLedgers()
  }

  /** The widest rows of the Dashboard's ledgers: a foreign savings account with a change, an estimated investment and a loan, each with its small
    * line under the amount.
    */
  private def seedWideLedgers(): Unit = {
    val repos      = TestServers.repos
    val statement  = TransactionSeed.daysAgo(40)
    val savings    =
      Account(AccountId("phone-savings"), "Oszczednosciowe EUR", Currency.EUR, AccountRole.Savings, 150000L, BalanceSource.Manual, Some(statement))
    val investment =
      Account(AccountId("phone-ike"), "IKZE (Emerytura 2045)", Currency.PLN, AccountRole.Investment, 785117L, BalanceSource.Manual, Some(statement))
    val loan       = Loan(LoanId("phone-loan"), "Mortgage (mBank)", Currency.PLN, "PHONELOAN1", Instant.now(), None, amountCents = Some(80000000L))
    val day        = LocalDate.now(ZoneOffset.UTC).minusDays(40)
    val seeded     = for {
      _ <- repos.accounts.createWithOpeningBalance(savings, statement)
      _ <- repos.accounts.setBalance(savings.id, 210000L, BalanceSource.Manual, Instant.now())
      _ <- repos.accounts.createWithOpeningBalance(investment, statement)
      _ <- repos.accounts.setEstimated(investment.id, true)
      _ <- repos.loans.create(loan, LoanRate(day, 600), LoanStatement(day, 72336113L, None, None), Instant.now())
    } yield ()
    seeded.unsafeRunSync()
    val _          = TransactionSeed.addTransaction("BANK PHONELOAN1 RATA", -400000, bookedAt = TransactionSeed.daysAgo(10))
  }

  /** The width of the page and of its view, once the page shows `marker` (a text that the seed is sure to put there, so the rows that can be too wide
    * are drawn); and the elements that end beyond the view, to say what is too wide.
    */
  private def measure(path: String, title: String, marker: String): Option[String] = {
    driver.get(s"$baseUrl$path")
    waitForPage(title)
    textShouldAppear(driver.findElement(org.openqa.selenium.By.tagName("body")), marker)
    val (scrollWidth, clientWidth) = overflow
    Option.when(scrollWidth != clientWidth) {
      val culprits = driver
        .asInstanceOf[org.openqa.selenium.JavascriptExecutor]
        .executeScript(
          """const w = document.documentElement.clientWidth;
            |return Array.from(document.querySelectorAll('body *'))
            |  .filter(e => e.getBoundingClientRect().right > w + 1 && e.children.length > 0)
            |  .slice(-6).map(e => e.tagName + '.' + e.className + ' ' + Math.round(e.getBoundingClientRect().right)).join(' | ')""".stripMargin,
        )
      s"$path: $scrollWidth > $clientWidth ($culprits)"
    }
  }

  "Every page" should "fit the width of a phone" in {
    cdp("Emulation.setDeviceMetricsOverride", Map("width" -> 390, "height" -> 844, "deviceScaleFactor" -> 1, "mobile" -> false))
    seed()
    val pages = List(
      ("/", "Dashboard", "UNCATEGORIZED SHOP WITH A RATHER LONG NAME"),
      ("/transactions", "Transactions", "EC1 LODZ MIASTO KULTURY"),
      ("/periods", "Periods", "open"),
      ("/accounts", "Accounts", "Phone Width Main Account"),
      // No bank row can be seeded here (the seed's connection is made once per run, and each spec starts on a new database).
      ("/banking", "Bank Connections", "Sync all banks"),
      ("/subscriptions", "Subscriptions", "PAYPAL *A REGULAR CHARGE WITH A LONG NAME"),
      ("/settings", "Settings", "MCP access"),
    )
    pages.flatMap { case (path, title, marker) => measure(path, title, marker) } shouldBe Nil
  }

  "The ledgers of the Dashboard" should "fit their cards at the width of a small phone (360 px), with no scroll inside the card" in {
    cdp("Emulation.setDeviceMetricsOverride", Map("width" -> 360, "height" -> 844, "deviceScaleFactor" -> 1, "mobile" -> false))
    openDashboard()
    // The words that a phone leaves out keep the header of the card on one line.
    val header = findCard("Accounts").findElement(org.openqa.selenium.By.cssSelector(".card-header"))
    header.getText should not include "Balances"
    header.getSize.height should be < 45
    List("Accounts" -> "IKZE (Emerytura 2045)", "Loans" -> "Mortgage (mBank)").foreach { case (title, marker) =>
      val card  = findCard(title)
      textShouldAppear(card, marker)
      textShouldAppear(card, "est. · statement")
      val table = card.findElement(org.openqa.selenium.By.cssSelector(".accounts-ledger"))
      withClue(s"$title: ")(table.getSize.width should be <= card.getSize.width)
    }
  }

  /** True when the centre of `el` is on screen and nothing covers it: a list cut off by a box that scrolls fails here. */
  private def reachable(el: org.openqa.selenium.WebElement): Boolean =
    driver
      .asInstanceOf[org.openqa.selenium.JavascriptExecutor]
      .executeScript(
        """const r = arguments[0].getBoundingClientRect();
          |const hit = document.elementFromPoint(r.left + r.width / 2, r.top + r.height / 2);
          |return hit !== null && (hit === arguments[0] || arguments[0].contains(hit));""".stripMargin,
        el,
      )
      .asInstanceOf[Boolean]

  "The inbox" should "show the whole category list of a row at the width of a phone" in {
    cdp("Emulation.setDeviceMetricsOverride", Map("width" -> 390, "height" -> 844, "deviceScaleFactor" -> 1, "mobile" -> false))
    // The last row of the inbox, and a list longer than the rows under it: a box that scrolls would cut the end of the list off.
    (1 to 6).foreach(i => TransactionSeed.addCategory(s"Phone Width Pick $i"))
    TransactionSeed.addTransaction("OLDEST INBOX ROW", -700, bookedAt = TransactionSeed.daysAgo(60))
    openDashboard()
    val card   = findCard("Recent transactions")
    val row    = card.findElement(org.openqa.selenium.By.xpath(".//tbody/tr[contains(.,'OLDEST INBOX ROW')]"))
    val _      = driver
      .asInstanceOf[org.openqa.selenium.JavascriptExecutor]
      .executeScript("arguments[0].scrollIntoView({block: 'start', behavior: 'instant'})", row)
    row.findElement(org.openqa.selenium.By.xpath(".//input[contains(@placeholder,'ategory')]")).click()
    val option = row.findElement(org.openqa.selenium.By.xpath(".//button[contains(.,'Phone Width Pick 3')]"))
    // Scroll the page (only the window, as a thumb does) until the option is in view; a box that scrolls inside the page would still cut it off.
    eventually {
      val _ = driver
        .asInstanceOf[org.openqa.selenium.JavascriptExecutor]
        .executeScript("const r = arguments[0].getBoundingClientRect(); window.scrollBy(0, Math.max(0, r.bottom - innerHeight + 20))", option)
      reachable(option) shouldBe true
    }
  }
}
