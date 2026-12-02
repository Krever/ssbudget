package ssbudget.backend.mcp

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{ACursor, Json, JsonObject}
import org.http4s.*
import org.http4s.circe.*
import org.http4s.implicits.*
import org.typelevel.ci.*
import ssbudget.backend.auth.McpTokenService
import ssbudget.backend.banking.{CategorizationService, RuleEngineService}
import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.RepositorySpec
import ssbudget.backend.service.AppClock
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

/** The MCP tools of category budgets: read the settings and figures of each category, set a budget (a planned spend or a planned income), and set the
  * remaining amount of the current period (the Plan card's "Paid" / "Received").
  */
class BudgetToolsSpec extends RepositorySpec {

  private var token = ""
  private val now   = Instant.parse("2026-03-10T12:00:00Z")
  private val rata  = CategoryId("rata")

  private def incoming(id: String, cents: Long, day: String): BankTransaction =
    BankTransaction(
      BankTransactionId(id),
      BankConnectionId("c"),
      "uid",
      Some(id),
      id,
      cents,
      Currency.PLN,
      TransactionStatus.Booked,
      Instant.parse(s"${day}T00:00:00Z"),
      Some("KAROLINA"),
      None,
      Some("RATA DZIALKA"),
      None,
      Some(rata),
      "{}",
      now,
      false,
      Some(CategorySource.Manual),
    )

  /** An open period from 1 March; the category "Rata" (no budget) with one 2,000.00 coming in each month, the last one on 5 March. */
  private def fixtures: IO[(Repositories, HttpApp[IO])] = {
    val repos  = Repositories.fromTransactor(xa)
    val server = McpGuide.server(repos, new CategorizationService(repos, new RuleEngineService(repos)), AppClock.fixed(now))
    val auth   = new McpTokenService(repos.mcpTokens)
    for {
      made <- auth.create("test")
      _     = token = made.toOption.get.token
      _    <- repos.periods.create(Period(PeriodId("p"), Instant.parse("2026-03-01T08:00:00Z"), LocalDate.parse("2026-04-01"), None))
      _    <- repos.categories.create(Category(rata, "Rata", None), Instant.EPOCH)
      _    <- repos.bankTransactions.insertNew(incoming("j", 200000L, "2026-01-12"))
      _    <- repos.bankTransactions.insertNew(incoming("f", 200000L, "2026-02-12"))
      _    <- repos.bankTransactions.insertNew(incoming("m", 200000L, "2026-03-05"))
    } yield (repos, McpRoutes.make(auth, server).orNotFound)
  }

  private def send(app: HttpApp[IO], body: Json): IO[Json] =
    app.run(Request[IO](Method.POST, uri"/mcp").withEntity(body).putHeaders(Header.Raw(ci"Authorization", s"Bearer $token"))).flatMap(_.as[Json])

  private def call(app: HttpApp[IO], tool: String, args: Json = Json.obj()): IO[(Boolean, Json)] =
    send(app, Json.obj("jsonrpc" := "2.0", "id" := 1, "method" := "tools/call", "params" := Json.obj("name" := tool, "arguments" := args))).map {
      json =>
        val result = json.hcursor.downField("result")
        val text   = result.downField("content").downArray.get[String]("text").toOption.get
        (result.get[Boolean]("isError").toOption.get, io.circe.parser.parse(text).getOrElse(Json.fromString(text)))
    }

  private def row(list: Json, name: String): ACursor =
    list.asArray.get.find(_.hcursor.get[String]("name").contains(name)).get.hcursor

  "set_category_budget makes a planned income: a Bill with a fixed 2,000.00 that comes in, written with the settings history" in {
    for {
      (repos, app) <- fixtures
      (err, out)   <- call(
                        app,
                        "set_category_budget",
                        Json.obj(
                          "categoryId"   := "rata",
                          "budgetType"   := "bill",
                          "method"       := "fixed",
                          "fixedAmount"  := "2000.00",
                          "direction"    := "income",
                          "billPayments" := 1,
                        ),
                      )
      saved        <- repos.categories.findById(rata)
      history      <- repos.settingsHistory.categoryRowCount(rata)
    } yield {
      err shouldBe false
      saved.flatMap(_.budgetType) shouldBe Some(CategoryBudgetType.Bill)
      saved.map(_.budget) shouldBe Some(CategoryBudget(CategoryBudgetMethod.Fixed, None, Some(-200000L)))
      history shouldBe 2
      // It came in this period already: nothing is still to receive.
      out.hcursor.get[String]("expectedMonthly") shouldBe Right("2000.00")
      out.hcursor.get[String]("direction") shouldBe Right("income")
      out.hcursor.get[String]("remaining") shouldBe Right("0.00")
    }
  }

