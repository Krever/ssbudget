package ssbudget.frontend.pages

import com.raquo.laminar.api.L.*
import ssbudget.frontend.components.{ChartKit, FreeMoneyChart, InlineEdit, Loading, LoadingState, NetWorthChart, NoteEditor}
import ssbudget.frontend.services.{ApiClient, DataService}
import ssbudget.frontend.util.{Formatting, MoneyFormatter}
import ssbudget.frontend.{Page, Router}
import ssbudget.shared.api.{CategoryFilter, MonthFilter, PeriodCategorySpend, PeriodSummary}
import ssbudget.shared.model.{FreeMoneyPoint, FreeMoneyTrend, Period, PeriodId}

import java.time.LocalDate
import scala.concurrent.Future
import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.Try

/** Period bookkeeping and the retrospective that goes with it: the running period on top (start, progress, and the one button that closes it), then
  * every past period as a row of what actually happened — money in and out per the bank, how the plan was executed, what savings did, and the balance
  * it ended on. Expanding a row shows where its spend went.
  */
object PeriodsPage {

  private val dataService = DataService.instance

  def apply(apiClient: ApiClient): HtmlElement = {
    val summaries = Var[LoadingState[List[PeriodSummary]]](LoadingState.Loading)
    val expanded  = Var(Set.empty[PeriodId])

    def load(): Unit = {
      apiClient.periods.summaries().onComplete(result => summaries.set(LoadingState.of(result)))
    }

    // The periods themselves come from the data service: an edit in place (a note, the expected end) shows in the history at once.
    val history = summaries.signal
      .combineWith(dataService.periods)
      .map { (state, periods) => state.map(_.map(s => s.copy(period = periods.find(_.id == s.period.id).getOrElse(s.period)))) }
      .distinct

    div(
      cls := "container-fluid mt-3",
      onMountCallback { _ =>
        val _ = dataService.refreshIfStale()
        load()
      },
      div(
        cls := "d-flex justify-content-between align-items-center mb-3",
        h4(cls := "mb-0", "Periods"),
        child.maybe <-- summaries.signal.map {
          case LoadingState.Loaded(s :: _) => Some(small(cls := "text-muted", s"Amounts in ${s.currency.code}, converted at latest rates"))
          case _                           => None
        },
      ),
      // Closing a period rewrites the history below it, so the same action reloads the retrospective.
      currentPeriodCard(asOf => dataService.startNewPeriod(asOf).map(_ => load())),
      netWorthCard(summaries.signal),
      periodHistoryCard(history, dataService.freeMoneyHistory, expanded),
    )
  }

  private def currentPeriodCard(startNew: Option[LocalDate] => Future[Unit]): HtmlElement = {
    // The day the next period starts. Today is "now". An earlier day is for a paycheck that came some days before the period is closed here.
    val startDay                                                                       = Var(DataService.today)
    def startDayInput(open: Option[Period]): HtmlElement                               =
      input(
        tpe          := "date",
        cls          := "form-control form-control-sm py-0",
        cls          := "w-rem-9h",
        title        := "The day the new period starts. Today means now; an earlier day gives the days since then to the new period.",
        defaultValue := DataService.today.toString,
        maxAttr      := DataService.today.toString,
        open.map(p => minAttr := p.startDay.plusDays(1).toString),
        onChange.mapToValue --> { value => Try(LocalDate.parse(value)).foreach(startDay.set) },
      )
    def start(): Future[Unit]                                                          = startNew(Some(startDay.now()).filter(_ != DataService.today))
    def startControl(label: String, btnCls: String, open: Option[Period]): HtmlElement =
      div(
        cls := "d-flex align-items-center gap-2",
        span(cls := "text-muted small", "as of"),
        startDayInput(open),
        Loading.actionButton(label, () => start(), btnCls),
      )
    div(
      cls := "card mb-3",
      div(cls := "card-header py-2", div("Current Period")),
      div(
        cls   := "card-body py-2",
        child <-- dataService.currentPeriod.map {
          case Some(period) =>
            div(
              div(
                cls := "d-flex flex-wrap align-items-end justify-content-between gap-3 mb-2",
                div(
                  cls := "d-flex flex-wrap gap-4",
                  stat("Started", Formatting.formatDate(period.startDate)),
                  stat("Expected end", expectedEndInput(period)),
                  stat("Planned saving", plannedSavingInput(period)),
                  stat("Days left", period.daysRemaining(DataService.today).toString),
                  stat("Day", period.dayOfPeriod(DataService.today).toString),
                ),
                startControl("End Period & Start New", "btn btn-warning btn-sm", Some(period)),
              ),
              div(
                cls := "progress",
                cls := "bar-6",
                div(
                  cls       := "progress-bar",
                  role      := "progressbar",
                  styleAttr := Formatting.progressWidth(period.elapsedFraction(DataService.today)),
                ),
              ),
              noteBlock(period),
            )
          case None         =>
            div(
              cls := "d-flex justify-content-between align-items-center",
              span(cls := "text-muted", "No active period"),
              startControl("Start New Period", "btn btn-primary btn-sm", None),
            )
        },
      ),
    )
  }

