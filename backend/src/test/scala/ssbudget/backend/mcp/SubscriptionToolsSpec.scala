package ssbudget.backend.mcp

import cats.effect.IO
import cats.implicits.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.RepositorySpec
import ssbudget.backend.service.{AppClock, LoanService, SubscriptionService}
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

/** The MCP tools of the subscriptions make the same edits as the page: both use `SubscriptionService`. */
class SubscriptionToolsSpec extends RepositorySpec {

  private val clock = AppClock.fixed(Instant.parse("2026-12-22T12:00:00Z"))

  private def tx(day: String, cents: Long): BankTransaction = BankTransaction(
    BankTransactionId(day),
    BankConnectionId("c"),
    "uid",
    Some(day),
    day,
    cents,
    Currency.PLN,
    TransactionStatus.Booked,
    Instant.parse(s"${day}T00:00:00Z"),
    None,
    None,
    Some("APPLE.COM/BILL           CORK         IRL PAYMENT"),
    None,
    None,
    "{}",
    Instant.EPOCH,
    false,
    None,
  )

  private def setup: IO[(SubscriptionService, SubscriptionTools)] = {
    val repos   = Repositories.fromTransactor(xa)
    val service = new SubscriptionService(repos, new LoanService(repos, clock), clock)
    List(tx("2026-11-13", -3499), tx("2026-12-14", -3899))
      .traverse_(repos.bankTransactions.insertNew)
      .as((service, new SubscriptionTools(service, clock)))
  }

  private def call(tools: SubscriptionTools, name: String, args: (String, Json)*): IO[Either[String, Json]] =
    tools.all.find(_.name == name).get.run(JsonObject(args*))

  private def id(result: Either[String, Json]): String = result.flatMap(_.hcursor.get[String]("id").left.map(_.getMessage)).toOption.get

  private val any = "filters" := Json.arr(Json.obj("text" := "APPLE.COM/BILL"))

  private def priced(prices: String*) = "filters" := prices.toList.map(p => Json.obj("text" := "APPLE.COM/BILL", "amount" := p))

  "find a charge, preview it, make the subscription, and read it back" in {
    (for {
      (_, tools) <- setup
      unlisted   <- call(tools, "list_unlisted_charges")
      preview    <- call(tools, "preview_subscription_payments", priced("38.99", "34.99"))
      made       <- call(tools, "create_subscription", "name" := "Cloud", priced("38.99", "34.99"), "cadence" := "monthly")
      listed     <- call(tools, "list_subscriptions")
    } yield (unlisted, preview, made, listed)).asserting { case (unlisted, preview, made, listed) =>
      unlisted.flatMap(_.hcursor.get[Int]("total").left.map(_.getMessage)) shouldBe Right(0)
      preview.flatMap(_.hcursor.get[Int]("count").left.map(_.getMessage)) shouldBe Right(2)
      made.isRight shouldBe true
      val out  = listed.toOption.get.hcursor
      out.get[String]("monthlyTotal") shouldBe Right("38.99")
      val item = out.downField("subscriptions").downArray
      item.get[String]("price") shouldBe Right("38.99")
      item.get[String]("status") shouldBe Right("active")
      item.get[String]("nextPayment") shouldBe Right("2027-01-14")
    }
  }

  "list_unlisted_charges gives the filters that create_subscription takes" in {
    (for {
      (_, tools) <- setup
      repos       = Repositories.fromTransactor(xa)
      _          <- repos.bankTransactions.insertNew(tx("2026-11-14", -3899))
      unlisted   <- call(tools, "list_unlisted_charges")
      charge      = unlisted.toOption.get.hcursor.downField("charges").downArray
      made       <- call(tools, "create_subscription", "name" := "Cloud", "cadence" := "monthly", "filters" := charge.downField("filters").focus.get)
      after      <- call(tools, "list_unlisted_charges")
    } yield (charge.get[Boolean]("proved"), made, after)).asserting { case (proved, made, after) =>
      proved shouldBe Right(false)
      made.toOption.get.hcursor.downField("filters").downArray.get[String]("amount") shouldBe Right("38.99")
      after.flatMap(_.hcursor.get[Int]("total").left.map(_.getMessage)) shouldBe Right(0)
    }
  }

