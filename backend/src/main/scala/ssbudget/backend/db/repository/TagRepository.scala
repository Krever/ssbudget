package ssbudget.backend.db.repository

import cats.effect.IO
import cats.implicits.*
import doobie.*
import doobie.implicits.*
import ssbudget.backend.db.DoobieMeta.given
import ssbudget.shared.model.*

import java.time.Instant

/** The tags and their links to bank transactions. The rules (names, batches, figures) are in `TagService`. */
trait TagRepository {
  def findAll: IO[List[Tag]]
  def findById(id: TagId): IO[Option[Tag]]
  def create(tag: Tag): IO[Unit]
  def rename(id: TagId, name: String): IO[Unit]

  /** Deletes the links of the tag, then the tag: one transaction. */
  def deleteWithLinks(id: TagId): IO[Unit]

  /** Puts the tag on each transaction, in one transaction. A link that exists stays as it is. */
  def link(tagId: TagId, txIds: List[BankTransactionId], at: Instant): IO[Unit]

  /** Removes the tag from each transaction. A link that is not there is not an error. */
  def unlink(tagId: TagId, txIds: List[BankTransactionId]): IO[Unit]

  /** The tags of each transaction. A transaction with no tag is not in the map. */
  def tagIdsFor(txIds: List[BankTransactionId]): IO[Map[BankTransactionId, List[TagId]]]

  /** Every link, with the fields of its transaction that the figures of a tag need. */
  def taggedAmounts: IO[List[TaggedAmount]]
}

class TagRepositoryImpl(xa: Transactor[IO]) extends TagRepository {

  private val columns = fr"id, name, created_at"

  override def findAll: IO[List[Tag]] =
    (fr"SELECT" ++ columns ++ fr"FROM tags ORDER BY created_at, id").query[Tag].to[List].transact(xa)

  override def findById(id: TagId): IO[Option[Tag]] =
    (fr"SELECT" ++ columns ++ fr"FROM tags WHERE id = $id").query[Tag].option.transact(xa)

  override def create(tag: Tag): IO[Unit] =
    sql"INSERT INTO tags (id, name, created_at) VALUES (${tag.id}, ${tag.name}, ${tag.createdAt})".update.run.transact(xa).void

  override def rename(id: TagId, name: String): IO[Unit] =
    sql"UPDATE tags SET name = $name WHERE id = $id".update.run.transact(xa).void

  override def deleteWithLinks(id: TagId): IO[Unit] =
    (sql"DELETE FROM transaction_tags WHERE tag_id = $id".update.run *> sql"DELETE FROM tags WHERE id = $id".update.run).transact(xa).void

  override def link(tagId: TagId, txIds: List[BankTransactionId], at: Instant): IO[Unit] =
    Update[(BankTransactionId, TagId, Instant)]("INSERT OR IGNORE INTO transaction_tags (transaction_id, tag_id, tagged_at) VALUES (?, ?, ?)")
      .updateMany(txIds.map(id => (id, tagId, at)))
      .transact(xa)
      .void

  override def unlink(tagId: TagId, txIds: List[BankTransactionId]): IO[Unit] =
    txIds.toNel match {
      case None           => IO.unit
      case Some(nonEmpty) =>
        (fr"DELETE FROM transaction_tags WHERE tag_id = $tagId AND" ++ Fragments.in(fr"transaction_id", nonEmpty)).update.run.transact(xa).void
    }

  override def tagIdsFor(txIds: List[BankTransactionId]): IO[Map[BankTransactionId, List[TagId]]] =
    txIds.distinct.toNel match {
      case None           => IO.pure(Map.empty)
      case Some(nonEmpty) =>
        (fr"SELECT tt.transaction_id, tt.tag_id FROM transaction_tags tt JOIN tags t ON t.id = tt.tag_id WHERE" ++
          Fragments.in(fr"tt.transaction_id", nonEmpty) ++ fr"ORDER BY t.name")
          .query[(BankTransactionId, TagId)]
          .to[List]
          .transact(xa)
          .map(_.groupMap(_._1)(_._2))
    }

  override def taggedAmounts: IO[List[TaggedAmount]] =
    sql"""SELECT tt.tag_id, t.id, t.amount_cents, t.currency, t.booked_at, t.category_id
          FROM transaction_tags tt JOIN bank_transactions t ON t.id = tt.transaction_id"""
      .query[TaggedAmount]
      .to[List]
      .transact(xa)
}
