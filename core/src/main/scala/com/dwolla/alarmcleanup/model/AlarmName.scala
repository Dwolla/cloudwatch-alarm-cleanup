package com.dwolla.alarmcleanup.model

opaque type AlarmName = String

object AlarmName:
  def apply(s: String): AlarmName = s

  extension (n: AlarmName) def value: String = n
end AlarmName
