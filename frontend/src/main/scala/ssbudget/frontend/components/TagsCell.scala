package ssbudget.frontend.components

import com.raquo.laminar.api.L.*
import ssbudget.shared.model.{BankTransaction, TagId, TagSummary}

import java.util.Locale

/** The tags of one transaction, as chips: "×" on a chip takes the tag off. "+ tag" opens a short list of the tags, with a field to filter it, and "+
  * New tag" at the end, which makes the tag and puts it on the row. "+ tag" shows when the pointer is over the row, and always on a row that has tags
  * and on a touch screen (`app.css`), so the column stays quiet.
  */
object TagsCell {

  def apply(
      t: BankTransaction,
      tags: Signal[List[TagSummary]],
      onAdd: TagId => Unit,
      onRemove: TagId => Unit,
      onCreate: String => Unit,
  ): HtmlElement = {
    val open  = Var(false)
    val query = Var("")

    def close(): Unit = Var.set(open -> false, query -> "")

    def folded(text: String): String = text.trim.toLowerCase(Locale.ROOT)

    def pick(id: TagId): Unit = { close(); onAdd(id) }

    def create(name: String): Unit = { close(); onCreate(name.trim) }

    /** The tags that the row does not have yet and that match the text, and whether the text is the name of a tag. */
    def matches(all: List[TagSummary], text: String): (List[TagSummary], Boolean) = {
      val key = folded(text)
      (all.filterNot(s => t.tagIds.contains(s.id)).filter(s => folded(s.name).contains(key)), all.exists(s => folded(s.name) == key))
    }

    def picker: HtmlElement = div(
      cls := "dropdown-menu show tag-picker p-1",
      input(
        cls         := "form-control form-control-sm mb-1",
        placeholder := "Tag…",
        controlled(value <-- query.signal, onInput.mapToValue --> query.writer),
        onMountFocus,
        // The items take the press without the focus (see below), so a blur means that the user went somewhere else.
        onBlur --> { _ => close() },
        onKeyDown.compose(_.withCurrentValueOf(tags)) --> { case (e, all) =>
          if e.key == "Escape" then close()
          else if e.key == "Enter" then {
            val (found, exists) = matches(all, query.now())
            found match {
              case only :: Nil                               => pick(only.id)
              case _ if !exists && query.now().trim.nonEmpty => create(query.now())
              case _                                         => ()
            }
          }
        },
      ),
      children <-- tags.combineWith(query.signal).map { case (all, text) =>
        val (found, exists) = matches(all, text)
        // `onMouseDown.preventDefault`: the field keeps the focus, so its blur does not close the list before the click.
        found.map(s =>
          button(tpe := "button", cls := "dropdown-item small", onMouseDown.preventDefault --> { _ => () }, onClick --> { _ => pick(s.id) }, s.name),
        ) ++
          Option
            .when(!exists && text.trim.nonEmpty)(
              button(
                tpe := "button",
                cls := "dropdown-item small text-primary",
                onMouseDown.preventDefault --> { _ => () },
                onClick --> { _ => create(text) },
                s"+ New tag “${text.trim}”",
              ),
            )
            .toList
      },
    )

    td(
      cls := "tags-cell position-relative",
      children <-- tags.map { all =>
        val names = all.map(s => s.id -> s.name).toMap
        // A tag that the list does not have yet (it was just made) shows when the list comes again.
        t.tagIds.flatMap(id => names.get(id).map(id -> _)).map { case (id, name) =>
          span(
            cls := "tag-chip",
            name,
            button(tpe := "button", cls := "tag-remove", title := s"Take “$name” off", onClick --> { _ => onRemove(id) }, "×"),
          )
        }
      },
      button(
        tpe := "button",
        cls := "tag-add",
        cls := (if t.tagIds.nonEmpty then "always" else ""),
        onClick --> { _ => open.update(!_) },
        "+ tag",
      ),
      child.maybe <-- open.signal.map(Option.when(_)(picker)),
    )
  }
}
