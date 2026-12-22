package ssbudget.shared.api

import sttp.tapir.*
import sttp.tapir.json.circe.*
import ssbudget.shared.model.*
import ssbudget.shared.api.TapirCodecs.given
import ssbudget.shared.api.TapirSchemas.given

import java.time.LocalDate

object Endpoints {

  /** Secured endpoint type with optional session cookie, string error, and any effect. */
  type Secured[I, O] = Endpoint[Option[String], I, ApiError, O, Any]

  /** Client endpoint type without security input (browser sends cookies automatically). */
  type Client[I, O] = Endpoint[Unit, I, ApiError, O, Any]

  private val baseEndpoint = endpoint.in("api")

  // All data endpoints require authentication
  private val secureEndpoint = baseEndpoint.securityIn(AuthEndpoints.sessionCookie)

  object accounts {
    val list: Secured[Unit, List[Account]] =
      secureEndpoint.get
        .in("accounts")
        .out(jsonBody[List[Account]])
        .errorOut(ApiError.output)

    val create: Secured[CreateAccount, Account] =
      secureEndpoint.post
        .in("accounts")
        .in(jsonBody[CreateAccount])
        .out(jsonBody[Account])
        .errorOut(ApiError.output)

    val update: Secured[(AccountId, UpdateAccount), Account] =
      secureEndpoint.put
        .in("accounts" / path[AccountId]("id"))
        .in(jsonBody[UpdateAccount])
        .out(jsonBody[Account])
        .errorOut(ApiError.output)

    val updateBalance: Secured[(AccountId, UpdateAccountBalance), Account] =
      secureEndpoint.put
        .in("accounts" / path[AccountId]("id") / "balance")
        .in(jsonBody[UpdateAccountBalance])
        .out(jsonBody[Account])
        .errorOut(ApiError.output)

    val delete: Secured[AccountId, Unit] =
      secureEndpoint.delete
        .in("accounts" / path[AccountId]("id"))
        .errorOut(ApiError.output)
  }

  object savings {
    // Balance at the current period's start per savings account (see AccountPeriodBaseline); accounts with no recorded history are omitted.
    val periodBaselines: Secured[Unit, List[AccountPeriodBaseline]] =
      secureEndpoint.get.in("savings" / "period-baselines").out(jsonBody[List[AccountPeriodBaseline]]).errorOut(ApiError.output)
  }

  object periods {
    val list: Secured[Unit, List[Period]] =
      secureEndpoint.get
        .in("periods")
        .out(jsonBody[List[Period]])
        .errorOut(ApiError.output)

    /** Close the open period and start the next one. `asOf` is the day the new period starts; without it, it starts now. */
    val startNew: Secured[Option[LocalDate], Period] =
      secureEndpoint.post
        .in("periods" / "start")
        .in(query[Option[LocalDate]]("asOf"))
        .out(jsonBody[Period])
        .errorOut(ApiError.output)

    /** Correct a period's expected end. Returns the updated period so the client can just replace its copy. */
    val setExpectedEnd: Secured[(PeriodId, SetPeriodExpectedEndRequest), Period] =
      secureEndpoint.put
        .in("periods" / path[PeriodId]("id") / "expected-end")
        .in(jsonBody[SetPeriodExpectedEndRequest])
        .out(jsonBody[Period])
        .errorOut(ApiError.output)

    /** Set how much a period plans to move to savings. Returns the updated period. */
    val setPlannedSaving: Secured[(PeriodId, SetPeriodPlannedSavingRequest), Period] =
      secureEndpoint.put
        .in("periods" / path[PeriodId]("id") / "planned-saving")
        .in(jsonBody[SetPeriodPlannedSavingRequest])
        .out(jsonBody[Period])
        .errorOut(ApiError.output)

    /** Write or remove the note of a period, open or closed. Returns the updated period. */
    val setNote: Secured[(PeriodId, SetPeriodNoteRequest), Period] =
      secureEndpoint.put
        .in("periods" / path[PeriodId]("id") / "note")
        .in(jsonBody[SetPeriodNoteRequest])
        .out(jsonBody[Period])
        .errorOut(ApiError.output)

    /** Per-period retrospective, newest first. `limit` caps how many periods are summarized (each costs a few aggregate queries). */
    val summaries: Secured[Option[Int], List[PeriodSummary]] =
      secureEndpoint.get
        .in("periods" / "summaries")
        .in(query[Option[Int]]("limit"))
        .out(jsonBody[List[PeriodSummary]])
        .errorOut(ApiError.output)

    /** The daily free-money terms of every recorded day, oldest first. The client groups them by period and draws the trend. */
    val freeMoneyHistory: Secured[Unit, FreeMoneyHistory] =
      secureEndpoint.get
        .in("periods" / "free-money-history")
        .out(jsonBody[FreeMoneyHistory])
        .errorOut(ApiError.output)

    /** The Dashboard of a closed period, as of the end of its last day. */
    val dashboard: Secured[PeriodId, PeriodDashboard] =
      secureEndpoint.get
        .in("periods" / path[PeriodId]("id") / "dashboard")
        .out(jsonBody[PeriodDashboard])
        .errorOut(ApiError.output)
  }

  object banking {
    val listAspsps: Secured[Option[String], List[Aspsp]] =
      secureEndpoint.get
        .in("banking" / "aspsps")
        .in(query[Option[String]]("country"))
        .out(jsonBody[List[Aspsp]])
        .errorOut(ApiError.output)

