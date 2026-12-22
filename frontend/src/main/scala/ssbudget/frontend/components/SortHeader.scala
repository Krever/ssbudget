package ssbudget.frontend.components

import com.raquo.laminar.api.L.*

/** The head of a column that sorts its table by a click, with an arrow on the column that sorts it now. What a click does (the first direction, a new
  * request) is of the table.
  */
object SortHeader {

  /** @param ascending
    *   the direction when the table is sorted by this column; None = it is sorted by another one
    */
  def apply(text: String, classes: String, ascending: Signal[Option[Boolean]], onSort: () => Unit): HtmlElement =
    th(
      cls := s"clickable user-select-none text-nowrap $classes",
      onClick --> { _ => onSort() },
      text,
      child.text <-- ascending.map(_.fold("")(up => if up then " ▲" else " ▼")),
    )
}
