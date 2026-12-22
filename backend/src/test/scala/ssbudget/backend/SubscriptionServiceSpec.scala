package ssbudget.backend

import cats.effect.IO
import cats.implicits.*
import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.{RepositorySpec, TransactionFilter}
import ssbudget.backend.service.{AppClock, Charge, LoanService, RegularPayments, SubscriptionService, TransactionDetails, TransactionQueryService}
import ssbudget.shared.api.*
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

/** The list of subscriptions: which payments are of which one, its state today, and the charges that are of none. */
class SubscriptionServiceSpec extends RepositorySpec {

  private val clock = AppClock.fixed(Instant.parse("2026-12-22T12:00:00Z"))
  private val apple = "APPLE.COM/BILL           APPLE.COM/BILIRL PAYMENT"
  private val subs  = CategoryId("subs")
  private val gifts = CategoryId("gifts")

  private def tx(
      day: String,
      cents: Long,
      text: String,
      category: Option[CategoryId] = Some(subs),
      currency: Currency = Currency.PLN,
      internal: Boolean = false,
      account: String = "uid",
  ): BankTransaction = {
    val id = s"$day $cents $text $account"
    BankTransaction(
      BankTransactionId(id),
      BankConnectionId("c"),
      account,
      Some(id),
      id,
      cents,
      currency,
      TransactionStatus.Booked,
      Instant.parse(s"${day}T00:00:00Z"),
      None,
      None,
      Some(text),
      None,
      category,
      "{}",
      Instant.parse("2026-12-01T00:00:00Z"),
      internal,
      category.map(_ => CategorySource.Manual),
    )
  }

  private def setup(txs: BankTransaction*): IO[SubscriptionService] = {
    val repos = Repositories.fromTransactor(xa)
    repos.categories.create(Category(subs, "Subscriptions", None), Instant.EPOCH) *>
      repos.categories.create(Category(gifts, "Gifts", None), Instant.EPOCH) *>
      txs.toList.traverse_(repos.bankTransactions.insertNew).as(new SubscriptionService(repos, new LoanService(repos, clock), clock))
  }