    val connect: Secured[ConnectBankRequest, ConnectBankResponse] =
      secureEndpoint.post
        .in("banking" / "connect")
        .in(jsonBody[ConnectBankRequest])
        .out(jsonBody[ConnectBankResponse])
        .errorOut(ApiError.output)

    val callback: Secured[BankCallbackRequest, BankConnectionView] =
      secureEndpoint.post
        .in("banking" / "callback")
        .in(jsonBody[BankCallbackRequest])
        .out(jsonBody[BankConnectionView])
        .errorOut(ApiError.output)

    val connections: Secured[Unit, List[BankConnectionView]] =
      secureEndpoint.get
        .in("banking" / "connections")
        .out(jsonBody[List[BankConnectionView]])
        .errorOut(ApiError.output)

    val disconnect: Secured[BankConnectionId, Unit] =
      secureEndpoint.delete
        .in("banking" / "connections" / path[BankConnectionId]("id"))
        .errorOut(ApiError.output)

    val linkAccount: Secured[(BankAccountLinkId, LinkAccountRequest), List[BankConnectionView]] =
      secureEndpoint.post
        .in("banking" / "links" / path[BankAccountLinkId]("linkId") / "account")
        .in(jsonBody[LinkAccountRequest])
        .out(jsonBody[List[BankConnectionView]])
        .errorOut(ApiError.output)

    val sync: Secured[BankConnectionId, List[BankConnectionView]] =
      secureEndpoint.post
        .in("banking" / "connections" / path[BankConnectionId]("id") / "sync")
        .out(jsonBody[List[BankConnectionView]])
        .errorOut(ApiError.output)

    /** Kick off a background "sync balances + import transactions across all connections" run; returns the tracked job immediately. */
    val syncAll: Secured[Unit, ImportJob] =
      secureEndpoint.post
        .in("banking" / "sync-all")
        .out(jsonBody[ImportJob])
        .errorOut(ApiError.output)

    val listCardGroups: Secured[Unit, List[CardGroup]] =
      secureEndpoint.get.in("banking" / "card-groups").out(jsonBody[List[CardGroup]]).errorOut(ApiError.output)

    val createCardGroup: Secured[CreateCardGroup, CardGroup] =
      secureEndpoint.post.in("banking" / "card-groups").in(jsonBody[CreateCardGroup]).out(jsonBody[CardGroup]).errorOut(ApiError.output)

    val deleteCardGroup: Secured[CardGroupId, Unit] =
      secureEndpoint.delete.in("banking" / "card-groups" / path[CardGroupId]("id")).errorOut(ApiError.output)

    val linkCardGroup: Secured[(CardGroupId, LinkCardGroupRequest), List[CardGroup]] =
      secureEndpoint.post
        .in("banking" / "card-groups" / path[CardGroupId]("id") / "account")
        .in(jsonBody[LinkCardGroupRequest])
        .out(jsonBody[List[CardGroup]])
        .errorOut(ApiError.output)

    val updateCardGroupLimit: Secured[(CardGroupId, UpdateCardGroupLimit), List[CardGroup]] =
      secureEndpoint.put
        .in("banking" / "card-groups" / path[CardGroupId]("id") / "limit")
        .in(jsonBody[UpdateCardGroupLimit])
        .out(jsonBody[List[CardGroup]])
        .errorOut(ApiError.output)

    // Kicks off a background import and returns the tracked job immediately (Running). Poll `jobs.get` for progress/result.
    val importTransactions: Secured[(BankConnectionId, ImportTransactionsRequest), ImportJob] =
      secureEndpoint.post
        .in("banking" / "connections" / path[BankConnectionId]("id") / "import-transactions")
        .in(jsonBody[ImportTransactionsRequest])
        .out(jsonBody[ImportJob])
        .errorOut(ApiError.output)
  }

  object jobs {
    val list: Secured[Unit, List[ImportJob]] =
      secureEndpoint.get.in("jobs").out(jsonBody[List[ImportJob]]).errorOut(ApiError.output)

    val get: Secured[ImportJobId, ImportJob] =
      secureEndpoint.get.in("jobs" / path[ImportJobId]("id")).out(jsonBody[ImportJob]).errorOut(ApiError.output)
  }

  object transactions {
    // Filtering/sorting/capping happen server-side: the browser can't hold thousands of rows. `category` = "all" | "uncategorized" | a categoryId.
    // `q` is the free-text box: diacritic-insensitive, typo-tolerant, ANDed across whitespace-separated terms, and ANDed with the other filters.
    val list: Secured[
      (
          Option[String],
          Option[String],
          Option[String],
          Option[Boolean],
          Option[String],
          Option[Boolean],
          Option[Int],
          Option[String],
          Option[String],
          Option[String],
      ),
      TransactionListResponse,
    ] =
      secureEndpoint.get
        .in("transactions")
        .in(query[Option[String]]("accountUid"))
        .in(query[Option[String]]("month"))
        .in(query[Option[String]]("category"))
        .in(query[Option[Boolean]]("hideInternal"))
        .in(query[Option[String]]("sort"))
        .in(query[Option[Boolean]]("asc"))
        .in(query[Option[Int]]("limit"))
        .in(query[Option[String]]("q"))
        .in(query[Option[String]]("tag"))
        .in(query[Option[String]]("subscription"))
        .out(jsonBody[TransactionListResponse])
        .errorOut(ApiError.output)

    val months: Secured[Unit, List[String]] =
      secureEndpoint.get
        .in("transactions" / "months")
        .out(jsonBody[List[String]])
        .errorOut(ApiError.output)

