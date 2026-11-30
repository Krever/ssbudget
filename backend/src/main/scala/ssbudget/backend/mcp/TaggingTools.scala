package ssbudget.backend.mcp

import cats.data.EitherT
import cats.effect.IO
import cats.implicits.*
import io.circe.Json
import io.circe.JsonObject
import io.circe.syntax.*
import ssbudget.backend.db.Repositories
import ssbudget.backend.db.repository.TransactionFilter
import ssbudget.backend.search.TransactionSearch
import ssbudget.backend.service.{TagService, TransactionDetails}
import ssbudget.shared.model.*

import java.time.{LocalDate, ZoneOffset}
import scala.util.Try

/** The MCP tools for tags. A token can read ANY transaction (by days and text) and write tags: make, rename, put on and take off. It cannot delete a
  * tag; that is done in the app. The owner decided this on 2026-11-30. All writes go through [[TagService]], the same code that the web UI calls.
  */
final class TaggingTools(repos: Repositories, tags: TagService, details: TransactionDetails) {

  import CategorizationTools.{ToolResult, arg, schema}
  import TaggingTools.*

  private val transactionIds = Json.obj(
    "type"     := "array",
    "minItems" := 1,
    "maxItems" := TagService.MaxBatch,
    "items"    := Json.obj("type" := "string"),
  )

  val all: List[McpTool] = List(
    McpTool(
      name = "find_transactions",
      description = "Transactions of any time, newest first, and the `total` that match. `from` and `to` are days (YYYY-MM-DD), both included " +
        "and both optional. `query` is the text search of the app (no case, no diacritics; all words must match; a number also matches the " +
        "amount). Internal transfers between the user's own accounts are left out unless `includeInternal` is true. `amount` is in the " +
        "currency of the row; `primaryAmount` is the amount in the primary currency at the rate of its day, when the row is in another currency.",
      inputSchema = schema(
        "from"            -> Json.obj("type" := "string", "description" := "First day, YYYY-MM-DD"),
        "to"              -> Json.obj("type" := "string", "description" := "Last day, YYYY-MM-DD"),
        "query"           -> Json.obj("type" := "string"),
        "accountUid"      -> Json.obj("type" := "string"),
        "includeInternal" -> Json.obj("type" := "boolean"),
        "limit"           -> Json.obj("type" := "integer", "minimum" := 1, "maximum" := MaxFind, "description" := s"Default $DefaultFind"),
        "offset"          -> Json.obj("type" := "integer", "minimum" := 0),
      )(),
      readOnly = true,
      run = findTransactions,
    ),
    McpTool(
      name = "list_tags",
      description = "All tags with their figures: how many transactions, `spent` (minus the net, in the primary currency, each line at the " +
        "rate of its day; a refund lowers it), the first and last day, and the split by category, largest first.",
      inputSchema = schema()(),
      readOnly = true,
      run = _ => listTags,
    ),
    McpTool(
      name = "create_tag",
      description = "Makes a tag. Only when the user agreed to it. The name must be new (no case).",
      inputSchema = schema("name" -> Json.obj("type" := "string", "maxLength" := TagService.MaxNameLength))("name"),
      readOnly = false,
      run = args => written(EitherT.fromEither[IO](arg[String](args, "name")).flatMap(n => EitherT(tags.create(n).map(_.left.map(_.message))))),
    ),
    McpTool(
      name = "rename_tag",
      description = "Gives a tag a new name. Only when the user asked for it.",
      inputSchema = schema(
        "tagId" -> Json.obj("type" := "string"),
        "name"  -> Json.obj("type" := "string", "maxLength" := TagService.MaxNameLength),
      )("tagId", "name"),
      readOnly = false,
      run = args =>
        written(
          EitherT.fromEither[IO]((arg[TagId](args, "tagId"), arg[String](args, "name")).tupled).flatMap { case (id, name) =>
            EitherT(tags.rename(id, name).map(_.left.map(_.message)))
          },
        ),
    ),
    McpTool(
      name = "tag_transactions",
      description = s"Puts one tag on up to ${TagService.MaxBatch} transactions. All or none: nothing is written unless the tag and every " +
        "transaction exist. A transaction that has the tag already stays as it is. Only after the user confirmed the list.",
      inputSchema = schema("tagId" -> Json.obj("type" := "string"), "transactionIds" -> transactionIds)("tagId", "transactionIds"),
      readOnly = false,
      run = batch(_, "tagged")(tags.tag),
    ),
    McpTool(
      name = "untag_transactions",
      description = s"Takes one tag off up to ${TagService.MaxBatch} transactions. All or none, as `tag_transactions`. Only after the user " +
        "confirmed the list.",
      inputSchema = schema("tagId" -> Json.obj("type" := "string"), "transactionIds" -> transactionIds)("tagId", "transactionIds"),
      readOnly = false,
      run = batch(_, "untagged")(tags.untag),
    ),
  )

  private def written(result: EitherT[IO, String, Tag]): ToolResult =
    result.map(t => Json.obj("id" := t.id, "name" := t.name)).value

  private def batch(args: JsonObject, field: String)(write: (TagId, List[BankTransactionId]) => IO[Either[ssbudget.shared.api.ApiError, Int]]) =
    (for {
      tagId <- EitherT.fromEither[IO](arg[TagId](args, "tagId"))
      ids   <- EitherT.fromEither[IO](arg[List[BankTransactionId]](args, "transactionIds"))
      count <- EitherT(write(tagId, ids).map(_.left.map(e => s"${e.message}. Nothing was written.")))
    } yield Json.obj(field := count)).value

