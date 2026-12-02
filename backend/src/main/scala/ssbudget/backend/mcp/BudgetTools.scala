package ssbudget.backend.mcp

import cats.data.EitherT
import cats.effect.IO
import cats.implicits.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import ssbudget.backend.db.Repositories
import ssbudget.backend.service.{AppClock, CategoryService, CategorySummaryService}
import ssbudget.shared.api.{ApiError, CategorySummary, UpdateCategory}
import ssbudget.shared.model.*

/** The MCP tools of category budgets (the owner's decision of 2026-12-02: "add missing tools to mcp", for a planned income). A token reads the budget
  * settings and figures of every category, sets the budget of a category (a planned spend or a planned income), and sets the remaining amount of the
  * current period (the Plan card's "Paid" / "Received"). The writes go through [[CategoryService]], which keeps the settings history.
  */
final class BudgetTools(repos: Repositories, categories: CategoryService, summaries: CategorySummaryService, clock: AppClock) {

  import CategorizationTools.{ToolResult, arg, schema}
  import LoansTools.{amount, cents}

  private val text = Json.obj("type" := "string")

  val all: List[McpTool] = List(
    McpTool(
      name = "list_budgets",
      description = "Every category with its budget settings: `budgetType` (steady, bill, subscription; null = not a budget), `method` (average, " +
        "median or fixed), `lookbackMonths` (null = all history), `fixedAmount` with `direction`, `billPayments`, and `transferAccountId` (a " +
        "transfer category is never a budget). For a budget also the figures of the current period: `expectedMonthly` and its `direction` " +
        "(spend or income), `thisPeriod` (so far, in that direction), `remaining` (what free money still counts) and `override` (a remaining amount " +
        "set by hand). Amounts are in the primary currency.",
      inputSchema = schema()(),
      readOnly = true,
      run = _ => rows.map(r => Right(r.asJson)),
    ),
    McpTool(
      name = "set_category_budget",
      description = "Sets the budget of a category. `budgetType` (required): steady (spread over the period), bill (expected in `billPayments` " +
        "payments; each releases its part), subscription (a pool drawn down), or null (not a budget). `method`: average or median of the last " +
        "`lookbackMonths` completed months (null = all history), or fixed: then `fixedAmount` (positive) and `direction` (spend or income) are " +
        "required. A planned income (money that comes in each period) is a bill with direction income. Omitted fields keep their value. Only " +
        "after the user confirmed.",
      inputSchema = schema(
        "categoryId"     -> text,
        "budgetType"     -> Json.obj(
          "type" := List("string", "null"),
          "enum" := List(Json.fromString("steady"), Json.fromString("bill"), Json.fromString("subscription"), Json.Null),
        ),
        "method"         -> Json.obj("type" := "string", "enum" := List("average", "median", "fixed")),
        "lookbackMonths" -> Json.obj("type" := List("integer", "null"), "minimum" := 1),
        "fixedAmount"    -> Json.obj("type" := "string", "description" := "An amount like 2000.00, positive"),
        "direction"      -> Json.obj("type" := "string", "enum" := List("spend", "income")),
        "billPayments"   -> Json.obj("type" := "integer", "minimum" := 1, "maximum" := Category.maxBillPayments),
      )("categoryId", "budgetType"),
      readOnly = false,
      run = setBudget,
    ),
    McpTool(
      name = "set_budget_remaining",
      description = "Sets what a budget still expects in the CURRENT period, by hand, in place of what its type computes: 0 closes it (the Plan " +
        "card's \"Paid\" / \"Received\", for a payment that will not come or came in another category). `remaining` is positive, in the " +
        "direction of the budget; null removes the amount set by hand. Only after the user confirmed.",
      inputSchema = schema("categoryId" -> text, "remaining" -> Json.obj("type" := List("string", "null")))("categoryId", "remaining"),
      readOnly = false,
      run = setRemaining,
    ),
  )

