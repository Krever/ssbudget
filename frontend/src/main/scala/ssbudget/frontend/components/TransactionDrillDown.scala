package ssbudget.frontend.components

import com.raquo.laminar.api.L.*
import ssbudget.frontend.services.DataService
import ssbudget.frontend.util.{Formatting, MoneyFormatter}
import ssbudget.frontend.{Page, Router}
import ssbudget.shared.api.TransactionListResponse
import ssbudget.shared.model.BankTransaction

import java.time.ZoneOffset
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future

/** The transactions behind a figure, under its row: the newest ones, compact and read-only, with a link that opens all of them on the Transactions
  * page, where they can be changed. The Plan card and the Subscriptions page use it.
  */
object TransactionDrillDown {

  /** @param rows
    *   how many to show; fetch one more. `total` of the response counts the whole match, so "+N more" is exact
    * @param target
    *   the Transactions page with the same filter
    */
  def apply(state: LoadingState[TransactionListResponse], rows: Int, target: Page.Transactions, emptyText: String): HtmlElement = {
    def linkOut = a(cls := "small text-nowrap", Router.linkTo(target), "open in Transactions →")

    div(
      cls := "border-start ps-2 ms-1 mt-1",
      state match {
        case LoadingState.Loading                            => div(cls := "small text-muted", "Loading…")
        case LoadingState.Error(msg)                         => div(cls := "small text-danger", s"Couldn't load transactions: $msg")
        case LoadingState.Loaded(page) if page.items.isEmpty =>
          div(cls := "d-flex justify-content-between", span(cls := "small text-muted", emptyText), linkOut)
        case LoadingState.Loaded(page)                       =>
          val shown = page.items.take(rows)
          div(
            shown.map(line),
            div(
              cls := "d-flex justify-content-between mt-1",
              span(cls := "small text-muted", if page.total > shown.size then s"+${page.total - shown.size} more" else ""),
              linkOut,
            ),
          )
      },
    )
  }

  private def line(t: BankTransaction): HtmlElement = {
    // Everything here is spend, so outflows stay neutral; an inflow (a refund) is called out because it lowers the spend.
    val amountCls = if t.amountCents < 0 then "" else "text-success"
    div(
      cls := "d-flex gap-2 small",
      span(cls := "text-muted text-nowrap font-monospace", day(t)),
      span(cls := "text-truncate flex-grow-1", title := t.description, t.description),
      span(cls := s"font-monospace text-nowrap $amountCls", MoneyFormatter.formatSimple(t.amountCents, t.currency)),
    )
  }

  // The payments of a subscription can go back for years, so a day can need its year.
  private def day(t: BankTransaction): String = Formatting.formatDay(t.bookedAt.atOffset(ZoneOffset.UTC).toLocalDate, DataService.today)

  /** Which rows of a table are unfolded, with the transactions of each. A key IS the unfolded state: to fold a row drops its transactions, so to
    * unfold it again shows those of now (a category can change on another page in the meantime).
    */
  final class Unfolded[K](fetch: K => Future[TransactionListResponse]) {
    private val states = Var(Map.empty[K, LoadingState[TransactionListResponse]])

    val signal: Signal[Map[K, LoadingState[TransactionListResponse]]] = states.signal

    def toggle(key: K): Unit = if states.now().contains(key) then states.update(_ - key) else open(key)

    def open(key: K): Unit = {
      states.update(_.updated(key, LoadingState.Loading))
      load(key)
    }

    /** Loads the unfolded rows again. */
    def reload(): Unit = states.now().keys.foreach(load)

    def clear(): Unit = states.set(Map.empty)

    // Only a row that is still unfolded gets the answer: a late one must not unfold it again.
    private def load(key: K): Unit =
      fetch(key).onComplete(result => states.update(m => if m.contains(key) then m.updated(key, LoadingState.of(result)) else m))
  }
}