    val setCategory: Secured[(BankTransactionId, SetCategoryRequest), BankTransaction] =
      secureEndpoint.post
        .in("transactions" / path[BankTransactionId]("id") / "category")
        .in(jsonBody[SetCategoryRequest])
        .out(jsonBody[BankTransaction])
        .errorOut(ApiError.output)

    val setNote: Secured[(BankTransactionId, SetNoteRequest), BankTransaction] =
      secureEndpoint.post
        .in("transactions" / path[BankTransactionId]("id") / "note")
        .in(jsonBody[SetNoteRequest])
        .out(jsonBody[BankTransaction])
        .errorOut(ApiError.output)

    // One link of a tag. To add a link that exists, or to remove one that is not there, is not an error.
    val addTag: Secured[(BankTransactionId, TagId), BankTransaction] =
      secureEndpoint.post
        .in("transactions" / path[BankTransactionId]("id") / "tags" / path[TagId]("tagId"))
        .out(jsonBody[BankTransaction])
        .errorOut(ApiError.output)

    val removeTag: Secured[(BankTransactionId, TagId), BankTransaction] =
      secureEndpoint.delete
        .in("transactions" / path[BankTransactionId]("id") / "tags" / path[TagId]("tagId"))
        .out(jsonBody[BankTransaction])
        .errorOut(ApiError.output)
  }

  object subscriptions {
    val list: Secured[Unit, SubscriptionList] =
      secureEndpoint.get.in("subscriptions").out(jsonBody[SubscriptionList]).errorOut(ApiError.output)

    /** The regular payments that are of no subscription. */
    val unlisted: Secured[Unit, List[UnlistedCharge]] =
      secureEndpoint.get
        .in("subscriptions" / "unlisted")
        .out(jsonBody[List[UnlistedCharge]])
        .errorOut(ApiError.output)

    val create: Secured[SubscriptionSettings, Subscription] =
      secureEndpoint.post.in("subscriptions").in(jsonBody[SubscriptionSettings]).out(jsonBody[Subscription]).errorOut(ApiError.output)

    val update: Secured[(SubscriptionId, SubscriptionSettings), Subscription] =
      secureEndpoint.put
        .in("subscriptions" / path[SubscriptionId]("id"))
        .in(jsonBody[SubscriptionSettings])
        .out(jsonBody[Subscription])
        .errorOut(ApiError.output)

    /** One field, so that the page does not write the others back. */
    val setEnd: Secured[(SubscriptionId, SetSubscriptionEnd), Subscription] =
      secureEndpoint.put
        .in("subscriptions" / path[SubscriptionId]("id") / "end")
        .in(jsonBody[SetSubscriptionEnd])
        .out(jsonBody[Subscription])
        .errorOut(ApiError.output)

    /** More filters for a subscription; those that it has stay. */
    val addFilters: Secured[(SubscriptionId, PaymentFilters), Subscription] =
      secureEndpoint.post
        .in("subscriptions" / path[SubscriptionId]("id") / "filters")
        .in(jsonBody[PaymentFilters])
        .out(jsonBody[Subscription])
        .errorOut(ApiError.output)

    val delete: Secured[SubscriptionId, Unit] =
      secureEndpoint.delete.in("subscriptions" / path[SubscriptionId]("id")).errorOut(ApiError.output)

    /** The payments that the user said are no subscription. */
    val hidden: Secured[Unit, List[HiddenCharge]] =
      secureEndpoint.get.in("subscriptions" / "hidden").out(jsonBody[List[HiddenCharge]]).errorOut(ApiError.output)

    val hide: Secured[HideCharge, HiddenCharge] =
      secureEndpoint.post.in("subscriptions" / "hidden").in(jsonBody[HideCharge]).out(jsonBody[HiddenCharge]).errorOut(ApiError.output)

    val unhide: Secured[HiddenChargeId, Unit] =
      secureEndpoint.delete.in("subscriptions" / "hidden" / path[HiddenChargeId]("id")).errorOut(ApiError.output)
  }

  object loans {

    /** The open loans today, with the payments of the current period. */
    val list: Secured[Unit, List[LoanState]] =
      secureEndpoint.get.in("loans").out(jsonBody[List[LoanState]]).errorOut(ApiError.output)

    val delete: Secured[LoanId, Unit] =
      secureEndpoint.delete.in("loans" / path[LoanId]("id")).errorOut(ApiError.output)

    val update: Secured[(LoanId, UpdateLoan), Loan] =
      secureEndpoint.put.in("loans" / path[LoanId]("id")).in(jsonBody[UpdateLoan]).out(jsonBody[Loan]).errorOut(ApiError.output)
  }

  object tags {
    val list: Secured[Unit, List[TagSummary]] =
      secureEndpoint.get.in("tags").out(jsonBody[List[TagSummary]]).errorOut(ApiError.output)

    val create: Secured[TagNameRequest, Tag] =
      secureEndpoint.post.in("tags").in(jsonBody[TagNameRequest]).out(jsonBody[Tag]).errorOut(ApiError.output)

    val rename: Secured[(TagId, TagNameRequest), Tag] =
      secureEndpoint.put.in("tags" / path[TagId]("id")).in(jsonBody[TagNameRequest]).out(jsonBody[Tag]).errorOut(ApiError.output)

    val delete: Secured[TagId, Unit] =
      secureEndpoint.delete.in("tags" / path[TagId]("id")).errorOut(ApiError.output)
  }

  object categories {
    val list: Secured[Unit, List[Category]] =
      secureEndpoint.get.in("categories").out(jsonBody[List[Category]]).errorOut(ApiError.output)

