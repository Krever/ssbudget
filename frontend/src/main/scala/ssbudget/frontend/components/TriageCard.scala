package ssbudget.frontend.components

import com.raquo.laminar.api.L.*
import ssbudget.frontend.services.{ApiClient, DataService}
import ssbudget.frontend.{Page, Router}
import ssbudget.shared.api.{CategoryFilter, SetNoteRequest}
import ssbudget.shared.model.{BankTransaction, BankTransactionId, Category, CategoryId, ClassificationRule, TagSummary}

import scala.concurrent.ExecutionContext.Implicits.global
import scala.util.{Failure, Success}

/** The inbox: the uncategorized transactions, newest first, on the Dashboard. It is THE place to categorize. Each row is the full row of the
  * Transactions page ([[TransactionRow]]): the category, "+ rule", the note, the tags. There are no filters; the Transactions page has them.
  *
  * The card is always there. With nothing to categorize it says so, so that it is always in the same place.
  */
object TriageCard {

  /** The most rows to show. The rest are on the Transactions page, which the footer links to. */
  private val PageSize = 50

  private val dataService = DataService.instance

  /** The category and the backlog go through [[DataService]], so the figures above the card stay in step. The note and the rules go through
    * `apiClient`: they change no figure.
    */
  def apply(apiClient: ApiClient): HtmlElement = {
    val txVar          = Var(List.empty[BankTransaction])
    val totalVar       = Var(0) // the whole backlog, of which the rows are the newest PageSize
    val loadedVar      = Var(false)
    val rulesVar       = Var(List.empty[ClassificationRule])
    val ruleModalState = Var(Option.empty[RuleModal.Seed])
    val tagsVar        = Var(List.empty[TagSummary])

    // Every category, from the same load the rest of the Dashboard is drawn from.
    val cats: Signal[List[Category]] = dataService.categorySummaries.map(_.map(_.category))

    def loadTransactions(): Unit =
      dataService.uncategorizedTransactions(PageSize).onComplete {
        // One transaction, so the card renders its rows and its count together.
        case Success(r) => Var.set(txVar -> r.items, totalVar -> r.total, loadedVar -> true)
        case Failure(_) => () // a failed load leaves the card as it was rather than showing an error on the Dashboard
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

    // A category takes the row out of the backlog: drop it at once, then load again to bring the next one up and keep the count true. On a
    // failure the load puts the row back.
    def setCategory(id: BankTransactionId, categoryId: Option[CategoryId]): Unit =
      if categoryId.isDefined then {
        txVar.update(_.filterNot(_.id == id))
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
        cls := "card-header py-2 d-flex justify-content-between align-items-center",
        span("To categorize", child.text <-- totalVar.signal.map(n => s" ($n)")),
        a(cls := "small text-muted text-decoration-none", Router.linkTo(Page.Transactions()), "all transactions →"),
      ),
      div(
        // No `table-responsive`: a box that scrolls would cut off the category and tag lists. Below `md` each row wraps instead (`tx-table`).
        cls := "card-body p-0",
        child <-- txVar.signal
          .combineWith(loadedVar.signal)
          .map { case (txs, loaded) => loaded && txs.isEmpty }
          .distinct
          .map { empty =>
            if empty then div(cls := "text-muted small px-3 py-2", "Nothing to categorize")
            else
              table(
                cls               := "table table-sm table-hover align-middle mb-0 tx-table",
                // Keyed by the whole transaction: a changed row (a note) is made again, and the others, with anything half typed in them, stay.
                tbody(children <-- txVar.signal.split(identity)((_, t, _) => TransactionRow(t, ctx))),
              )
          },
      ),
      child.maybe <-- txVar.signal.combineWith(totalVar.signal).map { case (txs, total) =>
        Option.when(total > txs.size && txs.nonEmpty)(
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
      // A saved rule categorizes this row and usually others with it, so the whole backlog is loaded again rather than the one row dropped — and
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
