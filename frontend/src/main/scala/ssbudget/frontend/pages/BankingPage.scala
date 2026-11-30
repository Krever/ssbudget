package ssbudget.frontend.pages

import com.raquo.laminar.api.L.*
import org.scalajs.dom
import ssbudget.frontend.components.{InlineEdit, Loading}
import ssbudget.frontend.services.{ApiClient, BankRenewal}
import ssbudget.frontend.util.{Formatting, MoneyFormatter}
import ssbudget.shared.api.{
  Aspsp,
  BankConnectionView,
  CreateAccount,
  CreateCardGroup,
  ImportTransactionsRequest,
  LinkAccountRequest,
  LinkCardGroupRequest,
  UpdateCardGroupLimit,
}
import ssbudget.shared.model.{
  Account,
  AccountId,
  AccountRole,
  BalanceSource,
  BankAccountLink,
  BankAccountLinkId,
  BankConnection,
  BankConnectionId,
  BankLinkTarget,
  CardGroup,
  CardGroupId,
  ConnectionHealth,
  ConnectionStatus,
  Currency,
  ImportItemStatus,
  ImportJob,
  ImportJobId,
  ImportJobItem,
  ImportJobStatus,
}

import scala.concurrent.ExecutionContext.Implicits.global
import scala.concurrent.Future
import java.time.Instant
import scala.util.{Failure, Success}

object BankingPage {

