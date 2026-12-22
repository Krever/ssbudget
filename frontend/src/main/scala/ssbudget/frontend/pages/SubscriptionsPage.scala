package ssbudget.frontend.pages

import cats.syntax.all.*
import com.raquo.laminar.api.L.*
import ssbudget.frontend.components.{Loading, LoadingState, SortHeader, TransactionDrillDown}
import ssbudget.frontend.services.{ApiClient, DataService, Notices}
import ssbudget.frontend.Page
import ssbudget.frontend.util.SubscriptionText.Column
import ssbudget.frontend.util.{Formatting, MoneyFormatter, SubscriptionText}
import ssbudget.shared.api.{SubscriptionList, TransactionListResponse, TransactionQuery}
// Laminar has a `Subscription` of its own.
import ssbudget.shared.model.{Subscription as NamedSubscription, *}

import java.time.LocalDate
import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import scala.scalajs.js
import scala.util.Try

/** The subscriptions that the user named, with their figures from the bank entries, and under them the charges that no subscription holds. Every edit
  * here (add, change, cancel, delete) is also an MCP tool; both use the same service. The list has no effect on the budgets.
  */
object SubscriptionsPage {

  /** What the form of the page is for. There is one form at a time. */
  private enum Editing {
    case Nothing
    case New(initial: FormValues)
    case Change(sub: NamedSubscription)

    /** Asks for the day it ended. */
    case End(sub: NamedSubscription)
  }

  /** The first values of a form. A new one can start with no filter; the settings of a subscription cannot, so they are made when it is saved. */
  final private case class FormValues(
      name: String,
      filters: List[PaymentFilter],
      cadence: SubscriptionCadence,
      note: String,
      endedOn: Option[LocalDate],
  )

  private object FormValues {
    val empty: FormValues                       = FormValues("", Nil, SubscriptionCadence.Monthly, "", None)
    def of(c: UnlistedCharge): FormValues       = empty.copy(filters = c.filters.toList, cadence = c.cadence)
    def of(s: SubscriptionSettings): FormValues = FormValues(s.name, s.filters.toList, s.cadence, s.note.getOrElse(""), s.endedOn)
  }

  /** Where the open form is: on top of the table, in place of a row, or under it. */
  private enum Place {
    case Top
    case InPlaceOf(id: SubscriptionId)
    case Under(id: SubscriptionId)
  }

  final private case class OpenForm(place: Place, element: HtmlElement)

  /** The typed text of one filter in the form. */
  final private class FilterRow(initial: PaymentFilter) {
    val text: Var[String]   = Var(initial.text)
    val amount: Var[String] = Var(initial.amountCents.fold("")(c => BigDecimal(c, 2).toString))

    /** Left = an amount that cannot be read. */
    def read: Either[String, PaymentFilter] =
      SubscriptionText.parseAmount(amount.now()).bimap(bad => s"“$bad” is not an amount.", PaymentFilter(text.now(), _))
  }

  private val columns       = 8
  private val chargeColumns = 5

  /** The payments under an unfolded row; the rest is a click away on the Transactions page. */
  private val drillDownRows = 12

  def apply(apiClient: ApiClient, page: Page.Subscriptions): HtmlElement = new SubscriptionsPage(apiClient, page).render
}

final private class SubscriptionsPage(apiClient: ApiClient, page: Page.Subscriptions) {
  import SubscriptionsPage.*

  private val list       = Var[LoadingState[SubscriptionList]](LoadingState.Loading)
  private val charges    = Var[LoadingState[List[UnlistedCharge]]](LoadingState.Loading)
  private val editing    = Var[Editing](Editing.Nothing)
  private val hidden     = Var(List.empty[HiddenCharge])
  private val showHidden = Var(false)
  private val sorting    = Var((Column.PerMonth, false)) // the column, and whether it is ascending

  /** The bank entries of each unfolded row. */
  private val unfolded    = new TransactionDrillDown.Unfolded[SubscriptionId](id =>
    apiClient.transactions.query(TransactionQuery(hideInternal = true, limit = Some(drillDownRows + 1), subscription = Some(id))),
  )
  private val showStopped = Var(false)

  /** The subscriptions in the order of the table: the current ones, and those that ended. */
  private val ordered: Signal[(List[SubscriptionState], List[SubscriptionState])] =
    list.signal.combineWith(sorting.signal).map { case (state, by, ascending) =>
      SubscriptionText.sorted(state.map(_.subscriptions).getOrElse(Nil), by, ascending).partition(_.status != SubscriptionStatus.Ended)
    }