  /** The period's expected end, typed directly into the row.
    *
    * It is the only thing that decides the period's length — days left, day N and the progress bar all read it — so it is edited in place rather than
    * behind a dialog: a paycheck landing early is a two-second correction, not a workflow.
    */
  private def expectedEndInput(period: Period): HtmlElement =
    input(
      tpe          := "date",
      cls          := "form-control form-control-sm py-0 fw-semibold",
      cls          := "w-rem-9h",
      defaultValue := period.expectedEnd.toString,
      // `change` rather than `input`: a date picker emits a half-typed year as you go, and each one would be a request. A cleared or half-typed
      // field parses to nothing and is simply ignored, leaving the period on the date it already had.
      onChange.mapToValue --> { value =>
        Try(LocalDate.parse(value)).foreach(date => dataService.setPeriodExpectedEnd(period.id, date))
      },
    )

  /** How much the period plans to move to savings, typed directly into the row, in the primary currency.
    *
    * It can be changed during the period. When less was saved than planned, the plan is made smaller, and the rest is free again at once. The
    * Dashboard has the same control in its Free money card. For what the field accepts, see [[InlineEdit.parseCentsOrZero]].
    */
  private def plannedSavingInput(period: Period): HtmlElement =
    InlineEdit
      .moneyInput(Option.when(period.plannedSavingCents > 0)(period.plannedSavingCents), placeholderText = "0")
      .amend(
        cls                        := "py-0 fw-semibold",
        cls                        := "w-rem-7",
        dataAttr("planned-saving") := period.plannedSavingCents.toString,
        InlineEdit.commitOnEnter,
        // `change`, as for the expected end: one request for a finished amount, not one for each key.
        onChange --> { ev =>
          InlineEdit
            .parseCentsOrZero(ev.target.asInstanceOf[org.scalajs.dom.html.Input].value)
            .filter(_ != period.plannedSavingCents)
            .foreach(dataService.setPeriodPlannedSaving(period.id, _))
        },
      )

  /** The note of a period, edited in place: what was special in it. The open period and a closed one have the same field. */
  private def noteBlock(period: Period): HtmlElement =
    div(
      cls                     := "mt-1 mw-rem-40",
      dataAttr("period-note") := period.id.value,
      NoteEditor(period.note, note => { val _ = dataService.setPeriodNote(period.id, note) }, multiline = true),
    )

  private def stat(label: String, value: Modifier[HtmlElement]): HtmlElement =
    div(
      div(cls := "text-muted small lh-1", label),
      div(cls := "fw-semibold", value),
    )

  /** Columns: the disclosure caret + Start, Days, In, Out, Net, Saved, Market, End balance, Free money, and the status. */
  private val historyColumns = 10

  /** A column that a phone does not show: there the table keeps the start, net, saved and free money (see CLAUDE.md). */
  private val DesktopOnly = "d-none d-md-table-cell"

  /** What was owned at the end of each listed period (see [[NetWorthChart]]). It shows when the periods are loaded and there are two or more. */
  private def netWorthCard(summaries: Signal[LoadingState[List[PeriodSummary]]]): HtmlElement =
    div(
      child.maybe <-- summaries.map {
        case LoadingState.Loaded(list) if list.size >= 2 =>
          Some(
            div(
              cls := "card mb-3",
              div(cls := "card-header py-2", div("Net worth")),
              div(cls := "card-body py-2", NetWorthChart(list)),
            ),
          )
        case _                                           => None
      },
    )

