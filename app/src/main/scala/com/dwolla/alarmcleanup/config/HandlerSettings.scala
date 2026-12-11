package com.dwolla.alarmcleanup.config

import cats.{Apply, MonadThrow}
import cats.data.EitherNec
import cats.syntax.all.*
import smithy4s.aws.kernel.AwsRegion

import java.time.Duration
import java.util.concurrent.TimeUnit.NANOSECONDS
import scala.concurrent.duration.FiniteDuration
import scala.util.control.NonFatal

/** What the Lambda needs from its environment.
  *
  * @param minAlarmAge
  *   how long an alarm's configuration must have been unchanged before the sweep may remove it
  */
final case class HandlerSettings(region: AwsRegion, minAlarmAge: FiniteDuration)

object HandlerSettings:
  /** Reads every variable up front and reports every one that is missing or malformed, so a misconfigured function
    * fails at start naming all its faults at once.
    */
  def read[F[_]: Apply](lookup: String => F[Option[String]]): F[EitherNec[SettingsError, HandlerSettings]] =
    def text(name: String): F[EitherNec[SettingsError, String]] =
      lookup(name).map(_.filter(_.nonEmpty).toRightNec(SettingsError.Missing(name)))

    def duration(name: String): F[EitherNec[SettingsError, FiniteDuration]] =
      text(name).map(_.flatMap(parseDuration(name, _)))

    (text("AWS_REGION"), duration("SWEEP_MIN_ALARM_AGE")).mapN: (region, minAlarmAge) =>
      (region, minAlarmAge).parMapN((region, age) => HandlerSettings(AwsRegion(region), age))
  end read

  /** [[read]] at the init boundary, where a misconfiguration must fail the Lambda's init: every fault is raised
    * together as one [[SettingsInvalid]].
    */
  def load[F[_]: MonadThrow](lookup: String => F[Option[String]]): F[HandlerSettings] =
    read(lookup).flatMap(_.leftMap(SettingsInvalid(_)).liftTo[F])

  private def parseDuration(name: String, value: String): EitherNec[SettingsError, FiniteDuration] =
    try
      val parsed = Duration.parse(value)
      if parsed.isNegative then SettingsError.Negative(name).leftNec
      else FiniteDuration(parsed.toNanos, NANOSECONDS).rightNec
    catch
      // DateTimeParseException for a malformed text, ArithmeticException for one beyond a Long of nanoseconds
      case NonFatal(_) => SettingsError.NotADuration(name).leftNec
end HandlerSettings
