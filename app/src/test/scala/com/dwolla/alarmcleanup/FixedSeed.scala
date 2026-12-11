package com.dwolla.alarmcleanup

import cats.syntax.all.*

import java.nio.charset.StandardCharsets.UTF_8
import java.util.Base64

/** A fixed seed for the `Random` that `TestControl` uses to order fibers that become runnable at the same instant,
  * so a test run under `TestControl.executeEmbed` schedules them the same way every run. cats-effect's `TestContext`
  * reads a seed as the base64 of a decimal `Long`.
  */
object FixedSeed:
  val testControl: Option[String] = Base64.getEncoder.encodeToString("1".getBytes(UTF_8)).some