  def apply(apiClient: ApiClient): HtmlElement = {
    val connectionsVar = Var(List.empty[BankConnectionView])
    val accountsVar    = Var(List.empty[Account])
    val cardGroupsVar  = Var(List.empty[CardGroup])
    val aspspsVar      = Var(List.empty[Aspsp])
    val loadingVar     = Var(true)
    val errorVar       = Var(Option.empty[String])
    val successVar     = Var(Option.empty[String])
    val countryVar     = Var("PL")
    val aspspNameVar   = Var("")
    val connectingVar  = Var(false)
    val syncingVar     = Var(Set.empty[String])      // connection ids currently syncing balances
    val importingVar   = Var(Set.empty[String])      // connection ids currently importing transactions
    val jobsVar        = Var(List.empty[ImportJob])  // recent import/sync jobs (polled)
    val expandedJobs   = Var(Set.empty[ImportJobId]) // jobs whose per-account breakdown is expanded
    val showAllJobs    = Var(false)                  // false = only the most recent few runs (see importActivityRowCap)

    // A background import/sync run is in progress → start buttons should reflect it (the server also refuses overlapping runs).
    val anyJobRunning: Signal[Boolean] = jobsVar.signal.map(_.exists(_.status == ImportJobStatus.Running))

    // Poll the job list; when a run just finished, refresh connections + balances so the UI reflects new data.
    def refreshJobs(): Unit =
      apiClient.jobs.list().onComplete {
        case Success(js) =>
          val wasRunning = jobsVar.now().exists(_.status == ImportJobStatus.Running)
          val running    = js.exists(_.status == ImportJobStatus.Running)
          if wasRunning && !running then {
            // The job wrote balances and transactions on the server: what the data service holds is old now.
            ApiClient.dataChanged()
            loadConnections()
            loadAccounts()
          }
          jobsVar.set(js)
        case Failure(_)  => () // polling is best-effort
      }

    def loadConnections(): Unit =
      apiClient.banking.connections().onComplete {
        case Success(cs) =>
          connectionsVar.set(cs)
          loadingVar.set(false)
        case Failure(ex) =>
          errorVar.set(Some(s"Failed to load connections: ${ex.getMessage}"))
          loadingVar.set(false)
      }

    def loadCardGroups(): Unit =
      apiClient.banking.listCardGroups().onComplete {
        case Success(g)  => cardGroupsVar.set(g)
        case Failure(ex) => errorVar.set(Some(s"Failed to load card groups: ${ex.getMessage}"))
      }

    def loadAccounts(): Unit =
      apiClient.accounts.list().onComplete {
        case Success(a)  => accountsVar.set(a)
        case Failure(ex) => errorVar.set(Some(s"Failed to load accounts: ${ex.getMessage}"))
      }

    def loadAspsps(): Unit =
      apiClient.banking.listAspsps(Some(countryVar.now().trim.toUpperCase)).onComplete {
        case Success(a)  => aspspsVar.set(a)
        case Failure(ex) => errorVar.set(Some(s"Failed to load banks: ${ex.getMessage}"))
      }

    def connect(): Unit = {
      val name = aspspNameVar.now()
      if name.nonEmpty then {
        connectingVar.set(true)
        errorVar.set(None)
        BankRenewal.start(apiClient, List(BankRenewal.Bank(name, countryVar.now().trim.toUpperCase))) { ex =>
          connectingVar.set(false)
          errorVar.set(Some(s"Failed to start connection: ${ex.getMessage}"))
        }
      }
    }

    def renew(conn: BankConnection): Unit = {
      errorVar.set(None)
      BankRenewal.start(apiClient, List(BankRenewal.Bank.of(conn))) { ex =>
        errorVar.set(Some(s"Failed to start the bank login: ${ex.getMessage}"))
      }
    }

    def disconnect(id: BankConnectionId): Unit =
      apiClient.banking.disconnect(id).onComplete {
        case Success(_)  => loadConnections(); loadAccounts()
        case Failure(ex) => errorVar.set(Some(s"Failed to disconnect: ${ex.getMessage}"))
      }

    def link(linkId: BankAccountLinkId, target: BankLinkTarget): Unit = {
      errorVar.set(None)
      apiClient.banking.linkAccount(linkId, LinkAccountRequest(target)).onComplete {
        case Success(cs) => connectionsVar.set(cs); loadAccounts()
        case Failure(ex) => errorVar.set(Some(s"Failed to link account: ${ex.getMessage}"))
      }
    }

    def createAndLink(linkId: BankAccountLinkId, defaultName: String, currency: Currency): Unit = {
      errorVar.set(None)
      apiClient.accounts.create(CreateAccount(defaultName, currency, AccountRole.Spending)).onComplete {
        case Success(account) =>
          loadAccounts()
          link(linkId, BankLinkTarget.Account(account.id))
        case Failure(ex)      =>
          errorVar.set(Some(s"Failed to create account (${currency.code}): ${ex.getMessage}. Enable the currency in Settings first."))
      }
    }

    def createGroup(name: String, limitCents: Long, currency: String): Unit = {
      errorVar.set(None)
      apiClient.banking.createCardGroup(CreateCardGroup(name, limitCents, Currency(currency))).onComplete {
        case Success(_)  =>
          loadCardGroups()
          loadAccounts()
          successVar.set(Some(s"Card group '$name' created. Assign your cards to it below, then Sync."))
        case Failure(ex) => errorVar.set(Some(s"Failed to create card group: ${ex.getMessage}"))
      }
    }

    def deleteGroup(id: CardGroupId): Unit = {
      errorVar.set(None)
      apiClient.banking.deleteCardGroup(id).onComplete {
        case Success(_)  =>
          loadCardGroups()
          loadConnections()
          loadAccounts()
        case Failure(ex) => errorVar.set(Some(s"Failed to delete card group: ${ex.getMessage}"))
      }
    }

    def linkGroup(id: CardGroupId, accountId: Option[AccountId]): Unit = {
      errorVar.set(None)
      apiClient.banking.linkCardGroup(id, LinkCardGroupRequest(accountId)).onComplete {
        case Success(gs) => cardGroupsVar.set(gs); loadAccounts()
        case Failure(ex) => errorVar.set(Some(s"Failed to link card group: ${ex.getMessage}"))
      }
    }

    def setGroupLimit(id: CardGroupId, limitCents: Long): Unit = {
      errorVar.set(None)
      apiClient.banking.updateCardGroupLimit(id, UpdateCardGroupLimit(limitCents)).onComplete {
        case Success(gs) => cardGroupsVar.set(gs); loadAccounts()
        case Failure(ex) => errorVar.set(Some(s"Failed to update card group limit: ${ex.getMessage}"))
      }
    }

    def createAndLinkGroup(groupId: CardGroupId, name: String, currency: Currency): Unit = {
      errorVar.set(None)
      apiClient.accounts.create(CreateAccount(name, currency, AccountRole.Spending)).onComplete {
        case Success(account) =>
          loadAccounts()
          linkGroup(groupId, Some(account.id))
        case Failure(ex)      => errorVar.set(Some(s"Failed to create account: ${ex.getMessage}"))
      }
    }

    def sync(id: BankConnectionId): Unit = {
      syncingVar.update(_ + id.value)
      errorVar.set(None)
      successVar.set(None)
      apiClient.banking.sync(id).onComplete {
        case Success(cs) =>
          syncingVar.update(_ - id.value)
          connectionsVar.set(cs)
          loadAccounts()
          successVar.set(Some("Balances synced from the bank. Refresh the app to see them on the dashboard."))
        case Failure(ex) =>
          syncingVar.update(_ - id.value)
          errorVar.set(Some(s"Sync failed: ${ex.getMessage}"))
      }
    }

    // Both actions now kick off a background job and return immediately; progress/results show in the "Import activity" card (polled).
    def syncAll(): Unit = {
      errorVar.set(None)
      successVar.set(None)
      apiClient.banking.syncAll().onComplete {
        case Success(_)  => refreshJobs()
        case Failure(ex) => errorVar.set(Some(s"Couldn't start sync: ${ex.getMessage}"))
      }
    }

    def importTx(id: BankConnectionId, monthsBack: Option[Int]): Unit = {
      errorVar.set(None)
      successVar.set(None)
      apiClient.banking.importTransactions(id, ImportTransactionsRequest(monthsBack)).onComplete {
        case Success(_)  => refreshJobs()
        case Failure(ex) => errorVar.set(Some(s"Couldn't start import: ${ex.getMessage}"))
      }
    }

    div(
      cls := "container-fluid mt-3",
      onMountCallback { _ =>
        loadConnections()
        loadCardGroups()
        loadAccounts()
        loadAspsps()
        refreshJobs()
      },
      // While a job runs, the list is read every 2.5 s so that the run stays live. With no job it is read every 30 s only, to see a run that
      // was started somewhere else: before, an open page asked the server 24 times a minute for nothing.
      EventStream.periodic(2500) --> Observer[Int] { tick =>
        if jobsVar.now().exists(_.status == ImportJobStatus.Running) || tick % 12 == 0 then refreshJobs()
      },
      div(
        cls := "d-flex justify-content-between align-items-center mb-3",
        h4(cls := "mb-0", "Bank Connections"),
        button(
          cls  := "btn btn-primary",
          disabled <-- anyJobRunning.combineWith(connectionsVar.signal).map { case (running, conns) => running || conns.isEmpty },
          onClick --> { _ => syncAll() },
          child <-- anyJobRunning.map { running =>
            if running then span(span(cls := "spinner-border spinner-border-sm me-1"), "Syncing…")
            else span("↻ Sync all banks")
          },
        ),
      ),
      child.maybe <-- errorVar.signal.map(_.map { error =>
        div(
          cls := "alert alert-danger alert-dismissible",
          error,
          button(tpe := "button", cls := "btn-close", onClick --> { _ => errorVar.set(None) }),
        )
      }),
      child.maybe <-- successVar.signal.map(_.map { msg =>
        div(
          cls := "alert alert-success alert-dismissible",
          msg,
          button(tpe := "button", cls := "btn-close", onClick --> { _ => successVar.set(None) }),
        )
      }),
      // Two columns on a wide window. On the left the banks and their accounts, which is what the page is for. On the right the tools: what
      // the last runs did, the card groups, and the form for a new bank. As one column each table was as wide as the window, and an account
      // and its link were far apart. On a narrow window the right column goes below the left one.
      div(
        cls := "row g-3",
        div(
          cls := "col-xl-7",
          child <-- loadingVar.signal.map { loading =>
            if loading then div(cls := "text-center py-3", div(cls := "spinner-border text-primary"))
            else
              connectionsList(
                connectionsVar.signal,
                accountsVar.signal,
                cardGroupsVar.signal,
                syncingVar,
                importingVar,
                disconnect,
                sync,
                importTx,
                renew,
                link,
                createAndLink,
              )
          },
        ),
        div(
          cls := "col-xl-5",
          importActivityCard(jobsVar.signal, expandedJobs, showAllJobs),
          cardGroupsCard(
            cardGroupsVar.signal,
            connectionsVar.signal,
            accountsVar.signal,
            createGroup,
            deleteGroup,
            linkGroup,
            setGroupLimit,
            createAndLinkGroup,
          ),
          connectCard(countryVar, aspspNameVar, aspspsVar, connectingVar, loadAspsps, connect),
        ),
      ),
    )
  }