  private def periodHistoryCard(
      summaries: Signal[LoadingState[List[PeriodSummary]]],
      freeMoney: Signal[Map[PeriodId, List[FreeMoneyPoint]]],
      expanded: Var[Set[PeriodId]],
  ): HtmlElement = {
    div(
      cls := "card",
      div(cls := "card-header py-2", div("Period History")),
      div(
        cls   := "card-body p-0 table-responsive-md",
        table(
          cls := "table table-sm table-hover mb-0 align-middle",
          thead(
            tr(
              th(cls  := "ps-3", "Start"),
              th(cls  := s"text-end $DesktopOnly", "Days"),
              th(cls  := s"text-end $DesktopOnly", "In"),
              th(cls  := s"text-end $DesktopOnly", "Out"),
              th(cls  := "text-end", "Net"),
              th(
                cls   := "text-end",
                title := "What was saved in the period (the change of the savings accounts plus what was moved into investments), and the savings balance at its end",
                "Saved",
              ),
              th(
                cls   := s"text-end $DesktopOnly",
                title := "What the market did to the investment accounts in the period (their change less what was moved; spend and income inside the " +
                  "investment account are in it) and what the exchange rate did to the accounts in other currencies, and the value of the investments " +
                  "at its end",
                "Market",
              ),
              th(cls  := s"text-end $DesktopOnly", "End balance"),
              th(cls  := "text-end", title := "Free money on each day of the period, and its last value", "Free money"),
              th(cls  := "pe-3", ""),
            ),
          ),
          children <-- summaries.combineWith(expanded.signal).combineWith(freeMoney).map {
            case (LoadingState.Loading, _, _)             => List(messageBody("Loading period history…", "text-muted"))
            case (LoadingState.Error(msg), _, _)          => List(messageBody(s"Couldn't load period history: $msg", "text-danger"))
            case (LoadingState.Loaded(Nil), _, _)         => List(messageBody("No periods yet — start one above.", "text-muted"))
            case (LoadingState.Loaded(list), open, trend) =>
              // The Transactions page can only reproduce two windows — the current period and the one before it — so only those rows get a link out.
              val previousId = list.find(_.period.endDate.isDefined).map(_.period.id)
              list.map { s =>
                val window =
                  if s.ongoing then Some(MonthFilter.CurrentPeriod)
                  else Option.when(previousId.contains(s.period.id))(MonthFilter.PreviousPeriod)
                periodBody(s, open.contains(s.period.id), window, expanded, trend)
              }
          },
        ),
      ),
      div(
        cls   := "card-footer py-2 small text-muted",
        "In/Out come from bank transactions (internal transfers excluded), so cash and unconnected banks are invisible there. Periods from before " +
          "the app was in use have no free money record.",
      ),
    )
  }

  private def messageBody(text: String, textCls: String): HtmlElement =
    tbody(tr(td(colSpan := historyColumns, cls := s"p-3 small $textCls", text)))

  /** One period as its own `<tbody>`: the summary row, plus a detail row while it's expanded. */
  private def periodBody(
      s: PeriodSummary,
      isExpanded: Boolean,
      linkWindow: Option[String],
      expanded: Var[Set[PeriodId]],
      trend: Map[PeriodId, List[FreeMoneyPoint]],
  ): HtmlElement = {
    val points = trend.getOrElse(s.period.id, Nil)

    tbody(
      tr(
        cls   := (if s.ongoing then "table-active" else ""),
        cls   := "clickable",
        title := "Show where this period's spend went",
        onClick --> { _ => expanded.update(set => if set.contains(s.period.id) then set - s.period.id else set + s.period.id) },
        td(
          cls  := "ps-3 text-nowrap",
          span(cls := "text-muted me-1", if isExpanded then "▾" else "▸"),
          Formatting.formatDate(s.period.startDate),
          s.period.note.fold(emptyNode) { note =>
            div(cls := "small fst-italic text-body-secondary text-truncate note-line", dataAttr("note-line") := "", title := note, note)
          },
        ),
        td(cls := s"text-end font-monospace $DesktopOnly", s.days.toString),
        td(cls := s"text-end font-monospace text-success $DesktopOnly", signed(s.inflowCents)),
        td(cls := s"text-end font-monospace text-danger $DesktopOnly", signed(-s.outflowCents)),
        td(cls := s"text-end font-monospace fw-bold ${amountCls(s.netCents)}", signed(s.netCents)),
        td(
          cls  := "text-end font-monospace text-nowrap",
          span(cls := s"small ${amountCls(s.savedCents)}", signed(s.savedCents)),
          s.savingsEndCents.fold(emptyNode)(cents => span(cls := "ms-2 d-none d-md-inline", money(cents))),
        ),
        td(
          cls  := s"text-end font-monospace text-nowrap $DesktopOnly",
          // No investment account with a record and no effect of a rate: the column has nothing to say.
          if s.investmentEndCents.isEmpty && s.marketResultCents == 0 then span(cls := "text-muted", "—")
          else
            span(
              span(cls := s"small ${amountCls(s.marketResultCents)}", signed(s.marketResultCents)),
              s.investmentEndCents.fold(emptyNode)(cents => span(cls := "ms-2", money(cents))),
            ),
        ),
        td(cls := s"text-end font-monospace $DesktopOnly", s.endBalanceCents.fold("—")(money)),
        td(
          cls  := "text-end font-monospace text-nowrap",
          FreeMoneyChart.mini(points),
          points.lastOption.fold(span("—"))(p => span(cls := s"ms-2 ${amountCls(p.cents)}", money(p.cents))),
        ),
        td(
          cls  := "pe-3 text-end",
          // Only the open period is marked. A badge on each closed row was fifteen grey boxes that said nothing.
          if s.ongoing then span(cls := "small text-success", dataAttr("period") := "open", "open") else emptyNode,
        ),
      ),
      if isExpanded then tr(td(colSpan := historyColumns, cls := "p-0", detailPanel(s, linkWindow, points))) else emptyNode,
    )
  }

