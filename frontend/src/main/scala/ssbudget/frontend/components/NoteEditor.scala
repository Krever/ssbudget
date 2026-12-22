package ssbudget.frontend.components

import com.raquo.laminar.api.L.*

/** A free-text note, edited in place: the note (or "＋ note") is a link that opens the field. To leave the field or to press Enter saves, Escape
  * restores the text. A transaction row and a period use it.
  *
  * `save` gets the trimmed text, or `None` to remove the note, and only when the note is changed. The caller makes the editor again with the new
  * note.
  */
object NoteEditor {

  /** @param multiline
    *   a field of some lines, where Shift+Enter starts a new line; without it, one line
    */
  def apply(note: Option[String], save: Option[String] => Unit, multiline: Boolean = false): Modifier[HtmlElement] = {
    val editing = Var(false)
    val draft   = Var(note.getOrElse(""))

    // Enter removes the field, and the browser can then send a blur too: only the first of the two saves.
    def commit(): Unit =
      if editing.now() then {
        val cleaned = Some(draft.now().trim).filter(_.nonEmpty)
        editing.set(false)
        if cleaned != note then save(cleaned)
      }

    val onKeys: Modifier[HtmlElement] = onKeyDown --> { e =>
      if e.key == "Enter" && !(multiline && e.shiftKey) then { e.preventDefault(); commit() }
      else if e.key == "Escape" then { draft.set(note.getOrElse("")); editing.set(false) }
    }

    val saves: Modifier[HtmlElement] = List[Modifier[HtmlElement]](onMountFocus, onBlur --> { _ => commit() }, onKeys)

    def field: HtmlElement =
      if multiline then textArea(
        cls           := "form-control form-control-sm mt-1",
        rows          := 3,
        placeholder   := "Note… (Enter saves, Shift+Enter starts a new line)",
        controlled(value <-- draft.signal, onInput.mapToValue --> draft.writer),
        saves,
      )
      else
        input(
          cls         := "form-control form-control-sm mt-1",
          placeholder := "Note…",
          controlled(value <-- draft.signal, onInput.mapToValue --> draft.writer),
          saves,
        )

    child <-- editing.signal.map {
      case true  => field
      case false =>
        note match {
          case Some(text) =>
            div(
              cls   := "small fst-italic text-body-secondary clickable note-text",
              title := "Click to edit note",
              onClick --> { _ => editing.set(true) },
              "💬 ",
              text,
            )
          case None       =>
            a(
              cls  := "small text-muted",
              href := "#",
              onClick.preventDefault --> { _ => editing.set(true) },
              "＋ note",
            )
        }
    }
  }
}
