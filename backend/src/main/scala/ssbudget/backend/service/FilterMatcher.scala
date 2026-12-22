package ssbudget.backend.service

import ssbudget.shared.model.{PaymentFilter, PaymentFilters}

/** A filter that is ready to be compared with many charges: its text is folded one time. THE one place that says what "a payment fits a filter"
  * means. An amount fits the price of the merchant or what the account paid.
  */
final class FilterMatcher(filter: PaymentFilter) {
  private val text = Charge.fold(filter.text)

  def fits(c: Charge): Boolean =
    c.foldedText.contains(text) && filter.amountCents.forall(a => a == c.amountCents || a == c.accountCents)

  /** The order of the filters when a charge fits more than one: one with an amount goes first, then the longer text. */
  def rank: (Boolean, Int) = (filter.amountCents.isEmpty, -text.length)
}

object FilterMatcher {
  def all(filters: PaymentFilters): List[FilterMatcher] = filters.toList.map(new FilterMatcher(_))

  /** The charge fits one of the filters. */
  def any(filters: PaymentFilters): Charge => Boolean = {
    val matchers = all(filters)
    c => matchers.exists(_.fits(c))
  }
}
