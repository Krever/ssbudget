package ssbudget.backend.service

import cats.effect.IO
import ssbudget.backend.db.Repositories
import ssbudget.shared.api.ApiError
import ssbudget.shared.model.*

import java.util.{Locale, UUID}

/** The rules and the figures of tags. A tag is a set of bank transactions that somebody picked; it has no effect on free money, the budgets or the
  * daily record. The REST routes and the MCP tools both call this service.
  */
final class TagService(repos: Repositories, details: TransactionDetails, clock: AppClock) {

  import TagService.*

  private type Result[A] = IO[Either[ApiError, A]]

  /** Each tag with its figures. The tags with no transaction come first (they were just made, newest first), then the others by their last day,
    * newest first. Spent is minus the net of the transactions, in the primary currency, each one at the rate of its own day.
    */
  def summaries: IO[List[TagSummary]] =
    for {
      tags    <- repos.tags.findAll
      amounts <- repos.tags.taggedAmounts
      rates   <- RateTable.load(repos)
    } yield {
      val byTag         = amounts.groupBy(_.tagId)
      val all           = tags.map { tag =>
        val lines = byTag.getOrElse(tag.id, Nil).map { a =>
          val day = PeriodWindow.dayOf(a.bookedAt)
          (day, a.categoryId, -rates.convert(a.amountCents, a.currency, day))
        }
        val days  = lines.map(_._1)
        TagSummary(
          id = tag.id,
          name = tag.name,
          count = lines.size,
          spentCents = lines.map(_._3).sum,
          firstDay = days.minOption,
          lastDay = days.maxOption,
          byCategory = lines
            .groupMapReduce(_._2)(_._3)(_ + _)
            .toList
            .map { case (category, spent) => TagCategoryAmount(category, spent) }
            .sortBy(c => (-c.spentCents, c.categoryId.fold("")(_.value))),
        )
      }
      val createdAt     = tags.map(t => t.id -> t.createdAt).toMap
      val (empty, used) = all.partition(_.count == 0)
      empty.sortBy(s => (createdAt(s.id), s.name)).reverse ++ used.sortBy(s => (s.lastDay.map(_.toEpochDay).getOrElse(0L), s.name)).reverse
    }

  def create(name: String): Result[Tag] =
    validName(name, except = None).flatMap {
      case Left(error)  => IO.pure(Left(error))
      case Right(clean) =>
        for {
          at <- clock.now
          tag = Tag(TagId(UUID.randomUUID().toString), clean, at)
          _  <- repos.tags.create(tag)
        } yield Right(tag)
    }

  def rename(id: TagId, name: String): Result[Tag] =
    repos.tags.findById(id).flatMap {
      case None      => IO.pure(Left(unknownTag(id)))
      case Some(tag) =>
        validName(name, except = Some(id)).flatMap {
          case Left(error)  => IO.pure(Left(error))
          case Right(clean) => repos.tags.rename(id, clean).as(Right(tag.copy(name = clean)))
        }
    }

  /** Deletes the tag and its links. The transactions stay as they are. */
  def delete(id: TagId): Result[Unit] =
    repos.tags.findById(id).flatMap {
      case None    => IO.pure(Left(unknownTag(id)))
      case Some(_) => repos.tags.deleteWithLinks(id).as(Right(()))
    }

  /** Puts the tag on each transaction. All or none: an unknown tag or transaction writes nothing. Gives the count of distinct ids. */
  def tag(tagId: TagId, txIds: List[BankTransactionId]): Result[Int] =
    checked(tagId, txIds) { ids =>
      clock.now.flatMap(at => repos.tags.link(tagId, ids, at))
    }

  /** Removes the tag from each transaction. A link that is not there is not an error. All or none, as [[tag]]. */
  def untag(tagId: TagId, txIds: List[BankTransactionId]): Result[Int] =
    checked(tagId, txIds)(ids => repos.tags.unlink(tagId, ids))

  def tagOne(txId: BankTransactionId, tagId: TagId): Result[BankTransaction] = withTransaction(txId)(tag(tagId, List(txId)))

  def untagOne(txId: BankTransactionId, tagId: TagId): Result[BankTransaction] = withTransaction(txId)(untag(tagId, List(txId)))

  private def withTransaction(txId: BankTransactionId)(write: Result[Int]): Result[BankTransaction] =
    write.flatMap {
      case Left(error) => IO.pure(Left(error))
      case Right(_)    =>
        repos.bankTransactions.findById(txId).flatMap {
          case None     => IO.pure(Left(ApiError.notFound(s"Transaction not found: ${txId.value}")))
          case Some(tx) => details.enrichOne(tx).map(Right(_))
        }
    }

  private def checked(tagId: TagId, txIds: List[BankTransactionId])(write: List[BankTransactionId] => IO[Unit]): Result[Int] = {
    val ids = txIds.distinct
    if ids.isEmpty then IO.pure(Left(ApiError.invalid("Give at least one transaction.")))
    else if ids.size > MaxBatch then IO.pure(Left(ApiError.invalid(s"At most $MaxBatch transactions in one request, not ${ids.size}.")))
    else
      repos.tags.findById(tagId).flatMap {
        case None    => IO.pure(Left(unknownTag(tagId)))
        case Some(_) =>
          repos.bankTransactions.findByIds(ids).flatMap { found =>
            val missing = ids.filterNot(found.map(_.id).toSet)
            if missing.nonEmpty then IO.pure(Left(ApiError.notFound(s"Transactions not found: ${missing.map(_.value).mkString(", ")}")))
            else write(ids).as(Right(ids.size))
          }
      }
  }

  /** The trimmed name, or the reason it is refused. The names are compared with the case rules of all letters, not ASCII only. */
  private def validName(name: String, except: Option[TagId]): Result[String] = {
    val clean = name.trim
    if clean.isEmpty then IO.pure(Left(ApiError.invalid("A tag needs a name.")))
    else if clean.length > MaxNameLength then IO.pure(Left(ApiError.invalid(s"A tag name has at most $MaxNameLength characters.")))
    else
      repos.tags.findAll.map { tags =>
        val key = folded(clean)
        tags.find(t => !except.contains(t.id) && folded(t.name) == key) match {
          case Some(other) => Left(ApiError.invalid(s"A tag with this name exists: ${other.name}"))
          case None        => Right(clean)
        }
      }
  }

  private def folded(name: String): String = name.trim.toLowerCase(Locale.ROOT)

  private def unknownTag(id: TagId): ApiError = ApiError.notFound(s"Tag not found: ${id.value}")
}

object TagService {

  /** The most transactions that one tag or untag request can name. */
  val MaxBatch = 100

  val MaxNameLength = 60
}