  private def day(args: JsonObject, name: String): Either[String, Option[LocalDate]] =
    arg[Option[String]](args, name).flatMap {
      case None       => Right(None)
      case Some(text) => Try(LocalDate.parse(text.trim)).toEither.bimap(_ => s"Invalid `$name`: '$text' is not a day in the form YYYY-MM-DD", Some(_))
    }

  private def findTransactions(args: JsonObject): ToolResult = {
    val parsed = for {
      from     <- day(args, "from")
      to       <- day(args, "to")
      _        <- (from, to) match {
                    case (Some(f), Some(t)) if f.isAfter(t) => Left(s"`from` ($f) is after `to` ($t)")
                    case _                                  => Right(())
                  }
      query    <- arg[Option[String]](args, "query")
      account  <- arg[Option[String]](args, "accountUid")
      internal <- arg[Option[Boolean]](args, "includeInternal")
      limit    <- arg[Option[Int]](args, "limit")
      offset   <- arg[Option[Int]](args, "offset")
    } yield (
      TransactionFilter(
        accountUid = account.filter(_.nonEmpty),
        from = from.map(_.atStartOfDay(ZoneOffset.UTC).toInstant),
        to = to.map(_.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant),
        hideInternal = !internal.getOrElse(false),
      ),
      query.map(_.trim).filter(_.nonEmpty),
      limit.getOrElse(DefaultFind).max(1).min(MaxFind),
      offset.getOrElse(0).max(0),
    )
    parsed.traverse { case (filter, query, limit, offset) =>
      for {
        (page, total) <- matching(filter, query, offset, limit)
        rows          <- details.enrich(page)
        names         <- names
      } yield Json.obj("total" := total, "offset" := offset, "items" := rows.map(txJson(_, names)))
    }
  }

  /** One page of the matching transactions, newest first, and the count of all that match. */
  private def matching(filter: TransactionFilter, query: Option[String], offset: Int, limit: Int): IO[(List[BankTransaction], Int)] =
    query match {
      case None       =>
        repos.bankTransactions.query(filter, "date", asc = false, limit = Some(offset + limit)).map { case (rows, total, _) =>
          (rows.drop(offset), total)
        }
      case Some(text) =>
        val parsed = TransactionSearch.parse(text)
        for {
          candidates <- repos.bankTransactions.searchCandidates(filter)
          exact       = candidates
                          .filter(r =>
                            TransactionSearch
                              .tierOf(parsed, TransactionSearch.fold(r.text), Math.abs(r.amountCents))
                              .contains(TransactionSearch.MatchTier.Exact),
                          )
                          .sortBy(_.bookedAt)
                          .reverse
          pageIds     = exact.slice(offset, offset + limit).map(_.id)
          full       <- repos.bankTransactions.findByIds(pageIds)
          byId        = full.map(t => t.id -> t).toMap
        } yield (pageIds.flatMap(byId.get), exact.size)
    }

  /** The names that a row shows instead of ids: of the bank accounts, the categories and the tags. */
  private def names: IO[Names] =
    for {
      connections <- repos.bankConnections.findAll
      links       <- connections.flatTraverse(c => repos.bankConnections.findLinksByConnection(c.id))
      categories  <- repos.categories.findAll
      allTags     <- repos.tags.findAll
    } yield Names(
      accounts = links.map(l => l.ebAccountUid -> l.label).toMap,
      categories = categories.map(c => c.id -> c.name).toMap,
      tags = allTags.map(t => t.id -> t.name).toMap,
    )

  private def listTags: ToolResult =
    for {
      summaries <- tags.summaries
      names     <- names
    } yield Right(summaries.map { s =>
      Json
        .obj(
          "id"         := s.id,
          "name"       := s.name,
          "count"      := s.count,
          "spent"      := money(s.spentCents),
          "firstDay"   := s.firstDay.map(_.toString),
          "lastDay"    := s.lastDay.map(_.toString),
          "byCategory" := s.byCategory.map(c => Json.obj("category" := categoryName(c.categoryId, names), "spent" := money(c.spentCents))),
        )
        .dropNullValues
    }.asJson)
}

object TaggingTools {

  val DefaultFind = 50
  val MaxFind     = 200

  final private case class Names(accounts: Map[String, String], categories: Map[CategoryId, String], tags: Map[TagId, String])

  private def money(cents: Long): String = BigDecimal(cents, 2).toString

  private def categoryName(id: Option[CategoryId], names: Names): String =
    id.map(c => names.categories.getOrElse(c, c.value)).getOrElse("(uncategorized)")

  /** What the model needs to decide on a transaction. The raw bank payload stays in the database. */
  private def txJson(tx: BankTransaction, names: Names): Json =
    Json
      .obj(
        "id"               := tx.id,
        "date"             := tx.bookedAt.toString.take(10),
        "account"          := names.accounts.getOrElse(tx.ebAccountUid, tx.ebAccountUid),
        "amount"           := money(tx.amountCents),
        "currency"         := tx.currency,
        "primaryAmount"    := tx.primaryAmountCents.map(money),
        "counterpartyName" := tx.counterpartyName,
        "remittance"       := tx.remittance,
        "category"         := tx.categoryId.map(c => names.categories.getOrElse(c, c.value)),
        "internal"         := Option.when(tx.internal)(true),
        "note"             := tx.note,
      )
      .dropNullValues
      .deepMerge(Json.obj("tags" := tx.tagIds.map(t => names.tags.getOrElse(t, t.value))))
}
