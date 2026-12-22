package ssbudget.shared.api

import sttp.tapir.Schema
import ssbudget.shared.model.*

/** Tapir Schema definitions for all model types */
object TapirSchemas {
  // ID types - derive as string
  given Schema[AccountId]            = Schema.string.map[AccountId]((s: String) => Some(AccountId(s)))(_.value)
  given Schema[PeriodId]             = Schema.string.map[PeriodId]((s: String) => Some(PeriodId(s)))(_.value)
  given Schema[BalanceSnapshotId]    = Schema.string.map[BalanceSnapshotId]((s: String) => Some(BalanceSnapshotId(s)))(_.value)
  given Schema[BankConnectionId]     = Schema.string.map[BankConnectionId]((s: String) => Some(BankConnectionId(s)))(_.value)
  given Schema[BankAccountLinkId]    = Schema.string.map[BankAccountLinkId]((s: String) => Some(BankAccountLinkId(s)))(_.value)
  given Schema[CardGroupId]          = Schema.string.map[CardGroupId]((s: String) => Some(CardGroupId(s)))(_.value)
  given Schema[BankTransactionId]    = Schema.string.map[BankTransactionId]((s: String) => Some(BankTransactionId(s)))(_.value)
  given Schema[CategoryId]           = Schema.string.map[CategoryId]((s: String) => Some(CategoryId(s)))(_.value)
  given Schema[TagId]                = Schema.string.map[TagId]((s: String) => Some(TagId(s)))(_.value)
  given Schema[LoanId]               = Schema.string.map[LoanId]((s: String) => Some(LoanId(s)))(_.value)
  given Schema[SubscriptionId]       = Schema.string.map[SubscriptionId]((s: String) => Some(SubscriptionId(s)))(_.value)
  given Schema[HiddenChargeId]       = Schema.string.map[HiddenChargeId]((s: String) => Some(HiddenChargeId(s)))(_.value)
  given Schema[ClassificationRuleId] = Schema.string.map[ClassificationRuleId]((s: String) => Some(ClassificationRuleId(s)))(_.value)
  given Schema[ImportJobId]          = Schema.string.map[ImportJobId]((s: String) => Some(ImportJobId(s)))(_.value)

  // Enums and value types
  given Schema[Currency]             = Schema.string.map[Currency]((s: String) => Some(Currency(s)))(_.code)
  given Schema[ConnectionStatus]     = Schema.derivedEnumeration[ConnectionStatus].defaultStringBased
  given Schema[AccountRole]          = Schema.derivedEnumeration[AccountRole].defaultStringBased
  given Schema[LoanInterestBasis]    = Schema.derivedEnumeration[LoanInterestBasis].defaultStringBased
  given Schema[SubscriptionCadence]  = Schema.derivedEnumeration[SubscriptionCadence].defaultStringBased
  given Schema[SubscriptionStatus]   = Schema.derivedEnumeration[SubscriptionStatus].defaultStringBased
  given Schema[BalanceSource]        = Schema.derivedEnumeration[BalanceSource].defaultStringBased
  given Schema[BankLinkTarget]       = Schema.derived[BankLinkTarget]
  given Schema[TransactionStatus]    = Schema.derivedEnumeration[TransactionStatus].defaultStringBased
  given Schema[CategorySource]       = Schema.derivedEnumeration[CategorySource].defaultStringBased
  given Schema[CategoryBudgetType]   = Schema.derivedEnumeration[CategoryBudgetType].defaultStringBased
  given Schema[CategoryBudgetMethod] = Schema.derivedEnumeration[CategoryBudgetMethod].defaultStringBased
  given Schema[ImportJobStatus]      = Schema.derivedEnumeration[ImportJobStatus].defaultStringBased
  given Schema[ImportJobKind]        = Schema.derivedEnumeration[ImportJobKind].defaultStringBased
  given Schema[ImportItemStatus]     = Schema.derivedEnumeration[ImportItemStatus].defaultStringBased
  given Schema[ImportJobItem]        = Schema.derived[ImportJobItem]
  given Schema[ImportJob]            = Schema.derived[ImportJob]
  given Schema[TextMatchOp]          = Schema.derivedEnumeration[TextMatchOp].defaultStringBased
  given Schema[AmountMatchOp]        = Schema.derivedEnumeration[AmountMatchOp].defaultStringBased
  given Schema[RuleCriterion]        = Schema.derived[RuleCriterion]
  given Schema[ClassificationRule]   = Schema.derived[ClassificationRule]

