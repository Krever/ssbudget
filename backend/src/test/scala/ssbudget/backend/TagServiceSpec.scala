package ssbudget.backend

import cats.effect.IO
import cats.implicits.*
import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.RepositorySpec
import ssbudget.backend.service.{AppClock, TagService, TransactionDetails}
import ssbudget.shared.api.{ApiError, ErrorKind}
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

class TagServiceSpec extends RepositorySpec {

  private val now   = Instant.parse("2026-11-30T08:00:00Z")
  private val clock = AppClock.fixed(now)

  private var seq = 0

  private def tx(cents: Long, day: String = "2026-11-28", currency: Currency = Currency.PLN, category: Option[String] = None): BankTransaction = {
    seq += 1
    val id = s"t$seq"
    BankTransaction(
      BankTransactionId(id),
      BankConnectionId("conn-1"),
      "uid-1",
      entryReference = Some(id),
      dedupKey = id,
      amountCents = cents,
      currency = currency,
      status = TransactionStatus.Booked,
      bookedAt = Instant.parse(s"${day}T00:00:00Z"),
      counterpartyName = Some("Shop"),
      counterpartyAccount = None,
      remittance = None,
      bankTransactionCode = None,
      categoryId = category.map(CategoryId(_)),
      rawJson = "{}",
      importedAt = now,
      internal = false,
      categorySource = None,
    )
  }

  /** The service, with the EUR→PLN rate of Friday 2026-11-27, the categories `food` and `fun`, and the given transactions. */
  private def setup(txs: BankTransaction*): IO[(Repositories, TagService)] = {
    val repos = Repositories.fromTransactor(xa)
    for {
      _ <- repos.exchangeRates.upsertAll(List(ExchangeRate(Currency.EUR, Currency.PLN, 44679, LocalDate.parse("2026-11-27"), now)))
      _ <- List("food", "fun").traverse_(c => repos.categories.create(Category(CategoryId(c), c, None), java.time.Instant.EPOCH))
      _ <- txs.toList.traverse_(repos.bankTransactions.insertNew)
    } yield (repos, new TagService(repos, new TransactionDetails(repos), clock))
  }

  private def created(service: TagService, name: String): IO[Tag] =
    service.create(name).flatMap(r => IO.fromEither(r.left.map(e => new RuntimeException(e.message))))

  private def summaryOf(service: TagService, id: TagId): IO[TagSummary] =
    service.summaries.map(_.find(_.id == id).getOrElse(fail(s"no summary for $id")))

  "Spent is minus the net, in PLN, each line at its day's rate" in {
    val (a, b) = (tx(-21000), tx(-3843, day = "2026-11-27", currency = Currency.EUR))
    (for {
      (_, service) <- setup(a, b)
      tag          <- created(service, "Łódź weekend")
      _            <- service.tag(tag.id, List(a.id, b.id))
      summary      <- summaryOf(service, tag.id)
    } yield summary).asserting { s =>
      s.spentCents shouldBe 21000L + 17170L
      s.count shouldBe 2
    }
  }

  "a refund lowers Spent" in {
    val (a, b) = (tx(-10000), tx(3000))
    (for {
      (_, service) <- setup(a, b)
      tag          <- created(service, "Trip")
      _            <- service.tag(tag.id, List(a.id, b.id))
      summary      <- summaryOf(service, tag.id)
    } yield summary.spentCents).asserting(_ shouldBe 7000L)
  }

  "a transaction with two tags counts in both" in {
    val a = tx(-10000)
    (for {
      (_, service) <- setup(a)
      x            <- created(service, "X")
      y            <- created(service, "Y")
      _            <- service.tag(x.id, List(a.id))
      _            <- service.tag(y.id, List(a.id))
      sx           <- summaryOf(service, x.id)
      sy           <- summaryOf(service, y.id)
    } yield (sx.spentCents, sy.spentCents)).asserting(_ shouldBe ((10000L, 10000L)))
  }

  "the split by category, largest first, and Uncategorized as None" in {
    val txs = List(tx(-1000, category = Some("food")), tx(-5000, category = Some("fun")), tx(-3000), tx(-500, category = Some("food")))
    (for {
      (_, service) <- setup(txs*)
      tag          <- created(service, "Trip")
      _            <- service.tag(tag.id, txs.map(_.id))
      summary      <- summaryOf(service, tag.id)
    } yield summary.byCategory).asserting {
      _ shouldBe List(
        TagCategoryAmount(Some(CategoryId("fun")), 5000L),
        TagCategoryAmount(None, 3000L),
        TagCategoryAmount(Some(CategoryId("food")), 1500L),
      )
    }
  }

  "firstDay and lastDay come from the transactions; a tag with none has None and comes first" in {
    val (a, b, c) = (tx(-100, day = "2026-11-27"), tx(-100, day = "2026-11-29"), tx(-100, day = "2025-12-20"))
    (for {
      (_, service) <- setup(a, b, c)
      old          <- created(service, "Christmas 2025")
      lodz         <- created(service, "Łódź weekend")
      empty        <- created(service, "Christmas 2026")
      _            <- service.tag(lodz.id, List(a.id, b.id))
      _            <- service.tag(old.id, List(c.id))
      all          <- service.summaries
    } yield (all, lodz.id, empty.id)).asserting { case (all, lodzId, emptyId) =>
      all.map(_.name) shouldBe List("Christmas 2026", "Łódź weekend", "Christmas 2025")
      val lodz  = all.find(_.id == lodzId).get
      (lodz.firstDay, lodz.lastDay) shouldBe ((Some(LocalDate.parse("2026-11-27")), Some(LocalDate.parse("2026-11-29"))))
      val empty = all.find(_.id == emptyId).get
      (empty.firstDay, empty.lastDay, empty.count, empty.spentCents) shouldBe ((None, None, 0, 0L))
    }
  }

