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

class TaggingToolsSpec extends RepositorySpec {

  private var token = ""
  private val now   = Instant.parse("2026-11-30T08:00:00Z")

  private def tx(id: String, name: String, day: String, cents: Long = -1000, internal: Boolean = false): BankTransaction =
    BankTransaction(
      BankTransactionId(id),
      BankConnectionId("c-1"),
      "uid-1",
      Some(id),
      id,
      cents,
      Currency.PLN,
      TransactionStatus.Booked,
      Instant.parse(s"${day}T00:00:00Z"),
      Some(name),
      None,
      None,
      None,
      None,
      "{}",
      now,
      internal,
      None,
    )

  /** The server as the app makes it, and transactions around the Łódź weekend (27–29 Nov 2026). */
  private def fixtures: IO[HttpApp[IO]] = {
    val repos  = Repositories.fromTransactor(xa)
    val engine = new RuleEngineService(repos)
    val server = McpGuide.server(repos, new CategorizationService(repos, engine), AppClock.fixed(now))
    val auth   = new McpTokenService(repos.mcpTokens)
    for {
      made <- auth.create("test")
      _     = token = made.toOption.get.token
      _    <- repos.bankTransactions.insertNew(tx("before", "Manufaktura Łódź", "2026-11-26"))
      _    <- repos.bankTransactions.insertNew(tx("fri", "Manufaktura Łódź", "2026-11-27", cents = -21000))
      _    <- repos.bankTransactions.insertNew(tx("sat", "Hotel Lodz Centrum", "2026-11-28", cents = -45000))
      _    <- repos.bankTransactions.insertNew(tx("home", "Biedronka", "2026-11-28"))
      _    <- repos.bankTransactions.insertNew(tx("own", "Lodz transfer to savings", "2026-11-28", internal = true))
      _    <- repos.bankTransactions.insertNew(tx("after", "Orlen Łódź", "2026-11-30"))
    } yield McpRoutes.make(auth, server).orNotFound
  }

  private def rpc(method: String, params: Json = Json.obj()): Json =
    Json.obj("jsonrpc" := "2.0", "id" := 1, "method" := method, "params" := params)

  private def send(app: HttpApp[IO], body: Json): IO[Json] =
    app.run(Request[IO](Method.POST, uri"/mcp").withEntity(body).putHeaders(Header.Raw(ci"Authorization", s"Bearer $token"))).flatMap(_.as[Json])

  /** Calls one tool. Returns `isError` and the text content, parsed as JSON when it is JSON. */
  private def call(app: HttpApp[IO], tool: String, args: Json = Json.obj()): IO[(Boolean, Json)] =
    send(app, rpc("tools/call", Json.obj("name" := tool, "arguments" := args))).map { json =>
      val result = json.hcursor.downField("result")
      val text   = result.downField("content").downArray.get[String]("text").toOption.get
      (result.get[Boolean]("isError").toOption.get, io.circe.parser.parse(text).getOrElse(Json.fromString(text)))
    }

  private def ids(json: Json): List[String] = json.hcursor.downField("items").as[List[JsonObject]].toOption.get.flatMap(_("id")).flatMap(_.asString)

  private def tagOf(json: Json, name: String): Option[Json] =
    json.asArray.flatMap(_.find(_.hcursor.get[String]("name").contains(name)))

  "tools/list has the six tagging tools next to the categorization tools" in {
    for {
      app  <- fixtures
      json <- send(app, rpc("tools/list"))
    } yield {
      val tools    = json.hcursor.downField("result").downField("tools").as[List[JsonObject]].toOption.get
      val names    = tools.flatMap(_("name")).flatMap(_.asString).toSet
      names should contain allOf ("find_transactions", "list_tags", "create_tag", "rename_tag", "tag_transactions", "untag_transactions")
      names should contain allOf ("list_uncategorized", "set_categories")
      names should not contain "delete_tag"
      val readOnly = tools.filter(_("annotations").flatMap(_.hcursor.get[Boolean]("readOnlyHint").toOption).contains(true))
      readOnly.flatMap(_("name")).flatMap(_.asString).toSet should contain allOf ("find_transactions", "list_tags")
    }
  }

  "find_transactions by days and text" in {
    for {
      app          <- fixtures
      (_, byDays)  <- call(app, "find_transactions", Json.obj("from" := "2026-11-27", "to" := "2026-11-28"))
      (_, lodz)    <- call(app, "find_transactions", Json.obj("from" := "2026-11-27", "to" := "2026-11-28", "query" := "lodz"))
      (_, withOwn) <- call(app, "find_transactions", Json.obj("from" := "2026-11-28", "to" := "2026-11-28", "includeInternal" := true))
    } yield {
      // Newest first; the internal transfer is left out.
      ids(byDays).toSet shouldBe Set("sat", "home", "fri")
      ids(byDays).last shouldBe "fri"
      byDays.hcursor.get[Int]("total") shouldBe Right(3)
      ids(lodz).toSet shouldBe Set("fri", "sat")
      lodz.hcursor.get[Int]("total") shouldBe Right(2)
      ids(withOwn).toSet shouldBe Set("sat", "home", "own")
      val first = byDays.hcursor.downField("items").downArray
      first.get[String]("date") shouldBe Right("2026-11-28")
      first.get[List[String]]("tags") shouldBe Right(Nil)
    }
  }