  /** Expanded detail: how the plan was executed, and the categories the period's spend actually went to. `linkWindow` is the Transactions-page month
    * filter that reproduces this period's spend, when one exists.
    */
  private def detailPanel(
      s: PeriodSummary,
      linkWindow: Option[String],
      points: List[FreeMoneyPoint],
  ): HtmlElement = {
    // Only the running period has days left to project across. A closed period shows the record and nothing more.
    val projection = Option.when(s.ongoing)(FreeMoneyTrend.project(s.period, points)).flatten
    div(
      cls := "p-3 bg-light",
      // The note of the open period is in the card at the top of the page.
      if s.ongoing then emptyNode else div(cls := "mb-2", noteBlock(s.period)),
      // A closed period opens as the Dashboard it was at the end of its last day.
      if s.ongoing then emptyNode
      else
        div(
          cls := "mb-2 small",
          a(Router.linkTo(Page.PeriodDashboard(s.period.id.value)), dataAttr("period-dashboard") := s.period.id.value, "Dashboard at the end →"),
        ),
      // The loans at the period's end: one line, outside net worth (details per loan in the Dashboard of the period).
      s.loansOwedEndCents.fold(emptyNode) { owed =>
        div(
          cls                   := "mb-2 small text-muted",
          dataAttr("loans-end") := "",
          s"Loans at the end: ${MoneyFormatter.formatBare(owed)} owed · ${MoneyFormatter.formatBare(s.loansRepaidCents)} repaid · " +
            s"${MoneyFormatter.formatBare(s.loansInterestCents)} interest (not in net worth)",
        )
      },
      // The second line is shown for a closed period too: it shows on which days the period went worse than its usual day.
      FreeMoneyChart(points, projection, FreeMoneyTrend.projectionHistory(s.period, points), s.currency, ChartKit.lightSurface).map { chart =>
        div(
          cls := "mb-3",
          // A width limit, because the plot takes the full width of its container: at the width of the table the line becomes too flat to read.
          cls := "mw-rem-40",
          div(
            cls   := "text-muted small text-uppercase mb-1",
            title := "Free money without savings transfers and unplanned income, so the line shows only what the plan lost",
            "Free money against the plan",
          ),
          chart,
          // The two amounts the line leaves out. Money from savings is the sign that the plan did not hold.
          points.lastOption.map { last =>
            div(
              cls := "small text-muted",
              s"Left out of the line: ${signed(last.fromSavingsCents)} from savings · ${signed(last.unplannedIncomeCents)} unplanned income",
            )
          },
        )
      },
      div(
        cls := "row g-3",
        div(
          cls := "col-12",
          div(
            cls := "d-flex justify-content-between align-items-baseline mb-1",
            span(cls := "text-muted small text-uppercase", "Where the money went"),
            linkWindow.fold[Node](emptyNode) { window =>
              a(
                cls := "small text-nowrap",
                Router.linkTo(Page.Transactions(category = Some(CategoryFilter.All), month = Some(window))),
                "open in Transactions →",
              )
            },
          ),
          if s.topCategories.isEmpty then div(cls := "small text-muted", "No categorized spend recorded in this period.")
          else {
            val max = s.topCategories.map(_.spentCents).max
            div(s.topCategories.map(c => categoryBar(c, max)))
          },
        ),
      ),
    )
  }

  private def categoryBar(c: PeriodCategorySpend, maxCents: Long): HtmlElement = {
    val pct   = if maxCents <= 0 then 0.0 else c.spentCents.toDouble / maxCents * 100.0
    val color = c.category.color.filter(_.trim.nonEmpty).getOrElse("#6c757d")
    div(
      cls := "mb-1",
      div(
        cls := "d-flex justify-content-between small",
        span(c.category.name),
        span(cls := "font-monospace", money(c.spentCents)),
      ),
      div(
        cls := "progress",
        cls := "bar-4",
        div(cls := "progress-bar", role := "progressbar", styleAttr := s"width: $pct%; background-color: $color"),
      ),
    )
  }

  /** Major-unit amount without a currency code — the card header states the currency once, so repeating it in every cell just adds noise. */
  private def money(cents: Long): String = MoneyFormatter.formatBare(cents)

  private def signed(cents: Long): String = MoneyFormatter.formatSigned(cents)

  private def amountCls(cents: Long): String = MoneyFormatter.amountCls(cents)
}
