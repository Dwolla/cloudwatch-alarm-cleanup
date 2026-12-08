package com.dwolla.alarmcleanup.config

import cats.Id
import cats.data.NonEmptyChain
import cats.syntax.all.*
import munit.FunSuite
import smithy4s.aws.kernel.AwsRegion

import scala.concurrent.duration.*

class HandlerSettingsSuite extends FunSuite:
  private val complete = Map("AWS_REGION" -> "us-west-2", "SWEEP_MIN_ALARM_AGE" -> "PT1H")

  private def read(environment: Map[String, String]) = HandlerSettings.read[Id](environment.get)

  test("reads region and minimum alarm age"):
    assertEquals(read(complete), HandlerSettings(AwsRegion("us-west-2"), 1.hour).asRight)

  test("reads a minimum alarm age of zero"):
    assertEquals(read(complete.updated("SWEEP_MIN_ALARM_AGE", "PT0S")).map(_.minAlarmAge), Duration.Zero.asRight)

  test("reports every missing or malformed variable at once"):
    assertEquals(
      read(Map.empty),
      NonEmptyChain(SettingsError.Missing("AWS_REGION"), SettingsError.Missing("SWEEP_MIN_ALARM_AGE")).asLeft
    )
    assertEquals(
      read(complete.updated("SWEEP_MIN_ALARM_AGE", "1h") - "AWS_REGION"),
      NonEmptyChain(SettingsError.Missing("AWS_REGION"), SettingsError.NotADuration("SWEEP_MIN_ALARM_AGE")).asLeft
    )
    assertEquals(
      read(complete.updated("SWEEP_MIN_ALARM_AGE", "PT-1H")),
      NonEmptyChain(SettingsError.Negative("SWEEP_MIN_ALARM_AGE")).asLeft
    )

  test("an empty variable counts as missing"):
    assertEquals(
      read(complete.updated("AWS_REGION", "")),
      NonEmptyChain(SettingsError.Missing("AWS_REGION")).asLeft
    )

  test("a duration too long to measure in nanoseconds is malformed, not a crash"):
    assertEquals(
      read(complete.updated("SWEEP_MIN_ALARM_AGE", "P99999999D")),
      NonEmptyChain(SettingsError.NotADuration("SWEEP_MIN_ALARM_AGE")).asLeft
    )

  private type Attempt[A] = Either[Throwable, A]

  private def load(environment: Map[String, String]): Attempt[HandlerSettings] =
    HandlerSettings.load[Attempt](name => environment.get(name).asRight)

  test("loading a complete environment yields the settings"):
    assertEquals(load(complete), HandlerSettings(AwsRegion("us-west-2"), 1.hour).asRight)

  test("loading raises SettingsInvalid naming every fault"):
    load(complete.updated("SWEEP_MIN_ALARM_AGE", "1h") - "AWS_REGION") match
      case Left(invalid: SettingsInvalid) =>
        assert(List("AWS_REGION", "SWEEP_MIN_ALARM_AGE").forall(invalid.getMessage.contains), invalid.getMessage)
      case other => fail(s"expected SettingsInvalid, got $other")
end HandlerSettingsSuite
