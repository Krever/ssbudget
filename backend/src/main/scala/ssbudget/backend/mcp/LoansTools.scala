package ssbudget.backend.mcp

import cats.data.EitherT
import cats.effect.IO
import cats.implicits.*
import io.circe.Json
import io.circe.JsonObject
import io.circe.syntax.*
import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.TransactionFilter
import ssbudget.backend.service.{AccountReads, AccountService, AppClock, LoanService}
import ssbudget.shared.api.ApiError
import ssbudget.shared.model.*

import java.time.LocalDate
import scala.util.Try

/** The MCP tools of loans and estimated investment accounts (the owner's decision of 2026-12-01: "all of that configuring should be AI friendly"). A
  * token can make and change loans, their rates and statements; make a manual investment account, mark it estimated and record its statements; and
  * link a category to an INVESTMENT account as its transfer category. It cannot delete a loan or an account, or touch a bank-fed balance. The writes
  * go through [[LoanService]], [[AccountService]] and the category repository (with the settings history).
  */
final class LoansTools(repos: Repositories, loans: LoanService, accounts: AccountService, clock: AppClock) {

  import CategorizationTools.{ToolResult, arg, schema}
  import LoansTools.*

  private val text  = Json.obj("type" := "string")
  private val day   = Json.obj("type" := "string", "description" := "A day, YYYY-MM-DD")
  private val money = Json.obj("type" := "string", "description" := "An amount like 1234.56")