  private def ok[A](result: IO[Either[ApiError, A]]): IO[A] = result.flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e.message))))

  private def filters(text: String, amounts: Long*): PaymentFilters =
    PaymentFilters.of(if amounts.isEmpty then List(PaymentFilter(text, None)) else amounts.toList.map(a => PaymentFilter(text, Some(a)))).toOption.get

  private def dto(name: String, text: String, amounts: Long*): SubscriptionSettings =
    SubscriptionSettings(name, filters(text, amounts*), SubscriptionCadence.Monthly, None, None)

  private def day(s: String): LocalDate = LocalDate.parse(s)

  "two subscriptions with one bank text are told apart by the amount; money in and internal entries are no payments" in {
    (for {
      s <- setup(
             tx("2026-11-13", -3899, apple),
             tx("2026-12-14", -3899, apple),
             tx("2026-12-16", -14999, apple),
             tx("2026-12-17", 3899, apple),
             tx("2026-12-18", -3899, apple, internal = true),
           )
      _ <- ok(s.create(dto("Cloud", "apple.com/bill", 3899)))
      _ <- ok(s.create(dto("One", "apple.com/bill", 14999)))
      l <- s.list
    } yield l).asserting { l =>
      l.subscriptions.map(x => (x.subscription.name, x.paymentCount, x.last.map(_.day.toString), x.since.map(_.toString))) shouldBe
        List(("Cloud", 2, Some("2026-12-14"), Some("2026-11-13")), ("One", 1, Some("2026-12-16"), Some("2026-12-16")))
      l.monthlyCents shouldBe 18898L
      // The refund is in the cost of the year, not in the payments.
      l.subscriptions.head.yearPaidCents shouldBe 3899L
    }
  }

  "a payment is of one subscription only: the one with the amount, then the longer text" in {
    (for {
      s <- setup(tx("2026-12-14", -3899, apple), tx("2026-12-10", -500, "GOOGLE ONE 18M"), tx("2026-12-11", -700, "GOOGLE PLAY"))
      _ <- ok(s.create(dto("All Apple", "APPLE")))
      _ <- ok(s.create(dto("Cloud", "APPLE.COM/BILL", 3899)))
      _ <- ok(s.create(dto("Google", "GOOGLE")))
      _ <- ok(s.create(dto("Google One", "GOOGLE ONE")))
      l <- s.list
    } yield l.subscriptions.map(x => x.subscription.name -> x.paymentCount).toMap)
      .asserting(_ shouldBe Map("All Apple" -> 0, "Cloud" -> 1, "Google" -> 1, "Google One" -> 1))
  }

  "a card payment from an account in another currency has the price of the merchant" in {
    def card(cents: String) = s"CARD-46 Card transaction of $cents PLN issued by X Corp. Paid Features ABOUT.X.COM (fee: 0.03 EUR)"
    (for {
      s <- setup(
             tx("2026-10-28", -340, card("15.00"), currency = Currency.EUR),
             tx("2026-11-28", -672, card("30.00"), currency = Currency.EUR),
           )
      _ <- ok(s.create(dto("X", "ABOUT.X.COM")))
      l <- s.list
    } yield l.subscriptions.head).asserting { x =>
      x.last.map(p => (p.amountCents, p.currency)) shouldBe Some((3000L, Currency.PLN))
      x.nextOn shouldBe Some(day("2026-12-28"))
    }
  }

  "a late payment is `not seen` and leaves the total; seven days late is still active" in {
    (for {
      s <- setup(tx("2026-11-14", -100, "LATE ONE"), tx("2026-11-15", -200, "JUST OK"), tx("2026-01-10", -12000, "YEARLY CLUB"))
      _ <- ok(s.create(dto("Late", "LATE ONE")))
      _ <- ok(s.create(dto("Ok", "JUST OK")))
      _ <- ok(s.create(dto("Yearly", "YEARLY CLUB").copy(cadence = SubscriptionCadence.Yearly)))
      _ <- ok(s.create(dto("Unpaid", "NOTHING HAS THIS")))
      l <- s.list
    } yield l).asserting { l =>
      l.subscriptions.map(x => x.subscription.name -> x.status).toMap shouldBe Map(
        "Late"   -> SubscriptionStatus.NotSeen,
        "Ok"     -> SubscriptionStatus.Active,
        "Yearly" -> SubscriptionStatus.Active,
        "Unpaid" -> SubscriptionStatus.NoPayments,
      )
      l.monthlyCents shouldBe 200L + 1000L
    }
  }

  "an ended subscription is not in the total, and a payment after the end shows as a fault" in {
    (for {
      s      <- setup(tx("2026-12-05", -4999, "DISNEY"), tx("2026-12-20", -5000, "GYM"))
      disney <- ok(s.create(dto("Disney", "DISNEY")))
      gym    <- ok(s.create(dto("Gym", "GYM")))
      _      <- ok(s.update(disney.id, dto("Disney", "DISNEY").copy(endedOn = Some(day("2026-12-04")))))
      _      <- ok(s.setEnd(gym.id, Some(day("2026-12-01"))))
      l      <- s.list
    } yield l).asserting { l =>
      // The payment of December 5 is one day after the end: it was on its way.
      l.subscriptions.map(x => (x.subscription.name, x.status, x.nextOn)) shouldBe List(
        ("Disney", SubscriptionStatus.Ended, None),
        ("Gym", SubscriptionStatus.ChargedAfterEnd, None),
      )
      l.monthlyCents shouldBe 5000L
    }
  }

  private def months(cents: Long, text: String, days: String*): List[BankTransaction] = days.toList.map(tx(_, -cents, text, None))

  private def proposals(txs: BankTransaction*): IO[List[UnlistedCharge]] = setup(txs*).flatMap(_.unlistedCharges)

  "regular payments are proposed from any category; single and irregular ones are not" in {
    proposals(
      List(
        months(3899, apple, "2026-10-13", "2026-11-13", "2026-12-14"),
        months(4999, apple, "2026-11-06", "2026-12-05"),
        months(99999, apple, "2026-09-24"),
        months(1000, "BAKERY", "2026-12-01", "2026-12-04", "2026-12-15"),
        months(8388, "WORKFLOWY.COM", "2025-07-29", "2026-08-02"),
        // The amount is different each time: a bill, not a subscription.
        List(tx("2026-10-02", -11565, "PHONE"), tx("2026-11-02", -12465, "PHONE"), tx("2026-12-02", -12834, "PHONE")),
      ).flatten*,
    ).asserting(
      _.map(c => (c.text, c.pricesCents, c.cadence, c.proved, c.filters)) shouldBe List(
        ("APPLE.COM/BILL", List(3899L), SubscriptionCadence.Monthly, true, filters("APPLE.COM/BILL", 3899L)),
        // Only two payments: after the sure ones.
        ("APPLE.COM/BILL", List(4999L), SubscriptionCadence.Monthly, false, filters("APPLE.COM/BILL", 4999L)),
        ("WORKFLOWY.COM", List(8388L), SubscriptionCadence.Yearly, false, filters("WORKFLOWY.COM")),
      ),
    )
  }

  "the same amount with a changed title is one proposal, with a filter for each title, also on another account" in {
    proposals(
      tx("2026-09-08", -4699, "GOOGLE *Google One       DUBLIN", None),
      tx("2026-10-08", -4699, "Google G1SK003M          DUBLIN", None),
      tx("2026-11-09", -4699, "Google GOOGLE*ONE 18M    DUBLIN", None, account = "other"),
      // Another purchase of the same amount, with no word in common.
      tx("2026-11-20", -4699, "BAKERY", None),
    ).asserting { found =>
      found.map(_.days.size) shouldBe List(3)
      found.head.filters.toList.toSet shouldBe
        Set("GOOGLE *Google One", "Google G1SK003M", "Google GOOGLE*ONE 18M").map(PaymentFilter(_, None))
    }
  }

  "a change of the price is one proposal, and its filter needs no amount" in {
    proposals((months(1500, "ABOUT.X.COM", "2026-08-28", "2026-09-28") ++ months(3000, "ABOUT.X.COM", "2026-10-28", "2026-11-28"))*)
      .asserting(_.map(c => (c.pricesCents, c.filters)) shouldBe List((List(3000L, 1500L), filters("ABOUT.X.COM"))))
  }

  "the same amount and account with other titles is proposed after three months" in {
    val days = List("2026-10-05" -> "SHOP AAA", "2026-11-05" -> "STREAMCO BV", "2026-12-05" -> "MEDIA LTD")
    proposals(days.map((d, t) => tx(d, -2999, t, None))*)
      .asserting(_.map(c => (c.cadence, c.filters.toList.size)) shouldBe List((SubscriptionCadence.Monthly, 3)))
  }

  "what a listed subscription holds, the instalments of a loan and the transfers to an investment are not proposed" in {
    val repos = Repositories.fromTransactor(xa)
    for {
      s     <- setup(
                 (months(5999, "DISNEY", "2026-10-05", "2026-11-05", "2026-12-05") ++
                   months(100000, "UG 25178769 RATA", "2026-10-04", "2026-11-04", "2026-12-04") ++
                   // The number of the contract can also be in the note only: the loans find such a payment too.
                   months(70000, "BANK TRANSFER", "2026-10-06", "2026-11-06", "2026-12-06").map(_.copy(note = Some("rata 25178769"))) ++
                   List("2026-10-07", "2026-11-07", "2026-12-07").map(d => tx(d, -50000, "PENSION FUND", Some(gifts))))*,
               )
      _     <- ok(s.create(dto("Disney", "DISNEY")))
      _     <- repos.loans.create(
                 Loan(LoanId("l"), "Mortgage", Currency.PLN, "25178769", Instant.EPOCH, None),
                 LoanRate(day("2026-01-01"), 600),
                 LoanStatement(day("2026-01-01"), 10000000L, None, None),
                 Instant.EPOCH,
               )
      _     <- repos.accounts.create(
                 Account(AccountId("inv"), "Fund", Currency.PLN, AccountRole.Investment, 0L, BalanceSource.Manual, None),
                 Instant.EPOCH,
               )
      cat   <- repos.categories.findById(gifts)
      _     <- repos.categories.update(cat.get.copy(transferAccount = Some(AccountId("inv"))), Instant.EPOCH)
      found <- s.unlistedCharges
    } yield found shouldBe Nil
  }

  "a proposal with a late payment has stopped and is last; two payments that did not go on are no proposal" in {
    proposals(
      (months(4599, "SPOTIFY", "2026-05-17", "2026-06-16", "2026-07-17") ++ months(2499, "SHOWTIME", "2026-01-02", "2026-02-02") ++
        months(5999, "DISNEY", "2026-11-05", "2026-12-05"))*,
    ).asserting(_.map(c => (c.text, c.stopped(day("2026-12-22")))) shouldBe List(("DISNEY", false), ("SPOTIFY", true)))
  }

  "one more filter joins the payments of a new bank text and price to the same subscription" in {
    (for {
      s   <- setup((months(3999, "PAYPAL HBOMAX", "2026-09-28", "2026-10-28") ++ months(2999, "BB-SAMSUNG", "2026-11-28"))*)
      hbo <- ok(s.create(dto("HBO", "HBOMAX")))
      _   <- ok(s.addFilters(hbo.id, filters("BB-SAMSUNG", 2999L)))
      l   <- s.list
    } yield l.subscriptions.head).asserting { x =>
      (x.paymentCount, x.last.map(_.amountCents), x.since) shouldBe (3, Some(2999L), Some(day("2026-09-28")))
    }
  }

  "an edit of one field keeps what was changed in another place in the meantime" in {
    (for {
      s    <- setup()
      made <- ok(s.create(dto("Stream", "STREAM")))
      // The page still shows `made`; the assistant changes the note and the name.
      _    <- ok(s.change(made.id)(_.copy(name = "Stream+", note = Some("family"))))
      _    <- ok(s.setEnd(made.id, Some(day("2026-12-01"))))
      _    <- ok(s.addFilters(made.id, filters("NEWCO", 100L)))
      _    <- ok(s.addFilters(made.id, filters("NEWCO", 100L)))
      l    <- s.list
      gone <- s.setEnd(SubscriptionId("nope"), None)
    } yield (l.subscriptions.head.subscription.settings, gone)).asserting { case (now, gone) =>
      now shouldBe SubscriptionSettings(
        "Stream+",
        filters("STREAM") ++ filters("NEWCO", 100L),
        SubscriptionCadence.Monthly,
        Some("family"),
        Some(day("2026-12-01")),
      )
      gone.left.map(_.kind) shouldBe Left(ErrorKind.NotFound)
    }
  }

  "titles that hold each other, or differ only at the end, give one filter that holds all the payments" in {
    val wiki = List(
      tx("2026-10-02", -1000, "PAYPAL *WIKIPEDIA        4029357733   USA PAYMENT", None),
      tx("2026-11-02", -1000, "Card transaction of 10.00 PLN issued by Paypal *Wikipedia 4029357733 (fee: 0.01 EUR)", None),
      tx("2026-12-02", -1000, "PAYPAL *WIKIPEDIA        4029357733   USA PAYMENT", None),
    )
    val fee  = List("2026-10-27" -> "21.09-20.10", "2026-11-27" -> "21.10-20.11").map((d, p) => tx(d, -700, s"CARD FEE MONTHLY 4569, $p CAR", None))
    proposals((wiki ++ fee)*).asserting(
      _.map(c => (c.days.size, c.filters)) shouldBe List((3, filters("PAYPAL *WIKIPEDIA")), (2, filters("CARD FEE MONTHLY 4569,"))),
    )
  }

  "the same price twice in a shop a year apart, and some payments on each of two days, are not proposed" in {
    proposals(
      tx("2025-10-31", -2597, "ZABKA", None),
      tx("2026-10-17", -2597, "ZABKA", None),
      tx("2026-10-20", -1111, "ZABKA", None),
      tx("2026-08-20", -1500, "VENDING", None, account = "a"),
      tx("2026-08-20", -1500, "VENDING", None, account = "b"),
      tx("2026-09-21", -1500, "VENDING", None, account = "a"),
      tx("2026-09-21", -1500, "VENDING", None, account = "b"),
    ).asserting(_ shouldBe Nil)
  }

  "a payment after the end gives a warning and a mark on the transaction; one of the last days does not" in {
    val repos   = Repositories.fromTransactor(xa)
    val details = new TransactionDetails(repos)
    for {
      s      <- setup(tx("2026-11-21", -6999, apple), tx("2026-12-20", -6999, apple), tx("2026-12-21", -3899, apple))
      made   <- ok(s.create(dto("CapCut", "APPLE.COM/BILL", 6999)))
      before <- s.warnings
      _      <- ok(s.setEnd(made.id, Some(day("2026-12-18"))))
      soon   <- s.warnings
      _      <- ok(s.setEnd(made.id, Some(day("2026-12-01"))))
      after  <- s.warnings
      txs    <- repos.bankTransactions.query(TransactionFilter(), "date", asc = true, limit = None).map(_._1).flatMap(details.enrich)
    } yield {
      before shouldBe Nil
      soon shouldBe Nil
      after.map(_.code) shouldBe List("charged-after-end")
      after.head.message should include("CapCut ended on 2026-12-01, but it was charged again: 69.99 PLN on 2026-12-20")
      // Each payment names its subscription; the one after the end is marked.
      txs.map(_.subscription.map(l => (l.name, l.afterEnd))) shouldBe List(Some(("CapCut", false)), Some(("CapCut", true)), None)
    }
  }

  "the transaction list can be read by subscription: its payments and refunds, with the same rule as the figures" in {
    val repos = Repositories.fromTransactor(xa)
    val query = new TransactionQueryService(repos, new TransactionDetails(repos))

    def of(id: String) = query.list(None, None, None, Some(true), None, None, None, None, subscription = Some(id))

    for {
      s      <- setup(
                  tx("2026-11-13", -3899, apple),
                  tx("2026-12-14", -3899, apple, category = Some(gifts)),
                  tx("2026-12-15", 3899, apple),
                  tx("2026-12-16", -14999, apple),
                  tx("2026-12-18", -3899, apple, internal = true),
                )
      made   <- ok(s.create(dto("Cloud", "APPLE.COM/BILL", 3899)))
      found  <- of(made.id.value)
      none   <- of("no-such-id")
      capped <- query.list(None, None, None, Some(true), None, None, Some(1), None, subscription = Some(made.id.value))
      search <- query.list(None, None, None, Some(true), None, None, None, Some("3899"), subscription = Some(made.id.value))
    } yield {
      found.items.map(_.bookedAt.toString.take(10)) shouldBe List("2026-12-15", "2026-12-14", "2026-11-13")
      found.items.flatMap(_.subscription.map(_.name)).distinct shouldBe List("Cloud")
      (none.items, none.total) shouldBe (Nil, 0)
      (capped.items.size, capped.total) shouldBe (1, 3)
      search.items.map(_.amountCents).toSet should not contain -14999L
    }
  }

  "a hidden charge is not proposed again, also with another price; a shared text hides that price only" in {
    val aws   = "AWS EMEA"
    val after = months(300, aws, "2026-10-07", "2026-11-07")
    for {
      s       <- setup(
                   (months(251, aws, "2026-11-05", "2026-12-01") ++ List(tx("2026-08-20", -999, aws)) ++
                     months(3899, apple, "2026-10-13", "2026-11-13", "2026-12-14") ++ months(4999, apple, "2026-11-06", "2026-12-05"))*,
                 )
      before  <- s.unlistedCharges
      aws1     = before.find(_.text == aws).get
      apple1   = before.find(_.pricesCents == List(4999L)).get
      hidden1 <- ok(s.hide(HideCharge(aws1.text, aws1.filters)))
      hidden2 <- ok(s.hide(HideCharge(apple1.text, apple1.filters)))
      _       <- after.traverse_(Repositories.fromTransactor(xa).bankTransactions.insertNew)
      left    <- s.unlistedCharges
      _       <- ok(s.unhide(hidden2.id))
      back    <- s.unlistedCharges
      missing <- s.unhide(hidden2.id)
      listed  <- s.hidden
    } yield {
      aws1.filters shouldBe filters(aws, 251L)
      hidden1.filters shouldBe filters(aws)
      hidden2.filters shouldBe filters("APPLE.COM/BILL", 4999L)
      left.map(_.pricesCents) shouldBe List(List(3899L))
      back.map(_.pricesCents) shouldBe List(List(3899L), List(4999L))
      missing shouldBe Left(ApiError.notFound(s"Hidden payment not found: ${hidden2.id.value}"))
      listed.map(_.text) shouldBe List(aws)
    }
  }

  "a yearly one has its cost of a month, and one that is late has it too, but not in the total" in {
    (for {
      s <- setup(tx("2026-08-02", -12000, "WORKFLOWY.COM"), tx("2026-09-02", -2000, "OLD STREAM"))
      _ <- ok(s.create(dto("Workflowy", "WORKFLOWY").copy(cadence = SubscriptionCadence.Yearly)))
      _ <- ok(s.create(dto("Old", "OLD STREAM")))
      l <- s.list
    } yield l).asserting { l =>
      l.subscriptions.map(x => (x.subscription.name, x.perMonthCents, x.countedCents)) shouldBe List(("Old", 2000L, 0L), ("Workflowy", 1000L, 1000L))
      l.monthlyCents shouldBe 1000L
    }
  }

  "the cadence of the days" in {
    def of(days: String*) = RegularPayments.cadenceOf(days.toList.map(day))
    IO.pure(
      List(
        of("2026-12-01"),
        of("2026-10-19", "2026-11-18", "2026-12-18"),
        of("2025-10-10", "2026-10-09"),
        of("2026-11-06", "2026-12-05"),
        of("2026-11-06", "2026-11-09"),
        // One month with no payment in a long row.
        of("2026-01-13", "2026-02-13", "2026-03-13", "2026-05-13", "2026-06-13", "2026-07-13"),
        of("2025-09-15", "2026-10-10"),
        // A pet shop: about each five weeks.
        of("2026-06-06", "2026-07-17", "2026-08-14", "2026-09-21", "2026-10-27"),
      ),
    ).asserting(
      _ shouldBe List(
        None,
        Some(SubscriptionCadence.Monthly),
        Some(SubscriptionCadence.Yearly),
        Some(SubscriptionCadence.Monthly),
        None,
        Some(SubscriptionCadence.Monthly),
        None,
        None,
      ),
    )
  }

  "the merchant is the part of the text that stays the same" in {
    IO.pure(
      List("Audible*2O4Q221H3 Newark", "Dodatek Do P*Yk1h68ep5 primevideo.pl", "PAYPAL *CANVAPTYLIM      4029357733   AUS PAYMENT", "MENSA POLSKA")
        .map(Charge.merchantOf),
    ).asserting(_ shouldBe List("Audible", "Dodatek Do P", "PAYPAL *CANVAPTYLIM", "MENSA POLSKA"))
  }

  "the settings are checked, trimmed and kept; a delete removes the entry" in {
    (for {
      s       <- setup()
      noName  <- s.create(dto("  ", "TEXT"))
      made    <-
        ok(s.create(SubscriptionSettings(" A ", filters("abc", 5L), SubscriptionCadence.Yearly, Some("  "), None)))
      stored  <- s.list
      missing <- s.update(SubscriptionId("nope"), dto("A", "abc"))
      _       <- ok(s.delete(made.id))
      after   <- s.list
    } yield (noName, stored, missing, after)).asserting { case (refused, stored, missing, after) =>
      refused.left.map(_.kind) shouldBe Left(ErrorKind.Invalid)
      val kept = stored.subscriptions.map(_.subscription).head
      (kept.name, kept.filters, kept.cadence, kept.note) shouldBe ("A", filters("abc", 5L), SubscriptionCadence.Yearly, None)
      missing.left.map(_.kind) shouldBe Left(ErrorKind.NotFound)
      after.subscriptions shouldBe Nil
    }
  }
}