  /** How many past runs the Import activity card shows before the "Show all" toggle. The last handful answers "did my last sync work?"; the rest is
    * archaeology and would otherwise push the whole page down.
    */
  private val importActivityRowCap = 5

  /** Tracked import/sync runs (top level): the current run with live progress, plus history + stats. Each row expands into its per-account breakdown
    * (second level). Fed by a polled job list, capped to [[importActivityRowCap]] rows unless `showAll` is set.
    */
  private def importActivityCard(jobs: Signal[List[ImportJob]], expandedJobs: Var[Set[ImportJobId]], showAll: Var[Boolean]): HtmlElement = {
    // Jobs arrive newest-first, so the cap keeps the most recent runs — including the one that's currently running.
    val visibleJobs = jobs.combineWith(showAll.signal).map { case (js, all) => if all then js else js.take(importActivityRowCap) }
    div(
      cls := "card mb-4",
      div(
        cls := "card-header d-flex justify-content-between align-items-center",
        span("Import activity"),
        small(cls := "text-muted", child.text <-- jobs.map(statsSummary)),
      ),
      div(
        cls := "card-body p-0 table-responsive-md",
        // Current run banner (rebuilds as progress text updates).
        child <-- jobs.map(_.find(_.status == ImportJobStatus.Running)).map {
          case Some(j) =>
            div(
              cls := "px-3 py-2 border-bottom bg-light d-flex align-items-center",
              span(cls := "spinner-border spinner-border-sm me-2"),
              span(cls := "fw-semibold me-2", j.label),
              span(cls := "text-muted small", j.progress.getOrElse("working…")),
              span(cls := "ms-auto text-muted small font-monospace", s"${j.imported} imported · ${j.skipped} skipped"),
            )
          case None    => emptyNode
        },
        table(
          cls := "table table-sm mb-0 align-middle",
          thead(
            tr(
              th(cls := "ps-3", "Started"),
              th("Job"),
              th("Status"),
              th(cls := "text-end", "Imported"),
              th(cls := "text-end", "Skipped"),
              th(cls := "pe-3", "Accounts"),
            ),
          ),
          children <-- visibleJobs.split(_.id)((id, _, jobSignal) => jobTbody(id, jobSignal, expandedJobs)),
          child <-- jobs.map(js =>
            if js.isEmpty then tbody(
              tr(td(colSpan := 6, cls := "p-3 text-muted small", "No imports yet — use “Sync all banks”, or a connection’s “Import tx”.")),
            )
            else emptyNode,
          ),
        ),
      ),
      // Only worth a footer once something is actually hidden.
      child <-- jobs.map(_.size).combineWith(showAll.signal).distinct.map { case (total, all) =>
        if total <= importActivityRowCap then emptyNode
        else
          div(
            cls := "card-footer py-1 text-center",
            button(
              tpe := "button",
              cls := "btn btn-sm btn-link py-0 text-decoration-none",
              if all then "Show fewer" else s"Show all $total runs",
              onClick --> { _ => showAll.update(!_) },
            ),
          )
      },
    )
  }

