package ssbudget.backend.mcp

import cats.effect.IO
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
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

import java.time.Instant

/** The MCP tools of loans and estimated investments: set up from a statement, over the procedure `set_up_from_statement`. */
class LoansToolsSpec extends RepositorySpec {

  private var token = ""
  private val now   = Instant.parse("2026-03-10T12:00:00Z")

  private def tx(id: String, cents: Long, day: String, text: String, category: Option[CategoryId] = None): BankTransaction =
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
      None,
      None,
      Some(text),
      None,
      category,
      "{}",
      now,
      false,
      category.map(_ => CategorySource.Manual),
    )

  private def fixtures: IO[(Repositories, HttpApp[IO])] = {
    val repos  = Repositories.fromTransactor(xa)
    val server = McpGuide.server(repos, new CategorizationService(repos, new RuleEngineService(repos)), AppClock.fixed(now))
    val auth   = new McpTokenService(repos.mcpTokens)
    for {
      made <- auth.create("test")
      _     = token = made.toOption.get.token
      _    <- repos.categories.create(Category(CategoryId("ikze"), "IKZE", None, budgetType = Some(CategoryBudgetType.Steady)), Instant.EPOCH)
      _    <- repos.bankTransactions.insertNew(tx("p1", -100000L, "2026-02-04", "UG 25178769/2019 KREDYT - SPŁATA RATY"))
      _    <- repos.bankTransactions.insertNew(tx("in", 5000L, "2026-02-10", "ZWROT 25178769"))
      _    <- repos.bankTransactions.insertNew(tx("k1", -50000L, "2026-02-05", "Emerytura 2045 IKZE", Some(CategoryId("ikze"))))
    } yield (repos, McpRoutes.make(auth, server).orNotFound)
  }

  private def send(app: HttpApp[IO], body: Json): IO[Json] =
    app.run(Request[IO](Method.POST, uri"/mcp").withEntity(body).putHeaders(Header.Raw(ci"Authorization", s"Bearer $token"))).flatMap(_.as[Json])

  private def rpc(method: String, params: Json = Json.obj()): Json = Json.obj("jsonrpc" := "2.0", "id" := 1, "method" := method, "params" := params)

  private def call(app: HttpApp[IO], tool: String, args: Json = Json.obj()): IO[(Boolean, Json)] =
    send(app, rpc("tools/call", Json.obj("name" := tool, "arguments" := args))).map { json =>
      val result = json.hcursor.downField("result")
      val text   = result.downField("content").downArray.get[String]("text").toOption.get
      (result.get[Boolean]("isError").toOption.get, io.circe.parser.parse(text).getOrElse(Json.fromString(text)))
    }

  "tools/list has the ten tools of loans and investments, and no delete of a loan or an account" in {
    for {
      (_, app) <- fixtures
      json     <- send(app, rpc("tools/list"))
    } yield {
      val names = json.hcursor.downField("result").downField("tools").as[List[JsonObject]].toOption.get.flatMap(_("name")).flatMap(_.asString).toSet
      names should contain allOf ("list_loans", "preview_loan_payments", "create_loan", "update_loan", "set_loan_rate", "add_loan_statement")
      names should contain allOf ("create_investment_account", "set_investment_estimated", "add_investment_statement", "link_transfer_category")
      names.filter(_.startsWith("delete")) shouldBe Set("delete_rule", "delete_subscription")
    }
  }

  "preview_loan_payments lists the outflows that the text matches, and not the money coming in" in {
    for {
      (_, app)   <- fixtures
      (_, found) <- call(app, "preview_loan_payments", Json.obj("paymentText" := "25178769"))
    } yield {
      found.hcursor.get[Int]("count") shouldBe Right(1)
      found.hcursor.downField("payments").downArray.get[String]("amount") shouldBe Right("1000.00")
    }
  }

  "create_loan, then list_loans gives what is still owed" in {
    for {
      (_, app)    <- fixtures
      (err, made) <- call(
                       app,
                       "create_loan",
                       Json.obj(
                         "name"              := "Mortgage",
                         "currency"          := "PLN",
                         "paymentText"       := "25178769",
                         "annualRatePercent" := "6.00",
                         "statementDate"     := "2026-01-04",
                         "principal"         := "100000.00",
                       ),
                     )
      (_, loans)  <- call(app, "list_loans")
    } yield {
      err shouldBe false
      made.hcursor.get[String]("id").isRight shouldBe true
      val first = loans.hcursor.downArray
      first.get[String]("name") shouldBe Right("Mortgage")
      first.get[String]("owed") shouldBe Right("99509.59")
      first.get[Boolean]("estimated") shouldBe Right(true)
    }
  }

  "link_transfer_category: a preview writes nothing, a non-investment account is refused, the link clears the budget" in {
    for {
      (repos, app) <- fixtures
      (_, acc)     <-
        call(app, "create_investment_account", Json.obj("name" := "IKZE", "currency" := "PLN", "value" := "5000.00", "date" := "2026-01-31"))
      accountId     = acc.hcursor.get[String]("id").toOption.get
      (_, preview) <- call(app, "link_transfer_category", Json.obj("categoryId" := "ikze", "accountId" := accountId, "preview" := true))
      unchanged    <- repos.categories.findById(CategoryId("ikze"))
      _            <-
        repos.accounts.create(Account(AccountId("sav"), "Savings", Currency.PLN, AccountRole.Savings, 0L, BalanceSource.Manual, None), Instant.EPOCH)
      (bad, _)     <- call(app, "link_transfer_category", Json.obj("categoryId" := "ikze", "accountId" := "sav"))
      (ok, _)      <- call(app, "link_transfer_category", Json.obj("categoryId" := "ikze", "accountId" := accountId, "since" := "2026-01-31"))
      linked       <- repos.categories.findById(CategoryId("ikze"))
      (estErr, _)  <- call(app, "set_investment_estimated", Json.obj("accountId" := accountId, "estimated" := true))
    } yield {
      preview.hcursor.get[Int]("transactions") shouldBe Right(1)
      unchanged.flatMap(_.transferAccount) shouldBe None
      bad shouldBe true
      ok shouldBe false
      linked.flatMap(_.transferAccount).map(_.value) shouldBe Some(accountId)
      linked.flatMap(_.budgetType) shouldBe None
      estErr shouldBe false
    }
  }

  "set_investment_estimated refuses an account with no transfer category, with a text" in {
    for {
      (_, app)      <- fixtures
      (_, acc)      <- call(app, "create_investment_account", Json.obj("name" := "Bare", "currency" := "PLN", "value" := "10.00", "date" := "2026-01-31"))
      (err, reason) <- call(app, "set_investment_estimated", Json.obj("accountId" := acc.hcursor.get[String]("id").toOption.get, "estimated" := true))
    } yield {
      err shouldBe true
      reason.asString.get should include("transfer category")
    }
  }

  "prompts/list has the procedures, and the instructions name the new one" in {
    for {
      (_, app) <- fixtures
      json     <- send(app, rpc("prompts/list"))
      init     <- send(app, rpc("initialize", Json.obj("protocolVersion" := "2025-03-26")))
    } yield {
      val names = json.hcursor.downField("result").downField("prompts").as[List[JsonObject]].toOption.get.flatMap(_("name")).flatMap(_.asString)
      names.toSet shouldBe Set("categorize_transactions", "tag_transactions", "set_up_from_statement", "set_up_budget", "review_subscriptions")
      init.hcursor.downField("result").get[String]("instructions").toOption.get should include("set_up_from_statement")
    }
  }

  "list_loans also lists a closed loan, so that it can be opened again" in {
    for {
      (_, app)  <- fixtures
      (_, made) <- call(
                     app,
                     "create_loan",
                     Json.obj(
                       "name"              := "Mower",
                       "currency"          := "PLN",
                       "paymentText"       := "MOWER123",
                       "annualRatePercent" := "0",
                       "statementDate"     := "2025-01-04",
                       "principal"         := "0",
                     ),
                   )
      id         = made.hcursor.get[String]("id").toOption.get
      _         <- call(app, "update_loan", Json.obj("loanId" := id, "closed" := true))
      (_, list) <- call(app, "list_loans")
    } yield {
      val mower = list.asArray.get.find(_.hcursor.get[String]("id").contains(id))
      mower.flatMap(_.hcursor.get[Boolean]("closed").toOption) shouldBe Some(true)
    }
  }

  "list_accounts lists every account with its id, type, live balance and source" in {
    for {
      (repos, app) <- fixtures
      _            <- repos.accounts.create(
                        Account(AccountId("spend"), "Main", Currency.PLN, AccountRole.Spending, 123456L, BalanceSource.Bank, None),
                        Instant.EPOCH,
                      )
      (_, acc)     <-
        call(app, "create_investment_account", Json.obj("name" := "IKZE", "currency" := "PLN", "value" := "5000.00", "date" := "2026-01-31"))
      (err, list)  <- call(app, "list_accounts")
    } yield {
      err shouldBe false
      val rows = list.asArray.get.map(_.hcursor)
      rows.map(_.get[String]("name").toOption.get).toSet shouldBe Set("Main", "IKZE")
      val main = rows.find(_.get[String]("id").contains("spend")).get
      (main.get[String]("role"), main.get[String]("balance"), main.get[String]("source")) shouldBe ((
        Right("spending"),
        Right("1234.56"),
        Right("bank"),
      ))
      rows.find(_.get[String]("id") == acc.hcursor.get[String]("id")).get.get[Boolean]("estimated") shouldBe Right(false)
    }
  }

  "create_loan with monthly interest and a charge for each payment" in {
    for {
      (_, app)    <- fixtures
      (err, _)    <- call(
                       app,
                       "create_loan",
                       Json.obj(
                         "name"              := "Plot",
                         "currency"          := "PLN",
                         "paymentText"       := "25178769",
                         "annualRatePercent" := "12",
                         "statementDate"     := "2026-01-04",
                         "principal"         := "100000.00",
                         "interestBasis"     := "monthly",
                         "chargePerPayment"  := "10.00",
                         "amount"            := "125000.00",
                       ),
                     )
      (_, loans)  <- call(app, "list_loans")
      (bad, text) <- call(app, "update_loan", Json.obj("loanId" := "x", "interestBasis" := "yearly"))
    } yield {
      err shouldBe false
      // 1,000.00 on 4 February is 1,000.00 interest (1% for the month) and the 10.00 charge, more than the payment: the payment is all interest, and
      // the principal does not move (it never grows).
      loans.hcursor.downArray.get[String]("owed") shouldBe Right("100000.00")
      loans.hcursor.downArray.get[String]("interestBasis") shouldBe Right("monthly")
      loans.hcursor.downArray.get[String]("amount") shouldBe Right("125000.00")
      loans.hcursor.downArray.get[Int]("leftPercent") shouldBe Right(80)
      bad shouldBe true
      text.asString.get should include("interestBasis")
    }
  }
}
