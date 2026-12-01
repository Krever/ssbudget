package ssbudget.shared.model

import io.circe.Codec
import ssbudget.shared.json.StringId

import java.time.{Instant, LocalDate}

final case class LoanId(value: String) extends AnyVal

object LoanId extends StringId[LoanId]

/** A loan: what is still owed is estimated from its statements, its rates and its payments (the outflows whose text holds `paymentText`). It is never
  * an account: it is in no sum of accounts (net worth, free money, "Saved").
  */
final case class Loan(id: LoanId, name: String, currency: Currency, paymentText: String, createdAt: Instant, closedAt: Option[Instant])
    derives Codec.AsObject

/** The nominal annual rate from a day on, in basis points (585 = 5.85%). */
final case class LoanRate(validFrom: LocalDate, annualRateBp: Int) derives Codec.AsObject

/** The remaining principal at the end of a day, from a statement or the bank's app. `estimateBeforeCents` is what the app estimated for that day
  * before the statement was recorded: how far off the estimate was.
  */
final case class LoanStatement(onDate: LocalDate, principalCents: Long, note: Option[String], estimateBeforeCents: Option[Long])
    derives Codec.AsObject

/** A loan on one day, with the payments of one period window.
  *
  * @param principalCents
  *   what is still owed at the end of the day; None before the first payment or with no statement
  * @param estimated
  *   the figure is carried from a statement through payments, not a statement of that day
  * @param repaidCents
  *   the principal part of the payments of the window
  * @param interestCents
  *   the interest part of the payments of the window
  */
final case class LoanState(
    loan: Loan,
    principalCents: Option[Long],
    estimated: Boolean,
    statement: Option[LoanStatement],
    rateBp: Option[Int],
    lastPaymentCents: Option[Long],
    repaidCents: Long,
    interestCents: Long,
    paymentsSinceStatement: Int,
    paidOff: Boolean,
    // The principal in the primary currency at the rate of the day (the same as principalCents for a loan in the primary currency).
    principalPrimaryCents: Option[Long] = None,
) derives Codec.AsObject
