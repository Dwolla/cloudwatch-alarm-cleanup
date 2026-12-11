package com.dwolla.alarmcleanup.config

import cats.data.NonEmptyChain
import cats.syntax.all.*

/** The environment does not configure the Lambda; raised at init, naming every variable at fault.
  */
final class SettingsInvalid(val errors: NonEmptyChain[SettingsError])
    extends RuntimeException(errors.map(_.message).mkString_("; "))
