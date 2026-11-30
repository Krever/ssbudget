package ssbudget.backend.db.repository

import ssbudget.shared.model.*

import java.time.Instant

class TagRepositorySpec extends RepositorySpec {

  private val at = Instant.parse("2026-11-30T08:00:00Z")

  private def tx(id: String, dedupKey: String, remittance: Option[String] = Some("note")): BankTransaction =
    BankTransaction(
      BankTransactionId(id),
      BankConnectionId("conn-1"),
      "uid-1",
      entryReference = Some(dedupKey),
      dedupKey = dedupKey,
      amountCents = -1000,
      currency = Currency.PLN,
      status = TransactionStatus.Booked,
      bookedAt = Instant.parse("2026-11-28T00:00:00Z"),
      counterpartyName = Some("Shop"),
      counterpartyAccount = None,
      remittance = remittance,
      bankTransactionCode = None,
      categoryId = None,
      rawJson = "{}",
      importedAt = at,
      internal = false,
      categorySource = None,
    )

  private val X = Tag(TagId("tag-x"), "Łódź weekend", at)
  private val Y = Tag(TagId("tag-y"), "Christmas 2026", at)

  private def repos = (new TagRepositoryImpl(xa), new BankTransactionRepositoryImpl(xa))

  "creates, lists, renames and deletes a tag with its links" in {
    val (tags, txs) = repos
    for {
      _       <- txs.insertNew(tx("a", "ra"))
      _       <- txs.insertNew(tx("b", "rb"))
      _       <- tags.create(X)
      listed  <- tags.findAll
      _       <- tags.rename(X.id, "Lodz")
      renamed <- tags.findById(X.id)
      _       <- tags.link(X.id, List(BankTransactionId("a"), BankTransactionId("b")), at)
      linked  <- tags.taggedAmounts
      _       <- tags.deleteWithLinks(X.id)
      after   <- tags.findAll
      links   <- tags.tagIdsFor(List(BankTransactionId("a"), BankTransactionId("b")))
    } yield {
      listed shouldBe List(X)
      renamed.map(_.name) shouldBe Some("Lodz")
      linked.map(_.transactionId.value).toSet shouldBe Set("a", "b")
      after shouldBe Nil
      links.values.flatten shouldBe empty
    }
  }

  "links a transaction once, even when linked again" in {
    val (tags, txs) = repos
    for {
      _      <- txs.insertNew(tx("a", "ra"))
      _      <- tags.create(X)
      _      <- tags.link(X.id, List(BankTransactionId("a")), at)
      _      <- tags.link(X.id, List(BankTransactionId("a")), at)
      linked <- tags.taggedAmounts
    } yield linked.size shouldBe 1
  }

  "gives the tags of each transaction" in {
    val (tags, txs) = repos
    val (a, b, c)   = (BankTransactionId("a"), BankTransactionId("b"), BankTransactionId("c"))
    for {
      _   <- txs.insertNew(tx("a", "ra"))
      _   <- txs.insertNew(tx("b", "rb"))
      _   <- txs.insertNew(tx("c", "rc"))
      _   <- tags.create(X)
      _   <- tags.create(Y)
      _   <- tags.link(X.id, List(a, b), at)
      _   <- tags.link(Y.id, List(a), at)
      ids <- tags.tagIdsFor(List(a, b, c))
    } yield {
      ids.get(a).map(_.toSet) shouldBe Some(Set(X.id, Y.id))
      ids.get(b) shouldBe Some(List(X.id))
      ids.getOrElse(c, Nil) shouldBe Nil
    }
  }

  "removes a link, and a link that is not there is not an error" in {
    val (tags, txs) = repos
    val a           = BankTransactionId("a")
    for {
      _      <- txs.insertNew(tx("a", "ra"))
      _      <- tags.create(X)
      _      <- tags.link(X.id, List(a), at)
      _      <- tags.unlink(X.id, List(a))
      _      <- tags.unlink(X.id, List(a))
      linked <- tags.taggedAmounts
    } yield linked shouldBe Nil
  }

  "keeps the links of a transaction that is imported again" in {
    val (tags, txs) = repos
    val first       = tx("a", "ra")
    for {
      _   <- txs.insertNew(first)
      _   <- tags.create(X)
      _   <- tags.link(X.id, List(first.id), at)
      _   <- txs.insertNew(first.copy(id = BankTransactionId("a-again"), remittance = Some("changed")))
      ids <- tags.tagIdsFor(List(first.id))
      row <- txs.findById(first.id)
    } yield {
      row.flatMap(_.remittance) shouldBe Some("changed")
      ids.get(first.id) shouldBe Some(List(X.id))
    }
  }

  "filters the transaction list by a tag" in {
    val (tags, txs) = repos
    for {
      _          <- txs.insertNew(tx("a", "ra"))
      _          <- txs.insertNew(tx("b", "rb"))
      _          <- tags.create(X)
      _          <- tags.link(X.id, List(BankTransactionId("a")), at)
      result     <- txs.query(TransactionFilter(tag = Some(X.id)), "date", false, None)
      candidates <- txs.searchCandidates(TransactionFilter(tag = Some(X.id)))
    } yield {
      val (rows, total, _) = result
      rows.map(_.id.value) shouldBe List("a")
      total shouldBe 1
      candidates.map(_.id.value) shouldBe List("a")
    }
  }
}
