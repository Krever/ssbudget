package ssbudget.backend.service

import cats.effect.IO
import cats.implicits.*
import ssbudget.backend.db.Repositories
import ssbudget.shared.api.*
import ssbudget.shared.model.*

import java.util.UUID

/** The accounts of the user: to make one, to change its name, currency and type, to set its balance by hand, and to delete it.
  *
  * The rules of an account are here and not in the route file: which type an account can take, when its currency can still change, and which accounts
  * are driven by a bank and so cannot be edited or deleted by hand.
  */
class AccountService(repos: Repositories, clock: AppClock = AppClock.system) {

  private type Result[A] = IO[Either[ApiError, A]]

  def create(dto: CreateAccount): Result[Account] = clock.now.flatMap { now =>
    val accountId = AccountId(UUID.randomUUID().toString)
    val account   = Account(accountId, dto.name, dto.currency, dto.role, 0L, BalanceSource.Manual, Some(now))
    // With the opening zero balance on record: without it, the first balance set later becomes the account's period-start baseline, and
    // money put into a new account never shows as a change in the period it was added.
    repos.accounts.createWithOpeningBalance(account, now).as(Right(account))
  }

  def update(id: AccountId, dto: UpdateAccount): Result[Account] = {
    for {
      existingOpt <- repos.accounts.findById(id)
      result      <- existingOpt match {
                       case Some(existing) =>
                         val role = dto.role.getOrElse(existing.role)
                         // The account of a card group is the remaining limit of the cards: that is spendable money and nothing else.
                         if role != existing.role && existing.balanceSource == BalanceSource.CardGroup then {
                           IO.pure(Left(ApiError.invalid("The account of a card group stays a spending account")))
                         } else {
                           val updated = existing.copy(name = dto.name, currency = dto.currency, role = role)
                           // Only an investment account has transfer categories.
                           // One write: an account that is no longer an investment loses its transfer categories in the same transaction.
                           val save    = clock.now.flatMap(now => repos.accounts.update(updated, now)).as(Right(updated))
                           if dto.currency == existing.currency then save
                           else {
                             // The recorded balances and the bank entries of the account are amounts in its currency. A new currency would
                             // give them a new meaning with no conversion. It is thus possible only while the account is still empty.
                             (repos.balanceSnapshots.findByAccount(id), repos.bankConnections.findLinkByAccount(id)).flatMapN { (history, link) =>
                               if link.isDefined then IO.pure(
                                 Left(ApiError.invalid("The currency cannot change: the account is linked to a bank account")),
                               )
                               else if existing.balanceCents != 0 || history.exists(_.amount != 0) then IO.pure(
                                 Left(
                                   ApiError.invalid("The currency cannot change: the account has a balance history in its currency. Add a new account."),
                                 ),
                               )
                               else save
                             }
                           }
                         }
                       case None           => IO.pure(Left(ApiError.notFound(s"Account not found: ${id.value}")))
                     }
    } yield result
  }

  def updateBalance(id: AccountId, dto: UpdateAccountBalance): Result[Account] = {
    for {
      existingOpt <- repos.accounts.findById(id)
      result      <- existingOpt match {
                       case None                                 =>
                         IO.pure(Left(ApiError.notFound(s"Account not found: ${id.value}")))
                       case Some(existing) if !existing.isManual =>
                         IO.pure(Left(ApiError.invalid("This account's balance is driven by a bank sync and cannot be edited manually")))
                       case Some(existing)                       =>
                         clock.now.flatMap { now =>
                           repos.accounts
                             .setBalance(id, dto.newBalanceCents, BalanceSource.Manual, now)
                             .as(Right(existing.copy(balanceCents = dto.newBalanceCents, balanceUpdatedAt = Some(now))))
                         }
                     }
    } yield result
  }

  def delete(id: AccountId): Result[Unit] = {
    for {
      accOpt <- repos.accounts.findById(id)
      result <- accOpt match {
                  case Some(a) if !a.isManual =>
                    IO.pure(Left(ApiError.invalid("This account's balance is driven by a bank link or card group; unlink it first, then delete.")))
                  case _                      =>
                    clock.now.flatMap(now => repos.accounts.deleteWithHistory(id, now)).as(Right(()))
                }
    } yield result
  }

  /** A manual investment account with its first value, recorded at the end of `day` (a statement): no opening zero record. */
  def createInvestment(name: String, currency: Currency, valueCents: Long, day: java.time.LocalDate): Result[Account] =
    if name.trim.isEmpty then IO.pure(Left(ApiError.invalid("An account needs a name.")))
    else {
      val at      = endOf(day)
      val account =
        Account(AccountId(UUID.randomUUID().toString), name.trim, currency, AccountRole.Investment, valueCents, BalanceSource.Manual, Some(at))
      // The first record is of `day`, but the account exists in the settings history from now, as the transfer category that is linked to it
      // now. A period that closed before the setup keeps its figures: with the account in it and the link not, its deposits were a market result.
      clock.now.flatMap(now => repos.accounts.createWithOpeningBalance(account, at, if now.isAfter(at) then now else at).as(Right(account)))
    }

