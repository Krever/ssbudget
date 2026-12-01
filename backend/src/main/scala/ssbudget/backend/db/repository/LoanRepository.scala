package ssbudget.backend.db.repository

import cats.effect.IO
import cats.implicits.*
import doobie.*
import doobie.implicits.*
import ssbudget.backend.db.DoobieMeta.given
import ssbudget.shared.model.*

import java.time.Instant

/** The loans, their rates and their statements (V40). The rules and the figures are in `LoanService`. */
trait LoanRepository {
  def findAll: IO[List[Loan]]
  def findById(id: LoanId): IO[Option[Loan]]

  /** The loan with its first rate and its first statement, in ONE transaction. */
  def create(loan: Loan, rate: LoanRate, statement: LoanStatement, at: Instant): IO[Unit]
  def update(loan: Loan): IO[Unit]

  /** A rate from a day on; a rate of the same day is replaced. */
  def setRate(id: LoanId, rate: LoanRate): IO[Unit]

  /** A statement of a day; a statement of the same day is replaced. */
  def addStatement(id: LoanId, statement: LoanStatement, at: Instant): IO[Unit]

  /** The statements and the rates, then the loan: ONE transaction. */
  def deleteWithChildren(id: LoanId): IO[Unit]
  def rates(id: LoanId): IO[List[LoanRate]]
  def statements(id: LoanId): IO[List[LoanStatement]]
}

class LoanRepositoryImpl(xa: Transactor[IO]) extends LoanRepository {

  override def findAll: IO[List[Loan]] =
    sql"SELECT id, name, currency, payment_text, created_at, closed_at, interest_basis, charge_per_payment_cents, amount_cents FROM loans ORDER BY name"
      .query[Loan]
      .to[List]
      .transact(xa)

  override def findById(id: LoanId): IO[Option[Loan]] =
    sql"SELECT id, name, currency, payment_text, created_at, closed_at, interest_basis, charge_per_payment_cents, amount_cents FROM loans WHERE id = $id"
      .query[Loan]
      .option
      .transact(xa)

  override def create(loan: Loan, rate: LoanRate, statement: LoanStatement, at: Instant): IO[Unit] =
    (sql"""INSERT INTO loans (id, name, currency, payment_text, created_at, closed_at, interest_basis, charge_per_payment_cents, amount_cents)
           VALUES (${loan.id}, ${loan.name}, ${loan.currency}, ${loan.paymentText}, ${loan.createdAt}, ${loan.closedAt}, ${loan.interestBasis},
                   ${loan.chargePerPaymentCents}, ${loan.amountCents})""".update.run *>
      setRateC(loan.id, rate) *> addStatementC(loan.id, statement, at)).transact(xa)

  override def update(loan: Loan): IO[Unit] =
    sql"""UPDATE loans SET name = ${loan.name}, payment_text = ${loan.paymentText}, closed_at = ${loan.closedAt},
                           interest_basis = ${loan.interestBasis}, charge_per_payment_cents = ${loan.chargePerPaymentCents},
                           amount_cents = ${loan.amountCents}
          WHERE id = ${loan.id}""".update.run
      .transact(xa)
      .void

  override def setRate(id: LoanId, rate: LoanRate): IO[Unit] = setRateC(id, rate).transact(xa)

  override def addStatement(id: LoanId, statement: LoanStatement, at: Instant): IO[Unit] = addStatementC(id, statement, at).transact(xa)

  override def deleteWithChildren(id: LoanId): IO[Unit] =
    (sql"DELETE FROM loan_statements WHERE loan_id = $id".update.run *>
      sql"DELETE FROM loan_rates WHERE loan_id = $id".update.run *>
      sql"DELETE FROM loans WHERE id = $id".update.run).transact(xa).void

  override def rates(id: LoanId): IO[List[LoanRate]] =
    sql"SELECT valid_from, annual_rate_bp FROM loan_rates WHERE loan_id = $id ORDER BY valid_from".query[LoanRate].to[List].transact(xa)

  override def statements(id: LoanId): IO[List[LoanStatement]] =
    sql"""SELECT on_date, principal_cents, note, estimate_before_cents FROM loan_statements WHERE loan_id = $id ORDER BY on_date"""
      .query[LoanStatement]
      .to[List]
      .transact(xa)

  private def setRateC(id: LoanId, rate: LoanRate): ConnectionIO[Unit] =
    sql"""INSERT OR REPLACE INTO loan_rates (loan_id, valid_from, annual_rate_bp) VALUES ($id, ${rate.validFrom}, ${rate.annualRateBp})""".update.run.void

  private def addStatementC(id: LoanId, s: LoanStatement, at: Instant): ConnectionIO[Unit] =
    sql"""INSERT OR REPLACE INTO loan_statements (loan_id, on_date, principal_cents, note, estimate_before_cents, recorded_at)
          VALUES ($id, ${s.onDate}, ${s.principalCents}, ${s.note}, ${s.estimateBeforeCents}, $at)""".update.run.void
}
