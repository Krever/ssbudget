package ssbudget.backend.db.repository

import cats.effect.IO
import cats.implicits.*
import doobie.*
import doobie.implicits.*
import ssbudget.backend.db.DoobieMeta.given
import ssbudget.shared.model.*

/** The subscriptions that the user named (V43), and the payments that are no subscription (V44). The rules and the figures are in
  * `SubscriptionService`.
  */
trait SubscriptionRepository {
  def findAll: IO[List[Subscription]]
  def create(s: Subscription): IO[Unit]

  /** Reads one, changes it with `f` and writes it, in one transaction: two edits at a time do not undo each other. None = there is no such one; when
    * `f` refuses, nothing is written.
    */
  def modify[E](id: SubscriptionId)(f: Subscription => Either[E, Subscription]): IO[Option[Either[E, Subscription]]]

  /** False = there is no such one. */
  def delete(id: SubscriptionId): IO[Boolean]

  def findHidden: IO[List[HiddenCharge]]
  def hide(h: HiddenCharge): IO[Unit]
  def unhide(id: HiddenChargeId): IO[Boolean]
}

class SubscriptionRepositoryImpl(xa: Transactor[IO]) extends SubscriptionRepository {

  private val select = fr"SELECT id, name, filters, cadence, note, ended_on, created_at FROM subscriptions"

  override def findAll: IO[List[Subscription]] =
    (select ++ fr"ORDER BY name").query[Subscription].to[List].transact(xa)

  override def create(s: Subscription): IO[Unit] =
    sql"""INSERT INTO subscriptions (id, name, filters, cadence, note, ended_on, created_at)
          VALUES (${s.id}, ${s.name}, ${s.filters}, ${s.cadence}, ${s.note}, ${s.endedOn}, ${s.createdAt})""".update.run
      .transact(xa)
      .void

  override def modify[E](id: SubscriptionId)(f: Subscription => Either[E, Subscription]): IO[Option[Either[E, Subscription]]] =
    (select ++ fr"WHERE id = $id")
      .query[Subscription]
      .option
      .flatMap(_.traverse(f(_).traverse(s => write(s).as(s))))
      .transact(xa)

  private def write(s: Subscription): ConnectionIO[Int] =
    sql"""UPDATE subscriptions SET name = ${s.name}, filters = ${s.filters},
                                   cadence = ${s.cadence}, note = ${s.note}, ended_on = ${s.endedOn}
          WHERE id = ${s.id}""".update.run

  override def delete(id: SubscriptionId): IO[Boolean] = sql"DELETE FROM subscriptions WHERE id = $id".update.run.transact(xa).map(_ > 0)

  override def findHidden: IO[List[HiddenCharge]] =
    sql"SELECT id, text, filters, created_at FROM hidden_charges ORDER BY text".query[HiddenCharge].to[List].transact(xa)

  override def hide(h: HiddenCharge): IO[Unit] =
    sql"INSERT INTO hidden_charges (id, text, filters, created_at) VALUES (${h.id}, ${h.text}, ${h.filters}, ${h.createdAt})".update.run
      .transact(xa)
      .void

  override def unhide(id: HiddenChargeId): IO[Boolean] = sql"DELETE FROM hidden_charges WHERE id = $id".update.run.transact(xa).map(_ > 0)
}