  /** Are the ended ones unfolded? None = the user did not say: then they are when the link names one of them. */
  private val endedChoice                = Var(Option.empty[Boolean])
  private val showEnded: Signal[Boolean] = endedChoice.signal.combineWith(ordered).map { case (choice, _, ended) =>
    choice.getOrElse(ended.exists(s => page.open.contains(s.subscription.id.value)))
  }

  /** The open form, made one time for each opening, so that the typed text stays while the table changes around it. */
  private val form: Signal[Option[OpenForm]] = editing.signal.map {
    case Editing.Nothing      => None
    case Editing.New(initial) => Some(OpenForm(Place.Top, formRow(None, initial)))
    case Editing.Change(sub)  => Some(OpenForm(Place.InPlaceOf(sub.id), formRow(Some(sub.id), FormValues.of(sub.settings))))
    case Editing.End(sub)     => Some(OpenForm(Place.Under(sub.id), endRow(sub)))
  }

  private def into[A](target: Var[LoadingState[A]], read: Future[A]): Unit = read.onComplete(result => target.set(LoadingState.of(result)))

  private def loadList(): Unit = into(list, apiClient.subscriptions.list())

  private def loadProposals(): Unit = {
    apiClient.subscriptions.hidden().foreach(hidden.set)
    into(charges, apiClient.subscriptions.unlisted())
  }

  /** After a change of an end: it moves no payment to another subscription, but it can make a warning true or false. */
  private def endChanged(): Unit = {
    loadList()
    Notices.reloadWarnings(apiClient)
  }

  /** After any other change of the list: a payment can now be of another subscription, or of none. */
  private def listChanged(): Unit = {
    endChanged()
    loadProposals()
    unfolded.reload()
  }

  /** The form closes only after the server accepted the change; a refusal shows in the notice strip and the typed text stays. */
  private def saved(write: Future[Any], reload: () => Unit = () => listChanged()): Future[Unit] = write.map { _ =>
    editing.set(Editing.Nothing)
    reload()
  }

  def render: HtmlElement =
    div(
      cls := "container-fluid mt-3 page-narrow",
      onMountCallback { _ =>
        // The link from a transaction names one subscription: its row is open.
        unfolded.clear()
        page.open.foreach(id => unfolded.open(SubscriptionId(id)))
        // The notice strip loads the warnings when a page opens.
        loadList()
        loadProposals()
      },
      h4("Subscriptions"),
      listCard,
      chargesCard,
    )

  // ---- The list ----

  private def listCard: HtmlElement =
    div(
      cls              := "card mt-3",
      dataAttr("card") := "subscriptions",
      div(
        cls := "card-header py-2 d-flex justify-content-between align-items-center",
        span(
          "My subscriptions",
          child.maybe <-- list.signal.map {
            case LoadingState.Loaded(l) if l.subscriptions.nonEmpty =>
              Some(
                span(
                  cls   := "ms-3 font-monospace fw-semibold",
                  title := "The last payment of each active subscription; a yearly one counts a twelfth",
                  s"${MoneyFormatter.formatSimple(l.monthlyCents, l.primary)} / month",
                ),
              )
            case _                                                  => None
          },
        ),
        button(tpe := "button", cls := "btn btn-link btn-sm p-0", "+ Add", onClick --> { _ => editing.set(Editing.New(FormValues.empty)) }),
      ),
      div(
        cls := "card-body p-0 table-responsive-md",
        table(
          cls := "table table-sm table-hover mb-0 accounts-ledger",
          thead(
            tr(
              sortable(Column.Name, "Name", ""),
              sortable(Column.Price, "Price", "text-end"),
              th(cls := "d-none d-md-table-cell", "Every"),
              sortable(Column.PerMonth, "Per month", "text-end d-none d-md-table-cell", "The last payment as a cost of one month"),
              sortable(Column.Last, "Last", ""),
              sortable(Column.Next, "Next", "d-none d-md-table-cell"),
              sortable(Column.Year, "Last 12 months", "text-end d-none d-md-table-cell", "Paid in the last 365 days, less the refunds"),
              th(),
            ),
          ),
          tbody(children <-- list.signal.combineWith(form).map(topRows)),
          children <-- ordered.map(_._1).split(_.subscription.id)((id, _, state) => entry(id, state)),
          tbody(
            children <-- ordered.combineWith(showEnded).map { case (_, ended, open) =>
              foldLine("ended", () => endedChoice.set(Some(!open)), open, columns, s"${ended.size} ended", ended.size).toList
            },
          ),
          children <-- ordered
            .combineWith(showEnded)
            .map { case (_, ended, open) => if open then ended else Nil }
            .split(_.subscription.id)((id, _, state) => entry(id, state)),
        ),
      ),
      div(
        cls := "card-footer py-2 text-muted small",
        "The price and the dates come from the bank entries. The list does not change the budget of a category.",
      ),
    )

