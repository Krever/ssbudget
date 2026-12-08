package ssbudget.frontend.components

import com.raquo.laminar.api.L.*
import ssbudget.frontend.services.{ApiClient, DataService}
import ssbudget.frontend.{Page, Router}
import ssbudget.shared.api.{CategoryFilter, SetNoteRequest}
import ssbudget.shared.model.{BankTransaction, BankTransactionId, Category, CategoryId, CategorySource, ClassificationRule, TagSummary}

import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}

/** "Recent transactions" on the Dashboard: the newest transactions of all categories, newest first, up to fifty. It is THE place to categorize. Each
  * row is the full row of the Transactions page ([[TransactionRow]]): the category, "+ rule", the note, the tags.
  *
  * One switch in the header, "Uncategorized only", shows only the transactions still waiting for a category: the backlog. Its label always has the
  * size of the backlog, so it shows that something waits also when the switch is off. The switch starts off each time the Dashboard opens. There are
  * no other filters; the Transactions page has them.
  *
  * The card is always there. With nothing to show it says so, so that it is always in the same place.
  */
object RecentTransactionsCard {

  /** The most rows to show. The rest are on the Transactions page, which the header and the footer link to. */
  private val PageSize = 50

  private val dataService = DataService.instance

  /** The category and the lists go through [[DataService]], so the figures above the card stay in step. The note and the rules go through
    * `apiClient`: they change no figure.
    */
  def apply(apiClient: ApiClient): HtmlElement = {
    val onlyUncategorized = Var(false)
    val txVar             = Var(List.empty[BankTransaction])
    val totalVar          = Var(0) // all that match the switch, of which the rows are the newest PageSize
    val backlogVar        = Var(0) // the uncategorized transactions, whatever the switch
    val loadedVar         = Var(false)
    val rulesVar          = Var(List.empty[ClassificationRule])
    val ruleModalState    = Var(Option.empty[RuleModal.Seed])
    val tagsVar           = Var(List.empty[TagSummary])

    // Every category, from the same load the rest of the Dashboard is drawn from.
    val cats: Signal[List[Category]] = dataService.categorySummaries.map(_.map(_.category))

    // With the switch on, the rows and the size of the backlog come from one read. With it off, a second read of one row gives the backlog.
    def loadTransactions(): Unit = {
      val only = onlyUncategorized.now()
      dataService.recentTransactions(PageSize, only).onComplete {
        // One transaction, so the card renders its rows and its count together. A reply for the other state of the switch is too late: drop it.
        case Success(r) if onlyUncategorized.now() == only =>
          if only then Var.set(txVar -> r.items, totalVar -> r.total, backlogVar -> r.total, loadedVar -> true)
          else Var.set(txVar         -> r.items, totalVar -> r.total, loadedVar  -> true)
        case _                                             => () // a failed load leaves the card as it was rather than showing an error
      }
      if !only then dataService.recentTransactions(1, uncategorizedOnly = true).onComplete {
        case Success(r) => backlogVar.set(r.total)
        case Failure(_) => ()
      }
    }

    def loadRules(): Unit =
      apiClient.rules.list().onComplete {
        case Success(r) => rulesVar.set(r)
        case Failure(_) => () // without the rules there is no rule badge; nothing else depends on them here
      }

    def loadTags(): Unit =
      apiClient.tags.list().onComplete {
        case Success(ts) => tagsVar.set(ts)
        case Failure(_)  => () // without the tags the chips are empty; the rest of the card works
      }

    def patch(updated: BankTransaction): Unit = txVar.update(_.map(t => if t.id == updated.id then updated else t))

    // With the switch on, a category takes the row out of the backlog: drop it at once, then load again to bring the next one up and keep the
    // count true. With it off, the row stays and shows its new category at once. On a failure the load puts the row back as it was.
    def setCategory(id: BankTransactionId, categoryId: Option[CategoryId]): Unit =
      if onlyUncategorized.now() then {
        if categoryId.isDefined then {
          txVar.update(_.filterNot(_.id == id))
          dataService.setTransactionCategory(id, categoryId).onComplete(_ => loadTransactions())
        }
      } else {
        txVar.update(_.map { t =>
          if t.id == id then t.copy(categoryId = categoryId, categorySource = categoryId.map(_ => CategorySource.Manual)) else t
        })
        dataService.setTransactionCategory(id, categoryId).onComplete(_ => loadTransactions())
      }

    // A note does not take the row out of the backlog: the row stays, with its note.
    def setNote(id: BankTransactionId, note: Option[String]): Unit =
      apiClient.transactions.setNote(id, SetNoteRequest(note)).foreach(patch)

    val ctx = TransactionRow.Context(
      cats = cats,
      rules = rulesVar.signal,
      accountLabel = identity,
      apiClient = apiClient,
      setCategory = setCategory,
      setNote = setNote,
      openRule = seed => ruleModalState.set(Some(seed)),
      onCategoryCreated = () => { val _ = dataService.initialize(); () },
      showAccountAndStatus = false,
      tags = tagsVar.signal,
      // A tag does not take the row out of the backlog: the row stays, with its tag.
      onTagsChanged = updated => { patch(updated); loadTags() },
    )

    div(
      cls := "card mb-3",
      onMountCallback { _ => loadTransactions(); loadRules(); loadTags() },
      div(
        cls := "card-header py-2 d-flex flex-wrap justify-content-between align-items-center gap-2",
        span("Recent transactions"),
        div(
          cls := "d-flex align-items-center gap-3",
          div(
            cls := "form-check form-switch mb-0",
            input(
              cls    := "form-check-input",
              tpe    := "checkbox",
              idAttr := "onlyUncategorized",
              checked <-- onlyUncategorized.signal,
              onChange.mapToChecked --> { on => onlyUncategorized.set(on); loadedVar.set(false); loadTransactions() },
            ),
            label(
              cls    := "form-check-label small",
              forId  := "onlyUncategorized",
              child.text <-- backlogVar.signal.map(n => s"Uncategorized only ($n)"),
            ),
          ),
          a(cls := "small text-muted text-decoration-none", Router.linkTo(Page.Transactions()), "all transactions →"),
        ),
      ),
      div(
        // No `table-responsive`: a box that scrolls would cut off the category and tag lists. Below `md` each row wraps instead (`tx-table`).
        cls := "card-body p-0",
        child <-- txVar.signal
          .combineWith(loadedVar.signal)
          .combineWith(onlyUncategorized.signal)
          .map { case (txs, loaded, only) => Option.when(loaded && txs.isEmpty)(only) }
          .distinct
          .map {
            case Some(true)  => div(cls := "text-muted small px-3 py-2", "Nothing to categorize")
            case Some(false) => div(cls := "text-muted small px-3 py-2", "No transactions")
            case None        =>
              table(
                cls := "table table-sm table-hover align-middle mb-0 tx-table",
                // Keyed by the whole transaction: a changed row (a note) is made again, and the others, with anything half typed in them, stay.
                tbody(children <-- txVar.signal.split(identity)((_, t, _) => TransactionRow(t, ctx))),
              )
          },
      ),
      // The rest of the backlog is on the Transactions page. With the switch off, "all transactions →" in the header is the way to the rest.
      child.maybe <-- txVar.signal.combineWith(totalVar.signal).combineWith(onlyUncategorized.signal).map { case (txs, total, only) =>
        Option.when(only && total > txs.size && txs.nonEmpty)(
          div(
            cls := "card-footer py-2 small",
            a(
              cls := "text-muted",
              Router.linkTo(Page.Transactions(category = Some(CategoryFilter.Uncategorized))),
              s"${total - txs.size} more on the Transactions page",
            ),
          ),
        )
      },
      // A saved rule categorizes this row and usually others with it, so the whole list is loaded again rather than the one row changed — and
      // the budgets those transactions now count towards are read again with it.
      RuleModal(
        ruleModalState,
        cats,
        apiClient,
        () => { val _ = dataService.initialize(); loadRules(); loadTransactions() },
        () => { val _ = dataService.initialize(); () },
      ),
    )
  }
}