  /** One job as its own <tbody>: a clickable summary row + (when expanded) a detail row with the per-account breakdown. */
  private def jobTbody(id: ImportJobId, job: Signal[ImportJob], expandedJobs: Var[Set[ImportJobId]]): HtmlElement =
    tbody(
      tr(
        cls := "table-row-clickable",
        cls := "clickable",
        onClick --> { _ => expandedJobs.update(s => if s.contains(id) then s - id else s + id) },
        td(
          cls  := "ps-3 text-muted small text-nowrap",
          span(cls := "me-1", child.text <-- expandedJobs.signal.map(s => if s.contains(id) then "▾" else "▸")),
          child.text <-- job.map(j => Formatting.formatDateTime(j.startedAt)),
        ),
        td(cls := "small", child.text <-- job.map(_.label)),
        td(child <-- job.map(statusBadge)),
        td(cls := "text-end font-monospace small", child.text <-- job.map(_.imported.toString)),
        td(cls := "text-end font-monospace small", child.text <-- job.map(_.skipped.toString)),
        td(cls := "pe-3 small", child <-- job.map(jobSummaryCell)),
      ),
      child <-- job.combineWith(expandedJobs.signal).map { case (j, expanded) =>
        if expanded.contains(id) then tr(td(colSpan := 6, cls := "p-0", detailPanel(j))) else emptyNode
      },
    )

  private def statusBadge(j: ImportJob): HtmlElement = j.status match {
    case ImportJobStatus.Running   => span(cls := "badge text-bg-secondary", "running")
    case ImportJobStatus.Succeeded =>
      if j.errors.nonEmpty then span(cls := "badge text-bg-warning", "done · warnings") else span(cls := "badge text-bg-success", "done")
    case ImportJobStatus.Failed    => span(cls := "badge text-bg-danger", "failed")
  }

  /** Summary shown in the collapsed row's "Accounts" column: account count + an issues badge when there are warnings/a failure. */
  private def jobSummaryCell(j: ImportJob): HtmlElement = {
    val issues = j.errors.size + j.message.size
    span(
      span(cls := "text-muted", s"${j.items.size} account(s)"),
      if issues > 0 then span(cls := "badge text-bg-warning ms-2", s"$issues issue(s)") else emptyNode,
    )
  }

  /** Expanded detail (second drill-down level): fatal message, the per-account items table, then connection-level warnings. */
  private def detailPanel(j: ImportJob): HtmlElement =
    div(
      cls := "p-3 bg-light table-responsive-md",
      j.message.map(m => div(cls := "text-danger small mb-2", s"Failed: $m")).getOrElse(emptyNode),
      if j.items.isEmpty then div(cls := "text-muted small", "No per-account activity recorded.")
      else
        table(
          cls                         := "table table-sm mb-2 bg-white",
          thead(
            tr(
              th("Bank"),
              th("Account"),
              th("Status"),
              th(cls := "text-end", "Imported"),
              th(cls := "text-end", "Skipped"),
              th("Error"),
            ),
          ),
          tbody(j.items.map(itemRow)),
        ),
      if j.errors.nonEmpty then div(cls := "small text-warning-emphasis", j.errors.map(e => div(s"⚠ $e"))) else emptyNode,
    )

  private def itemRow(it: ImportJobItem): HtmlElement =
    tr(
      td(cls := "small", it.connection),
      td(cls := "small", it.account),
      td(itemStatusBadge(it.status)),
      td(cls := "text-end font-monospace small", it.imported.toString),
      td(cls := "text-end font-monospace small", it.skipped.toString),
      td(cls := "small text-danger", it.error.getOrElse("")),
    )

  private def itemStatusBadge(status: ImportItemStatus): HtmlElement = status match {
    case ImportItemStatus.Pending => span(cls := "badge text-bg-light text-muted", "pending")
    case ImportItemStatus.Running => span(cls := "badge text-bg-secondary", "running")
    case ImportItemStatus.Done    => span(cls := "badge text-bg-success", "done")
    case ImportItemStatus.Failed  => span(cls := "badge text-bg-danger", "failed")
  }

