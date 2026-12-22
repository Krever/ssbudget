package ssbudget.backend.service

import cats.effect.IO
import cats.implicits.*
import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.{TransactionFilter, TransactionSearchRow}
import ssbudget.backend.search.TransactionSearch
import ssbudget.shared.api.ApiError
import ssbudget.shared.model.*

import java.time.LocalDate
import java.util.UUID

/** The loans: the rules of their settings and the figures (what is still owed, what the payments of a period repaid and paid as interest).
  *
  * A loan is NOT an account. It is in no sum of accounts: not net worth, free money, "Saved", the budgets or the daily record. Its payments are the
  * outflows that are not internal transfers and whose text (as the search reads it, without case and diacritics) holds the loan's payment text. The
  * figures come from [[LoanMath]].
  */
final class LoanService(repos: Repositories, clock: AppClock) {

  private type Result[A] = IO[Either[ApiError, A]]

  /** The open loans that have a figure on `day`, with the repaid principal and interest of the payments in `window`. */
  def states(day: LocalDate, window: PeriodWindow): IO[List[LoanState]] = statesMany(List((day, window))).map(_.head)

  /** [[states]] for many days at once (the Periods page asks for each period): the transactions, rates and loans are read once.
    *
    * A closed loan is in the windows that began before it was closed, so a period keeps its loans when one is paid off later.
    */
  def statesMany(points: List[(LocalDate, PeriodWindow)]): IO[List[List[LoanState]]] =
    for {
      loans <- repos.loans.findAll
      rows  <- if loans.isEmpty then IO.pure(Nil) else outflows
      rates <- RateTable.load(repos)
      data  <- loans.traverse(l => (repos.loans.statements(l.id), repos.loans.rates(l.id)).mapN((s, r) => (l, s, r, paymentsOf(l, rows, rates))))
    } yield points.map { case (day, window) =>
      data
        .filter(_._1.closedAt.forall(_.isAfter(PeriodWindow.startOf(window.firstDay))))
        .flatMap { case (l, s, r, p) =>
          state(l, s, r, day, window, p).map(st => st.copy(principalPrimaryCents = st.principalCents.map(rates.convert(_, l.currency, day))))
        }
    }

  /** The loans today, with the payments of the current period (of the current month when no period is open). */
  def live: IO[List[LoanState]] =
    for {
      today   <- clock.today
      current <- repos.periods.findCurrent
      window   = current.fold(PeriodWindow(today.withDayOfMonth(1), None))(PeriodWindow.of)
      states  <- states(today, window)
    } yield states

  /** The payments of a loan, oldest first, in the loan's currency (another currency at the rate of its day). */
  def payments(loan: Loan): IO[List[LoanMath.Payment]] =
    (outflows, RateTable.load(repos)).mapN((rows, rates) => paymentsOf(loan, rows, rates))

  /** The outflows that a payment text matches (for the assistant to check a payment text before it writes it). */
  def preview(paymentText: String): IO[List[TransactionSearchRow]] =
    outflows.map(rows => matching(paymentText, rows).sortBy(_.bookedAt.toEpochMilli))

  /** The entries that are a payment of any loan. */
  def instalmentIds: IO[Set[BankTransactionId]] =
    repos.loans.findAll.flatMap { loans =>
      if loans.isEmpty then IO.pure(Set.empty)
      else outflows.map(rows => loans.flatMap(l => matching(l.paymentText, rows)).map(_.id).toSet)
    }

  def create(
      name: String,
      currency: Currency,
      paymentText: String,
      rateBp: Int,
      statementDay: LocalDate,
      principalCents: Long,
      basis: LoanInterestBasis = LoanInterestBasis.Daily,
      chargeCents: Long = 0L,
      amountCents: Option[Long] = None,
  ): Result[Loan] =
    validate(name, paymentText, Some(rateBp), Some(principalCents))
      .orElse(validCharge(chargeCents))
      .orElse(amountCents.flatMap(validAmount)) match {
      case Some(error) => IO.pure(Left(error))
      case None        =>
        for {
          now <- clock.now
          loan = Loan(LoanId(UUID.randomUUID().toString), name.trim, currency, paymentText.trim, now, None, basis, chargeCents, amountCents)
          _   <- repos.loans.create(loan, LoanRate(statementDay, rateBp), LoanStatement(statementDay, principalCents, None, None), now)
        } yield Right(loan)
    }

  def update(
      id: LoanId,
      name: Option[String],
      paymentText: Option[String],
      closed: Option[Boolean],
      basis: Option[LoanInterestBasis] = None,
      chargeCents: Option[Long] = None,
      amountCents: Option[Long] = None,
  ): Result[Loan] =
    withLoan(id) { loan =>
      validate(name.getOrElse(loan.name), paymentText.getOrElse(loan.paymentText), None, None)
        .orElse(chargeCents.flatMap(validCharge))
        .orElse(amountCents.flatMap(validAmount)) match {
        case Some(error) => IO.pure(Left(error))
        case None        =>
          clock.now.flatMap { now =>
            val updated = loan.copy(
              name = name.fold(loan.name)(_.trim),
              paymentText = paymentText.fold(loan.paymentText)(_.trim),
              closedAt = closed.fold(loan.closedAt)(c => if c then loan.closedAt.orElse(Some(now)) else None),
              interestBasis = basis.getOrElse(loan.interestBasis),
              chargePerPaymentCents = chargeCents.getOrElse(loan.chargePerPaymentCents),
              amountCents = amountCents.orElse(loan.amountCents),
            )
            repos.loans.update(updated).as(Right(updated))
          }
      }
    }