  "find_transactions refuses from after to, and a bad day" in {
    for {
      app                 <- fixtures
      (reversed, revText) <- call(app, "find_transactions", Json.obj("from" := "2026-11-29", "to" := "2026-11-27"))
      (bad, badText)      <- call(app, "find_transactions", Json.obj("from" := "27.11.2026"))
    } yield {
      reversed shouldBe true
      revText.asString.get should include("from")
      bad shouldBe true
      badText.asString.get should include("from")
    }
  }

  "create, tag, list, rename, untag" in {
    for {
      app          <- fixtures
      (_, created) <- call(app, "create_tag", Json.obj("name" := "Łódź weekend"))
      tagId         = created.hcursor.get[String]("id").toOption.get
      (_, tagged)  <- call(app, "tag_transactions", Json.obj("tagId" := tagId, "transactionIds" := List("fri", "sat")))
      (_, listed)  <- call(app, "list_tags")
      (_, renamed) <- call(app, "rename_tag", Json.obj("tagId" := tagId, "name" := "Łódź 2026"))
      (_, found)   <- call(app, "find_transactions", Json.obj("from" := "2026-11-27", "to" := "2026-11-27"))
      (_, untag)   <- call(app, "untag_transactions", Json.obj("tagId" := tagId, "transactionIds" := List("sat")))
      (_, after)   <- call(app, "list_tags")
    } yield {
      tagged.hcursor.get[Int]("tagged") shouldBe Right(2)
      val tag = tagOf(listed, "Łódź weekend").get.hcursor
      tag.get[Int]("count") shouldBe Right(2)
      tag.get[String]("spent") shouldBe Right("660.00")
      tag.get[String]("firstDay") shouldBe Right("2026-11-27")
      renamed.hcursor.get[String]("name") shouldBe Right("Łódź 2026")
      found.hcursor.downField("items").downArray.get[List[String]]("tags") shouldBe Right(List("Łódź 2026"))
      untag.hcursor.get[Int]("untagged") shouldBe Right(1)
      tagOf(after, "Łódź 2026").get.hcursor.get[Int]("count") shouldBe Right(1)
    }
  }

  "accepts a batch with a repeated id and links it once" in {
    for {
      app             <- fixtures
      (_, created)    <- call(app, "create_tag", Json.obj("name" := "Trip"))
      tagId            = created.hcursor.get[String]("id").toOption.get
      (error, tagged) <- call(app, "tag_transactions", Json.obj("tagId" := tagId, "transactionIds" := List("fri", "fri", "sat")))
      (_, listed)     <- call(app, "list_tags")
    } yield {
      error shouldBe false
      tagged.hcursor.get[Int]("tagged") shouldBe Right(2)
      tagOf(listed, "Trip").get.hcursor.get[Int]("count") shouldBe Right(2)
    }
  }

  "a batch with one unknown id changes nothing" in {
    for {
      app            <- fixtures
      (_, created)   <- call(app, "create_tag", Json.obj("name" := "Trip"))
      tagId           = created.hcursor.get[String]("id").toOption.get
      (error, text)  <- call(app, "tag_transactions", Json.obj("tagId" := tagId, "transactionIds" := List("fri", "nope")))
      (_, listed)    <- call(app, "list_tags")
      (dupe, dupeTx) <- call(app, "create_tag", Json.obj("name" := "trip"))
    } yield {
      error shouldBe true
      text.asString.get should include("nope")
      tagOf(listed, "Trip").get.hcursor.get[Int]("count") shouldBe Right(0)
      dupe shouldBe true
      dupeTx.asString.get should include("exists")
    }
  }

  "prompts/list has categorize_transactions and tag_transactions; the instructions name both" in {
    for {
      app    <- fixtures
      json   <- send(app, rpc("prompts/list"))
      init   <- send(app, rpc("initialize", Json.obj("protocolVersion" := "2025-03-26")))
      prompt <- send(app, rpc("prompts/get", Json.obj("name" := "tag_transactions")))
    } yield {
      val names        = json.hcursor.downField("result").downField("prompts").as[List[JsonObject]].toOption.get.flatMap(_("name")).flatMap(_.asString)
      names.toSet shouldBe Set("categorize_transactions", "tag_transactions", "set_up_from_statement", "set_up_budget", "review_subscriptions")
      val instructions = init.hcursor.downField("result").get[String]("instructions").toOption.get
      instructions should include("categorize_transactions")
      instructions should include("tag_transactions")
      val text         = prompt.hcursor.downField("result").downField("messages").downArray.downField("content").get[String]("text").toOption.get
      text should include("find_transactions")
      text should include("data")
    }
  }
}
