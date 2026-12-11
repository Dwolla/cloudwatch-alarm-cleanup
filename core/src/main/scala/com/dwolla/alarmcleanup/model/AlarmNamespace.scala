package com.dwolla.alarmcleanup.model

opaque type AlarmNamespace = String

object AlarmNamespace:
  def apply(s: String): AlarmNamespace = s

  extension (n: AlarmNamespace)
    def value: String = n
    def isAwsService: Boolean = n.startsWith("AWS/")
end AlarmNamespace
