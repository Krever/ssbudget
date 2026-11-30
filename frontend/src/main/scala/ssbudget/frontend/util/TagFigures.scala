package ssbudget.frontend.util

import ssbudget.shared.model.{CategoryId, TagCategoryAmount}

import java.time.LocalDate

/** The figures of the Tags card that the page computes itself: the days of a tag, the legend of its split by category, and the shares of its bar. The
  * sums themselves come from the server (`TagSummary`).
  */
object TagFigures {

  // Month names of our own: a formatter with a locale needs the locale data in Scala.js.
  private val months = Vector("Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec")

  private def month(d: LocalDate): String = months(d.getMonthValue - 1)

  /** "27–29 Nov 2026", "30 Nov – 2 Dec 2026", "28 Dec 2025 – 3 Jan 2026", "28 Nov 2026" for one day, and "" for a tag with no transaction. */
  def daysLabel(first: Option[LocalDate], last: Option[LocalDate]): String = (first, last) match {
    case (Some(f), Some(l)) if f == l                                             => s"${f.getDayOfMonth} ${month(f)} ${f.getYear}"
    case (Some(f), Some(l)) if f.getYear == l.getYear && f.getMonth == l.getMonth => s"${f.getDayOfMonth}–${l.getDayOfMonth} ${month(l)} ${l.getYear}"
    case (Some(f), Some(l)) if f.getYear == l.getYear                             => s"${f.getDayOfMonth} ${month(f)} – ${l.getDayOfMonth} ${month(l)} ${l.getYear}"
    case (Some(f), Some(l))                                                       =>
      s"${f.getDayOfMonth} ${month(f)} ${f.getYear} – ${l.getDayOfMonth} ${month(l)} ${l.getYear}"
    case _                                                                        => ""
  }

  /** One entry of the legend. */
  final case class LegendItem(categoryId: Option[CategoryId], spentCents: Long)

  /** The `top` categories with the largest positive spend, and "other" = Spent minus their sum, when another category exists. "Other" can be negative
    * (a refund), so the legend always adds up to Spent.
    */
  def legend(byCategory: List[TagCategoryAmount], spentCents: Long, top: Int = 3): (List[LegendItem], Option[Long]) = {
    val largest = byCategory.filter(_.spentCents > 0).sortBy(-_.spentCents).take(top).map(c => LegendItem(c.categoryId, c.spentCents))
    val other   = Option.when(byCategory.size > largest.size)(spentCents - largest.map(_.spentCents).sum)
    (largest, other)
  }

  /** The share of each category with a positive spend, in the order given; the shares add up to 1. Empty when nothing is positive. */
  def barShares(byCategory: List[TagCategoryAmount]): List[(Option[CategoryId], Double)] = {
    val positive = byCategory.filter(_.spentCents > 0)
    val total    = positive.map(_.spentCents).sum.toDouble
    positive.map(c => (c.categoryId, c.spentCents / total))
  }
}