    val summaries: Secured[Unit, List[CategorySummary]] =
      secureEndpoint.get.in("categories" / "summaries").out(jsonBody[List[CategorySummary]]).errorOut(ApiError.output)

    val create: Secured[CreateCategory, Category] =
      secureEndpoint.post.in("categories").in(jsonBody[CreateCategory]).out(jsonBody[Category]).errorOut(ApiError.output)

    val update: Secured[(CategoryId, UpdateCategory), Category] =
      secureEndpoint.put
        .in("categories" / path[CategoryId]("id"))
        .in(jsonBody[UpdateCategory])
        .out(jsonBody[Category])
        .errorOut(ApiError.output)

    val delete: Secured[CategoryId, Unit] =
      secureEndpoint.delete.in("categories" / path[CategoryId]("id")).errorOut(ApiError.output)

    // Manual remaining-amount override for the current period; both variants return the refreshed summaries so the client can just replace its state.
    val setOverride: Secured[(CategoryId, SetCategoryOverrideRequest), List[CategorySummary]] =
      secureEndpoint.put
        .in("categories" / path[CategoryId]("id") / "override")
        .in(jsonBody[SetCategoryOverrideRequest])
        .out(jsonBody[List[CategorySummary]])
        .errorOut(ApiError.output)

    val clearOverride: Secured[CategoryId, List[CategorySummary]] =
      secureEndpoint.delete
        .in("categories" / path[CategoryId]("id") / "override")
        .out(jsonBody[List[CategorySummary]])
        .errorOut(ApiError.output)
  }

  object rules {
    val list: Secured[Unit, List[ClassificationRule]] =
      secureEndpoint.get.in("rules").out(jsonBody[List[ClassificationRule]]).errorOut(ApiError.output)

    val create: Secured[CreateRuleRequest, ClassificationRule] =
      secureEndpoint.post.in("rules").in(jsonBody[CreateRuleRequest]).out(jsonBody[ClassificationRule]).errorOut(ApiError.output)

    val update: Secured[(ClassificationRuleId, UpdateRuleRequest), ClassificationRule] =
      secureEndpoint.put
        .in("rules" / path[ClassificationRuleId]("id"))
        .in(jsonBody[UpdateRuleRequest])
        .out(jsonBody[ClassificationRule])
        .errorOut(ApiError.output)

    val delete: Secured[ClassificationRuleId, Unit] =
      secureEndpoint.delete.in("rules" / path[ClassificationRuleId]("id")).errorOut(ApiError.output)

    val reorder: Secured[ReorderRulesRequest, List[ClassificationRule]] =
      secureEndpoint.post
        .in("rules" / "reorder")
        .in(jsonBody[ReorderRulesRequest])
        .out(jsonBody[List[ClassificationRule]])
        .errorOut(ApiError.output)

    val apply: Secured[Unit, ApplyRulesResult] =
      secureEndpoint.post.in("rules" / "apply").out(jsonBody[ApplyRulesResult]).errorOut(ApiError.output)

    val preview: Secured[RulePreviewRequest, RulePreviewResponse] =
      secureEndpoint.post.in("rules" / "preview").in(jsonBody[RulePreviewRequest]).out(jsonBody[RulePreviewResponse]).errorOut(ApiError.output)

    val exportRules: Secured[Unit, RulesExport] =
      secureEndpoint.get.in("rules" / "export").out(jsonBody[RulesExport]).errorOut(ApiError.output)

    val importRules: Secured[ImportRulesRequest, ImportRulesResult] =
      secureEndpoint.post.in("rules" / "import").in(jsonBody[ImportRulesRequest]).out(jsonBody[ImportRulesResult]).errorOut(ApiError.output)
  }

  object analytics {
    // Whether analytics is deployed, plus freshly signed URLs for the embedded dashboard and for Metabase itself.
    val config: Secured[Unit, AnalyticsConfig] =
      secureEndpoint.get
        .in("analytics" / "config")
        .out(jsonBody[AnalyticsConfig])
        .errorOut(ApiError.output)
  }

  object exchangeRates {
    val getAll: Secured[Unit, List[ExchangeRate]] =
      secureEndpoint.get
        .in("exchange-rates")
        .out(jsonBody[List[ExchangeRate]])
        .errorOut(ApiError.output)
  }

  object warnings {
    val list: Secured[Unit, List[DataWarning]] =
      secureEndpoint.get
        .in("warnings")
        .out(jsonBody[List[DataWarning]])
        .errorOut(ApiError.output)
  }

  object currencies {
    val getSettings: Secured[Unit, CurrencySettingsResponse] =
      secureEndpoint.get
        .in("currencies")
        .out(jsonBody[CurrencySettingsResponse])
        .errorOut(ApiError.output)

    val enable: Secured[EnableCurrencyRequest, CurrencySetting] =
      secureEndpoint.post
        .in("currencies")
        .in(jsonBody[EnableCurrencyRequest])
        .out(jsonBody[CurrencySetting])
        .errorOut(ApiError.output)

    val disable: Secured[String, Unit] =
      secureEndpoint.delete
        .in("currencies" / path[String]("code"))
        .errorOut(ApiError.output)

    val setPrimary: Secured[SetPrimaryCurrencyRequest, Unit] =
      secureEndpoint.post
        .in("currencies" / "primary")
        .in(jsonBody[SetPrimaryCurrencyRequest])
        .errorOut(ApiError.output)

    val refreshRates: Secured[Unit, ExchangeRatesResponse] =
      secureEndpoint.post
        .in("currencies" / "refresh-rates")
        .out(jsonBody[ExchangeRatesResponse])
        .errorOut(ApiError.output)
  }

