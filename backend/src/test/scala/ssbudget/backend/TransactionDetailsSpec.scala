package ssbudget.backend

import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.RepositorySpec
import ssbudget.backend.service.{TransactionDetails, TransactionQueryService}
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

class TransactionDetailsSpec extends RepositorySpec {

  private val at = Instant.parse("2026-11-30T08:00:00Z")

  private def tx(id: String, cents: Long, currency: Currency, day: String): BankTransaction =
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
      categoryId = None,
      rawJson = "{}",
      importedAt = at,
      internal = false,
      categorySource = None,
    )

  private def eurRate(day: String, rate: Long) = ExchangeRate(Currency.EUR, Currency.PLN, rate, LocalDate.parse(day), at)

  /** EUR→PLN on Thursday 2026-11-26 and Friday 2026-11-27, and the given transactions. */
  private def setup(txs: BankTransaction*): cats.effect.IO[(Repositories, TransactionDetails)] = {
    val repos = Repositories.fromTransactor(xa)
    for {
      _ <- repos.exchangeRates.upsertAll(List(eurRate("2026-11-26", 44837), eurRate("2026-11-27", 44679)))
      _ <- cats.effect.IO.parSequenceN(1)(txs.toList.map(repos.bankTransactions.insertNew))
    } yield (repos, new TransactionDetails(repos))
  }

  "converts a EUR transaction at the rate of its own day" in {
    val t = tx("e", -3843, Currency.EUR, "2026-11-27")
    setup(t).flatMap { case (_, details) => details.enrichOne(t) }.asserting(_.primaryAmountCents shouldBe Some(-17170L))
  }

  "takes the rate of Friday for a Sunday" in {
    val t = tx("e", -3843, Currency.EUR, "2026-11-29")
    setup(t).flatMap { case (_, details) => details.enrichOne(t) }.asserting(_.primaryAmountCents shouldBe Some(-17170L))
  }

  "takes the rate of Thursday for a Thursday" in {
    val t = tx("e", -3843, Currency.EUR, "2026-11-26")
    // -3843 × 4.4837 = -17230.86, cut toward zero as ExchangeRate.convert does.
    setup(t).flatMap { case (_, details) => details.enrichOne(t) }.asserting(_.primaryAmountCents shouldBe Some(-17230L))
  }

  "leaves a PLN transaction without a second amount" in {
    val t = tx("p", -21000, Currency.PLN, "2026-11-27")
    setup(t).flatMap { case (_, details) => details.enrichOne(t) }.asserting(_.primaryAmountCents shouldBe None)
  }

  "counts a currency with no rate 1:1" in {
    val t = tx("u", -5000, Currency.USD, "2026-11-27")
    setup(t).flatMap { case (_, details) => details.enrichOne(t) }.asserting(_.primaryAmountCents shouldBe Some(-5000L))
  }

  "fills the tags" in {
    val t   = tx("p", -21000, Currency.PLN, "2026-11-27")
    val tag = Tag(TagId("x"), "Łódź weekend", at)
    (for {
      (repos, details) <- setup(t)
      _                <- repos.tags.create(tag)
      _                <- repos.tags.link(tag.id, List(t.id), at)
      enriched         <- details.enrich(List(t))
    } yield enriched.map(_.tagIds)).asserting(_ shouldBe List(List(tag.id)))
  }

  "the transaction list carries both fields, on the plain path and on the search path" in {
    val t   = tx("e", -3843, Currency.EUR, "2026-11-27").copy(counterpartyName = Some("Manufaktura"))
    val tag = Tag(TagId("x"), "Łódź weekend", at)
    (for {
      (repos, details) <- setup(t)
      _                <- repos.tags.create(tag)
      _                <- repos.tags.link(tag.id, List(t.id), at)
      service           = new TransactionQueryService(repos, details)
      plain            <- service.list(None, None, None, None, None, None, None, None)
      searched         <- service.list(None, None, None, None, None, None, None, Some("manufaktura"))
    } yield (plain.items, searched.items)).asserting { case (plain, searched) =>
      plain.map(r => (r.tagIds, r.primaryAmountCents)) shouldBe List((List(tag.id), Some(-17170L)))
      searched.map(r => (r.tagIds, r.primaryAmountCents)) shouldBe List((List(tag.id), Some(-17170L)))
    }
  }
}