  private def statsSummary(js: List[ImportJob]): String =
    js.find(_.status != ImportJobStatus.Running) match {
      case Some(j) =>
        val when   = Formatting.formatDateTime(j.finishedAt.getOrElse(j.startedAt))
        val issues = js.count(x => x.status != ImportJobStatus.Running && (x.message.isDefined || x.errors.nonEmpty))
        s"last run $when · ${j.imported} imported" + (if issues > 0 then s" · $issues with issues" else "")
      case None    => "no completed runs yet"
    }

  private def connectCard(
      countryVar: Var[String],
      aspspNameVar: Var[String],
      aspspsVar: Var[List[Aspsp]],
      connectingVar: Var[Boolean],
      loadAspsps: () => Unit,
      connect: () => Unit,
  ): HtmlElement =
    div(
      cls := "card mb-4",
      div(cls := "card-header", h5(cls := "mb-0", "Connect a bank")),
      div(
        cls   := "card-body",
        div(
          cls     := "row g-2 align-items-end",
          div(
            cls := "col-auto",
            label(cls := "form-label small mb-1", "Country"),
            input(
              cls     := "form-control",
              cls     := "mw-rem-6",
              controlled(value <-- countryVar.signal, onInput.mapToValue --> countryVar.writer),
              onBlur --> { _ => loadAspsps() },
            ),
          ),
          div(
            cls := "col",
            label(cls := "form-label small mb-1", "Bank"),
            select(
              cls     := "form-select",
              onChange.mapToValue --> aspspNameVar.writer,
              option(value := "", "Select a bank..."),
              children <-- aspspsVar.signal.map(_.map(a => option(value := a.name, a.name))),
            ),
          ),
          div(
            cls := "col-auto",
            button(
              cls := "btn btn-primary",
              disabled <-- connectingVar.signal.combineWith(aspspNameVar.signal).map { case (connecting, name) => connecting || name.isEmpty },
              child <-- connectingVar.signal.map { connecting =>
                if connecting then span(span(cls := "spinner-border spinner-border-sm me-2"), "Connecting...")
                else span("Connect")
              },
              onClick --> { _ => connect() },
            ),
          ),
        ),
        small(cls := "text-muted mt-2 d-block", "You'll be redirected to your bank to authorize access, then back here."),
      ),
    )

  private def cardGroupsCard(
      groups: Signal[List[CardGroup]],
      connections: Signal[List[BankConnectionView]],
      accounts: Signal[List[Account]],
      createGroup: (String, Long, String) => Unit,
      deleteGroup: CardGroupId => Unit,
      linkGroup: (CardGroupId, Option[AccountId]) => Unit,
      setGroupLimit: (CardGroupId, Long) => Unit,
      createAndLinkGroup: (CardGroupId, String, Currency) => Unit,
  ): HtmlElement = {
    val nameVar     = Var("")
    val limitVar    = Var("")
    val currencyVar = Var("PLN")
    val formErrorV  = Var(Option.empty[String])

    def submit(): Unit = {
      val name                        = nameVar.now().trim
      val limit: Either[String, Long] =
        if name.isEmpty then Left("Enter a group name.")
        else InlineEdit.parseCentsOpt(limitVar.now()).toRight("Enter a valid limit amount, e.g. 10000.").flatMap(CardGroup.validLimit)
      limit match {
        case Left(err)    => formErrorV.set(Some(err))
        case Right(cents) =>
          formErrorV.set(None)
          createGroup(name, cents, currencyVar.now().trim.toUpperCase)
          nameVar.set("")
          limitVar.set("")
      }
    }

    div(
      cls := "card mb-4",
      div(cls := "card-header", h5(cls := "mb-0", "Credit card groups (shared limit)")),
      div(
        cls   := "card-body",
        p(
          cls := "text-muted small",
          "Cards that share one credit limit. Remaining limit = sum of the cards' available balances − (cards − 1) × limit. " +
            "Link a group to one of your accounts (or create one) so the remaining limit counts toward your balance; assign your cards below, then Sync. " +
            "The bank does not report the limit: when it changes, edit it here.",
        ),
        child <-- groups.combineWith(connections).combineWith(accounts).map { case (gs, conns, accs) =>
          if gs.isEmpty then p(cls := "text-muted mb-3", "No card groups yet.")
          else
            div(
              cls                  := "table-responsive-md",
              table(
                cls := "table table-sm align-middle mb-3",
                thead(
                  tr(th("Group"), th(cls := "text-end", "Limit"), th(cls := "text-end", "Remaining"), th("Counts as"), th()),
                ),
                tbody(gs.map(g => cardGroupRow(g, conns, accs, deleteGroup, linkGroup, setGroupLimit, createAndLinkGroup))),
              ),
            )
        },
        // New group form
        div(
          cls := "row g-2 align-items-end",
          div(
            cls   := "col",
            label(cls := "form-label small mb-1", "Name"),
            input(cls := "form-control", placeholder := "e.g. PKO cards", controlled(value <-- nameVar.signal, onInput.mapToValue --> nameVar.writer)),
          ),
          div(
            cls   := "col-auto",
            label(cls     := "form-label small mb-1", "Shared limit"),
            input(
              cls         := "form-control",
              cls         := "mw-rem-9",
              placeholder := "10000",
              controlled(value <-- limitVar.signal, onInput.mapToValue --> limitVar.writer),
            ),
          ),
          div(
            cls   := "col-auto",
            label(cls := "form-label small mb-1", "Currency"),
            input(
              cls     := "form-control",
              cls     := "mw-rem-6",
              controlled(value <-- currencyVar.signal, onInput.mapToValue --> currencyVar.writer),
            ),
          ),
          div(cls := "col-auto", button(cls := "btn btn-outline-primary", "Add group", onClick --> { _ => submit() })),
        ),
        child.maybe <-- formErrorV.signal.map(_.map(e => div(cls := "text-danger small mt-2", e))),
      ),
    )
  }

