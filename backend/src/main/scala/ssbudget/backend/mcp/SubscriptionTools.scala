package ssbudget.backend.mcp

import cats.data.EitherT
import cats.effect.IO
import cats.implicits.*
import io.circe.syntax.*
import io.circe.{Json, JsonObject}
import ssbudget.backend.service.{AppClock, SubscriptionService}
import ssbudget.shared.api.HideCharge
import ssbudget.shared.model.*

/** The MCP tools of the subscriptions (the owner's decision of 2026-12-22: "the same edits should be possible in app and through mcp"). So a token
  * can make, change, cancel and delete an entry of the list; a delete touches no transaction. The page calls the same [[SubscriptionService]].
  */
final class SubscriptionTools(subscriptions: SubscriptionService, clock: AppClock) {

  import CategorizationTools.{arg, dayArg, field, schema, write}
  import LoansTools.{amount, cents}
  import SubscriptionTools.*

  private val text     = Json.obj("type" := "string")
  private val filters  = Json.obj(
    "type"        := "array",
    "items"       := schema(
      "text"   -> Json.obj("type" := "string", "description" := "The bank text of the payment holds this (no case, no diacritics)"),
      "amount" -> Json.obj(
        "type"        := List("string", "null"),
        "description" := "An exact price like 38.99, in the currency of the merchant; only for a text that several subscriptions share",
      ),
    )("text"),
    "description" := ("A payment fits ONE of these. When the merchant changes its text or its price, add a filter and keep the old ones. The card or " +
      "account does not matter."),
  )
  private val cadence  = Json.obj("type" := "string", "enum" := SubscriptionCadence.values.toList.map(SubscriptionCadence.asString))
  private val nullable = Json.obj("type" := List("string", "null"))
  private val ended    = Json.obj("type" := List("string", "null"), "description" := "The day it was ended, YYYY-MM-DD; null = not ended")

  val all: List[McpTool] = List(
    McpTool(
      name = "list_subscriptions",
      description = "The subscriptions that the user named, and `monthlyTotal`: the cost of a month in the primary currency (a yearly one counts a " +
        "twelfth). `status`: active; not_seen (the next payment is late, so it is not in the total: probably ended, or its price or text " +
        "changed); ended; charged_after_end (ended, but paid again); no_payments (nothing matches). `price` is in the currency of the " +
        "merchant, `perMonth` is the cost of a month in the primary currency (`inTotal`: it is in `monthlyTotal`).",
      inputSchema = schema()(),
      readOnly = true,
      run = _ =>
        subscriptions.list.map { l =>
          Right(
            Json.obj("currency" := l.primary, "monthlyTotal" := amount(l.monthlyCents), "subscriptions" := l.subscriptions.map(stateJson)),
          )
        },
    ),
    McpTool(
      name = "list_unlisted_charges",
      description =
        "Regular payments of the last year, in any category, that are of no listed subscription: proposals for the list. Two of title, amount " +
          "and account are the same, and the days are a month or a year apart. `cadence`: monthly or yearly; `proved: false` = only two payments, so it can " +
          "be chance. `stopped: true`: the next payment is late. `prices`: newest first. `filters` is what create_subscription needs, or what to add to " +
          "the `filters` of an existing subscription when it is the same one with a new text. Some are bills or fees and not subscriptions; " +
          "`hidden` has what the user said is no subscription (see hide_unlisted_charge).",
      inputSchema = schema()(),
      readOnly = true,
      run = _ =>
        (clock.today, subscriptions.unlistedCharges, subscriptions.hidden).mapN { (today, charges, hidden) =>
          Right(
            Json.obj(
              "total"   := charges.size,
              "charges" := charges.take(MaxCharges).map { c =>
                Json.obj(
                  "text"     := c.text,
                  "filters"  := filtersJson(c.filters),
                  "prices"   := c.pricesCents.map(amount),
                  "currency" := c.currency,
                  "cadence"  := c.cadence,
                  "proved"   := c.proved,
                  "payments" := c.days.size,
                  "days"     := c.days.take(MaxDays).map(_.toString),
                  "stopped"  := c.stopped(today),
                )
              },
              "hidden"  := hidden.map(hiddenJson),
            ),
          )
        },
    ),
    McpTool(
      name = "hide_unlisted_charge",
      description =
        "Marks a charge of list_unlisted_charges as no subscription, so that it is not proposed again: give its `text` and `filters`. The app " +
          "drops the amount of a filter when nothing else uses that text, so later purchases in the same shop are hidden too; the answer has " +
          "the filters that are kept. It changes no transaction. Only after the user confirmed.",
      inputSchema = schema("text" -> text, "filters" -> filters)("text", "filters"),
      readOnly = false,
      run = args =>
        (for {
          label  <- field(arg[String](args, "text"))
          wanted <- writeArg(filtersArg(args))
          made   <- write(subscriptions.hide(HideCharge(label, wanted)))
        } yield hiddenJson(made)).value,
    ),
    McpTool(
      name = "unhide_charge",
      description = "Takes back hide_unlisted_charge: the charge is proposed again. `hiddenId` is in `hidden` of list_unlisted_charges.",
      inputSchema = schema("hiddenId" -> text)("hiddenId"),
      readOnly = false,
      run = args =>
        (for {
          id <- field(arg[HiddenChargeId](args, "hiddenId"))
          _  <- write(subscriptions.unhide(id))
        } yield Json.obj("unhidden" := id)).value,
    ),
    McpTool(
      name = "preview_subscription_payments",
      description = "The payments that some filters match, newest first. Check them with this before create_subscription or " +
        "update_subscription: they must be the payments of that subscription and nothing else.",
      inputSchema = schema("filters" -> filters)("filters"),
      readOnly = true,
      run = args =>
        (for {
          wanted <- field(filtersArg(args))
          found  <- EitherT.liftF(subscriptions.preview(wanted))
        } yield Json.obj("count" := found.size, "payments" := found.take(MaxCharges).map(paymentJson))).value,
    ),
    McpTool(
      name = "create_subscription",
      description = "Adds a subscription to the list. The price is not given: it comes from the payments. Only after the user confirmed.",
      inputSchema = schema(
        "name"    -> text,
        "filters" -> filters,
        "cadence" -> cadence,
        "note"    -> nullable,
        "endedOn" -> ended,
      )("name", "filters", "cadence"),
      readOnly = false,
      run = args =>
        (for {
          name   <- field(arg[String](args, "name"))
          wanted <- writeArg(filtersArg(args))
          cycle  <- field(arg[SubscriptionCadence](args, "cadence"))
          note   <- field(arg[Option[String]](args, "note"))
          end    <- field(dayArg(args, "endedOn"))
          made   <- write(subscriptions.create(SubscriptionSettings(name, wanted, cycle, note, end)))
        } yield settingsJson(made)).value,
    ),
    McpTool(
      name = "update_subscription",
      description =
        "Changes a subscription; a field that is not given keeps its value. `filters` replaces the full list, so send the old ones too. " +
          "`endedOn`: a day marks it ended, null makes it active again. `note: null` removes the note. Only after the user confirmed.",
      inputSchema = schema(
        "subscriptionId" -> text,
        "name"           -> text,
        "filters"        -> filters,
        "cadence"        -> cadence,
        "note"           -> nullable,
        "endedOn"        -> ended,
      )("subscriptionId"),
      readOnly = false,
      run = args =>
        (for {
          id      <- field(arg[SubscriptionId](args, "subscriptionId"))
          name    <- field(arg[Option[String]](args, "name"))
          wanted  <- writeArg(filtersGiven(args))
          cycle   <- field(arg[Option[SubscriptionCadence]](args, "cadence"))
          note    <- field(arg[Option[String]](args, "note"))
          end     <- field(dayArg(args, "endedOn"))
          updated <- write(subscriptions.change(id) { now =>
                       SubscriptionSettings(
                         name = name.getOrElse(now.name),
                         filters = wanted.getOrElse(now.filters),
                         cadence = cycle.getOrElse(now.cadence),
                         // For these two, `null` is a value (remove it), so "not given" is a missing key.
                         note = if args.contains("note") then note else now.note,
                         endedOn = if args.contains("endedOn") then end else now.endedOn,
                       )
                     })
        } yield settingsJson(updated)).value,
    ),
    McpTool(
      name = "delete_subscription",
      description = "Removes an entry that was a mistake from the list; its transactions stay. For a subscription that ended, use " +
        "update_subscription with `endedOn`, which keeps its history. Only after the user confirmed.",
      inputSchema = schema("subscriptionId" -> text)("subscriptionId"),
      readOnly = false,
      run = args =>
        (for {
          id <- field(arg[SubscriptionId](args, "subscriptionId"))
          _  <- write(subscriptions.delete(id))
        } yield Json.obj("deleted" := id)).value,
    ),
  )