  private def setBudget(args: JsonObject): ToolResult =
    (for {
      id       <- field(arg[CategoryId](args, "categoryId"))
      _        <- EitherT.cond[IO](args.contains("budgetType"), (), "`budgetType` is required (null: not a budget). Nothing was written.")
      typeText <- field(arg[Option[String]](args, "budgetType"))
      typ      <- field(typeText.traverse(t => CategoryBudgetType.fromString(t.trim).leftMap(_ => s"Invalid `budgetType`: '$t'")))
      category <- EitherT.fromOptionF(repos.categories.findById(id), s"Category not found: ${id.value}")
      _        <- EitherT.cond[IO](
                    typ.isEmpty || category.transferAccount.isEmpty,
                    (),
                    s"${category.name} is the transfer category of an investment account: it is never a budget. Nothing was written.",
                  )
      method   <- field(arg[Option[String]](args, "method").flatMap(_.traverse(m => CategoryBudgetMethod.fromString(m.trim))))
      lookback <- field(
                    if args.contains("lookbackMonths") then arg[Option[Int]](args, "lookbackMonths").map(Some(_))
                    else Right(None),
                  )
      fixed    <- field(arg[Option[String]](args, "fixedAmount").flatMap(_.traverse(cents)))
      dir      <- field(arg[Option[String]](args, "direction").flatMap(_.traverse(direction)))
      payments <- field(arg[Option[Int]](args, "billPayments"))
      newMethod = method.getOrElse(category.budget.method)
      signed   <- field(
                    (newMethod, fixed, dir) match {
                      case (CategoryBudgetMethod.Fixed, Some(a), Some(d)) if a > 0   => Right(Some(if d then -a else a))
                      case (CategoryBudgetMethod.Fixed, Some(_), Some(_))            => Left("`fixedAmount` is above zero. Nothing was written.")
                      case (CategoryBudgetMethod.Fixed, Some(_), None)               =>
                        Left("A `fixedAmount` needs a `direction` (spend or income). Nothing was written.")
                      case (CategoryBudgetMethod.Fixed, None, _) if method.isDefined =>
                        Left("The fixed method needs a `fixedAmount` and a `direction`. Nothing was written.")
                      case (CategoryBudgetMethod.Fixed, None, _)                     => Right(category.budget.fixedCents)
                      case (_, Some(_), _)                                           =>
                        Left("A `fixedAmount` is only for the fixed method. Nothing was written.")
                      case _                                                         => Right(None)
                    },
                  )
      updated   = category
                    .copy(
                      budgetType = typ,
                      budget = CategoryBudget(newMethod, lookback.getOrElse(category.budget.lookbackMonths), signed),
                      billPayments = payments.getOrElse(category.billPayments),
                    )
      _        <- EitherT(categories.update(id, UpdateCategory.of(updated)).map(_.left.map((e: ApiError) => s"${e.message}. Nothing was written.")))
      out      <- EitherT.liftF(rows.map(_.find(_("id").contains(id.asJson)).map(_.asJson).getOrElse(Json.Null)))
    } yield out).value

  private def setRemaining(args: JsonObject): ToolResult =
    (for {
      id      <- field(arg[CategoryId](args, "categoryId"))
      value   <- field(arg[Option[String]](args, "remaining").flatMap(_.traverse(cents)))
      _       <- EitherT.cond[IO](value.forall(_ >= 0), (), "`remaining` is not below zero; the direction comes from the budget. Nothing was written.")
      summary <- EitherT.fromOptionF(summaries.summaries.map(_.find(_.category.id == id)), s"Category not found: ${id.value}")
      _       <- EitherT.cond[IO](summary.category.budgetType.isDefined, (), s"${summary.category.name} is not a budget. Nothing was written.")
      income   = isIncome(summary)
      _       <- EitherT(
                   categories
                     .setOverride(id, value.map(v => if income then -v else v))
                     .map(_.left.map((e: ApiError) => s"${e.message}. Nothing was written.")),
                 )
      out     <- EitherT.liftF(rows.map(_.find(_("id").contains(id.asJson)).map(_.asJson).getOrElse(Json.Null)))
    } yield out).value

  /** One row for each category: its settings, and the figures of the current period for a budget. */
  private def rows: IO[List[JsonObject]] =
    for {
      cats   <- repos.categories.findAll
      sums   <- summaries.summaries.map(_.map(s => s.category.id -> s).toMap)
      period <- repos.periods.findCurrent
      today  <- clock.today
      elapsed = period.fold(0.0)(_.elapsedFraction(today))
    } yield cats.sortBy(_.name.toLowerCase).map { c =>
      val settings = JsonObject(
        "id"                -> c.id.asJson,
        "name"              -> c.name.asJson,
        "budgetType"        -> c.budgetType.map(CategoryBudgetType.asString).asJson,
        "method"            -> CategoryBudgetMethod.asString(c.budget.method).asJson,
        "lookbackMonths"    -> c.budget.lookbackMonths.asJson,
        "fixedAmount"       -> c.budget.fixedCents.map(f => amount(math.abs(f))).asJson,
        "fixedDirection"    -> c.budget.fixedCents.map(f => if f < 0 then "income" else "spend").asJson,
        "billPayments"      -> c.billPayments.asJson,
        "transferAccountId" -> c.transferAccount.asJson,
      )
      sums.get(c.id).filter(_ => c.budgetType.isDefined).fold(settings) { s =>
        val sign = if isIncome(s) then -1 else 1
        settings
          .add("expectedMonthly", amount(math.abs(s.expectedMonthlyCents)).asJson)
          .add("direction", (if sign < 0 then "income" else "spend").asJson)
          .add("thisPeriod", amount(s.currentPeriodSpentCents * sign).asJson)
          .add("remaining", amount(math.abs(s.remainingCents(elapsed))).asJson)
          .add("override", s.overrideRemainingCents.map(o => amount(math.abs(o))).asJson)
      }
    }

  /** A budget expects income when its figure is negative (the app's sign: spend is positive). */
  private def isIncome(s: CategorySummary): Boolean = s.expectedMonthlyCents < 0

  private def direction(t: String): Either[String, Boolean] = t.trim match {
    case "income" => Right(true)
    case "spend"  => Right(false)
    case other    => Left(s"Invalid `direction`: '$other' (spend or income)")
  }

  private def field[A](either: Either[String, A]): EitherT[IO, String, A] = EitherT.fromEither[IO](either)
}