  "counts a currency with no rate 1:1" in {
    val a = tx(-5000, currency = Currency.USD)
    (for {
      (_, service) <- setup(a)
      tag          <- created(service, "Trip")
      _            <- service.tag(tag.id, List(a.id))
      summary      <- summaryOf(service, tag.id)
    } yield summary.spentCents).asserting(_ shouldBe 5000L)
  }

  "refuses an empty name, a name over 60 characters, and a name that differs only in case, with Polish letters" in {
    (for {
      (_, service) <- setup()
      tag          <- created(service, "Łódź weekend")
      empty        <- service.create("   ")
      long         <- service.create("x" * 61)
      same         <- service.create(" łódź WEEKEND ")
      renamed      <- service.rename(tag.id, "ŁÓDŹ Weekend")
      trimmed      <- service.create("  Christmas 2026  ")
    } yield (empty, long, same, renamed, trimmed)).asserting { case (empty, long, same, renamed, trimmed) =>
      empty.left.map(_.kind) shouldBe Left(ErrorKind.Invalid)
      long.left.map(_.kind) shouldBe Left(ErrorKind.Invalid)
      same.left.map(_.kind) shouldBe Left(ErrorKind.Invalid)
      renamed.map(_.name) shouldBe Right("ŁÓDŹ Weekend")
      trimmed.map(_.name) shouldBe Right("Christmas 2026")
    }
  }

  "a rename to the name of another tag is refused; an unknown id is notFound" in {
    (for {
      (_, service) <- setup()
      _            <- created(service, "Łódź weekend")
      other        <- created(service, "Trip")
      clash        <- service.rename(other.id, "łódź weekend")
      unknown      <- service.rename(TagId("nope"), "Anything")
    } yield (clash, unknown)).asserting { case (clash, unknown) =>
      clash.left.map(_.kind) shouldBe Left(ErrorKind.Invalid)
      unknown.left.map(_.kind) shouldBe Left(ErrorKind.NotFound)
    }
  }

  "tag is all or none" in {
    val a = tx(-100)
    (for {
      (repos, service) <- setup(a)
      tag              <- created(service, "Trip")
      result           <- service.tag(tag.id, List(a.id, BankTransactionId("unknown")))
      unknownTag       <- service.tag(TagId("nope"), List(a.id))
      links            <- repos.tags.taggedAmounts
    } yield (result, unknownTag, links)).asserting { case (result, unknownTag, links) =>
      result match {
        case Left(ApiError(ErrorKind.NotFound, message)) => message should include("unknown")
        case other                                       => fail(s"expected notFound, got $other")
      }
      unknownTag.left.map(_.kind) shouldBe Left(ErrorKind.NotFound)
      links shouldBe Nil
    }
  }

  "tag and untag are idempotent, count distinct ids; untag of a link that is not there is not an error" in {
    val (a, b) = (tx(-100), tx(-200))
    (for {
      (_, service) <- setup(a, b)
      tag          <- created(service, "Trip")
      first        <- service.tag(tag.id, List(a.id, a.id, b.id))
      again        <- service.tag(tag.id, List(a.id))
      afterTag     <- summaryOf(service, tag.id)
      untagged     <- service.untag(tag.id, List(a.id))
      untagAgain   <- service.untag(tag.id, List(a.id))
      afterUntag   <- summaryOf(service, tag.id)
    } yield (first, again, afterTag.count, untagged, untagAgain, afterUntag.count)).asserting {
      _ shouldBe ((Right(2), Right(1), 2, Right(1), Right(1), 1))
    }
  }

  "refuses more than 100 ids" in {
    (for {
      (_, service) <- setup()
      tag          <- created(service, "Trip")
      result       <- service.tag(tag.id, (1 to 101).toList.map(i => BankTransactionId(s"x$i")))
    } yield result.left.map(_.kind)).asserting(_ shouldBe Left(ErrorKind.Invalid))
  }

  "delete removes the tag and its links; an unknown id is notFound" in {
    val a = tx(-100)
    (for {
      (repos, service) <- setup(a)
      tag              <- created(service, "Trip")
      _                <- service.tag(tag.id, List(a.id))
      deleted          <- service.delete(tag.id)
      unknown          <- service.delete(tag.id)
      tags             <- repos.tags.findAll
      links            <- repos.tags.taggedAmounts
    } yield (deleted, unknown.left.map(_.kind), tags, links)).asserting {
      _ shouldBe ((Right(()), Left(ErrorKind.NotFound), Nil, Nil))
    }
  }

  "tagOne gives the transaction with its tags" in {
    val a = tx(-100)
    (for {
      (_, service) <- setup(a)
      tag          <- created(service, "Trip")
      tagged       <- service.tagOne(a.id, tag.id)
      untagged     <- service.untagOne(a.id, tag.id)
    } yield (tag.id, tagged.map(_.tagIds), untagged.map(_.tagIds))).asserting { case (id, tagged, untagged) =>
      (tagged, untagged) shouldBe ((Right(List(id)), Right(Nil)))
    }
  }
}