  // Model types
  given Schema[Account]             = Schema.derived[Account]
  given Schema[BalanceSnapshot]     = Schema.derived[BalanceSnapshot]
  given Schema[Period]              = Schema.derived[Period]
  given Schema[SnapshotSource]      = Schema.derivedEnumeration[SnapshotSource].defaultStringBased
  given Schema[DailyBudgetSnapshot] = Schema.derived[DailyBudgetSnapshot]
  given Schema[ExchangeRate]        = Schema.derived[ExchangeRate]
  given Schema[DataWarning]         = Schema.derived[DataWarning]
  given Schema[Money]               = Schema.derived[Money]
  given Schema[BankConnection]      = Schema.derived[BankConnection]
  given Schema[BankAccountLink]     = Schema.derived[BankAccountLink]
  given Schema[CardGroup]           = Schema.derived[CardGroup]
  given Schema[Category]            = Schema.derived[Category]
  given Schema[SubscriptionLink]    = Schema.derived[SubscriptionLink]
  given Schema[BankTransaction]     = Schema.derived[BankTransaction]

  // DTO types
  given Schema[CreateAccount]         = Schema.derived[CreateAccount]
  given Schema[UpdateAccount]         = Schema.derived[UpdateAccount]
  given Schema[UpdateLoan]            = Schema.derived[UpdateLoan]
  given Schema[UpdateAccountBalance]  = Schema.derived[UpdateAccountBalance]
  given Schema[AccountPeriodBaseline] = Schema.derived[AccountPeriodBaseline]
  given Schema[IdResponse]            = Schema.derived[IdResponse]

  // Banking DTOs
  given Schema[Aspsp]                      = Schema.derived[Aspsp]
  given Schema[ConnectBankRequest]         = Schema.derived[ConnectBankRequest]
  given Schema[ConnectBankResponse]        = Schema.derived[ConnectBankResponse]
  given Schema[BankCallbackRequest]        = Schema.derived[BankCallbackRequest]
  given Schema[BankConnectionView]         = Schema.derived[BankConnectionView]
  given Schema[LinkAccountRequest]         = Schema.derived[LinkAccountRequest]
  given Schema[LinkCardGroupRequest]       = Schema.derived[LinkCardGroupRequest]
  given Schema[CreateCardGroup]            = Schema.derived[CreateCardGroup]
  given Schema[UpdateCardGroupLimit]       = Schema.derived[UpdateCardGroupLimit]
  given Schema[ImportTransactionsRequest]  = Schema.derived[ImportTransactionsRequest]
  given Schema[AccountImportResult]        = Schema.derived[AccountImportResult]
  given Schema[ImportResult]               = Schema.derived[ImportResult]
  given Schema[SetCategoryRequest]         = Schema.derived[SetCategoryRequest]
  given Schema[SetNoteRequest]             = Schema.derived[SetNoteRequest]
  given Schema[TagNameRequest]             = Schema.derived[TagNameRequest]
  given Schema[Tag]                        = Schema.derived[Tag]
  given Schema[TagCategoryAmount]          = Schema.derived[TagCategoryAmount]
  given Schema[TagSummary]                 = Schema.derived[TagSummary]
  given Schema[Loan]                       = Schema.derived[Loan]
  given Schema[LoanStatement]              = Schema.derived[LoanStatement]
  given Schema[LoanState]                  = Schema.derived[LoanState]
  given Schema[PaymentFilter]              = Schema.derived[PaymentFilter]
  given Schema[PaymentFilters]             = Schema.schemaForIterable[PaymentFilter, List].map(l => PaymentFilters.of(l).toOption)(_.toList)
  given Schema[SubscriptionSettings]       = Schema.derived[SubscriptionSettings]
  given Schema[Subscription]               = Schema.derived[Subscription]
  given Schema[SubscriptionPayment]        = Schema.derived[SubscriptionPayment]
  given Schema[SubscriptionState]          = Schema.derived[SubscriptionState]
  given Schema[SubscriptionList]           = Schema.derived[SubscriptionList]
  given Schema[SetSubscriptionEnd]         = Schema.derived[SetSubscriptionEnd]
  given Schema[HiddenCharge]               = Schema.derived[HiddenCharge]
  given Schema[HideCharge]                 = Schema.derived[HideCharge]
  given Schema[UnlistedCharge]             = Schema.derived[UnlistedCharge]
  given Schema[CreateCategory]             = Schema.derived[CreateCategory]
  given Schema[UpdateCategory]             = Schema.derived[UpdateCategory]
  given Schema[MonthlySpend]               = Schema.derived[MonthlySpend]
  given Schema[CategoryBudget]             = Schema.derived[CategoryBudget]
  given Schema[CategorySummary]            = Schema.derived[CategorySummary]
  given Schema[SetCategoryOverrideRequest] = Schema.derived[SetCategoryOverrideRequest]
  given Schema[CreateRuleRequest]          = Schema.derived[CreateRuleRequest]
  given Schema[UpdateRuleRequest]          = Schema.derived[UpdateRuleRequest]
  given Schema[ReorderRulesRequest]        = Schema.derived[ReorderRulesRequest]
  given Schema[ApplyRulesResult]           = Schema.derived[ApplyRulesResult]
  given Schema[RuleExport]                 = Schema.derived[RuleExport]
  given Schema[RulesExport]                = Schema.derived[RulesExport]
  given Schema[ImportRulesRequest]         = Schema.derived[ImportRulesRequest]
  given Schema[ImportRulesResult]          = Schema.derived[ImportRulesResult]
  given Schema[TransactionListResponse]    = Schema.derived[TransactionListResponse]
  given Schema[RulePreviewRequest]         = Schema.derived[RulePreviewRequest]
  given Schema[RulePreviewResponse]        = Schema.derived[RulePreviewResponse]

