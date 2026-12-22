package ssbudget.backend.service

import cats.effect.IO
import cats.implicits.*
import ssbudget.backend.db.Repositories
import ssbudget.shared.api.*
import ssbudget.shared.model.*

import java.time.LocalDate
import java.util.UUID

/** The list of subscriptions: the rules of its settings, and its figures from the bank entries ([[SubscriptionMath]]). The page and the MCP tools
  * both use it, so an edit is the same from both. A subscription has no effect on free money, the budgets or the daily record.
  */
final class SubscriptionService(repos: Repositories, loans: LoanService, clock: AppClock) {

  private type Result[A] = IO[Either[ApiError, A]]

  def list: IO[SubscriptionList] =
    for {
      today   <- clock.today
      subs    <- repos.subscriptions.findAll
      rates   <- RateTable.load(repos)
      charges <- if subs.isEmpty then IO.pure(Nil) else SubscriptionLinks.charges(repos)
      find     = SubscriptionLinks.of(subs)
      own      = charges.flatMap(c => find(c).map(s => s.id -> c)).groupMap(_._1)(_._2)
    } yield SubscriptionList(rates.primary, subs.map(s => SubscriptionMath.state(s, own.getOrElse(s.id, Nil), rates, today)))

  /** The regular payments that nothing in the app accounts for ([[ChargeOwner]]), in any category. */
  def unlistedCharges: IO[List[UnlistedCharge]] = survey.map(_.proposals)

  def hidden: IO[List[HiddenCharge]] = repos.subscriptions.findHidden

  /** "This is no subscription": its payments are not proposed again. A filter loses its amount, so that the next purchases in that shop are not
    * proposed either. It keeps the amount when the text is also of a listed subscription or of another proposal (`APPLE.COM/BILL`): those must stay.
    */
  def hide(dto: HideCharge): Result[HiddenCharge] =
    for {
      now   <- clock.now
      found <- survey
      others = found.proposals.map(_.filters).filterNot(_.toList.exists(dto.filters.toList.contains)).map(FilterMatcher.any)
      loose  = dto.filters.anyAmountWhere { f =>
                 val anyAmount = new FilterMatcher(f.copy(amountCents = None))
                 !found.charges.exists(c => anyAmount.fits(c) && (found.isListed(c) || others.exists(_(c))))
               }
      text   = Some(dto.text.trim).filter(_.nonEmpty).getOrElse(loose.toList.head.text)
      made   = HiddenCharge(HiddenChargeId(UUID.randomUUID().toString), text, loose, now)
      _     <- repos.subscriptions.hide(made)
    } yield Right(made)

  def unhide(id: HiddenChargeId): Result[Unit] =
    repos.subscriptions.unhide(id).map(Either.cond(_, (), ApiError.notFound(s"Hidden payment not found: ${id.value}")))

  /** A warning for each subscription that ended and was paid again after that. It stays until the user changes the end. */
  def warnings: IO[List[DataWarning]] =
    repos.subscriptions.findAll.flatMap { subs =>
      // Each page asks for the warnings, so only the charges since the first end are read: an earlier one is of no interest here.
      subs.flatMap(_.endedOn).minOption.fold(IO.pure(List.empty[DataWarning])) { firstEnd =>
        SubscriptionLinks.charges(repos, from = Some(firstEnd)).map { charges =>
          val find   = SubscriptionLinks.of(subs)
          val newest = SubscriptionMath.newestFirst(charges)
          for {
            s   <- subs
            end <- s.endedOn
            c   <- newest.find(c => find(c).exists(_.id == s.id)).filter(SubscriptionMath.afterEnd(s, _))
          } yield DataWarning(
            "charged-after-end",
            s"${s.name} ended on $end, but it was charged again: ${BigDecimal(c.amountCents, 2)} ${c.currency.code} on ${c.day}. See Subscriptions.",
          )
        }
      }
    }

  /** The payments that these filters match now, newest first: to check them before a write. */
  def preview(filters: PaymentFilters): IO[List[SubscriptionPayment]] =
    (RateTable.load(repos), SubscriptionLinks.charges(repos)).mapN { (rates, charges) =>
      SubscriptionMath.payments(charges.filter(FilterMatcher.any(filters)), rates)
    }

  def create(settings: SubscriptionSettings): Result[Subscription] =
    clock.now.flatMap { now =>
      checked(settings).traverse { ok =>
        val made = Subscription(SubscriptionId(UUID.randomUUID().toString), ok, now)
        repos.subscriptions.create(made).as(made)
      }
    }

  /** Changes the settings: `edit` gets those of now, so a change of one field leaves the others as they are. */
  def change(id: SubscriptionId)(edit: SubscriptionSettings => SubscriptionSettings): Result[Subscription] =
    repos.subscriptions
      .modify(id)(s => checked(edit(s.settings)).map(ok => s.copy(settings = ok)))
      .map(_.getOrElse(Left(notFound(id))))

  def update(id: SubscriptionId, settings: SubscriptionSettings): Result[Subscription] = change(id)(_ => settings)

  /** Records the day it ended, or takes it away. */
  def setEnd(id: SubscriptionId, endedOn: Option[LocalDate]): Result[Subscription] = change(id)(_.copy(endedOn = endedOn))

  /** The same subscription with a new bank text or price. */
  def addFilters(id: SubscriptionId, more: PaymentFilters): Result[Subscription] = change(id)(s => s.copy(filters = s.filters ++ more))

  /** Deletes the entry of the list. The transactions stay. */
  def delete(id: SubscriptionId): Result[Unit] = repos.subscriptions.delete(id).map(Either.cond(_, (), notFound(id)))

  private def checked(s: SubscriptionSettings): Either[ApiError, SubscriptionSettings] =
    Either.cond(
      s.name.trim.nonEmpty,
      s.copy(name = s.name.trim, note = s.note.map(_.trim).filter(_.nonEmpty)),
      ApiError.invalid("A subscription needs a name."),
    )

  private def notFound(id: SubscriptionId): ApiError = ApiError.notFound(s"Subscription not found: ${id.value}")

  /** All charges with their owners, and what is proposed from the rest. */
  final private class Survey(val charges: List[Charge], owner: Charge => Option[ChargeOwner], today: LocalDate) {
    lazy val proposals: List[UnlistedCharge] = RegularPayments.proposals(charges.filter(owner(_).isEmpty), charges, today)

    def isListed(c: Charge): Boolean = owner(c).contains(ChargeOwner.Listed)
  }

  private def survey: IO[Survey] =
    for {
      today       <- clock.today
      subs        <- repos.subscriptions.findAll
      hidden      <- repos.subscriptions.findHidden
      instalments <- loans.instalmentIds
      categories  <- repos.categories.findAll
      charges     <- SubscriptionLinks.charges(repos)
    } yield new Survey(charges, ChargeOwner.of(subs, hidden, instalments, categories), today)
}
