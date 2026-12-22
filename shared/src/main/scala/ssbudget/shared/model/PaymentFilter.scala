package ssbudget.shared.model

import io.circe.{Codec, Decoder, Encoder}

/** Which bank entries are meant: the bank text holds `text` and, when it is given, the price is exactly `amountCents`. The amount is for a text that
  * several things share (`APPLE.COM/BILL`).
  */
final case class PaymentFilter(text: String, amountCents: Option[Long]) derives Codec.AsObject

/** One filter or more; a payment fits when it fits ONE of them. The merchant or its payment agent can change the bank text, and the price can change:
  * what the filters stand for stays, and gets one more filter. The card or account of a payment is not in a filter.
  *
  * There is no value that breaks the rules: [[PaymentFilters.of]] is the only way to make one, also from JSON and from the database.
  */
final case class PaymentFilters private (toList: List[PaymentFilter]) {
  def ++(more: PaymentFilters): PaymentFilters = PaymentFilters((toList ++ more.toList).distinct)

  /** Without the amount where `canDrop` says so: such a filter then takes each price. */
  def anyAmountWhere(canDrop: PaymentFilter => Boolean): PaymentFilters =
    PaymentFilters(toList.map(f => if canDrop(f) then f.copy(amountCents = None) else f).distinct)
}

object PaymentFilters {
  private val MinText = 3

  /** Left = the text for the user. Texts are trimmed, and an empty line of a form is left out. */
  def of(filters: List[PaymentFilter]): Either[String, PaymentFilters] = {
    val kept = filters.map(f => f.copy(text = f.text.trim)).filter(f => f.text.nonEmpty || f.amountCents.isDefined).distinct
    if kept.isEmpty then Left("A filter is needed: a part of the bank text of the payments.")
    else if kept.exists(_.text.length < MinText) then Left(s"The text of a filter needs at least $MinText characters, or it matches too much.")
    else if kept.exists(_.amountCents.exists(_ <= 0)) then Left("An amount is above zero.")
    else Right(PaymentFilters(kept))
  }

  given Codec[PaymentFilters] = Codec.from(Decoder[List[PaymentFilter]].emap(of), Encoder[List[PaymentFilter]].contramap(_.toList))
}
