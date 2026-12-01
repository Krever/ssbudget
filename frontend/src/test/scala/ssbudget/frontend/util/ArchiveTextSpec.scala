package ssbudget.frontend.util

import org.scalatest.freespec.AnyFreeSpec
import org.scalatest.matchers.should.Matchers

import java.time.{Instant, LocalDate}

/** The period line of the Dashboard of a closed period. */
class ArchiveTextSpec extends AnyFreeSpec with Matchers {

  "a period gives its first and last day, and the day it was closed" in {
    ArchiveText.periodLine(Instant.parse("2026-11-01T08:00:00Z"), LocalDate.parse("2026-11-30"), Instant.parse("2026-12-01T07:00:00Z")) shouldBe
      s"${Formatting.formatDate(Instant.parse("2026-11-01T08:00:00Z"))} – ${Formatting.formatDate(Instant.parse("2026-11-30T00:00:00Z"))}, closed ${Formatting
          .formatDate(Instant.parse("2026-12-01T07:00:00Z"))}"
  }

  "a period closed on the day it opened has no day of its own" in {
    // Its last day would be the day before it opened.
    ArchiveText.periodLine(Instant.parse("2026-10-01T08:00:00Z"), LocalDate.parse("2026-09-30"), Instant.parse("2026-10-01T20:00:00Z")) shouldBe
      s"${Formatting.formatDate(Instant.parse("2026-10-01T08:00:00Z"))}, closed the day it opened"
  }
}