  "a charge that is no subscription is hidden and can come back" in {
    (for {
      (_, tools) <- setup
      _          <- Repositories.fromTransactor(xa).bankTransactions.insertNew(tx("2026-11-14", -3899))
      charge     <- call(tools, "list_unlisted_charges").map(_.toOption.get.hcursor.downField("charges").downArray)
      hidden     <-
        call(tools, "hide_unlisted_charge", "text" := charge.get[String]("text").toOption.get, "filters" := charge.downField("filters").focus.get)
      after      <- call(tools, "list_unlisted_charges")
      _          <- call(tools, "unhide_charge", "hiddenId" := id(hidden))
      back       <- call(tools, "list_unlisted_charges")
    } yield (after, back)).asserting { case (after, back) =>
      def counts(r: Either[String, Json]) = {
        val c = r.toOption.get.hcursor
        (c.get[Int]("total").toOption, c.downField("hidden").as[List[Json]].toOption.map(_.size))
      }
      counts(after) shouldBe (Some(0), Some(1))
      counts(back) shouldBe (Some(1), Some(0))
    }
  }

  "an update keeps what is not given; null removes the day of the end and the note" in {
    (for {
      (service, tools) <- setup
      made             <- call(tools, "create_subscription", "name" := "Cloud", any, "cadence" := "monthly", "note" := "family")
      key               = "subscriptionId" := id(made)
      _                <- call(tools, "update_subscription", key, "endedOn" := "2026-12-20", priced("38.99"))
      ended            <- service.list.map(_.subscriptions.head.subscription)
      _                <- call(tools, "update_subscription", key, "endedOn" := Json.Null, "note" := Json.Null)
      active           <- service.list.map(_.subscriptions.head.subscription)
    } yield (ended, active)).asserting { case (ended, active) =>
      (ended.name, ended.note, ended.filters.toList) shouldBe ("Cloud", Some("family"), List(PaymentFilter("APPLE.COM/BILL", Some(3899L))))
      ended.endedOn shouldBe Some(LocalDate.parse("2026-12-20"))
      (active.endedOn, active.note, active.filters) shouldBe (None, None, ended.filters)
    }
  }

  "a wrong value writes nothing and says so; a delete removes the entry only" in {
    (for {
      (service, tools) <- setup
      badDay           <- call(tools, "create_subscription", "name" := "A", any, "cadence" := "monthly", "endedOn" := "soon")
      badText          <- call(tools, "create_subscription", "name" := "A", "filters" := Json.arr(Json.obj("text" := "ab")), "cadence" := "monthly")
      badCadence       <- call(tools, "create_subscription", "name" := "A", any, "cadence" := "weekly")
      none             <- service.list
      made             <- call(tools, "create_subscription", "name" := "A", any, "cadence" := "monthly")
      deleted          <- call(tools, "delete_subscription", "subscriptionId" := id(made))
      again            <- call(tools, "delete_subscription", "subscriptionId" := id(made))
      after            <- service.list
      charges          <- call(tools, "preview_subscription_payments", any)
    } yield (List(badDay, badText, badCadence, again), none, deleted, after, charges)).asserting { case (refused, none, deleted, after, charges) =>
      refused.forall(_.isLeft) shouldBe true
      refused(1).left.getOrElse("") should include("Nothing was written")
      none.subscriptions shouldBe Nil
      deleted.isRight shouldBe true
      after.subscriptions shouldBe Nil
      charges.flatMap(_.hcursor.get[Int]("count").left.map(_.getMessage)) shouldBe Right(2)
    }
  }
}
