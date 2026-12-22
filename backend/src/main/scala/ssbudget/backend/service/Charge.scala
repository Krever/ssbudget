package ssbudget.backend.service

import ssbudget.backend.search.TransactionSearch
import ssbudget.shared.model.*

import java.time.LocalDate
import scala.util.Try

/** One bank entry as the subscriptions see it: what its text says. There is no rate in it, because a rate does not change what was bought.
  *
  * @param merchant
  *   the part of the bank text that stays the same from payment to payment (see [[Charge.merchantOf]])
  * @param amountCents
  *   the price of the merchant, positive, in `currency`: for a card payment in another currency, not what the account paid
  * @param accountCents
  *   what the account paid, positive, in its own currency
  * @param refund
  *   money that came back
  */
final case class Charge(
    id: BankTransactionId,
    day: LocalDate,
    accountUid: String,
    categoryId: Option[CategoryId],
    merchant: String,
    amountCents: Long,
    currency: Currency,
    accountCents: Long,
    accountCurrency: Currency,
    text: String,
    refund: Boolean,
) {
  lazy val foldedText: String = Charge.fold(text)

  /** The merchant without regard to case, diacritics and spaces: two charges with one title are of one merchant. */
  lazy val title: String = Charge.fold(merchant)

  /** What it cost, at the rate of its day. */
  def primaryCents(rates: RateTable): Long = rates.convert(accountCents, accountCurrency, day)
}

object Charge {

  // The text of a multi-currency card account: "Card transaction of 30.00 PLN issued by X Corp. Paid Features ABOUT.X.COM (fee: 0.03 EUR)".
  private val cardText = """(?i)card transaction of ([\d.,]+) ([A-Z]{3}) issued by (.+?)(?:\s*\(fee.*)?$""".r

  // An id of one payment that is joined to the merchant: "Audible*2O4Q221H3", "SPOTIFY*P438BF".
  private val paymentId = """\*(?=[A-Za-z]*\d)[A-Za-z0-9]{5,}""".r

  private val MaxMerchant = 60

  /** None = an internal transfer: nothing was bought. */
  def of(tx: BankTransaction): Option[Charge] = Option.when(!tx.internal) {
    val paid         = math.abs(tx.amountCents)
    val card         = tx.remittance.flatMap(cardText.findFirstMatchIn)
    val (cents, cur) = card
      .flatMap(m => Try((BigDecimal(m.group(1).replace(",", "")) * 100).toLongExact).toOption.map((_, Currency(m.group(2).toUpperCase))))
      .getOrElse((paid, tx.currency))
    Charge(
      id = tx.id,
      day = PeriodWindow.dayOf(tx.bookedAt),
      accountUid = tx.ebAccountUid,
      categoryId = tx.categoryId,
      merchant = merchantOf(card.map(_.group(3)).orElse(tx.counterpartyName).orElse(tx.remittance).getOrElse("")),
      amountCents = cents,
      currency = cur,
      accountCents = paid,
      accountCurrency = tx.currency,
      text = (tx.counterpartyName.toList ++ tx.remittance.toList).mkString(" "),
      refund = tx.amountCents > 0,
    )
  }

  /** The start of a bank text, up to an id of the payment or to the next column (the text of a card payment has the merchant, the city and the
    * country, with spaces between them). It is a part of the bank text as it is, so it can be used as the text of a filter.
    */
  private[backend] def merchantOf(text: String): String = {
    val head = paymentId.findFirstMatchIn(text).fold(text)(m => text.take(m.start)).split(" {2,}").find(_.nonEmpty).getOrElse("").trim
    (if head.length >= 3 then head else text.trim).take(MaxMerchant).trim
  }

  /** Case, diacritics and the number of spaces do not matter. */
  def fold(s: String): String = TransactionSearch.fold(s.trim).replaceAll("\\s+", " ")
}