  val all: List[McpTool] = List(
    McpTool(
      name = "list_loans",
      description = "The open loans: what is still owed (`owed`; `estimated` when carried from a statement through payments), the last statement, " +
        "the rate in force, the last payment, and the principal repaid and the interest paid in the current period. A closed loan has `closed: true`.",
      inputSchema = schema()(),
      readOnly = true,
      run = _ =>
        for {
          states <- loans.live
          all    <- repos.loans.findAll
        } yield {
          // A closed loan that the current figures do not hold: its id and name, so that it can be opened again.
          val closed = all.filter(l => l.closedAt.isDefined && !states.exists(_.loan.id == l.id))
          Right((states.map(stateJson) ++ closed.map(l => Json.obj("id" := l.id, "name" := l.name, "closed" := true))).asJson)
        },
    ),
    McpTool(
      name = "preview_loan_payments",
      description = "The outflows that a payment text matches (no case, no diacritics; internal transfers and money coming in are never payments). " +
        "Check a payment text with this before create_loan or update_loan: it must match the instalments of that loan and nothing else.",
      inputSchema = schema("paymentText" -> text)("paymentText"),
      readOnly = true,
      run = args =>
        arg[String](args, "paymentText").traverse { needle =>
          loans.preview(needle).map { rows =>
            Json.obj(
              "count"    := rows.size,
              "payments" := rows
                .takeRight(MaxPreview)
                .map(r =>
                  Json
                    .obj("date" := r.bookedAt.toString.take(10), "amount" := amount(-r.amountCents), "currency" := r.currency, "text" := r.text.trim),
                ),
            )
          }
        },
    ),
    McpTool(
      name = "list_accounts",
      description = "All accounts: id, name, currency, type (spending, holding, savings, investment), live balance (an estimated investment " +
        "from its last statement and its deposits since), the source of its balance (manual, bank, card_group), whether it is estimated, and " +
        "when the balance was last set. The ids are for set_investment_estimated, add_investment_statement and link_transfer_category.",
      inputSchema = schema()(),
      readOnly = true,
      run = _ =>
        new AccountReads(repos, clock).all.map { all =>
          Right(all.map { a =>
            Json.obj(
              "id"               := a.id,
              "name"             := a.name,
              "currency"         := a.currency,
              "role"             := a.role,
              "balance"          := amount(a.balanceCents),
              "source"           := a.balanceSource,
              "estimated"        := a.isEstimated,
              "balanceUpdatedAt" := a.balanceUpdatedAt.map(_.toString),
            )
          }.asJson)
        },
    ),
    McpTool(
      name = "create_loan",
      description = "Makes a loan from a statement: the remaining principal at the end of `statementDate`, and the rate from that day on. " +
        "`interestBasis`: `monthly` when the schedule's interest of an instalment is principal × rate / 12 (mBank), `daily` when it follows the " +
        "days (the default). `chargePerPayment`: a fixed part of each instalment that lowers no principal (for example the interest of a payment " +
        "holiday). `amount`: the full credit amount (what was lent), for the percent still owed. Only after the user confirmed the values.",
      inputSchema = schema(
        "name"              -> text,
        "currency"          -> text,
        "paymentText"       -> text,
        "annualRatePercent" -> Json.obj("type" := "string", "description" := "The nominal annual rate, like 5.85"),
        "statementDate"     -> day,
        "principal"         -> money,
        "interestBasis"     -> basisSchema,
        "chargePerPayment"  -> money,
        "amount"            -> money,
      )("name", "currency", "paymentText", "annualRatePercent", "statementDate", "principal"),
      readOnly = false,
      run = args =>
        (for {
          name   <- field(arg[String](args, "name"))
          cur    <- field(arg[String](args, "currency").map(c => Currency(c.trim.toUpperCase)))
          text   <- field(arg[String](args, "paymentText"))
          rate   <- field(arg[String](args, "annualRatePercent").flatMap(percentBp))
          from   <- field(dayArg(args, "statementDate"))
          owed   <- field(arg[String](args, "principal").flatMap(cents))
          basis  <- field(basisArg(args).map(_.getOrElse(LoanInterestBasis.Daily)))
          charge <- field(arg[Option[String]](args, "chargePerPayment").flatMap(_.traverse(cents)).map(_.getOrElse(0L)))
          full   <- field(arg[Option[String]](args, "amount").flatMap(_.traverse(cents)))
          loan   <- write(loans.create(name, cur, text, rate, from, owed, basis, charge, full))
        } yield Json.obj("id" := loan.id, "name" := loan.name)).value,
    ),
    McpTool(
      name = "update_loan",
      description = "Changes the name, the payment text, the interest basis, the charge for each payment or the full credit amount (`amount`) " +
        "of a loan, or closes it (`closed: " +
        "true`, for a loan that is paid off) or opens it again. Only after the user confirmed.",
      inputSchema = schema(
        "loanId"           -> text,
        "name"             -> text,
        "paymentText"      -> text,
        "closed"           -> Json.obj("type" := "boolean"),
        "interestBasis"    -> basisSchema,
        "chargePerPayment" -> money,
        "amount"           -> money,
      )("loanId"),
      readOnly = false,
      run = args =>
        (for {
          id     <- field(arg[LoanId](args, "loanId"))
          name   <- field(arg[Option[String]](args, "name"))
          text   <- field(arg[Option[String]](args, "paymentText"))
          closed <- field(arg[Option[Boolean]](args, "closed"))
          basis  <- field(basisArg(args))
          charge <- field(arg[Option[String]](args, "chargePerPayment").flatMap(_.traverse(cents)))
          full   <- field(arg[Option[String]](args, "amount").flatMap(_.traverse(cents)))
          loan   <- write(loans.update(id, name, text, closed, basis, charge, full))
        } yield Json.obj("id" := loan.id, "name" := loan.name, "closed" := loan.closedAt.isDefined)).value,
    ),
    McpTool(
      name = "set_loan_rate",
      description = "The rate of a loan from a day on (a variable rate changes at its reset days). A rate of the same day is replaced. Only after " +
        "the user confirmed.",
      inputSchema = schema("loanId" -> text, "from" -> day, "annualRatePercent" -> text)("loanId", "from", "annualRatePercent"),
      readOnly = false,
      run = args =>
        (for {
          id   <- field(arg[LoanId](args, "loanId"))
          from <- field(dayArg(args, "from"))
          rate <- field(arg[String](args, "annualRatePercent").flatMap(percentBp))
          _    <- write(loans.setRate(id, from, rate))
        } yield Json.obj("loanId" := id, "from" := from.toString, "annualRateBp" := rate)).value,
    ),
    McpTool(
      name = "add_loan_statement",
      description = "The remaining principal of a loan at the end of a day, from a statement or the bank's app. A statement of the same day is " +
        "replaced. The answer gives what the app estimated for that day before, to check the rate and the payment text. Only after the user confirmed.",
      inputSchema = schema("loanId" -> text, "date" -> day, "principal" -> money, "note" -> text)("loanId", "date", "principal"),
      readOnly = false,
      run = args =>
        (for {
          id   <- field(arg[LoanId](args, "loanId"))
          on   <- field(dayArg(args, "date"))
          owed <- field(arg[String](args, "principal").flatMap(cents))
          note <- field(arg[Option[String]](args, "note"))
          s    <- write(loans.addStatement(id, on, owed, note))
        } yield Json
          .obj("date" := s.onDate.toString, "principal" := amount(s.principalCents), "estimateBefore" := s.estimateBeforeCents.map(amount))).value,
    ),
    McpTool(
      name = "create_investment_account",
      description = "Makes a manual investment account with its value at the end of `date` (from a statement). Only after the user confirmed.",
      inputSchema = schema("name" -> text, "currency" -> text, "value" -> money, "date" -> day)("name", "currency", "value", "date"),
      readOnly = false,
      run = args =>
        (for {
          name  <- field(arg[String](args, "name"))
          cur   <- field(arg[String](args, "currency").map(c => Currency(c.trim.toUpperCase)))
          value <- field(arg[String](args, "value").flatMap(cents))
          on    <- field(dayArg(args, "date"))
          acc   <- write(accounts.createInvestment(name, cur, value, on))
        } yield Json.obj("id" := acc.id, "name" := acc.name)).value,
    ),
    McpTool(
      name = "set_investment_estimated",
      description = "Marks a manual investment account estimated: its balance is then its last statement plus what was moved into it since (the " +
        "transactions of its transfer category). It needs a transfer category first (link_transfer_category). Only after the user confirmed.",
      inputSchema = schema("accountId" -> text, "estimated" -> Json.obj("type" := "boolean"))("accountId", "estimated"),
      readOnly = false,
      run = args =>
        (for {
          id  <- field(arg[AccountId](args, "accountId"))
          on  <- field(arg[Boolean](args, "estimated"))
          acc <- write(accounts.setEstimated(id, on))
        } yield Json.obj("id" := acc.id, "estimated" := acc.isEstimated)).value,
    ),
    McpTool(
      name = "add_investment_statement",
      description = "The value of a manual investment account at the end of a day, from a statement. Only after the user confirmed.",
      inputSchema = schema("accountId" -> text, "date" -> day, "value" -> money)("accountId", "date", "value"),
      readOnly = false,
      run = args =>
        (for {
          id    <- field(arg[AccountId](args, "accountId"))
          on    <- field(dayArg(args, "date"))
          value <- field(arg[String](args, "value").flatMap(cents))
          acc   <- write(accounts.addStatement(id, value, on))
        } yield Json.obj("id" := acc.id, "value" := amount(value), "date" := on.toString)).value,
    ),
    McpTool(
      name = "link_transfer_category",
      description = "Makes a category the transfer category of an INVESTMENT account (`accountId: null` removes the link). Its transactions are then " +
        "money moved to or from that investment: no longer spend or income, never a budget. With `preview: true` it writes nothing and gives the " +
        "category's transactions: show them to the user, and propose the link only for a category that holds the deposits of that investment and " +
        "nothing else. `since` (a day, not before the account's first value): the link and the account count from that day in the settings history, " +
        "so the closed periods after it have the account and its deposits as money moved (it changes their figures); without it both count " +
        "from now. Only after the user confirmed.",
      inputSchema = schema(
        "categoryId" -> text,
        "accountId"  -> Json.obj("type" := List("string", "null")),
        "preview"    -> Json.obj("type" := "boolean"),
        "since"      -> day,
      )(
        "categoryId",
      ),
      readOnly = false,
      run = linkTransfer,
    ),
  )

