package ssbudget.backend.db.repository

import cats.effect.IO
import cats.implicits.*
import doobie.*
import doobie.implicits.*
import ssbudget.backend.db.DoobieMeta.given
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

trait PeriodRepository {
  def create(period: Period): IO[Unit]
  def findById(id: PeriodId): IO[Option[Period]]
  def findCurrent: IO[Option[Period]]
  def findAll: IO[List[Period]]
  def updateExpectedEnd(id: PeriodId, expectedEnd: LocalDate): IO[Unit]
  def updatePlannedSaving(id: PeriodId, plannedSavingCents: Long): IO[Unit]
  def updateNote(id: PeriodId, note: Option[String]): IO[Unit]
  def close(id: PeriodId, endedAt: Instant): IO[Unit]

  /** Close `closing` (when there is an open period) at `at`, and create `next`, in ONE transaction. */
  def rollover(closing: Option[PeriodId], at: Instant, next: Period): IO[Unit]
  def delete(id: PeriodId): IO[Unit]
}

class PeriodRepositoryImpl(xa: Transactor[IO]) extends PeriodRepository {

  private val select = fr"SELECT id, started_at, expected_end, ended_at, planned_saving_cents, note FROM periods"

  private def insert(p: Period): ConnectionIO[Int] =
    sql"""
      INSERT INTO periods (id, started_at, expected_end, ended_at, planned_saving_cents, note)
      VALUES (${p.id}, ${p.startDate}, ${p.expectedEnd}, ${p.endDate}, ${p.plannedSavingCents}, ${p.note})
    """.update.run

  override def create(period: Period): IO[Unit] = insert(period).transact(xa).void

  override def findById(id: PeriodId): IO[Option[Period]] =
    (select ++ fr"WHERE id = $id").query[Period].option.transact(xa)

  override def findCurrent: IO[Option[Period]] =
    (select ++ fr"WHERE ended_at IS NULL LIMIT 1").query[Period].option.transact(xa)

  override def findAll: IO[List[Period]] =
    (select ++ fr"ORDER BY started_at DESC").query[Period].to[List].transact(xa)

  override def updateExpectedEnd(id: PeriodId, expectedEnd: LocalDate): IO[Unit] = {
    sql"""
      UPDATE periods SET expected_end = $expectedEnd WHERE id = $id
    """.update.run.transact(xa).void
  }

  override def updatePlannedSaving(id: PeriodId, plannedSavingCents: Long): IO[Unit] = {
    sql"""
      UPDATE periods SET planned_saving_cents = $plannedSavingCents WHERE id = $id
    """.update.run.transact(xa).void
  }

  override def updateNote(id: PeriodId, note: Option[String]): IO[Unit] = {
    sql"""
      UPDATE periods SET note = $note WHERE id = $id
    """.update.run.transact(xa).void
  }

  override def close(id: PeriodId, endedAt: Instant): IO[Unit] = {
    sql"""
      UPDATE periods SET ended_at = $endedAt WHERE id = $id
    """.update.run.transact(xa).void
  }

  override def rollover(closing: Option[PeriodId], at: Instant, next: Period): IO[Unit] = {
    val close = closing.traverse_(id => sql"UPDATE periods SET ended_at = $at WHERE id = $id".update.run)
    (close *> insert(next)).transact(xa).void
  }

  override def delete(id: PeriodId): IO[Unit] = {
    sql"""
      DELETE FROM periods WHERE id = $id
    """.update.run.transact(xa).void
  }
}