  object database {
    val download: Secured[Unit, (String, Array[Byte])] =
      secureEndpoint.get
        .in("database" / "export")
        .out(header[String]("Content-Disposition"))
        .out(byteArrayBody)
        .errorOut(ApiError.output)

    val `import`: Secured[Array[Byte], String] =
      secureEndpoint.post
        .in("database" / "import")
        .in(byteArrayBody)
        .out(stringBody)
        .errorOut(ApiError.output)
  }

  val all: List[AnyEndpoint] = List(
    accounts.list,
    accounts.create,
    accounts.update,
    accounts.updateBalance,
    accounts.delete,
    periods.list,
    periods.startNew,
    periods.setExpectedEnd,
    periods.setPlannedSaving,
    periods.setNote,
    subscriptions.list,
    subscriptions.unlisted,
    subscriptions.create,
    subscriptions.update,
    subscriptions.setEnd,
    subscriptions.addFilters,
    subscriptions.delete,
    subscriptions.hidden,
    subscriptions.hide,
    subscriptions.unhide,
    savings.periodBaselines,
    exchangeRates.getAll,
    warnings.list,
    currencies.getSettings,
    currencies.enable,
    currencies.disable,
    currencies.setPrimary,
    currencies.refreshRates,
    banking.listAspsps,
    banking.connect,
    banking.callback,
    banking.connections,
    banking.disconnect,
    banking.linkAccount,
    banking.sync,
    banking.syncAll,
    banking.listCardGroups,
    banking.createCardGroup,
    banking.deleteCardGroup,
    banking.linkCardGroup,
    banking.updateCardGroupLimit,
    banking.importTransactions,
    jobs.list,
    jobs.get,
    transactions.list,
    transactions.months,
    transactions.setCategory,
    transactions.setNote,
    categories.list,
    categories.summaries,
    categories.create,
    categories.update,
    categories.delete,
    categories.setOverride,
    categories.clearOverride,
    rules.list,
    rules.create,
    rules.update,
    rules.delete,
    rules.reorder,
    rules.apply,
    rules.preview,
    rules.exportRules,
    rules.importRules,
    analytics.config,
  )

  /** Client-side endpoint definitions for browser use.
    *
    * These don't have securityIn because the browser automatically sends cookies with the request. The server still validates the session cookie via
    * Tapir's security input.
    */
  object client {
    object accounts {
      val list: Client[Unit, List[Account]] =
        baseEndpoint.get.in("accounts").out(jsonBody[List[Account]]).errorOut(ApiError.output)

      val create: Client[CreateAccount, Account] =
        baseEndpoint.post.in("accounts").in(jsonBody[CreateAccount]).out(jsonBody[Account]).errorOut(ApiError.output)

      val update: Client[(AccountId, UpdateAccount), Account] =
        baseEndpoint.put
          .in("accounts" / path[AccountId]("id"))
          .in(jsonBody[UpdateAccount])
          .out(jsonBody[Account])
          .errorOut(ApiError.output)

      val updateBalance: Client[(AccountId, UpdateAccountBalance), Account] =
        baseEndpoint.put
          .in("accounts" / path[AccountId]("id") / "balance")
          .in(jsonBody[UpdateAccountBalance])
          .out(jsonBody[Account])
          .errorOut(ApiError.output)

      val delete: Client[AccountId, Unit] =
        baseEndpoint.delete.in("accounts" / path[AccountId]("id")).errorOut(ApiError.output)
    }

    object savings {
      val periodBaselines: Client[Unit, List[AccountPeriodBaseline]] =
        baseEndpoint.get.in("savings" / "period-baselines").out(jsonBody[List[AccountPeriodBaseline]]).errorOut(ApiError.output)
    }

    object periods {
      val list: Client[Unit, List[Period]] =
        baseEndpoint.get.in("periods").out(jsonBody[List[Period]]).errorOut(ApiError.output)

      val startNew: Client[Option[LocalDate], Period] =
        baseEndpoint.post.in("periods" / "start").in(query[Option[LocalDate]]("asOf")).out(jsonBody[Period]).errorOut(ApiError.output)

      val setExpectedEnd: Client[(PeriodId, SetPeriodExpectedEndRequest), Period] =
        baseEndpoint.put
          .in("periods" / path[PeriodId]("id") / "expected-end")
          .in(jsonBody[SetPeriodExpectedEndRequest])
          .out(jsonBody[Period])
          .errorOut(ApiError.output)

      val setPlannedSaving: Client[(PeriodId, SetPeriodPlannedSavingRequest), Period] =
        baseEndpoint.put
          .in("periods" / path[PeriodId]("id") / "planned-saving")
          .in(jsonBody[SetPeriodPlannedSavingRequest])
          .out(jsonBody[Period])
          .errorOut(ApiError.output)

      val setNote: Client[(PeriodId, SetPeriodNoteRequest), Period] =
        baseEndpoint.put
          .in("periods" / path[PeriodId]("id") / "note")
          .in(jsonBody[SetPeriodNoteRequest])
          .out(jsonBody[Period])
          .errorOut(ApiError.output)

      val summaries: Client[Option[Int], List[PeriodSummary]] =
        baseEndpoint.get
          .in("periods" / "summaries")
          .in(query[Option[Int]]("limit"))
          .out(jsonBody[List[PeriodSummary]])
          .errorOut(ApiError.output)

      val freeMoneyHistory: Client[Unit, FreeMoneyHistory] =
        baseEndpoint.get.in("periods" / "free-money-history").out(jsonBody[FreeMoneyHistory]).errorOut(ApiError.output)