  /** Marks a manual investment account estimated (its balance is its last statement plus what was moved into it since), or not. It needs a transfer
    * category, which tells what is moved into it.
    */
  def setEstimated(id: AccountId, on: Boolean): Result[Account] =
    repos.accounts.findById(id).flatMap {
      case None                                              => IO.pure(Left(ApiError.notFound(s"Account not found: ${id.value}")))
      case Some(a) if on && !a.isManual                      => IO.pure(Left(ApiError.invalid(s"${a.name} has its balance from a bank: it is not estimated")))
      case Some(a) if on && a.role != AccountRole.Investment => IO.pure(Left(ApiError.invalid(s"${a.name} is not an investment account")))
      case Some(a)                                           =>
        repos.categories.findAll.flatMap { cats =>
          if on && !cats.exists(_.transferAccount.contains(id)) then IO.pure(
            Left(ApiError.invalid(s"${a.name} has no transfer category: link the category of its deposits first")),
          )
          else repos.accounts.setEstimated(id, on).as(Right(a.copy(estimated = on)))
        }
    }

  /** Makes a category the transfer category of an investment account (or of none). With `since`, the link and the account count from that day in the
    * settings history, so the periods after it have the account and its deposits as moved money; without it both count from now. `since` is not after
    * today and not before the account's first value (the account cannot exist before it has a value).
    */
  def linkTransfer(categoryId: CategoryId, accountId: Option[AccountId], since: Option[java.time.LocalDate]): Result[Category] =
    repos.categories.findById(categoryId).flatMap {
      case None           => IO.pure(Left(ApiError.notFound(s"Category not found: ${categoryId.value}")))
      case Some(category) =>
        val checked: IO[Either[ApiError, Option[java.time.Instant]]] = (accountId, since) match {
          case (None, Some(_))      => IO.pure(Left(ApiError.invalid("A since date is for a link, not for its removal.")))
          case (None, None)         => IO.pure(Right(None))
          case (Some(id), sinceDay) =>
            repos.accounts.findById(id).flatMap {
              case None                                        => IO.pure(Left(ApiError.notFound(s"Account not found: ${id.value}")))
              case Some(a) if a.role != AccountRole.Investment => IO.pure(Left(ApiError.invalid(s"${a.name} is not an investment account")))
              case Some(a)                                     =>
                sinceDay.fold(IO.pure[Either[ApiError, Option[java.time.Instant]]](Right(None))) { day =>
                  (clock.today, repos.balanceSnapshots.findByAccount(id)).mapN { (today, records) =>
                    val first = records.map(r => PeriodWindow.dayOf(r.recordedAt)).minOption
                    if day.isAfter(today) then Left(ApiError.invalid(s"The since date $day is after today."))
                    else if first.forall(day.isBefore) then Left(
                      ApiError
                        .invalid(s"${a.name} has no value before ${first.fold("now")(_.toString)}: the since date is not before its first value."),
                    )
                    else Right(Some(PeriodWindow.startOf(day)))
                  }
                }
            }
        }
        checked.flatMap {
          case Left(error) => IO.pure(Left(error))
          case Right(from) =>
            val linked = category.copy(transferAccount = accountId).normalized
            clock.now.flatMap(now => repos.categories.linkTransfer(linked, from, now)).as(Right(linked))
        }
    }

  /** The value of a manual investment account at the end of `day`, from a statement. */
  def addStatement(id: AccountId, valueCents: Long, day: java.time.LocalDate): Result[Account] =
    repos.accounts.findById(id).flatMap {
      case None                                                       => IO.pure(Left(ApiError.notFound(s"Account not found: ${id.value}")))
      case Some(a) if !a.isManual || a.role != AccountRole.Investment =>
        IO.pure(Left(ApiError.invalid(s"${a.name} is not a manual investment account")))
      case Some(_)                                                    =>
        clock.today.flatMap { today =>
          // A statement of an earlier day goes into the history; it is the current balance only when no later one was set.
          if day.isAfter(today) then IO.pure(Left(ApiError.invalid(s"A statement is of a past day, not of $day.")))
          else
            repos.accounts.recordBalance(id, valueCents, endOf(day)) *>
              repos.accounts.findById(id).map(_.toRight(ApiError.notFound(s"Account not found: ${id.value}")))
        }
    }

  /** The last millisecond of a day: a statement is the value at the end of its day. */
  private def endOf(day: java.time.LocalDate): java.time.Instant = PeriodWindow.startOf(day.plusDays(1)).minusMillis(1)
}