  private def cardGroupRow(
      g: CardGroup,
      conns: List[BankConnectionView],
      accounts: List[Account],
      deleteGroup: CardGroupId => Unit,
      linkGroup: (CardGroupId, Option[AccountId]) => Unit,
      setGroupLimit: (CardGroupId, Long) => Unit,
      createAndLinkGroup: (CardGroupId, String, Currency) => Unit,
  ): HtmlElement = {
    val members    = conns.flatMap(_.accounts).filter(_.target == BankLinkTarget.CardGroupMember(g.id))
    val remaining  = g.remaining(members.flatMap(_.lastBalanceCents))
    val currentAcc = g.accountId.map(_.value).getOrElse("")
    // A group can mirror onto any spending account that isn't already driven by a different group.
    val linkable   = accounts.filter(a => a.role == AccountRole.Spending && (a.balanceSource != BalanceSource.CardGroup || g.accountId.contains(a.id)))
    tr(
      // The number of cards is a second line under the name, not a column: the card sits in the narrow column of the page.
      td(cls := "text-nowrap", g.name, span(cls := "ledger-sub", s"${members.size} ${if members.size == 1 then "card" else "cards"}")),
      td(
        cls  := "text-end",
        // Edit in place: the bank does not report the limit, so a change at the bank must be typed here. Saves on blur or Enter.
        div(
          cls := "d-inline-block",
          cls := "w-rem-6h",
          InlineEdit
            .moneyInput(Some(g.limitCents), placeholderText = "Limit")
            .amend(
              cls := "font-monospace",
              InlineEdit.commitOnEnter,
              onBlur --> { ev =>
                val in = ev.target.asInstanceOf[dom.html.Input]
                InlineEdit.parseCentsOpt(in.value).flatMap(c => CardGroup.validLimit(c).toOption) match {
                  case Some(c) => if c != g.limitCents then setGroupLimit(g.id, c)
                  case None    => in.value = InlineEdit.centsText(g.limitCents) // reject: show the stored limit again
                }
              },
            ),
        ),
      ),
      td(cls := "ledger-num", remaining.map(r => MoneyFormatter.formatSimple(r, g.currency)).getOrElse("— sync —")),
      td(
        div(
          cls := "d-flex gap-2 align-items-center",
          select(
            cls   := "form-select form-select-sm",
            value := currentAcc,
            onChange.mapToValue --> { v => linkGroup(g.id, if v.isEmpty then None else Some(AccountId(v))) },
            option(value := "", "— not linked —"),
            linkable.map(a => option(value := a.id.value, selected := (a.id.value == currentAcc), s"${a.name} (${a.currency.code})")),
          ),
          if g.accountId.isEmpty then button(
            cls := "btn btn-outline-success btn-sm text-nowrap",
            "Create & link",
            onClick --> { _ => createAndLinkGroup(g.id, g.name, g.currency) },
          )
          else emptyNode,
        ),
      ),
      td(cls := "text-end", Loading.confirmActionButton("Delete", () => Future.successful(deleteGroup(g.id)))),
    )
  }

  // The connections whose idle accounts are shown. Kept outside the card: a card is built again each time the connections load (after a link,
  // after a sync), and a fold that was opened must stay open.
  private val shownIdle = Var(Set.empty[String])

  private def connectionsList(
      connections: Signal[List[BankConnectionView]],
      accounts: Signal[List[Account]],
      cardGroups: Signal[List[CardGroup]],
      syncingVar: Var[Set[String]],
      importingVar: Var[Set[String]],
      disconnect: BankConnectionId => Unit,
      sync: BankConnectionId => Unit,
      importTx: (BankConnectionId, Option[Int]) => Unit,
      renew: BankConnection => Unit,
      link: (BankAccountLinkId, BankLinkTarget) => Unit,
      createAndLink: (BankAccountLinkId, String, Currency) => Unit,
  ): HtmlElement =
    div(
      child <-- connections.combineWith(accounts).combineWith(cardGroups).map { case (conns, accs, groups) =>
        if conns.isEmpty then p(cls := "text-muted", "No banks connected yet.")
        else div(conns.map(v => connectionCard(v, accs, groups, syncingVar, importingVar, disconnect, sync, importTx, renew, link, createAndLink)))
      },
    )

