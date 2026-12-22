package ssbudget.frontend.services

import com.raquo.laminar.api.L.*
import ssbudget.shared.api.{CategorySummary, PeriodDashboard, TransactionListResponse, UpdateLoan}
import ssbudget.shared.model.*

import java.time.LocalDate
import scala.concurrent.Future

/** The data of the Dashboard of a closed period, from one `PeriodDashboard`: constant, as of the end of the period's last day. Its "current period"
  * is that period and its "today" is that last day, so the derived figures of [[DataService]] (free money, saved, still to pay, …) work unchanged. It
  * writes nothing: the page shows no control that writes, and a write that is reached anyway fails.
  */
final class ArchivedDataService(d: PeriodDashboard) extends DataService {

  private def readOnly[A]: Future[A] = Future.failed(new IllegalStateException("The Dashboard of a closed period cannot be changed"))

  private val rates: Map[Currency, Double] = d.rates.map { case (code, rate) => Currency(code) -> rate }

  private def sum(accounts: List[Account]): Money = DataService.sumInPrimary(accounts.map(_.balance), rates, d.primary)

  private def ofRole(role: AccountRole): List[Account] = d.accounts.filter(_.role == role)

  override def today: LocalDate = d.lastDay

  override def initialize(): Future[Unit]     = Future.successful(())
  override def refreshIfStale(): Future[Unit] = Future.successful(())

  override def accounts: Signal[List[Account]]           = Val(d.accounts)
  override def spendingAccounts: Signal[List[Account]]   = Val(ofRole(AccountRole.Spending))
  override def savingsAccounts: Signal[List[Account]]    = Val(ofRole(AccountRole.Savings))
  override def investmentAccounts: Signal[List[Account]] = Val(ofRole(AccountRole.Investment))
  override def holdingAccounts: Signal[List[Account]]    = Val(ofRole(AccountRole.Holding))

  override def periods: Signal[List[Period]]                                 = Val(List(d.period))
  override def currentPeriod: Signal[Option[Period]]                         = Val(Some(d.period))
  override def freeMoneyHistory: Signal[Map[PeriodId, List[FreeMoneyPoint]]] =
    Val(FreeMoneyTrend.byPeriod(d.freeMoney.snapshots, d.freeMoney.causes))

  override def exchangeRates: Signal[Map[Currency, Double]]        = Val(rates)
  override def currencySettings: Signal[List[CurrencySetting]]     = Val(Nil)
  override def availableCurrencies: Signal[List[(String, String)]] = Val(Nil)
  override def enabledCurrencies: Signal[List[Currency]]           = Val(d.primary :: rates.keys.toList)
  override def primaryCurrency: Signal[Currency]                   = Val(d.primary)

  override def savingsBaselines: Signal[Map[AccountId, Money]] = Val(d.baselines.map(b => b.accountId -> b.baseline).toMap)
  override def investmentMoved: Signal[Map[AccountId, Long]]   = Val(d.baselines.map(b => b.accountId -> b.movedCents).toMap)
  override def currencyEffects: Signal[Map[AccountId, Long]]   = Val(d.baselines.map(b => b.accountId -> b.currencyEffectCents).toMap)

  override def categorySummaries: Signal[List[CategorySummary]]  = Val(d.categories)
  override def budgetedCategories: Signal[List[CategorySummary]] =
    Val(d.categories.filter(_.category.budgetType.isDefined).sortBy(_.category.name))

  override def loans: Signal[List[LoanState]]                        = Val(d.loans)
  override def deleteLoan(id: LoanId): Future[Unit]                  = readOnly
  override def updateLoan(id: LoanId, dto: UpdateLoan): Future[Unit] = readOnly

  override def bankAccountBalance: Signal[Money] = Val(sum(ofRole(AccountRole.Spending)))
  override def totalBalance: Signal[Money]       = Val(sum(d.accounts))

  override def addAccount(name: String, currency: Currency): Future[Unit]                                      = readOnly
  override def deleteAccount(accountId: AccountId): Future[Unit]                                               = readOnly
  override def updateAccountBalance(accountId: AccountId, amountCents: Long): Future[Unit]                     = readOnly
  override def startNewPeriod(asOf: Option[LocalDate]): Future[Unit]                                           = readOnly
  override def setPeriodExpectedEnd(id: PeriodId, expectedEnd: LocalDate): Future[Unit]                        = readOnly
  override def setPeriodPlannedSaving(id: PeriodId, plannedSavingCents: Long): Future[Unit]                    = readOnly
  override def setPeriodNote(id: PeriodId, note: Option[String]): Future[Unit]                                 = readOnly
  override def enableCurrency(code: String): Future[Unit]                                                      = readOnly
  override def disableCurrency(code: String): Future[Unit]                                                     = readOnly
  override def setPrimaryCurrency(code: String): Future[Unit]                                                  = readOnly
  override def refreshExchangeRates(): Future[Unit]                                                            = readOnly
  override def addSavingsAccount(name: String, currency: Currency, role: AccountRole): Future[Unit]            = readOnly
  override def updateAccount(id: AccountId, name: String, currency: Currency, role: AccountRole): Future[Unit] = readOnly
  override def setCategoryBudgetOverride(categoryId: CategoryId, remainingCents: Long): Future[Unit]           = readOnly
  override def clearCategoryBudgetOverride(categoryId: CategoryId): Future[Unit]                               = readOnly
  override def categoryPeriodTransactions(categoryId: CategoryId, limit: Int): Future[TransactionListResponse] = readOnly
  override def recentTransactions(limit: Int, uncategorizedOnly: Boolean): Future[TransactionListResponse]     = readOnly
  override def uncategorizedCount: Future[Int]                                                                 = readOnly
  override def setTransactionCategory(txId: BankTransactionId, categoryId: Option[CategoryId]): Future[Unit]   = readOnly
}
