package ssbudget.backend.db.repository

import ssbudget.backend.db.Repositories
import ssbudget.shared.model.*

import java.time.Instant

/** The history of the settings that change the figures of a past Dashboard: the budget settings of a category and the role of an account. */
class SettingsHistoryRepositorySpec extends RepositorySpec {

  private val t1 = Instant.parse("2026-10-01T10:00:00Z")
  private val t2 = Instant.parse("2026-11-01T10:00:00Z")
  private val t3 = Instant.parse("2026-11-15T10:00:00Z")

  private val fixed1000 = CategoryBudget(CategoryBudgetMethod.Fixed, None, Some(100000L))
  private val food      = Category(CategoryId("food"), "Food", None, Some(CategoryBudgetType.Steady), fixed1000)

  private def repos = Repositories.fromTransactor(xa)

  "The settings of a category" - {
    "a create writes the first row; the value at an instant is the latest row at or before it" in {
      val r = repos
      for {
        _      <- r.categories.create(food, t1)
        _      <- r.categories.update(food.copy(budget = fixed1000.copy(fixedCents = Some(200000L))), t2)
        before <- r.settingsHistory.categorySettingsAt(t1.minusSeconds(1))
        first  <- r.settingsHistory.categorySettingsAt(t2.minusSeconds(1))
        second <- r.settingsHistory.categorySettingsAt(t2)
      } yield {
        before.get(food.id) shouldBe None // the category did not exist yet
        first.get(food.id).flatMap(_.budget.fixedCents) shouldBe Some(100000L)
        second.get(food.id).flatMap(_.budget.fixedCents) shouldBe Some(200000L)
      }
    }

    "an update of the name or colour only writes no row" in {
      val r = repos
      for {
        _    <- r.categories.create(food, t1)
        _    <- r.categories.update(food.copy(name = "Groceries", color = Some("#abc")), t2)
        rows <- r.settingsHistory.categoryRowCount(food.id)
      } yield rows shouldBe 1
    }

    "clearTransferAccount writes a row for each category that changed" in {
      val r        = repos
      val broker   = Account(AccountId("inv"), "Broker", Currency.PLN, AccountRole.Investment, 0L, BalanceSource.Manual, None)
      val transfer = Category(CategoryId("brk"), "Broker", None, transferAccount = Some(broker.id))
      for {
        _      <- r.accounts.create(broker, t1)
        _      <- r.categories.create(transfer, t1)
        _      <- r.categories.create(food, t1)
        _      <- r.categories.clearTransferAccount(broker.id, t2)
        before <- r.settingsHistory.categorySettingsAt(t1)
        after  <- r.settingsHistory.categorySettingsAt(t2)
        foods  <- r.settingsHistory.categoryRowCount(food.id)
      } yield {
        before.get(transfer.id).flatMap(_.transferAccount) shouldBe Some(broker.id)
        after.get(transfer.id).flatMap(_.transferAccount) shouldBe None
        foods shouldBe 1
      }
    }

    "a delete removes its rows" in {
      val r = repos
      for {
        _    <- r.categories.create(food, t1)
        _    <- r.categories.deleteWithDependents(food.id)
        rows <- r.settingsHistory.categoryRowCount(food.id)
        map  <- r.settingsHistory.categorySettingsAt(t3)
      } yield {
        rows shouldBe 0
        map.get(food.id) shouldBe None
      }
    }
  }

  "The role of an account" - {
    "a create writes the first row, and a change of role writes another" in {
      val r   = repos
      val sav = Account(AccountId("sav"), "Savings", Currency.PLN, AccountRole.Savings, 0L, BalanceSource.Manual, None)
      for {
        _      <- r.accounts.createWithOpeningBalance(sav, t1)
        _      <- r.accounts.update(sav.copy(name = "Renamed"), t2) // the name only: no row
        _      <- r.accounts.update(sav.copy(role = AccountRole.Spending), t3)
        before <- r.settingsHistory.accountRolesAt(t1.minusSeconds(1))
        mid    <- r.settingsHistory.accountRolesAt(t2)
        after  <- r.settingsHistory.accountRolesAt(t3)
        rows   <- r.settingsHistory.accountRowCount(sav.id)
      } yield {
        before.get(sav.id) shouldBe None
        mid.get(sav.id) shouldBe Some(AccountRole.Savings)
        after.get(sav.id) shouldBe Some(AccountRole.Spending)
        rows shouldBe 2
      }
    }

    "a delete removes its rows" in {
      val r   = repos
      val sav = Account(AccountId("sav"), "Savings", Currency.PLN, AccountRole.Savings, 0L, BalanceSource.Manual, None)
      for {
        _    <- r.accounts.createWithOpeningBalance(sav, t1)
        _    <- r.accounts.deleteWithHistory(sav.id, t3)
        rows <- r.settingsHistory.accountRowCount(sav.id)
      } yield rows shouldBe 0
    }
  }

  "The start of the history is the time of the migration" in {
    repos.settingsHistory.startedAt.asserting(_.isAfter(Instant.parse("2026-11-30T00:00:00Z")) shouldBe true)
  }
}