      val dashboard: Client[PeriodId, PeriodDashboard] =
        baseEndpoint.get.in("periods" / path[PeriodId]("id") / "dashboard").out(jsonBody[PeriodDashboard]).errorOut(ApiError.output)
    }

    object banking {
      val listAspsps: Client[Option[String], List[Aspsp]] =
        baseEndpoint.get
          .in("banking" / "aspsps")
          .in(query[Option[String]]("country"))
          .out(jsonBody[List[Aspsp]])
          .errorOut(ApiError.output)

      val connect: Client[ConnectBankRequest, ConnectBankResponse] =
        baseEndpoint.post
          .in("banking" / "connect")
          .in(jsonBody[ConnectBankRequest])
          .out(jsonBody[ConnectBankResponse])
          .errorOut(ApiError.output)

      val callback: Client[BankCallbackRequest, BankConnectionView] =
        baseEndpoint.post
          .in("banking" / "callback")
          .in(jsonBody[BankCallbackRequest])
          .out(jsonBody[BankConnectionView])
          .errorOut(ApiError.output)

      val connections: Client[Unit, List[BankConnectionView]] =
        baseEndpoint.get.in("banking" / "connections").out(jsonBody[List[BankConnectionView]]).errorOut(ApiError.output)

      val disconnect: Client[BankConnectionId, Unit] =
        baseEndpoint.delete.in("banking" / "connections" / path[BankConnectionId]("id")).errorOut(ApiError.output)

      val linkAccount: Client[(BankAccountLinkId, LinkAccountRequest), List[BankConnectionView]] =
        baseEndpoint.post
          .in("banking" / "links" / path[BankAccountLinkId]("linkId") / "account")
          .in(jsonBody[LinkAccountRequest])
          .out(jsonBody[List[BankConnectionView]])
          .errorOut(ApiError.output)

      val sync: Client[BankConnectionId, List[BankConnectionView]] =
        baseEndpoint.post
          .in("banking" / "connections" / path[BankConnectionId]("id") / "sync")
          .out(jsonBody[List[BankConnectionView]])
          .errorOut(ApiError.output)

      val syncAll: Client[Unit, ImportJob] =
        baseEndpoint.post
          .in("banking" / "sync-all")
          .out(jsonBody[ImportJob])
          .errorOut(ApiError.output)

      val listCardGroups: Client[Unit, List[CardGroup]] =
        baseEndpoint.get.in("banking" / "card-groups").out(jsonBody[List[CardGroup]]).errorOut(ApiError.output)

      val createCardGroup: Client[CreateCardGroup, CardGroup] =
        baseEndpoint.post.in("banking" / "card-groups").in(jsonBody[CreateCardGroup]).out(jsonBody[CardGroup]).errorOut(ApiError.output)

      val deleteCardGroup: Client[CardGroupId, Unit] =
        baseEndpoint.delete.in("banking" / "card-groups" / path[CardGroupId]("id")).errorOut(ApiError.output)

      val updateCardGroupLimit: Client[(CardGroupId, UpdateCardGroupLimit), List[CardGroup]] =
        baseEndpoint.put
          .in("banking" / "card-groups" / path[CardGroupId]("id") / "limit")
          .in(jsonBody[UpdateCardGroupLimit])
          .out(jsonBody[List[CardGroup]])
          .errorOut(ApiError.output)

      val linkCardGroup: Client[(CardGroupId, LinkCardGroupRequest), List[CardGroup]] =
        baseEndpoint.post
          .in("banking" / "card-groups" / path[CardGroupId]("id") / "account")
          .in(jsonBody[LinkCardGroupRequest])
          .out(jsonBody[List[CardGroup]])
          .errorOut(ApiError.output)

      val importTransactions: Client[(BankConnectionId, ImportTransactionsRequest), ImportJob] =
        baseEndpoint.post
          .in("banking" / "connections" / path[BankConnectionId]("id") / "import-transactions")
          .in(jsonBody[ImportTransactionsRequest])
          .out(jsonBody[ImportJob])
          .errorOut(ApiError.output)
    }

    object jobs {
      val list: Client[Unit, List[ImportJob]] =
        baseEndpoint.get.in("jobs").out(jsonBody[List[ImportJob]]).errorOut(ApiError.output)

      val get: Client[ImportJobId, ImportJob] =
        baseEndpoint.get.in("jobs" / path[ImportJobId]("id")).out(jsonBody[ImportJob]).errorOut(ApiError.output)
    }

    object transactions {
      val list: Client[
        (
            Option[String],
            Option[String],
            Option[String],
            Option[Boolean],
            Option[String],
            Option[Boolean],
            Option[Int],
            Option[String],
            Option[String],
            Option[String],
        ),
        TransactionListResponse,
      ] =
        baseEndpoint.get
          .in("transactions")
          .in(query[Option[String]]("accountUid"))
          .in(query[Option[String]]("month"))
          .in(query[Option[String]]("category"))
          .in(query[Option[Boolean]]("hideInternal"))
          .in(query[Option[String]]("sort"))
          .in(query[Option[Boolean]]("asc"))
          .in(query[Option[Int]]("limit"))
          .in(query[Option[String]]("q"))
          .in(query[Option[String]]("tag"))
          .in(query[Option[String]]("subscription"))
          .out(jsonBody[TransactionListResponse])
          .errorOut(ApiError.output)

      val months: Client[Unit, List[String]] =
        baseEndpoint.get.in("transactions" / "months").out(jsonBody[List[String]]).errorOut(ApiError.output)

