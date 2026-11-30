package ssbudget.frontend.components

import com.raquo.laminar.api.L.*
import org.scalajs.dom
import ssbudget.frontend.services.ApiClient
import ssbudget.frontend.util.{Formatting, MoneyFormatter, TagFigures}
import ssbudget.shared.model.{Category, CategoryId, TagId, TagSummary}

import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.Try

/** The Tags card of the Transactions page: each tag with its days, its count, what it cost (Spent, in the primary currency) and where the money went
  * (a bar and a legend by category). The figures come from the server. A click on a tag sets the Tag filter of the table and opens a strip under the
  * row: the name, edited in place, and "Delete tag". New tags are made in the footer.
  */
object TagsCard {

  /** Fold state, kept as the Categories card keeps its own. */
  private val foldKey = "ssbudget.transactions.tagsCollapsed"

  // The storage can be blocked (a private window); the card then opens unfolded and forgets the fold.
  private def loadFolded: Boolean = Try(Option(dom.window.localStorage.getItem(foldKey)).contains("true")).getOrElse(false)

  private def saveFolded(folded: Boolean): Unit = { val _ = Try(dom.window.localStorage.setItem(foldKey, folded.toString)) }

  private val columns = 5

  def apply(
      tags: Signal[List[TagSummary]],
      cats: Signal[List[Category]],
      selected: Signal[Option[TagId]],
      onPick: TagId => Unit,
      apiClient: ApiClient,
      reload: () => Unit,
  ): HtmlElement = {
    val folded    = Var(loadFolded)
    val stripOf   = Var(Option.empty[TagId]) // the tag whose strip is open
    val confirmOf = Var(Option.empty[TagId]) // the tag whose delete waits for a confirmation
    val newName   = Var("")

    def add(): Unit = {
      val name = newName.now().trim
      if name.nonEmpty then apiClient.tags.create(name).foreach { _ => newName.set(""); reload() }
    }

    def rename(id: TagId, name: String): Unit = apiClient.tags.rename(id, name.trim).foreach(_ => reload())

    def delete(id: TagId): Unit = apiClient.tags.delete(id).foreach { _ => Var.set(stripOf -> None, confirmOf -> None); reload() }

    def legend(s: TagSummary, colours: Map[CategoryId, String], names: Map[CategoryId, String]): HtmlElement = {
      val byId                                   = TagFigures.colours(s.byCategory, colours)
      def colour(id: Option[CategoryId]): String = byId.getOrElse(id, TagFigures.Neutral)
      def name(id: Option[CategoryId]): String   = id.flatMap(names.get).getOrElse("Uncategorized")
      val (top, other)                           = TagFigures.legend(s.byCategory, s.spentCents)
      div(
        div(
          cls := "tag-bar",
          TagFigures.barShares(s.byCategory).map { case (id, share) =>
            span(styleAttr := s"width:${share * 100}%;background:${colour(id)}")
          },
        ),
        div(
          cls := "tag-legend mt-1",
          top.map(item =>
            span(
              i(cls := "tag-swatch", styleAttr := s"background:${colour(item.categoryId)}"),
              s"${name(item.categoryId)} ${Formatting.formatMoneyShort(item.spentCents)}",
            ),
          ) ++
            other
              .map(o => span(i(cls := "tag-swatch", styleAttr := s"background:${TagFigures.Neutral}"), s"other ${Formatting.formatMoneyShort(o)}"))
              .toList,
        ),
      )
    }

    def strip(s: TagSummary): HtmlElement = {
      val draft          = Var(s.name)
      def commit(): Unit = if draft.now().trim.nonEmpty && draft.now().trim != s.name then rename(s.id, draft.now())
      tr(
        cls := "table-light",
        td(
          colSpan := columns,
          cls     := "py-2",
          div(
            cls := "d-flex flex-wrap gap-2 align-items-center small",
            input(
              cls        := "form-control form-control-sm w-rem-14",
              aria.label := "Tag name",
              controlled(value <-- draft.signal, onInput.mapToValue --> draft.writer),
              onBlur --> { _ => commit() },
              onKeyDown.filter(_.key == "Enter") --> { _ => commit() },
            ),
            div(
              cls        := "ms-auto d-flex gap-2 align-items-center",
              child <-- confirmOf.signal.map(_.contains(s.id)).map {
                case false =>
                  button(tpe := "button", cls := "btn btn-sm btn-outline-danger", onClick --> { _ => confirmOf.set(Some(s.id)) }, "Delete tag")
                case true  =>
                  span(
                    cls := "d-flex gap-2 align-items-center",
                    span(s"Delete “${s.name}”? Its transactions stay; only the tag goes."),
                    button(tpe := "button", cls := "btn btn-sm btn-danger", onClick --> { _ => delete(s.id) }, "Delete"),
                    button(tpe := "button", cls := "btn btn-sm btn-outline-secondary", onClick --> { _ => confirmOf.set(None) }, "Cancel"),
                  )
              },
            ),
          ),
        ),
      )
    }

    def row(s: TagSummary, isSelected: Boolean, colours: Map[CategoryId, String], names: Map[CategoryId, String]): HtmlElement =
      tr(
        cls := "clickable",
        cls := (if isSelected then "tag-selected" else ""),
        onClick --> { _ =>
          onPick(s.id)
          stripOf.update(open => if open.contains(s.id) then None else Some(s.id))
        },
        td(span(cls := "tag-chip", s.name)),
        td(cls := "small text-nowrap", TagFigures.daysLabel(s.firstDay, s.lastDay)),
        td(cls := "text-end font-monospace", s.count.toString),
        td(cls := "text-end font-monospace fw-semibold text-nowrap", MoneyFormatter.formatSimple(s.spentCents, MoneyFormatter.primary)),
        td(cls := "w-pct-38", legend(s, colours, names)),
      )

    def body: HtmlElement = tbody(
      children <-- tags
        .combineWith(cats)
        .combineWith(selected)
        .combineWith(stripOf.signal)
        .map { case (all, categories, sel, open) =>
          val colours = categories.flatMap(c => c.color.map(c.id -> _)).toMap
          val names   = categories.map(c => c.id -> c.name).toMap
          if all.isEmpty then List(tr(td(colSpan := columns, cls := "text-muted small", "No tags yet. Make one below, or with the assistant (MCP).")))
          else all.flatMap(s => row(s, sel.contains(s.id), colours, names) :: (if open.contains(s.id) then List(strip(s)) else Nil))
        },
    )

    div(
      cls              := "card mb-3",
      dataAttr("card") := "tags",
      folded.signal.changes --> Observer[Boolean](saveFolded),
      div(
        cls := "card-header py-2 d-flex justify-content-between align-items-center",
        span(
          cls := "user-select-none",
          cls := "clickable flex-grow-1",
          onClick --> { _ => folded.update(!_) },
          child.text <-- folded.signal.map(f => if f then "▸ " else "▾ "),
          "Tags",
          child.text <-- tags.map(ts => if ts.isEmpty then "" else s" (${ts.size})"),
        ),
      ),
      children <-- folded.signal.map {
        case true  => Nil
        case false =>
          List(
            div(
              cls := "card-body p-0 table-responsive-md",
              table(
                cls := "table table-sm table-hover align-middle mb-0",
                thead(tr(th("Tag"), th("Days"), th(cls := "text-end", "Tx"), th(cls := "text-end", "Spent"), th("Where it went"))),
                body,
              ),
            ),
            div(
              cls := "card-footer py-2 d-flex gap-2 align-items-center small",
              input(
                cls         := "form-control form-control-sm w-rem-14",
                placeholder := "New tag name",
                controlled(value <-- newName.signal, onInput.mapToValue --> newName.writer),
                onKeyDown.filter(_.key == "Enter") --> { _ => add() },
              ),
              button(tpe    := "button", cls := "btn btn-sm btn-primary", onClick --> { _ => add() }, "+ Add"),
            ),
          )
      },
    )
  }
}