  private def linkTransfer(args: JsonObject): ToolResult =
    (for {
      catId    <- field(arg[CategoryId](args, "categoryId"))
      accId    <- field(arg[Option[AccountId]](args, "accountId"))
      preview  <- field(arg[Option[Boolean]](args, "preview").map(_.getOrElse(false)))
      since    <- field(arg[Option[String]](args, "since").flatMap(_.traverse(t => dayArg(JsonObject("since" -> Json.fromString(t)), "since"))))
      category <- EitherT.fromOptionF(repos.categories.findById(catId), s"Category not found: ${catId.value}")
      account  <- accId.traverse(id => EitherT.fromOptionF(repos.accounts.findById(id), s"Account not found: ${id.value}"))
      _        <-
        EitherT.cond[IO](account.forall(_.role == AccountRole.Investment), (), s"${account.map(_.name).getOrElse("")} is not an investment account")
      rows     <-
        EitherT.liftF(repos.bankTransactions.query(TransactionFilter(category = Some(catId.value)), "date", asc = false, limit = None).map(_._1))
      result   <-
        if preview then EitherT.rightT[IO, String](
          Json.obj(
            "category"     := category.name,
            "transactions" := rows.size,
            "net"          := amount(rows.map(_.amountCents).sum),
            "sample"       := rows
              .take(MaxPreview)
              .map(t => Json.obj("date" := t.bookedAt.toString.take(10), "amount" := amount(t.amountCents), "text" := t.description)),
          ),
        )
        else
          write(accounts.linkTransfer(catId, accId, since))
            .map(_ => Json.obj("category" := category.name, "accountId" := accId, "since" := since.map(_.toString)))
    } yield result).value
}