      val setCategory: Client[(BankTransactionId, SetCategoryRequest), BankTransaction] =
        baseEndpoint.post
          .in("transactions" / path[BankTransactionId]("id") / "category")
          .in(jsonBody[SetCategoryRequest])
          .out(jsonBody[BankTransaction])
          .errorOut(ApiError.output)

      val setNote: Client[(BankTransactionId, SetNoteRequest), BankTransaction] =
        baseEndpoint.post
          .in("transactions" / path[BankTransactionId]("id") / "note")
          .in(jsonBody[SetNoteRequest])
          .out(jsonBody[BankTransaction])
          .errorOut(ApiError.output)

      val addTag: Client[(BankTransactionId, TagId), BankTransaction] =
        baseEndpoint.post
          .in("transactions" / path[BankTransactionId]("id") / "tags" / path[TagId]("tagId"))
          .out(jsonBody[BankTransaction])
          .errorOut(ApiError.output)

      val removeTag: Client[(BankTransactionId, TagId), BankTransaction] =
        baseEndpoint.delete
          .in("transactions" / path[BankTransactionId]("id") / "tags" / path[TagId]("tagId"))
          .out(jsonBody[BankTransaction])
          .errorOut(ApiError.output)
    }

    object subscriptions {
      val list: Client[Unit, SubscriptionList] =
        baseEndpoint.get.in("subscriptions").out(jsonBody[SubscriptionList]).errorOut(ApiError.output)

      /** The regular payments that are of no subscription. */
      val unlisted: Client[Unit, List[UnlistedCharge]] =
        baseEndpoint.get
          .in("subscriptions" / "unlisted")
          .out(jsonBody[List[UnlistedCharge]])
          .errorOut(ApiError.output)

      val create: Client[SubscriptionSettings, Subscription] =
        baseEndpoint.post.in("subscriptions").in(jsonBody[SubscriptionSettings]).out(jsonBody[Subscription]).errorOut(ApiError.output)

      val update: Client[(SubscriptionId, SubscriptionSettings), Subscription] =
        baseEndpoint.put
          .in("subscriptions" / path[SubscriptionId]("id"))
          .in(jsonBody[SubscriptionSettings])
          .out(jsonBody[Subscription])
          .errorOut(ApiError.output)

      /** One field, so that the page does not write the others back. */
      val setEnd: Client[(SubscriptionId, SetSubscriptionEnd), Subscription] =
        baseEndpoint.put
          .in("subscriptions" / path[SubscriptionId]("id") / "end")
          .in(jsonBody[SetSubscriptionEnd])
          .out(jsonBody[Subscription])
          .errorOut(ApiError.output)

      /** More filters for a subscription; those that it has stay. */
      val addFilters: Client[(SubscriptionId, PaymentFilters), Subscription] =
        baseEndpoint.post
          .in("subscriptions" / path[SubscriptionId]("id") / "filters")
          .in(jsonBody[PaymentFilters])
          .out(jsonBody[Subscription])
          .errorOut(ApiError.output)

      val delete: Client[SubscriptionId, Unit] =
        baseEndpoint.delete.in("subscriptions" / path[SubscriptionId]("id")).errorOut(ApiError.output)

      /** The payments that the user said are no subscription. */
      val hidden: Client[Unit, List[HiddenCharge]] =
        baseEndpoint.get.in("subscriptions" / "hidden").out(jsonBody[List[HiddenCharge]]).errorOut(ApiError.output)

      val hide: Client[HideCharge, HiddenCharge] =
        baseEndpoint.post.in("subscriptions" / "hidden").in(jsonBody[HideCharge]).out(jsonBody[HiddenCharge]).errorOut(ApiError.output)

      val unhide: Client[HiddenChargeId, Unit] =
        baseEndpoint.delete.in("subscriptions" / "hidden" / path[HiddenChargeId]("id")).errorOut(ApiError.output)
    }

    object loans {
      val list: Client[Unit, List[LoanState]] =
        baseEndpoint.get.in("loans").out(jsonBody[List[LoanState]]).errorOut(ApiError.output)

      val delete: Client[LoanId, Unit] =
        baseEndpoint.delete.in("loans" / path[LoanId]("id")).errorOut(ApiError.output)

      val update: Client[(LoanId, UpdateLoan), Loan] =
        baseEndpoint.put.in("loans" / path[LoanId]("id")).in(jsonBody[UpdateLoan]).out(jsonBody[Loan]).errorOut(ApiError.output)
    }

    object tags {
      val list: Client[Unit, List[TagSummary]] =
        baseEndpoint.get.in("tags").out(jsonBody[List[TagSummary]]).errorOut(ApiError.output)

      val create: Client[TagNameRequest, Tag] =
        baseEndpoint.post.in("tags").in(jsonBody[TagNameRequest]).out(jsonBody[Tag]).errorOut(ApiError.output)

      val rename: Client[(TagId, TagNameRequest), Tag] =
        baseEndpoint.put.in("tags" / path[TagId]("id")).in(jsonBody[TagNameRequest]).out(jsonBody[Tag]).errorOut(ApiError.output)

      val delete: Client[TagId, Unit] =
        baseEndpoint.delete.in("tags" / path[TagId]("id")).errorOut(ApiError.output)
    }

    object categories {
      val list: Client[Unit, List[Category]] =
        baseEndpoint.get.in("categories").out(jsonBody[List[Category]]).errorOut(ApiError.output)

      val summaries: Client[Unit, List[CategorySummary]] =
        baseEndpoint.get.in("categories" / "summaries").out(jsonBody[List[CategorySummary]]).errorOut(ApiError.output)

