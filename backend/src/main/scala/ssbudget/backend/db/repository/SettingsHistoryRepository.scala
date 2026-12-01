package ssbudget.backend.db.repository

import cats.effect.IO
import cats.implicits.*
import doobie.*
import doobie.implicits.*
import ssbudget.backend.db.DoobieMeta.given
import ssbudget.shared.model.*

import java.time.Instant

/** The settings of a category that change the figures of a Dashboard: whether it is a budget, how its figure is made and spread, and the investment
  * account it is the transfer category of. Its name and colour are not here: a past Dashboard shows the names of today.
  */
final case class CategorySettings(
    budgetType: Option[CategoryBudgetType],
    budget: CategoryBudget,
    billPayments: Int,
    transferAccount: Option[AccountId],
) {

  /** The category with these settings in place of its own. */
  def applyTo(category: Category): Category =
    category.copy(budgetType = budgetType, budget = budget, billPayments = billPayments, transferAccount = transferAccount)
}

object CategorySettings {
  def of(category: Category): CategorySettings =
    CategorySettings(category.budgetType, category.budget, category.billPayments, category.transferAccount)
}

/** The history of the settings of categories and of the roles of accounts (V39), for the Dashboard of a closed period. The rows are written by
  * [[CategoryRepository]] and [[AccountRepository]], in the transaction of each change (see [[SettingsHistory]]).
  */
trait SettingsHistoryRepository {

  /** The settings of each category at `at`. A category with no row at or before `at` did not exist then, and is not in the map. */
  def categorySettingsAt(at: Instant): IO[Map[CategoryId, CategorySettings]]

  /** The role of each account at `at`. An account with no row at or before `at` did not exist then, and is not in the map. */
  def accountRolesAt(at: Instant): IO[Map[AccountId, AccountRole]]

  /** When the history started (the migration). Before it, the oldest settings known stand for the settings of the time. */
  def startedAt: IO[Instant]

  def categoryRowCount(id: CategoryId): IO[Int]
  def accountRowCount(id: AccountId): IO[Int]
}

class SettingsHistoryRepositoryImpl(xa: Transactor[IO]) extends SettingsHistoryRepository {

  override def categorySettingsAt(at: Instant): IO[Map[CategoryId, CategorySettings]] =
    sql"""SELECT h.category_id, h.budget_type, h.budget_method, h.budget_lookback_months, h.budget_fixed_cents, h.bill_payments,
                 h.transfer_account_id
          FROM category_settings_history h
          WHERE h.valid_from = (SELECT MAX(valid_from) FROM category_settings_history WHERE category_id = h.category_id AND valid_from <= $at)"""
      .query[(CategoryId, Option[CategoryBudgetType], CategoryBudgetMethod, Option[Int], Option[Long], Int, Option[AccountId])]
      .map { case (id, budgetType, method, lookback, fixed, payments, transfer) =>
        id -> CategorySettings(budgetType, CategoryBudget(method, lookback, fixed), payments, transfer)
      }
      .to[List]
      .transact(xa)
      .map(_.toMap)

  override def accountRolesAt(at: Instant): IO[Map[AccountId, AccountRole]] =
    sql"""SELECT h.account_id, h.role FROM account_role_history h
          WHERE h.valid_from = (SELECT MAX(valid_from) FROM account_role_history WHERE account_id = h.account_id AND valid_from <= $at)"""
      .query[(AccountId, AccountRole)]
      .to[List]
      .transact(xa)
      .map(_.toMap)

  override def startedAt: IO[Instant] =
    sql"SELECT started_at FROM settings_history_start".query[Instant].unique.transact(xa)

  override def categoryRowCount(id: CategoryId): IO[Int] =
    sql"SELECT COUNT(*) FROM category_settings_history WHERE category_id = $id".query[Int].unique.transact(xa)

  override def accountRowCount(id: AccountId): IO[Int] =
    sql"SELECT COUNT(*) FROM account_role_history WHERE account_id = $id".query[Int].unique.transact(xa)
}

/** The steps that write the history, for the transaction of each change. A row is written only when the value differs from the latest row. Two
  * changes at one instant keep the last value (one row for each instant).
  */
object SettingsHistory {

  def recordCategory(category: Category, at: Instant): ConnectionIO[Unit] = {
    val now = CategorySettings.of(category)
    latestCategory(category.id).flatMap {
      case Some(last) if last == now => ().pure[ConnectionIO]
      case _                         =>
        sql"""INSERT OR REPLACE INTO category_settings_history
                (category_id, valid_from, budget_type, budget_method, budget_lookback_months, budget_fixed_cents, bill_payments, transfer_account_id)
              VALUES (${category.id}, $at, ${now.budgetType}, ${now.budget.method}, ${now.budget.lookbackMonths}, ${now.budget.fixedCents},
                      ${now.billPayments}, ${now.transferAccount})""".update.run.void
    }
  }

  def recordAccountRole(id: AccountId, role: AccountRole, at: Instant): ConnectionIO[Unit] =
    sql"SELECT role FROM account_role_history WHERE account_id = $id ORDER BY valid_from DESC LIMIT 1".query[AccountRole].option.flatMap {
      case Some(last) if last == role => ().pure[ConnectionIO]
      case _                          =>
        sql"INSERT OR REPLACE INTO account_role_history (account_id, valid_from, role) VALUES ($id, $at, $role)".update.run.void
    }

  def deleteCategory(id: CategoryId): ConnectionIO[Unit] =
    sql"DELETE FROM category_settings_history WHERE category_id = $id".update.run.void

  def deleteAccount(id: AccountId): ConnectionIO[Unit] =
    sql"DELETE FROM account_role_history WHERE account_id = $id".update.run.void

  private def latestCategory(id: CategoryId): ConnectionIO[Option[CategorySettings]] =
    sql"""SELECT budget_type, budget_method, budget_lookback_months, budget_fixed_cents, bill_payments, transfer_account_id
          FROM category_settings_history WHERE category_id = $id ORDER BY valid_from DESC LIMIT 1"""
      .query[(Option[CategoryBudgetType], CategoryBudgetMethod, Option[Int], Option[Long], Int, Option[AccountId])]
      .map { case (budgetType, method, lookback, fixed, payments, transfer) =>
        CategorySettings(budgetType, CategoryBudget(method, lookback, fixed), payments, transfer)
      }
      .option
}