  /** What is above the subscriptions: the form of a new one, or why there are none. */
  private def topRows(state: LoadingState[SubscriptionList], edit: Option[OpenForm]): List[HtmlElement] = state match {
    case LoadingState.Loading        => List(messageRow("Loading…"))
    case LoadingState.Error(message) => List(messageRow(message))
    case LoadingState.Loaded(l)      =>
      edit match {
        case Some(OpenForm(Place.Top, form)) => List(form)
        case _ if l.subscriptions.isEmpty    =>
          List(messageRow("No subscriptions yet. Add one from the charges below, or with the assistant (the prompt review_subscriptions)."))
        case _                               => Nil
      }
  }

  /** The first click on a column takes its usual direction, the next one turns it. */
  private def sortable(column: Column, text: String, classes: String, hint: String = ""): HtmlElement =
    SortHeader(
      text,
      classes,
      sorting.signal.map { case (now, ascending) => Option.when(now == column)(ascending) },
      () => sorting.update { case (now, ascending) => if now == column then (now, !ascending) else (column, column.startsAscending) },
    ).amend(dataAttr("sort") := column.toString, title := hint)

  private def messageRow(text: String, span: Int = columns): HtmlElement = tr(td(colSpan := span, cls := "text-muted small", text))

  /** A line that unfolds the rows under it; None when there is no row. */
  private def foldLine(key: String, toggle: () => Unit, open: Boolean, span: Int, text: String, rows: Int): Option[HtmlElement] =
    Option.when(rows > 0)(
      messageRow(s"${if open then "▾" else "▸"} $text", span).amend(cls := "clickable", dataAttr("toggle") := key, onClick --> { _ => toggle() }),
    )

  /** One subscription as its own `<tbody>`: its row, the form that is open for it, and its payments when it is unfolded. It is made one time and then
    * only changes, so a sort or a load of the list leaves the rest of the page as it is.
    */
  private def entry(id: SubscriptionId, changes: Signal[SubscriptionState]): HtmlElement = {
    val state    = changes.distinct
    val replaced = form.map {
      case Some(OpenForm(Place.InPlaceOf(`id`), _)) => true
      case _                                        => false
    }.distinct
    val ownForm  = form.map {
      case Some(OpenForm(Place.InPlaceOf(`id`) | Place.Under(`id`), element)) => Some(element)
      case _                                                                  => None
    }.distinct
    val payments = unfolded.signal.map(_.get(id)).distinct

    tbody(
      // The link from a transaction names it: it comes into view.
      onMountCallback(ctx =>
        if page.open.contains(id.value) then {
          val _ = ctx.thisNode.ref.asInstanceOf[js.Dynamic].scrollIntoView(js.Dynamic.literal(block = "nearest"))
        },
      ),
      child.maybe <-- replaced.map(Option.unless(_)(row(id, state))),
      child.maybe <-- ownForm,
      child.maybe <-- payments.combineWith(state).combineWith(replaced).map { case (found, s, hidden) =>
        found.filterNot(_ => hidden).map(paymentsRow(s, _))
      },
    )
  }

  private def row(id: SubscriptionId, state: Signal[SubscriptionState]): HtmlElement =
    tr(
      cls := "clickable",
      dataAttr("subscription") <-- state.map(_.subscription.name),
      onClick --> { _ => unfolded.toggle(id) },
      children <-- state.combineWith(unfolded.signal.map(_.contains(id)).distinct).map(cells),
    )

