package ssbudget.backend.db.repository

import cats.effect.IO
import cats.implicits.*
import doobie.*
import doobie.implicits.*
import ssbudget.backend.db.DoobieMeta.given
import ssbudget.shared.model.*

import java.time.Instant

/** The categories. A write that changes the settings of a category also writes its history (`SettingsHistory`), in the same transaction, with the
  * instant `at` (from the clock of the service; `Instant.EPOCH` for a category that counts as existing from the start).
  */
trait CategoryRepository {
  def create(category: Category, at: Instant): IO[Unit]
  def findAll: IO[List[Category]]
  def findById(id: CategoryId): IO[Option[Category]]
  def update(category: Category, at: Instant): IO[Unit]
  def delete(id: CategoryId): IO[Unit]

  /** Writes `category` (linked to an investment account, or not) at `at`; with `since`, the link and the account count from then in the history
    * ([[SettingsHistory.backdateTransfer]], [[SettingsHistory.backdateAccount]]). ONE transaction: the two halves never come apart.
    */
  def linkTransfer(category: Category, since: Option[Instant], at: Instant): IO[Unit]

  /** Deletes the category and all that names it, in ONE transaction: its transactions lose the category, its rules and its budget overrides go. With
    * separate commits, a failure in the middle left transactions with no category while the category and its budget were still there.
    */
  def deleteWithDependents(id: CategoryId): IO[Unit]
}

class CategoryRepositoryImpl(xa: Transactor[IO]) extends CategoryRepository {

  private val columns =
    fr"id, name, color, budget_type, budget_method, budget_lookback_months, budget_fixed_cents, bill_payments, transfer_account_id"

  override def create(category: Category, at: Instant): IO[Unit] = CategoryRepositoryImpl.insert(category, at).transact(xa)

  override def deleteWithDependents(id: CategoryId): IO[Unit] =
    (sql"UPDATE bank_transactions SET category_id = NULL, category_source = NULL WHERE category_id = $id".update.run *>
      sql"DELETE FROM classification_rules WHERE category_id = $id".update.run *>
      sql"DELETE FROM category_budget_overrides WHERE category_id = $id".update.run *>
      SettingsHistory.deleteCategory(id) *>
      sql"DELETE FROM categories WHERE id = $id".update.run).transact(xa).void

  override def findAll: IO[List[Category]] =
    (fr"SELECT" ++ columns ++ fr"FROM categories ORDER BY name").query[Category].to[List].transact(xa)

  override def findById(id: CategoryId): IO[Option[Category]] =
    (fr"SELECT" ++ columns ++ fr"FROM categories WHERE id = $id").query[Category].option.transact(xa)

  override def update(category: Category, at: Instant): IO[Unit] = updateC(category, at).transact(xa)

  override def linkTransfer(category: Category, since: Option[Instant], at: Instant): IO[Unit] =
    (updateC(category, at) *> (since, category.transferAccount).tupled.traverse_ { case (from, account) =>
      SettingsHistory.backdateTransfer(category, from) *> SettingsHistory.backdateAccount(account, from)
    }).transact(xa)

  private def updateC(category: Category, at: Instant): ConnectionIO[Unit] =
    (sql"""UPDATE categories
          SET name = ${category.name}, color = ${category.color}, budget_type = ${category.budgetType},
              budget_method = ${category.budget.method}, budget_lookback_months = ${category.budget.lookbackMonths},
              budget_fixed_cents = ${category.budget.fixedCents}, bill_payments = ${category.billPayments},
              transfer_account_id = ${category.transferAccount}
          WHERE id = ${category.id}""".update.run *> SettingsHistory.recordCategory(category, at))

  override def delete(id: CategoryId): IO[Unit] =
    (SettingsHistory.deleteCategory(id) *> sql"DELETE FROM categories WHERE id = $id".update.run).transact(xa).void
}

object CategoryRepositoryImpl {

  /** The insert of one category and its first history row, as a step of a transaction: the rule import makes categories and rules together. */
  private[repository] def insert(category: Category, at: Instant): ConnectionIO[Unit] =
    insertRow(category) *> SettingsHistory.recordCategory(category, at)

  /** Makes ordinary categories of the transfer categories of `account`, and writes the history of each one that changed: a step of the account writes
    * (an account that is deleted, or is no longer an investment).
    */
  private[repository] def clearTransferAccountC(account: AccountId, at: Instant): ConnectionIO[Unit] =
    for {
      ids <- sql"SELECT id FROM categories WHERE transfer_account_id = $account".query[CategoryId].to[List]
      _   <- sql"UPDATE categories SET transfer_account_id = NULL WHERE transfer_account_id = $account".update.run
      _   <- ids.traverse_ { id =>
               (fr"SELECT" ++ columnsFr ++ fr"FROM categories WHERE id = $id").query[Category].unique.flatMap(SettingsHistory.recordCategory(_, at))
             }
    } yield ()

  private val columnsFr =
    fr"id, name, color, budget_type, budget_method, budget_lookback_months, budget_fixed_cents, bill_payments, transfer_account_id"

  private def insertRow(category: Category): ConnectionIO[Unit] =
    sql"""INSERT INTO categories (id, name, color, budget_type, budget_method, budget_lookback_months, budget_fixed_cents, bill_payments,
                                  transfer_account_id)
          VALUES (${category.id}, ${category.name}, ${category.color}, ${category.budgetType},
                  ${category.budget.method}, ${category.budget.lookbackMonths}, ${category.budget.fixedCents},
                  ${category.billPayments}, ${category.transferAccount})""".update.run.void
}
