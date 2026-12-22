package ssbudget.backend.service

import ssbudget.shared.model.*

/** What already accounts for a charge, so that it is not proposed as a new subscription. */
enum ChargeOwner {

  /** A payment of a subscription of the list. */
  case Listed

  /** The user said that it is no subscription. */
  case Hidden

  /** An instalment: the loans have a place of their own. */
  case Instalment

  /** Money that moved to an investment account, by the transfer category. */
  case Investment
}

object ChargeOwner {

  /** The first owner in the order of the cases; None = nothing accounts for the charge.
    *
    * @param instalments
    *   the payments of the loans, as [[LoanService]] finds them
    */
  def of(
      subscriptions: List[Subscription],
      hidden: List[HiddenCharge],
      instalments: Set[BankTransactionId],
      categories: List[Category],
  ): Charge => Option[ChargeOwner] = {
    val subscription = SubscriptionLinks.of(subscriptions)
    val hiders       = hidden.map(h => FilterMatcher.any(h.filters))
    val transfers    = categories.filter(_.transferAccount.isDefined).map(_.id).toSet
    c =>
      if subscription(c).isDefined then Some(Listed)
      else if hiders.exists(_(c)) then Some(Hidden)
      else if instalments(c.id) then Some(Instalment)
      else if c.categoryId.exists(transfers) then Some(Investment)
      else None
  }
}