  private def cells(s: SubscriptionState, open: Boolean): List[HtmlElement] = {
    val sub = s.subscription
    List(
      td(
        s"${if open then "▾" else "▸"} ${sub.name}",
        SubscriptionText.mark(s).map { case (text, colour) => span(cls := s"badge ms-2 $colour", text) },
        sub.note.map(n => span(cls := "ledger-sub note-text", n)),
      ),
      td(
        cls  := "ledger-num",
        s.last.fold("—")(p => MoneyFormatter.formatSimple(p.amountCents, p.currency)),
      ),
      td(cls := "d-none d-md-table-cell", SubscriptionText.every(sub.cadence)),
      // Grey when it is not in the total: late, or ended.
      td(
        cls  := "ledger-num d-none d-md-table-cell",
        cls  := (if s.status.counts then "" else "text-muted"),
        if s.last.isEmpty then "—" else MoneyFormatter.formatBare(s.perMonthCents),
      ),
      td(cls := "text-nowrap", s.last.fold("—")(p => Formatting.formatDay(p.day, DataService.today))),
      td(cls := "d-none d-md-table-cell text-nowrap", s.nextOn.fold("—")(d => Formatting.formatDay(d, DataService.today))),
      td(cls := "ledger-num d-none d-md-table-cell", MoneyFormatter.formatBare(s.yearPaidCents)),
      td(
        cls  := "text-end text-nowrap",
        Option.when(sub.endedOn.isDefined)(
          span(
            cls   := "me-2",
            title := "It did not end: takes the day of the end away",
            onClick.stopPropagation --> { _ => () },
            Loading.actionButton(
              "Active again",
              () => saved(apiClient.subscriptions.setEnd(sub.id, None), () => endChanged()),
              "btn btn-link btn-sm p-0",
            ),
          ),
        ),
        Option.when(s.status != SubscriptionStatus.Ended)(
          button(
            tpe   := "button",
            cls   := "btn btn-link btn-sm p-0 me-2",
            title := "Record the day it ended",
            "Ended",
            onClick.stopPropagation --> { _ =>
              editing.update {
                case Editing.End(open) if open.id == sub.id => Editing.Nothing
                case _                                      => Editing.End(sub)
              }
            },
          ),
        ),
        button(
          tpe := "button",
          cls := "btn btn-link btn-sm p-0",
          "Edit",
          onClick.stopPropagation --> { _ => editing.set(Editing.Change(sub)) },
        ),
      ),
    )
  }

  private def endRow(sub: NamedSubscription): HtmlElement = {
    val day                           = Var(DataService.today.toString)
    val save                          = Loading.actionGroup(
      "Save",
      () =>
        Try(LocalDate.parse(day.now())).toOption.fold(Future.unit)(d => saved(apiClient.subscriptions.setEnd(sub.id, Some(d)), () => endChanged())),
    )
    tr(
      cls                          := "table-warning",
      dataAttr("subscription-end") := sub.name,
      td(
        colSpan := columns,
        div(
          cls := "d-flex flex-wrap gap-2 align-items-center small",
          span(s"${sub.name} ended on"),
          input(
            tpe               := "date",
            cls               := "form-control form-control-sm w-rem-9h",
            dataAttr("field") := "end-day",
            controlled(value <-- day.signal, onInput.mapToValue --> day.writer),
            onMountFocus,
            save.onEnter,
          ),
          save.btn,
          button(tpe          := "button", cls := "btn btn-secondary btn-sm", "Cancel", onClick --> { _ => editing.set(Editing.Nothing) }),
          span(cls            := "text-muted", "A later charge is then flagged."),
        ),
      ),
    )
  }

  private def paymentsRow(s: SubscriptionState, payments: LoadingState[TransactionListResponse]): HtmlElement =
    tr(
      cls                               := "table-light",
      dataAttr("subscription-payments") := s.subscription.name,
      td(
        colSpan := columns,
        cls     := "small",
        div(
          cls := "text-muted",
          s"Filters: ${SubscriptionText.filters(s.subscription.filters)}",
          s.subscription.endedOn.fold("")(d => s" · ended ${Formatting.formatDay(d, DataService.today)}"),
          s.since.fold("")(d => s" · since ${Formatting.formatDay(d, DataService.today)}"),
          s" · ${s.paymentCount} payments",
        ),
        TransactionDrillDown(
          payments,
          drillDownRows,
          Page.Transactions(subscription = Some(s.subscription.id.value)),
          "No transaction fits the filters.",
        ),
      ),
    )

