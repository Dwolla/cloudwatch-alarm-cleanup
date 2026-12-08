package com.dwolla.alarmcleanup.telemetry

object LogMessages:
  /** Logged once per sweep that removed everything it set out to. A CloudWatch Logs metric filter counts these lines
    * to alarm when sweeps stop completing, so the text must match that filter.
    */
  val SweepCompleted = "sweep completed"

  /** Logged as soon as the trigger is recognized, so a run that fails before it removes anything still names what
    * woke it.
    */
  val CleanupStarted = "cleanup started"

  val AlarmRemoved = "removed alarm"
end LogMessages