  "list_budgets gives the settings of every category, and the figures of a budget" in {
    for {
      (_, app) <- fixtures
      (_, _)   <- call(
                    app,
                    "set_category_budget",
                    Json.obj("categoryId" := "rata", "budgetType" := "bill", "method" := "average", "lookbackMonths" := 2),
                  )
      (_, out) <- call(app, "list_budgets")
    } yield {
      val r = row(out, "Rata")
      r.get[String]("budgetType") shouldBe Right("bill")
      r.get[String]("method") shouldBe Right("average")
      r.get[Int]("lookbackMonths") shouldBe Right(2)
      r.get[String]("expectedMonthly") shouldBe Right("2000.00")
      r.get[String]("direction") shouldBe Right("income")
      r.get[String]("thisPeriod") shouldBe Right("2000.00")
    }
  }

  "set_budget_remaining sets the remaining amount of the current period, and null clears it" in {
    for {
      (repos, app) <- fixtures
      _            <- call(
                        app,
                        "set_category_budget",
                        Json.obj("categoryId" := "rata", "budgetType" := "bill", "method" := "fixed", "fixedAmount" := "2500", "direction" := "income"),
                      )
      (err, set)   <- call(app, "set_budget_remaining", Json.obj("categoryId" := "rata", "remaining" := "0"))
      stored       <- repos.categoryBudgetOverrides.findByPeriod(PeriodId("p"))
      (_, cleared) <- call(app, "set_budget_remaining", Json.obj("categoryId" := "rata", "remaining" := Json.Null))
    } yield {
      err shouldBe false
      stored shouldBe Map(rata -> 0L)
      set.hcursor.get[String]("remaining") shouldBe Right("0.00")
      // 2,500.00 expected and 2,000.00 came (one payment of one): the Bill is paid, so nothing is left without the override either.
      cleared.hcursor.get[Option[String]]("override") shouldBe Right(None)
    }
  }

  "set_category_budget refuses, with a text and no write: a fixed method with no amount, a budget on a transfer category, a bad type" in {
    for {
      (repos, app) <- fixtures
      _            <- repos.accounts.create(
                        Account(AccountId("inv"), "Fund", Currency.PLN, AccountRole.Investment, 0L, BalanceSource.Manual, None),
                        Instant.EPOCH,
                      )
      _            <- repos.categories.create(Category(CategoryId("t"), "Transfers", None, transferAccount = Some(AccountId("inv"))), Instant.EPOCH)
      (e1, t1)     <- call(app, "set_category_budget", Json.obj("categoryId" := "rata", "budgetType" := "bill", "method" := "fixed"))
      (e2, t2)     <- call(app, "set_category_budget", Json.obj("categoryId" := "t", "budgetType" := "steady"))
      (e3, _)      <- call(app, "set_category_budget", Json.obj("categoryId" := "rata", "budgetType" := "monthly"))
      saved        <- repos.categories.findById(rata)
    } yield {
      List(e1, e2, e3) shouldBe List(true, true, true)
      t1.asString.get should include("fixedAmount")
      t2.asString.get should include("transfer category")
      saved.flatMap(_.budgetType) shouldBe None
    }
  }

  "budgetType null: the category is no longer a budget" in {
    for {
      (repos, app) <- fixtures
      _            <- call(app, "set_category_budget", Json.obj("categoryId" := "rata", "budgetType" := "steady"))
      (err, _)     <- call(app, "set_category_budget", Json.obj("categoryId" := "rata", "budgetType" := Json.Null))
      saved        <- repos.categories.findById(rata)
    } yield {
      err shouldBe false
      saved.flatMap(_.budgetType) shouldBe None
    }
  }

  "prompts/list has the procedure set_up_budget" in {
    for {
      (_, app) <- fixtures
      json     <- send(app, Json.obj("jsonrpc" := "2.0", "id" := 1, "method" := "prompts/list", "params" := Json.obj()))
    } yield {
      val names = json.hcursor.downField("result").downField("prompts").as[List[JsonObject]].toOption.get.flatMap(_("name")).flatMap(_.asString)
      names should contain("set_up_budget")
    }
  }
}