  /** The form of a new subscription, or of a change. It is one row over the full width: the texts and the note are too long for the columns. */
  private def formRow(id: Option[SubscriptionId], initial: FormValues): HtmlElement = {
    val name    = Var(initial.name)
    // Each filter is a row with its own state; an empty one is ready for typing.
    val filters = Var(if initial.filters.isEmpty then List(new FilterRow(PaymentFilter("", None))) else initial.filters.map(new FilterRow(_)))
    val cadence = Var(initial.cadence)
    val note    = Var(initial.note)
    val ended   = Var(initial.endedOn.fold("")(_.toString))
    val wrong   = Var(Option.empty[String])

    def submit(): Future[Unit] =
      filters.now().traverse(_.read).flatMap(PaymentFilters.of) match {
        case Left(problem) => wrong.set(Some(problem)); Future.unit
        case Right(read)   =>
          wrong.set(None)
          val end      = Try(LocalDate.parse(ended.now())).toOption
          val settings = SubscriptionSettings(name.now(), read, cadence.now(), Some(note.now()), end)
          saved(id.fold(apiClient.subscriptions.create(settings))(apiClient.subscriptions.update(_, settings)))
      }

    val save = Loading.actionGroup("Save", () => submit())

    def field(caption: String, width: String, control: HtmlElement): HtmlElement =
      label(cls := s"small text-muted $width", caption, control)

    def textField(key: String, state: Var[String], hint: String, kind: String = "text"): HtmlElement =
      input(
        cls               := "form-control form-control-sm",
        tpe               := kind,
        dataAttr("field") := key,
        placeholder       := hint,
        controlled(value <-- state.signal, onInput.mapToValue --> state.writer),
        save.onEnter,
      )

    tr(
      cls                           := "table-warning",
      dataAttr("subscription-form") := id.fold("new")(_.value),
      td(
        colSpan := columns,
        div(
          cls := "row g-2",
          field("Name", "col-12 col-md-4", textField("name", name, "Name").amend(onMountFocus)),
          field(
            "Paid",
            "col-6 col-md-2",
            select(
              cls               := "form-select form-select-sm",
              dataAttr("field") := "cadence",
              SubscriptionCadence.values.toList.map(c =>
                option(value := SubscriptionCadence.asString(c), selected := (c == initial.cadence), SubscriptionText.every(c)),
              ),
              onChange.mapToValue --> { v => SubscriptionCadence.fromString(v).foreach(cadence.set) },
            ),
          ),
          field("Ended on", "col-6 col-md-2", textField("ended-on", ended, "", "date")),
          field("Note", "col-12 col-md-4", textField("note", note, "")),
        ),
        div(
          cls := "small text-muted mt-2",
          "Filters: a payment fits one of them. Add one when the bank text or the price changes; give the amount when the text is shared.",
        ),
        children <-- filters.signal.map(_.map { f =>
          div(
            cls                := "d-flex gap-2 mb-1",
            dataAttr("filter") := "row",
            div(cls      := "flex-grow-1", textField("filter-text", f.text, "Bank text")),
            div(cls      := "w-rem-9h", textField("filter-amount", f.amount, "Any amount")),
            button(
              tpe        := "button",
              cls        := "btn btn-outline-secondary btn-sm",
              aria.label := "Remove the filter",
              "×",
              onClick --> { _ => filters.update(_.filterNot(_ eq f)) },
            ),
          )
        }),
        button(
          tpe := "button",
          cls := "btn btn-link btn-sm p-0",
          "+ filter",
          onClick --> { _ => filters.update(_ :+ new FilterRow(PaymentFilter("", None))) },
        ),
        div(
          cls := "d-flex gap-2 align-items-center mt-2",
          save.btn,
          button(tpe := "button", cls := "btn btn-secondary btn-sm", "Cancel", onClick --> { _ => editing.set(Editing.Nothing) }),
          child.maybe <-- wrong.signal.map(_.map(text => span(cls := "text-danger small", text))),
          id.map(i =>
            span(
              cls := "ms-auto",
              Loading.confirmActionButton(
                "Delete",
                () => saved(apiClient.subscriptions.delete(i)),
                hint = "Removes it from the list; the transactions stay. For one that ended, set the day in Ended on",
              ),
            ),
          ),
        ),
      ),
    )
  }

  // ---- The regular payments with no subscription ----