      val create: Client[CreateCategory, Category] =
        baseEndpoint.post.in("categories").in(jsonBody[CreateCategory]).out(jsonBody[Category]).errorOut(ApiError.output)

      val update: Client[(CategoryId, UpdateCategory), Category] =
        baseEndpoint.put
          .in("categories" / path[CategoryId]("id"))
          .in(jsonBody[UpdateCategory])
          .out(jsonBody[Category])
          .errorOut(ApiError.output)

      val delete: Client[CategoryId, Unit] =
        baseEndpoint.delete.in("categories" / path[CategoryId]("id")).errorOut(ApiError.output)

      val setOverride: Client[(CategoryId, SetCategoryOverrideRequest), List[CategorySummary]] =
        baseEndpoint.put
          .in("categories" / path[CategoryId]("id") / "override")
          .in(jsonBody[SetCategoryOverrideRequest])
          .out(jsonBody[List[CategorySummary]])
          .errorOut(ApiError.output)

      val clearOverride: Client[CategoryId, List[CategorySummary]] =
        baseEndpoint.delete
          .in("categories" / path[CategoryId]("id") / "override")
          .out(jsonBody[List[CategorySummary]])
          .errorOut(ApiError.output)
    }

    object rules {
      val list: Client[Unit, List[ClassificationRule]] =
        baseEndpoint.get.in("rules").out(jsonBody[List[ClassificationRule]]).errorOut(ApiError.output)

      val create: Client[CreateRuleRequest, ClassificationRule] =
        baseEndpoint.post.in("rules").in(jsonBody[CreateRuleRequest]).out(jsonBody[ClassificationRule]).errorOut(ApiError.output)

      val update: Client[(ClassificationRuleId, UpdateRuleRequest), ClassificationRule] =
        baseEndpoint.put
          .in("rules" / path[ClassificationRuleId]("id"))
          .in(jsonBody[UpdateRuleRequest])
          .out(jsonBody[ClassificationRule])
          .errorOut(ApiError.output)

      val delete: Client[ClassificationRuleId, Unit] =
        baseEndpoint.delete.in("rules" / path[ClassificationRuleId]("id")).errorOut(ApiError.output)

      val reorder: Client[ReorderRulesRequest, List[ClassificationRule]] =
        baseEndpoint.post
          .in("rules" / "reorder")
          .in(jsonBody[ReorderRulesRequest])
          .out(jsonBody[List[ClassificationRule]])
          .errorOut(ApiError.output)

      val apply: Client[Unit, ApplyRulesResult] =
        baseEndpoint.post.in("rules" / "apply").out(jsonBody[ApplyRulesResult]).errorOut(ApiError.output)

      val preview: Client[RulePreviewRequest, RulePreviewResponse] =
        baseEndpoint.post.in("rules" / "preview").in(jsonBody[RulePreviewRequest]).out(jsonBody[RulePreviewResponse]).errorOut(ApiError.output)

      val exportRules: Client[Unit, RulesExport] =
        baseEndpoint.get.in("rules" / "export").out(jsonBody[RulesExport]).errorOut(ApiError.output)

      val importRules: Client[ImportRulesRequest, ImportRulesResult] =
        baseEndpoint.post.in("rules" / "import").in(jsonBody[ImportRulesRequest]).out(jsonBody[ImportRulesResult]).errorOut(ApiError.output)
    }

    object analytics {
      val config: Client[Unit, AnalyticsConfig] =
        baseEndpoint.get
          .in("analytics" / "config")
          .out(jsonBody[AnalyticsConfig])
          .errorOut(ApiError.output)
    }

    object exchangeRates {
      val getAll: Client[Unit, List[ExchangeRate]] =
        baseEndpoint.get.in("exchange-rates").out(jsonBody[List[ExchangeRate]]).errorOut(ApiError.output)
    }

    object warnings {
      val list: Client[Unit, List[DataWarning]] =
        baseEndpoint.get.in("warnings").out(jsonBody[List[DataWarning]]).errorOut(ApiError.output)
    }

    object currencies {
      val getSettings: Client[Unit, CurrencySettingsResponse] =
        baseEndpoint.get.in("currencies").out(jsonBody[CurrencySettingsResponse]).errorOut(ApiError.output)

      val enable: Client[EnableCurrencyRequest, CurrencySetting] =
        baseEndpoint.post.in("currencies").in(jsonBody[EnableCurrencyRequest]).out(jsonBody[CurrencySetting]).errorOut(ApiError.output)

      val disable: Client[String, Unit] =
        baseEndpoint.delete.in("currencies" / path[String]("code")).errorOut(ApiError.output)

      val setPrimary: Client[SetPrimaryCurrencyRequest, Unit] =
        baseEndpoint.post.in("currencies" / "primary").in(jsonBody[SetPrimaryCurrencyRequest]).errorOut(ApiError.output)

      val refreshRates: Client[Unit, ExchangeRatesResponse] =
        baseEndpoint.post.in("currencies" / "refresh-rates").out(jsonBody[ExchangeRatesResponse]).errorOut(ApiError.output)
    }

    object database {
      val download: Client[Unit, (String, Array[Byte])] =
        baseEndpoint.get
          .in("database" / "export")
          .out(header[String]("Content-Disposition"))
          .out(byteArrayBody)
          .errorOut(ApiError.output)

      val `import`: Client[Array[Byte], String] =
        baseEndpoint.post
          .in("database" / "import")
          .in(byteArrayBody)
          .out(stringBody)
          .errorOut(ApiError.output)
    }
  }
}
