package com.dwolla.alarmcleanup.config

/** One environment variable the Lambda could not read.
  */
enum SettingsError:
  case Missing(name: String)
  case NotADuration(name: String)
  case Negative(name: String)

  def message: String = this match
    case Missing(name)      => s"$name is not set"
    case NotADuration(name) => s"$name is not an ISO-8601 duration (for example PT1H)"
    case Negative(name)     => s"$name is negative"
end SettingsError
