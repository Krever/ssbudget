package ssbudget.backend

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers
import ssbudget.backend.service.BalanceHistory
import ssbudget.shared.model.*

import java.time.{Instant, LocalDate}

/** The balance of an account at a past instant: a recorded balance where one exists, and the ledger before the first record.
  *
  * The Periods page and the Dashboard read the savings change of a period from this. Before, a period that began before the first record showed no
  * change at all, or a change counted only from the first record.
  */
class BalanceHistorySpec extends AnyFreeSpec with Matchers {

  private val acc = AccountId("savings")

  private def snap(at: String, cents: Long): BalanceSnapshot =
    BalanceSnapshot(BalanceSnapshotId(at), acc, cents, Currency.PLN, Instant.parse(at))

  private def day(d: String): LocalDate = LocalDate.parse(d)

  private def history(snaps: List[BalanceSnapshot], ledger: (String, Long)*): BalanceHistory =
    BalanceHistory(Map(acc -> snaps), Map(acc -> ledger.map { case (d, c) => day(d) -> c }.toMap))

  "A balance at an instant" - {
    "is the balance at the end of the day before: a record of that day is the answer as it is" in {
      val h = history(List(snap("2026-07-09T14:00:00Z", 500_00), snap("2026-07-20T09:00:00Z", 700_00)), "2026-07-09" -> 999_00, "2026-07-10" -> 50_00)
      // The entries of the record's own day are in the record already; the entries of the instant's own day count as after it.
      h.asOf(acc, Instant.parse("2026-07-10T08:00:00Z")) shouldBe Some(500_00)
      // A record of the instant's own day is not used, even one before the instant: the day before ends with the record of 9 July and the
      // entries of the days after it (+50.00 on 10 July).
      h.asOf(acc, Instant.parse("2026-07-20T09:00:01Z")) shouldBe Some(550_00)
    }

    "does not use a record of the instant's own day, even one taken before the instant" in {
      // A sync at 06:00 on the day a period is closed (07:17): its balance holds bookings of that day, which are of the next period.
      val h = history(
        List(snap("2026-11-29T19:00:00Z", 100_00), snap("2026-11-30T06:00:00Z", 150_00)),
        "2026-11-29" -> 20_00, // the record's own day: in the record already
        "2026-11-30" -> 50_00, // the instant's own day: after it
      )
      h.asOf(acc, Instant.parse("2026-11-30T07:17:00Z")) shouldBe Some(100_00)
    }

    "is an older record carried forward through the ledger: the days after the record's day, to the day before the instant" in {
      val h = history(
        List(snap("2026-07-09T14:00:00Z", 500_00), snap("2026-07-20T09:00:00Z", 700_00)),
        "2026-07-09" -> 999_00, // the record's own day: in the record already
        "2026-07-12" -> -40_00,
        "2026-07-15" -> 100_00,
        "2026-07-19" -> 7_00,   // the instant's own day: after it
        "2026-07-25" -> 300_00, // after the instant
      )
      h.asOf(acc, Instant.parse("2026-07-19T23:00:00Z")) shouldBe Some(500_00 - 40_00 + 100_00)
      // On the day of the next record, that record is of the instant's own day and is not used: the end of 19 July, with its own +7.00.
      h.asOf(acc, Instant.parse("2026-07-20T09:00:01Z")) shouldBe Some(500_00 - 40_00 + 100_00 + 7_00)
      // The day after it, the record of 20 July is the answer.
      h.asOf(acc, Instant.parse("2026-07-21T09:00:00Z")) shouldBe Some(700_00)
    }

    "before the first record is that record, less what the account moved from the day of the instant on" in {
      // 100 came in on 1 July and 250 went out on 5 July; the balance was first recorded on 9 July as 500.
      val h = history(List(snap("2026-07-09T14:00:00Z", 500_00)), "2026-07-01" -> 100_00, "2026-07-05" -> -250_00)
      h.asOf(acc, Instant.parse("2026-07-06T10:00:00Z")) shouldBe Some(500_00)
      h.asOf(acc, Instant.parse("2026-07-02T10:00:00Z")) shouldBe Some(750_00)
      h.asOf(acc, Instant.parse("2026-06-30T10:00:00Z")) shouldBe Some(650_00)
    }

    "counts the entries of the instant's own day as after it, because an entry has a date and no time" in {
      // A period opens when the paycheck arrives. What moves on that day is of the new period.
      val h = history(List(snap("2026-07-09T14:00:00Z", 500_00)), "2026-07-01" -> 100_00, "2026-07-05" -> -250_00)
      h.asOf(acc, Instant.parse("2026-07-05T10:00:00Z")) shouldBe Some(750_00)
      h.asOf(acc, Instant.parse("2026-07-01T10:00:00Z")) shouldBe Some(650_00)
    }

    "counts the entries of the first recorded day as in the record, and as after an instant earlier on that day" in {
      val h = history(List(snap("2026-07-09T14:00:00Z", 500_00)), "2026-07-09" -> 80_00)
      h.asOf(acc, Instant.parse("2026-07-08T10:00:00Z")) shouldBe Some(420_00)
      h.asOf(acc, Instant.parse("2026-07-09T10:00:00Z")) shouldBe Some(420_00)
      // The first record is of the instant's own day, so it is carried back as for an earlier instant.
      h.asOf(acc, Instant.parse("2026-07-09T14:00:00Z")) shouldBe Some(420_00)
    }

    "is anchored to the last record of the first recorded day, not to the opening zero of a new account" in {
      // An account made in the app starts at zero, and the first sync gives the real balance a moment later.
      val h = history(
        List(snap("2026-10-30T13:55:27Z", 0), snap("2026-10-30T13:55:28Z", 585_01)),
        "2026-10-27" -> 291_67,
        "2026-10-30" -> 291_67,
      )
      h.asOf(acc, Instant.parse("2026-10-30T07:47:00Z")) shouldBe Some(293_34)
      h.asOf(acc, Instant.parse("2026-10-01T07:47:00Z")) shouldBe Some(1_67)
    }

    "is not a record taken at the instant itself: every boundary is the end of the day before" in {
      // Until December 2026 a record taken at the moment a period opened won. The owner chose one day rule for all boundaries; the records that
      // a script wrote at the close instants were moved one day back by V38.
      val h = history(
        List(snap("2026-10-30T07:47:33Z", 0), snap("2026-10-30T13:55:28Z", 585_01)),
        "2026-10-27" -> 291_67,
        "2026-10-30" -> 291_67,
      )
      h.asOf(acc, Instant.parse("2026-10-30T07:47:33.705Z")) shouldBe Some(293_34)
    }

    "of an account with no transactions is its first record for all the time before it" in {
      val h = BalanceHistory(Map(acc -> List(snap("2026-07-09T14:00:00Z", 9352_00))), Map.empty)
      h.asOf(acc, Instant.parse("2026-01-29T22:00:00Z")) shouldBe Some(9352_00)
    }

    "is unknown for an account with no record at all" in {
      history(Nil, "2026-07-01" -> 100_00).asOf(acc, Instant.parse("2026-07-04T10:00:00Z")) shouldBe None
    }
  }
}
