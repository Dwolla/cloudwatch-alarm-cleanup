package com.dwolla.alarmcleanup.cleanup

import com.dwolla.alarmcleanup.model.*

/** Raised after a cleanup run that could not remove every alarm it set out to, so the invocation is reported as failed.
  */
final class CleanupIncomplete(val report: CleanupReport)
    extends RuntimeException(CleanupIncomplete.describe(report))

object CleanupIncomplete:
  private def describe(report: CleanupReport): String =
    val failures = report.failed.map((alarm, error) => s"${alarm.name.value}: ${error.getMessage}")
    s"${failures.size} alarm(s) could not be removed: ${failures.mkString("; ")}"
end CleanupIncomplete