  // Period retrospective DTOs
  given Schema[PeriodCategorySpend]           = Schema.derived[PeriodCategorySpend]
  given Schema[PeriodSummary]                 = Schema.derived[PeriodSummary]
  given Schema[LineCause]                     = Schema.derived[LineCause]
  given Schema[DayCauses]                     = Schema.derived[DayCauses]
  given Schema[FreeMoneyHistory]              = Schema.derived[FreeMoneyHistory]
  given Schema[PeriodDashboard]               = Schema.derived[PeriodDashboard]
  given Schema[SetPeriodExpectedEndRequest]   = Schema.derived[SetPeriodExpectedEndRequest]
  given Schema[SetPeriodPlannedSavingRequest] = Schema.derived[SetPeriodPlannedSavingRequest]
  given Schema[SetPeriodNoteRequest]          = Schema.derived[SetPeriodNoteRequest]

  // Analytics DTOs
  given Schema[AnalyticsConfig] = Schema.derived[AnalyticsConfig]

  // Currency settings DTOs
  given Schema[CurrencySetting]           = Schema.derived[CurrencySetting]
  given Schema[EnableCurrencyRequest]     = Schema.derived[EnableCurrencyRequest]
  given Schema[SetPrimaryCurrencyRequest] = Schema.derived[SetPrimaryCurrencyRequest]
  given Schema[KnownCurrency]             = Schema.derived[KnownCurrency]
  given Schema[CurrencySettingsResponse]  = Schema.derived[CurrencySettingsResponse]
  given Schema[ExchangeRatesResponse]     = Schema.derived[ExchangeRatesResponse]

  // Auth DTO types
  given Schema[AuthStatus]                    = Schema.derived[AuthStatus]
  given Schema[SetupRequest]                  = Schema.derived[SetupRequest]
  given Schema[LoginRequest]                  = Schema.derived[LoginRequest]
  given Schema[IdentityProof]                 = Schema.derived[IdentityProof]
  given Schema[ChangePasswordRequest]         = Schema.derived[ChangePasswordRequest]
  given Schema[PasskeyInfo]                   = Schema.derived[PasskeyInfo]
  given Schema[McpTokenInfo]                  = Schema.derived[McpTokenInfo]
  given Schema[CreateMcpTokenRequest]         = Schema.derived[CreateMcpTokenRequest]
  given Schema[CreatedMcpToken]               = Schema.derived[CreatedMcpToken]
  given Schema[PasskeyRegisterStartRequest]   = Schema.derived[PasskeyRegisterStartRequest]
  given Schema[PasskeyRegistrationOptions]    = Schema.derived[PasskeyRegistrationOptions]
  given Schema[AuthenticatorSelection]        = Schema.derived[AuthenticatorSelection]
  given Schema[PubKeyCredParam]               = Schema.derived[PubKeyCredParam]
  given Schema[PasskeyRegistrationResponse]   = Schema.derived[PasskeyRegistrationResponse]
  given Schema[AttestationResponse]           = Schema.derived[AttestationResponse]
  given Schema[PasskeyAuthenticationOptions]  = Schema.derived[PasskeyAuthenticationOptions]
  given Schema[AllowCredential]               = Schema.derived[AllowCredential]
  given Schema[PasskeyAuthenticationResponse] = Schema.derived[PasskeyAuthenticationResponse]
  given Schema[AssertionResponse]             = Schema.derived[AssertionResponse]
}