object LoansTools {

  val MaxPreview = 40

  private def field[A](either: Either[String, A]): EitherT[IO, String, A] = EitherT.fromEither[IO](either)

  private def write[A](result: IO[Either[ApiError, A]]): EitherT[IO, String, A] =
    EitherT(result.map(_.left.map(e => s"${e.message}. Nothing was written.")))

  private def dayArg(args: JsonObject, name: String): Either[String, LocalDate] =
    CategorizationTools
      .arg[String](args, name)
      .flatMap(t => Try(LocalDate.parse(t.trim)).toEither.leftMap(_ => s"Invalid `$name`: '$t' is not a day"))

  private[mcp] def cents(text: String): Either[String, Long] =
    Try((BigDecimal(text.trim.replace(",", ".")) * 100).setScale(0, BigDecimal.RoundingMode.HALF_UP).toLongExact).toEither.leftMap(_ =>
      s"'$text' is not an amount",
    )

  private def percentBp(text: String): Either[String, Int] =
    Try((BigDecimal(text.trim.replace(",", ".").stripSuffix("%")) * 100).setScale(0, BigDecimal.RoundingMode.HALF_UP).toIntExact).toEither
      .leftMap(_ => s"'$text' is not a rate in percent")

  private[mcp] def amount(cents: Long): String = BigDecimal(cents, 2).toString

  private val basisSchema = Json.obj("type" := "string", "enum" := List("monthly", "daily"))

  private def basisArg(args: JsonObject): Either[String, Option[LoanInterestBasis]] =
    CategorizationTools
      .arg[Option[String]](args, "interestBasis")
      .flatMap(_.traverse(t => LoanInterestBasis.fromString(t.trim).leftMap(_ => s"Invalid `interestBasis`: '$t' (monthly or daily)")))

  private def stateJson(s: LoanState): Json =
    Json
      .obj(
        "id"                     := s.loan.id,
        "name"                   := s.loan.name,
        "currency"               := s.loan.currency,
        "paymentText"            := s.loan.paymentText,
        "interestBasis"          := LoanInterestBasis.asString(s.loan.interestBasis),
        "chargePerPayment"       := amount(s.loan.chargePerPaymentCents),
        "amount"                 := s.loan.amountCents.map(amount),
        "leftPercent"            := s.leftPercent,
        "owed"                   := s.principalCents.map(amount),
        "estimated"              := s.estimated,
        "paidOff"                := s.paidOff,
        "annualRatePercent"      := s.rateBp.map(bp => BigDecimal(bp, 2).toString),
        "lastPayment"            := s.lastPaymentCents.map(amount),
        "repaidThisPeriod"       := amount(s.repaidCents),
        "interestThisPeriod"     := amount(s.interestCents),
        "statement"              := s.statement.map(st => Json.obj("date" := st.onDate.toString, "principal" := amount(st.principalCents))),
        "paymentsSinceStatement" := s.paymentsSinceStatement,
        "closed"                 := s.loan.closedAt.isDefined,
      )
      .dropNullValues
}
