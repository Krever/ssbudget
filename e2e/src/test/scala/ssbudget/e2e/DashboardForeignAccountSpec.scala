package ssbudget.e2e

import cats.effect.unsafe.implicits.global
import org.openqa.selenium.By
import ssbudget.shared.model.*

import java.time.Instant
import java.util.UUID

/** The accounts ledger of the Dashboard is in the primary currency, so that a column reads down. A foreign account says its own currency under its
  * figures: under the balance, and under the change of the period.
  */
class DashboardForeignAccountSpec extends E2ESpec {

  "A savings account in another currency" should "show its change of the period in its own currency too" in {
    ensurePeriodExists()
    val repos   = TestServers.repos
    // The currency of an account must be one that is enabled.
    if repos.currencySettings.findByCode("USD").unsafeRunSync().isEmpty then repos.currencySettings
      .create(CurrencySetting(Currency.USD, "US Dollar", isPrimary = false, Instant.now()))
      .unsafeRunSync()
    val account = Account(
      AccountId(UUID.randomUUID().toString),
      "Foreign Savings E2E",
      Currency.USD,
      AccountRole.Savings,
      115160L,
      BalanceSource.Manual,
      Some(Instant.now()),
    )
    repos.accounts.create(account, java.time.Instant.EPOCH).unsafeRunSync()
    // 860.76 USD before the period started, 1,151.60 USD now: +290.84 USD in the period.
    repos.balanceSnapshots
      .create(BalanceSnapshot(BalanceSnapshotId(UUID.randomUUID().toString), account.id, 86076L, Currency.USD, Instant.now().minusSeconds(86400)))
      .unsafeRunSync()
    repos.balanceSnapshots
      .create(BalanceSnapshot(BalanceSnapshotId(UUID.randomUUID().toString), account.id, 115160L, Currency.USD, Instant.now()))
      .unsafeRunSync()

    openDashboard()
    rowShouldExist(findCard("Accounts"), "Foreign Savings E2E")
    val row = findCard("Accounts").findElement(By.xpath(".//tr[contains(.,'Foreign Savings E2E')]"))
    textShouldAppear(row, "1,151.60 USD")
    textShouldAppear(row, "+290.84 USD")
  }
}
