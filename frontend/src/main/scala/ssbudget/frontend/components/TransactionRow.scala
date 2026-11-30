package ssbudget.frontend.components

import com.raquo.laminar.api.L.*
import ssbudget.frontend.services.ApiClient
import ssbudget.frontend.util.{Formatting, MoneyFormatter}
import ssbudget.shared.model.{
  BankTransaction,
  BankTransactionId,
  Category,
  CategoryId,
  CategorySource,
  ClassificationRule,
  TagSummary,
  TransactionStatus,
}
import ssbudget.shared.rules.RuleMatcher

import scala.concurrent.ExecutionContext.Implicits.global

/** One transaction as a table row, with all its tools: the category, "+ rule", the rule badge, the note, the tags and the amount in the primary
  * currency. The Transactions page and the Dashboard inbox both use it, so the two never drift apart.
  */
object TransactionRow {

  /** A column that a phone does not show (see "The width of a phone" in CLAUDE.md). The header cell of the column takes it too. */
  val DesktopOnly = "d-none d-md-table-cell"

  /** What a row needs from its page.
    *
    * @param accountLabel
    *   the name to show for a bank account uid
    * @param openRule
    *   opens the rule modal of the page: "+ rule" seeds it from the row, the rule badge from the rule
    * @param showAccountAndStatus
    *   the Account and Status columns. The Dashboard inbox leaves them out
    * @param tags
    *   all tags, for the names on the chips and the list of "+ tag"
    * @param onTagsChanged
    *   gets the transaction after a tag went on or came off: the page puts it in its row and loads the tag figures again
    */
  final case class Context(
      cats: Signal[List[Category]],
      rules: Signal[List[ClassificationRule]],
      accountLabel: String => String,
      apiClient: ApiClient,
      setCategory: (BankTransactionId, Option[CategoryId]) => Unit,
      setNote: (BankTransactionId, Option[String]) => Unit,
      openRule: RuleModal.Seed => Unit,
      onCategoryCreated: () => Unit,
      showAccountAndStatus: Boolean,
      tags: Signal[List[TagSummary]],
      onTagsChanged: BankTransaction => Unit,
  )

  def apply(t: BankTransaction, ctx: Context): HtmlElement = {
    val amountCls = if t.amountCents < 0 then "text-danger" else "text-success"

    tr(
      td(cls := s"text-muted small text-nowrap $DesktopOnly", Formatting.formatDate(t.bookedAt)),
      if ctx.showAccountAndStatus then td(cls := s"small $DesktopOnly", ctx.accountLabel(t.ebAccountUid)) else emptyNode,
      td(
        cls  := "tx-desc text-break",
        // On a phone the date and the account have no column of their own: they are the first line of the description.
        div(
          cls := "small text-muted d-md-none",
          Formatting.formatDate(t.bookedAt),
          if ctx.showAccountAndStatus then s" · ${ctx.accountLabel(t.ebAccountUid)}" else "",
        ),
        div(t.description, if t.internal then span(cls := "badge text-bg-light text-muted ms-2", "internal") else emptyNode),
        t.remittance.filter(r => !t.counterpartyName.contains(r)).map(r => small(cls := "text-muted d-block", r)).getOrElse(emptyNode),
        noteBlock(t, ctx.setNote),
      ),
      td(
        cls  := s"tx-amount text-end font-monospace text-nowrap $amountCls",
        MoneyFormatter.formatSimple(t.amountCents, t.currency),
        t.primaryAmountCents
          .map(c => small(cls := "text-muted d-block", s"≈ ${MoneyFormatter.formatSimple(c, MoneyFormatter.primary)}"))
          .getOrElse(emptyNode),
      ),
      if ctx.showAccountAndStatus then td(cls := DesktopOnly, statusBadge(t.status)) else emptyNode,
      td(
        cls  := "category-cell",
        div(
          cls := "d-flex align-items-center gap-1",
          div(
            cls   := "flex-grow-1",
            CategoryCombobox(
              cats = ctx.cats,
              selectedId = Val(t.categoryId),
              onSelect = opt => ctx.setCategory(t.id, opt),
              apiClient = ctx.apiClient,
              onCreated = ctx.onCategoryCreated,
              allowClear = true,
              placeholderText = "Category…",
            ),
          ),
          ruleBadge(t, ctx.rules, rule => ctx.openRule(RuleModal.fromRule(rule))),
          button(
            tpe   := "button",
            cls   := "btn btn-sm btn-outline-secondary text-nowrap",
            title := "Create a categorization rule from this transaction",
            onClick --> { _ => ctx.openRule(RuleModal.fromTransaction(t)) },
            "+ rule",
          ),
        ),
      ),
      TagsCell(
        t,
        ctx.tags,
        onAdd = id => ctx.apiClient.transactions.addTag(t.id, id).foreach(ctx.onTagsChanged),
        onRemove = id => ctx.apiClient.transactions.removeTag(t.id, id).foreach(ctx.onTagsChanged),
        onCreate = name => ctx.apiClient.tags.create(name).flatMap(tag => ctx.apiClient.transactions.addTag(t.id, tag.id)).foreach(ctx.onTagsChanged),
      ),
    )
  }