  private def chargesCard: HtmlElement =
    div(
      cls              := "card mt-3",
      dataAttr("card") := "unlisted-charges",
      div(
        cls := "card-header py-2",
        span("Regular payments not in the list", span(cls := "text-muted small ms-2", "last 12 months, all categories")),
      ),
      div(
        cls := "card-body p-0 table-responsive-md",
        table(
          cls := "table table-sm table-hover mb-0 accounts-ledger",
          thead(tr(th("Bank text"), th(cls := "text-end", "Price"), th("Comes"), th(cls := "d-none d-md-table-cell", "Days"), th())),
          tbody(
            children <-- charges.signal
              .combineWith(showStopped.signal)
              .combineWith(list.signal)
              .combineWith(hidden.signal)
              .combineWith(showHidden.signal)
              .map {
                case (LoadingState.Loading, _, _, _, _)                   => List(messageRow("Loading…", chargeColumns))
                case (LoadingState.Error(text), _, _, _, _)               => List(messageRow(text, chargeColumns))
                case (LoadingState.Loaded(all), open, l, not, openHidden) =>
                  val mine               = l.map(_.subscriptions.map(_.subscription).sortBy(_.name.toLowerCase)).getOrElse(Nil)
                  val (stopped, current) = all.partition(_.stopped(DataService.today))
                  val none               = if all.isEmpty then List(messageRow("Every regular payment has its subscription.", chargeColumns)) else Nil
                  none ++ current.map(chargeRow(_, mine)) ++
                    foldLine("stopped", () => showStopped.update(!_), open, chargeColumns, s"${stopped.size} stopped", stopped.size) ++
                    (if open then stopped.map(chargeRow(_, mine)) else Nil) ++
                    foldLine("hidden", () => showHidden.update(!_), openHidden, chargeColumns, s"${not.size} hidden, no subscription", not.size) ++
                    (if openHidden then not.map(hiddenRow) else Nil)
              },
          ),
        ),
      ),
      div(
        cls := "card-footer py-2 text-muted small",
        "Two of bank text, amount and account are the same, and the payments are a month or a year apart. “?” = only two payments so far.",
      ),
    )

  private def hiddenRow(h: HiddenCharge): HtmlElement =
    tr(
      dataAttr("hidden-charge") := h.id.value,
      td(colSpan := chargeColumns - 1, cls := "text-muted text-break", SubscriptionText.filters(h.filters)),
      td(
        cls      := "text-end text-nowrap",
        Loading.actionButton("Show again", () => apiClient.subscriptions.unhide(h.id).map(_ => loadProposals()), "btn btn-link btn-sm p-0"),
      ),
    )

  private def chargeRow(c: UnlistedCharge, mine: List[NamedSubscription]): HtmlElement =
    tr(
      dataAttr("charge") := s"${c.text} ${c.pricesCents.headOption.fold("")(BigDecimal(_, 2).toString)}",
      td(
        cls   := "text-break",
        title := c.filters.toList.map(SubscriptionText.filter).mkString("\n"),
        c.text,
        Option.when(c.filters.toList.map(_.text).distinct.size > 1)(span(cls := "ledger-sub", s"${c.filters.toList.map(_.text).distinct.size} texts")),
      ),
      td(
        cls   := "ledger-num",
        c.pricesCents.headOption.map(MoneyFormatter.formatSimple(_, c.currency)),
      ),
      td(
        SubscriptionText.cadence(c),
        span(cls := "ledger-sub d-md-none", c.days.headOption.fold("")(d => s"last ${Formatting.formatDay(d, DataService.today)}")),
      ),
      td(
        cls   := "small text-muted d-none d-md-table-cell",
        title := c.days.map(_.toString).mkString(", "),
        c.days.take(3).map(Formatting.formatDay(_, DataService.today)).mkString(", ") + (if c.days.size > 3 then s" +${c.days.size - 3}" else ""),
      ),
      td(
        cls   := "text-end",
        select(
          cls        := "form-select form-select-sm w-rem-7 d-inline-block",
          aria.label := "Add to the list",
          option(value := "", "+ Add…"),
          option(value := "new", "New subscription"),
          // The same subscription with a new bank text or price: it gets the filters.
          mine.map(s => option(value := s.id.value, s"To ${s.name}")),
          onChange.mapToValue --> { choice =>
            mine.find(_.id.value == choice) match {
              case Some(s) =>
                val _ = saved(apiClient.subscriptions.addFilters(s.id, c.filters))
              case None    =>
                editing.set(Editing.New(FormValues.of(c)))
                org.scalajs.dom.window.scrollTo(0, 0)
            }
          },
        ),
        span(
          title      := "No subscription: do not propose it again",
          Loading.actionButton(
            "Hide",
            () => apiClient.subscriptions.hide(c.filters).map(_ => loadProposals()),
            "btn btn-link btn-sm p-0 ms-2",
          ),
        ),
      ),
    )
}
