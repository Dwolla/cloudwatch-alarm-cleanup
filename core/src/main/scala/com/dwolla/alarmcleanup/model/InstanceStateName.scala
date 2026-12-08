package com.dwolla.alarmcleanup.model

opaque type InstanceStateName = String

object InstanceStateName:
  def apply(s: String): InstanceStateName = s

  extension (s: InstanceStateName)
    def value: String = s
    def isTerminated: Boolean = s == "terminated"
end InstanceStateName