  def setRate(id: LoanId, from: LocalDate, rateBp: Int): Result[Unit] =
    withLoan(id) { _ =>
      if rateBp < 0 then IO.pure(Left(ApiError.invalid("A rate is not below zero.")))
      else repos.loans.setRate(id, LoanRate(from, rateBp)).as(Right(()))
    }

  /** Records the principal at the end of `day`. A statement of the same day is replaced. It keeps the estimate for that day from the other statements
    * and the payments, so that the page can show how far off the estimate was.
    */
  def addStatement(id: LoanId, day: LocalDate, principalCents: Long, note: Option[String]): Result[LoanStatement] =
    withLoan(id) { loan =>
      if principalCents < 0 then IO.pure(Left(ApiError.invalid("A principal is not below zero.")))
      else
        for {
          stmts <- repos.loans.statements(id)
          rates <- repos.loans.rates(id)
          pays  <- payments(loan)
          now   <- clock.now
          others = stmts.filterNot(_.onDate == day)
          before = LoanMath.principalAt(day, others, rates, pays, termsOf(loan)).map(_._1)
          s      = LoanStatement(day, principalCents, note.map(_.trim).filter(_.nonEmpty), before)
          _     <- repos.loans.addStatement(id, s, now)
        } yield Right(s)
    }

  def delete(id: LoanId): Result[Unit] = withLoan(id)(_ => repos.loans.deleteWithChildren(id).as(Right(())))

  private def state(
      loan: Loan,
      stmts: List[LoanStatement],
      rates: List[LoanRate],
      day: LocalDate,
      window: PeriodWindow,
      pays: List[LoanMath.Payment],
  ): Option[LoanState] =
    LoanMath.principalAt(day, stmts, rates, pays, termsOf(loan)).map { case (principal, estimated) =>
      val until     = window.closedOn.fold(day)(c => if c.minusDays(1).isBefore(day) then c.minusDays(1) else day)
      val split     = LoanMath.split(window.firstDay, until, stmts, rates, pays, termsOf(loan))
      val statement = stmts.filterNot(_.onDate.isAfter(day)).lastOption.orElse(stmts.headOption)
      val rateNow   = rates.filterNot(_.validFrom.isAfter(day)).lastOption.orElse(rates.headOption).map(_.annualRateBp)
      LoanState(
        loan = loan,
        principalCents = Some(principal),
        estimated = estimated,
        statement = statement,
        rateBp = rateNow,
        lastPaymentCents = pays.filterNot(_.day.isAfter(day)).lastOption.map(_.cents),
        repaidCents = split.repaidCents,
        interestCents = split.interestCents,
        paymentsSinceStatement = statement.fold(0)(s => pays.count(p => p.day.isAfter(s.onDate) && !p.day.isAfter(day))),
        paidOff = principal == 0L,
      )
    }

  private def outflows: IO[List[TransactionSearchRow]] =
    repos.bankTransactions.searchCandidates(TransactionFilter(hideInternal = true)).map(_.filter(_.amountCents < 0))

  private def matching(paymentText: String, rows: List[TransactionSearchRow]): List[TransactionSearchRow] = {
    val needle = TransactionSearch.fold(paymentText.trim)
    if needle.isEmpty then Nil else rows.filter(r => TransactionSearch.fold(r.text).contains(needle))
  }

  private def paymentsOf(loan: Loan, rows: List[TransactionSearchRow], rates: RateTable): List[LoanMath.Payment] =
    matching(loan.paymentText, rows)
      .map { r =>
        val day            = PeriodWindow.dayOf(r.bookedAt)
        val cents          = -r.amountCents
        // A payment in another currency than the loan's, at the rate of its day (through the primary currency).
        val inLoanCurrency =
          if r.currency == loan.currency then cents
          else if loan.currency == rates.primary then rates.convert(cents, r.currency, day)
          else math.round(rates.convert(cents, r.currency, day).toDouble * cents / math.max(1L, rates.convert(cents, loan.currency, day)))
        LoanMath.Payment(day, inLoanCurrency)
      }
      .sortBy(_.day.toEpochDay)

  private def validate(name: String, paymentText: String, rateBp: Option[Int], principal: Option[Long]): Option[ApiError] =
    if name.trim.isEmpty then Some(ApiError.invalid("A loan needs a name."))
    else if paymentText.trim.length < 3 then Some(ApiError.invalid("The payment text needs at least 3 characters, or it matches too much."))
    else if rateBp.exists(_ < 0) then Some(ApiError.invalid("A rate is not below zero."))
    else if principal.exists(_ < 0) then Some(ApiError.invalid("A principal is not below zero."))
    else None

  private def validCharge(cents: Long): Option[ApiError] =
    Option.when(cents < 0)(ApiError.invalid("A charge for each payment is not below zero."))

  private def validAmount(cents: Long): Option[ApiError] =
    Option.when(cents <= 0)(ApiError.invalid("The full credit amount is above zero."))

  private def termsOf(loan: Loan): LoanMath.Terms = LoanMath.Terms(loan.interestBasis, loan.chargePerPaymentCents)

  private def withLoan[A](id: LoanId)(f: Loan => Result[A]): Result[A] =
    repos.loans.findById(id).flatMap {
      case None       => IO.pure(Left(ApiError.notFound(s"Loan not found: ${id.value}")))
      case Some(loan) => f(loan)
    }
}
