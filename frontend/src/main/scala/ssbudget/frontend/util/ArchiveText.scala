package ssbudget.frontend.util

import java.time.{Instant, LocalDate, ZoneOffset}

/** The text of the strip of the Dashboard of a closed period. */
object ArchiveText {

  /** "1 Nov – 30 Nov, closed 1 Dec" (in the date form of the app). A period that was closed on the day it opened has no day of its own: its last day
    * would be the day before it opened.
    */
  def periodLine(start: Instant, lastDay: LocalDate, closed: Instant): String =
    if lastDay.isBefore(start.atZone(ZoneOffset.UTC).toLocalDate) then s"${Formatting.formatDate(start)}, closed the day it opened"
    else
      s"${Formatting.formatDate(start)} – ${Formatting.formatDate(lastDay.atStartOfDay(ZoneOffset.UTC).toInstant)}, closed ${Formatting.formatDate(closed)}"
}
