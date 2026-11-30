package ssbudget.e2e

import cats.effect.unsafe.implicits.global
import org.openqa.selenium.chrome.ChromeDriver
import ssbudget.shared.model.{Currency, Tag, TagId}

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
    TransactionSeed.addRate(Currency.EUR, LocalDate.now(ZoneOffset.UTC).minusDays(10), 44679)
    val eur        = TransactionSeed.addTransaction("EC1 LODZ MIASTO KULTURY", -3843, currency = Currency.EUR)
    val tag        = Tag(TagId("phone-tag"), "Łódź weekend", Instant.now())
    TestServers.repos.tags.create(tag).unsafeRunSync()
    TestServers.repos.tags.link(tag.id, List(eur.id), Instant.now()).unsafeRunSync()
  }

  /** The width of the page and of its view, after the page settled; and the elements that end beyond the view, to say what is too wide. */
  private def measure(path: String, title: String): Option[String] = {
    driver.get(s"$baseUrl$path")
    waitForPage(title)
    // The cards fill in after the title: wait until the width stops changing.
    var last                       = -1L
    eventually {
      val (now, _) = overflow
      val same     = now == last
      last = now
      same shouldBe true
    }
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
    val pages = List("/" -> "Dashboard", "/transactions" -> "Transactions", "/periods" -> "Periods", "/accounts" -> "Accounts") ++
      List("/banking" -> "Bank Connections", "/settings" -> "Settings")
    pages.flatMap { case (path, title) => measure(path, title) } shouldBe Nil
  }
}