  private def connectionCard(
      view: BankConnectionView,
      accounts: List[Account],
      cardGroups: List[CardGroup],
      syncingVar: Var[Set[String]],
      importingVar: Var[Set[String]],
      disconnect: BankConnectionId => Unit,
      sync: BankConnectionId => Unit,
      importTx: (BankConnectionId, Option[Int]) => Unit,
      renew: BankConnection => Unit,
      link: (BankAccountLinkId, BankLinkTarget) => Unit,
      createAndLink: (BankAccountLinkId, String, Currency) => Unit,
  ): HtmlElement = {
    val conn      = view.connection
    val health    = conn.health(Instant.now())
    val monthsVar = Var("0") // "0" = incremental (new only); otherwise months to backfill

    // A bank gives every currency pocket and every old sub-account as an account. One that is not linked and holds nothing is noise in the
    // table (a multi-currency account alone gives six of them), so those fold into one line, as the small balances of the Dashboard do.
    def idle(l: BankAccountLink): Boolean = l.target == BankLinkTarget.Unlinked && l.lastBalanceCents.forall(_ == 0L)
    val (folded, shown)                   = view.accounts.partition(idle)
    def rowOf(l: BankAccountLink)         = accountRow(l, accounts, cardGroups, link, createAndLink)

    div(
      cls                    := "card mb-3",
      dataAttr("connection") := conn.aspspName,
      // The header is the bank: its name, what state the access is in, and what can be done with the whole connection.
      div(
        cls := "card-header d-flex flex-wrap justify-content-between align-items-center gap-2",
        div(
          span(cls := "fw-semibold", conn.aspspName),
          span(cls := "text-muted small ms-2", conn.aspspCountry),
          // "Active" is the usual state and says nothing; only another state gets a mark.
          if conn.status == ConnectionStatus.Active then emptyNode else span(cls := "ms-2", statusBadge(conn.status)),
          consentNote(conn, health),
          view.accounts
            .flatMap(_.lastSyncedAt)
            .maxOption
            .map(t => small(cls := "text-muted ms-2", s"· synced ${Formatting.formatDateTime(t)}"))
            .getOrElse(emptyNode),
        ),
        div(
          cls := "d-flex flex-wrap align-items-center gap-2",
          div(
            cls := "input-group input-group-sm",
            cls := "w-auto",
            select(
              cls := "form-select form-select-sm",
              onChange.mapToValue --> monthsVar.writer,
              option(value := "0", "New only"),
              option(value := "1", "1 month"),
              option(value := "3", "3 months"),
              option(value := "6", "6 months"),
              option(value := "12", "12 months"),
            ),
            button(
              cls := "btn btn-outline-secondary text-nowrap",
              disabled <-- importingVar.signal.map(_.contains(conn.id.value)),
              child <-- importingVar.signal.map(_.contains(conn.id.value)).map { importing =>
                if importing then span(span(cls := "spinner-border spinner-border-sm me-1"), "Importing...")
                else span("Import tx")
              },
              onClick --> { _ =>
                val m = monthsVar.now()
                importTx(conn.id, if m == "0" then None else Some(m.toInt))
              },
            ),
          ),
          div(
            cls := "btn-group btn-group-sm",
            button(
              cls := "btn btn-outline-primary",
              disabled <-- syncingVar.signal.map(_.contains(conn.id.value)),
              child <-- syncingVar.signal.map(_.contains(conn.id.value)).map { syncing =>
                if syncing then span(span(cls := "spinner-border spinner-border-sm me-1"), "Syncing...")
                else span("Sync balances")
              },
              onClick --> { _ => sync(conn.id) },
            ),
            if health != ConnectionHealth.Ok then button(
              cls   := "btn btn-warning",
              title := "Log in to the bank again; history and links are kept",
              "Renew",
              onClick --> { _ => renew(conn) },
            )
            else emptyNode,
            Loading.confirmActionButton(
              "Disconnect",
              () => Future.successful(disconnect(conn.id)),
              btnClass = "btn btn-outline-danger",
              hint = "Removes the connection and its links; the transactions that came through it stay",
            ),
          ),
        ),
      ),
      if view.accounts.isEmpty then emptyNode
      else
        div(
          cls := "card-body p-0 table-responsive-md",
          table(
            cls := "table table-sm align-middle mb-0 accounts-ledger",
            thead(tr(th("Bank account"), th(cls := "text-end", "Balance"), th(cls := "w-pct-42", "Counts as"))),
            tbody(
              shown.map(rowOf),
              children <-- shownIdle.signal.map(_.contains(conn.id.value)).map { open =>
                if folded.isEmpty then Nil
                else {
                  val toggle = tr(
                    td(
                      colSpan := 3,
                      button(
                        tpe              := "button",
                        cls              := "btn btn-link btn-sm p-0 text-muted",
                        dataAttr("fold") := "idle",
                        if open then "hide them"
                        else s"${folded.size} more ${if folded.size == 1 then "account" else "accounts"} with no balance and no link",
                        onClick --> { _ => shownIdle.update(set => if open then set - conn.id.value else set + conn.id.value) },
                      ),
                    ),
                  )
                  if open then folded.map(rowOf) :+ toggle else List(toggle)
                }
              },
            ),
          ),
        ),
    )
  }

