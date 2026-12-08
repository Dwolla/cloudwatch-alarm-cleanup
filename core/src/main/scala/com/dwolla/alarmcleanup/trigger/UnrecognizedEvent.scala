package com.dwolla.alarmcleanup.trigger

final case class UnrecognizedEvent(source: Option[String], detailType: Option[String])
    extends RuntimeException(
      s"unrecognized event: source=${source.getOrElse("absent")}, detail-type=${detailType.getOrElse("absent")}",
    )