  private def statusBadge(status: TransactionStatus): HtmlElement = status match {
    case TransactionStatus.Booked  => span(cls := "badge text-bg-light text-muted", "booked")
    case TransactionStatus.Pending => span(cls := "badge text-bg-warning", "pending")
  }

  /** The note, edited in place. The row is made again when its transaction changes, so a save closes the editor and shows the new note. */
  private def noteBlock(t: BankTransaction, setNote: (BankTransactionId, Option[String]) => Unit): Modifier[HtmlElement] = {
    val editingNote        = Var(false)
    val draft              = Var(t.note.getOrElse(""))
    def commitNote(): Unit = {
      val cleaned = Some(draft.now().trim).filter(_.nonEmpty)
      editingNote.set(false)
      if cleaned != t.note then setNote(t.id, cleaned) // skip a no-op write (also makes Escape-then-blur harmless)
    }
    child <-- editingNote.signal.map {
      case true  =>
        input(
          cls         := "form-control form-control-sm mt-1",
          placeholder := "Note…",
          controlled(value <-- draft.signal, onInput.mapToValue --> draft.writer),
          onMountFocus,
          onBlur --> { _ => commitNote() },
          onKeyDown --> { e =>
            if e.key == "Enter" then commitNote()
            else if e.key == "Escape" then { draft.set(t.note.getOrElse("")); editingNote.set(false) }
          },
        )
      case false =>
        t.note match {
          case Some(n) =>
            div(
              cls   := "small fst-italic text-body-secondary",
              cls   := "clickable",
              title := "Click to edit note",
              onClick --> { _ => editingNote.set(true) },
              "💬 ",
              n,
            )
          case None    =>
            a(
              cls  := "small text-muted",
              href := "#",
              onClick.preventDefault --> { _ => editingNote.set(true) },
              "＋ note",
            )
        }
    }
  }

  // The rule list made ready for matching, kept for as long as the page holds that same list. Each rule-categorized row asks for its rule; with
  // no memory, each row made all the rules ready again (up to 500 rows times some hundreds of rules, on each reload of the rules).
  private var readyRules: Option[(List[ClassificationRule], BankTransaction => Option[ClassificationRule])] = None
  private def ruleOf(rules: List[ClassificationRule]): BankTransaction => Option[ClassificationRule]        =
    readyRules.collect { case (forRules, find) if forRules eq rules => find }.getOrElse {
      val find = RuleMatcher.compileRules(rules)
      readyRules = Some((rules, find))
      find
    }

  /** The "rule" mark on a rule-categorized transaction, and the way in to the rule that set it.
    *
    * Which rule that is is not stored on the transaction. The rule engine applies all rules again to every non-manual row after each rule change and
    * each import, so the first matching rule IS the rule that set the category, and [[RuleMatcher.compileRules]] finds it here from the rules the
    * page holds.
    */
  private def ruleBadge(
      t: BankTransaction,
      rules: Signal[List[ClassificationRule]],
      onInspectRule: ClassificationRule => Unit,
  ): Modifier[HtmlElement] =
    // Tested outside the subscription: a row that a rule did not categorize must not subscribe to `rules`, or each rule reload runs the matcher for
    // every row and gets nothing.
    if !t.categorySource.contains(CategorySource.Rule) then emptyNode
    else
      child <-- rules.map { rs =>
        ruleOf(rs)(t) match {
          case Some(rule) =>
            button(
              tpe   := "button",
              cls   := "badge text-bg-info border-0",
              title := s"Categorized by rule “${rule.name}” — click to inspect",
              onClick --> { _ => onInspectRule(rule) },
              "rule",
            )
          // Only when the rule list of the page is older than the server's, since the engine keeps the two the same.
          case None       =>
            span(cls := "badge text-bg-secondary", title := "Set by a rule that no longer matches — reload to refresh the rule list", "rule?")
        }
      }
}