  // The <select> value is a view-layer token; the wire model is the typed BankLinkTarget.
  private def targetToValue(t: BankLinkTarget): String = t match {
    case BankLinkTarget.Unlinked            => ""
    case BankLinkTarget.Account(id)         => s"acc:${id.value}"
    case BankLinkTarget.CardGroupMember(id) => s"grp:${id.value}"
  }

  private def valueToTarget(v: String): BankLinkTarget =
    if v.startsWith("acc:") then BankLinkTarget.Account(AccountId(v.drop(4)))
    else if v.startsWith("grp:") then BankLinkTarget.CardGroupMember(CardGroupId(v.drop(4)))
    else BankLinkTarget.Unlinked

  private def accountRow(
      l: BankAccountLink,
      accounts: List[Account],
      cardGroups: List[CardGroup],
      link: (BankAccountLinkId, BankLinkTarget) => Unit,
      createAndLink: (BankAccountLinkId, String, Currency) => Unit,
  ): HtmlElement = {
    val title                                 = l.label
    val currentVal                            = targetToValue(l.target)
    // Offer only targets in the bank account's currency (all of them when the bank does not report one).
    // The current target stays in the list, so an existing link with a different currency still shows.
    def fits(c: Currency, isCurrent: Boolean) = isCurrent || l.currency.forall(_ == c)
    // A bank account cannot link to a card-group's own mirror account.
    val linkable                              = accounts.filter(a => a.balanceSource != BalanceSource.CardGroup && fits(a.currency, l.target == BankLinkTarget.Account(a.id)))
    val groups                                = cardGroups.filter(g => fits(g.currency, l.target == BankLinkTarget.CardGroupMember(g.id)))

    val balanceCell: Node = (l.lastBalanceCents, l.lastBalanceCurrency.orElse(l.currency)) match {
      case (Some(cents), cur) => MoneyFormatter.formatSimple(cents, cur.getOrElse(Currency.PLN))
      case (None, cur)        => span(cls := "text-muted", s"not synced${cur.fold("")(c => s" · ${c.code}")}")
    }

    // The second line of the name: what tells this account from the others of the same owner (the product, the IBAN).
    val details = List(l.product.filter(p => !l.name.contains(p)), l.iban).flatten

    tr(
      td(
        title,
        if details.isEmpty then emptyNode else span(cls := "ledger-sub font-monospace", details.mkString(" · ")),
      ),
      td(cls := "ledger-num", balanceCell),
      td(
        div(
          cls := "d-flex gap-2 align-items-center",
          select(
            cls   := "form-select form-select-sm",
            value := currentVal,
            onChange.mapToValue --> { v => link(l.id, valueToTarget(v)) },
            option(value := "", "— not linked —"),
            linkable.map { a =>
              val v      = targetToValue(BankLinkTarget.Account(a.id))
              val prefix = a.role match {
                case AccountRole.Spending   => ""
                case AccountRole.Savings    => "Savings: "
                case AccountRole.Investment => "Investment: "
                case AccountRole.Holding    => "On hold: "
              }
              val label  = s"$prefix${a.name} (${a.currency.code})"
              option(value := v, selected := (v == currentVal), label)
            },
            groups.map { g =>
              val v = targetToValue(BankLinkTarget.CardGroupMember(g.id))
              option(value := v, selected := (v == currentVal), s"Card group: ${g.name}")
            },
          ),
          if l.target == BankLinkTarget.Unlinked then button(
            cls := "btn btn-outline-success btn-sm text-nowrap",
            "Create & link",
            onClick --> { _ => createAndLink(l.id, title, l.currency.getOrElse(Currency.PLN)) },
          )
          else emptyNode,
        ),
      ),
    )
  }

  /** The consent end date, coloured by how soon a new login is due. */
  private def consentNote(conn: BankConnection, health: ConnectionHealth): Node = {
    val date = conn.validUntil.map(Formatting.formatIso)
    health match {
      case ConnectionHealth.NeedsRenewal   =>
        small(cls := "text-danger ms-2", date.fold("Access ended")(d => s"Access ended $d"), " — renew to sync again")
      case ConnectionHealth.ExpiresSoon(d) =>
        small(cls := "text-warning-emphasis ms-2", s"Access ends ${date.getOrElse("")} ($d ${if d == 1 then "day" else "days"} left)")
      case ConnectionHealth.Ok             => date.fold(emptyNode)(d => small(cls := "text-muted ms-2", s"Valid until $d"))
    }
  }

  private def statusBadge(status: ConnectionStatus): HtmlElement = {
    val (cls0, label) = status match {
      case ConnectionStatus.Active  => ("text-bg-success", "Active")
      case ConnectionStatus.Pending => ("text-bg-warning", "Pending")
      case ConnectionStatus.Expired => ("text-bg-secondary", "Expired")
      case ConnectionStatus.Revoked => ("text-bg-danger", "Revoked")
    }
    span(cls := s"badge $cls0", label)
  }
}