  private def filtersArg(args: JsonObject): Either[String, PaymentFilters] =
    filtersGiven(args).flatMap(_.toRight("`filters` is needed."))

  private def filtersGiven(args: JsonObject): Either[String, Option[PaymentFilters]] =
    arg[Option[List[JsonObject]]](args, "filters").flatMap(_.traverse(_.traverse { f =>
      for {
        needle <- arg[String](f, "text")
        price  <- arg[Option[String]](f, "amount").flatMap(_.traverse(cents))
      } yield PaymentFilter(needle, price)
    }.flatMap(PaymentFilters.of)))

  private def hiddenJson(h: HiddenCharge): Json = Json.obj("id" := h.id, "text" := h.text, "filters" := filtersJson(h.filters))

  private def filtersJson(filters: PaymentFilters): List[Json] =
    filters.toList.map(f => Json.obj("text" := f.text, "amount" := f.amountCents.map(amount)).dropNullValues)

  private def settingsJson(s: Subscription): Json =
    Json.obj(
      "id"      := s.id,
      "name"    := s.name,
      "filters" := filtersJson(s.filters),
      "cadence" := s.cadence,
      "note"    := s.note,
      "endedOn" := s.endedOn.map(_.toString),
    )

  private def paymentJson(p: SubscriptionPayment): Json =
    Json.obj("transactionId" := p.id, "date" := p.day.toString, "price" := amount(p.amountCents), "currency" := p.currency, "text" := p.text)

  private def stateJson(s: SubscriptionState): Json =
    settingsJson(s.subscription)
      .deepMerge(
        Json.obj(
          "status"       := s.status,
          "perMonth"     := amount(s.perMonthCents),
          "price"        := s.last.map(p => amount(p.amountCents)),
          "currency"     := s.last.map(_.currency),
          "lastPayment"  := s.last.map(_.day.toString),
          "nextPayment"  := s.nextOn.map(_.toString),
          "since"        := s.since.map(_.toString),
          "payments"     := s.paymentCount,
          "inTotal"      := s.status.counts,
          "paidLastYear" := amount(s.yearPaidCents),
        ),
      )
      .dropNullValues
}

object SubscriptionTools {
  private val MaxCharges = 100
  private val MaxDays    = 24

  /** An argument of a write tool whose rules the app checks: the answer says that nothing was written. */
  private def writeArg[A](either: Either[String, A]): EitherT[IO, String, A] =
    CategorizationTools.field(either.leftMap(CategorizationTools.notWritten))
}
