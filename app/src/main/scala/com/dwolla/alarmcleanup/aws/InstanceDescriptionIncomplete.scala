package com.dwolla.alarmcleanup.aws

/** EC2 returned an instance without something needed to tell whether it is gone. Guessing could delete the alarms of a
  * live instance, so the lookup fails instead.
  */
final class InstanceDescriptionIncomplete(message: String) extends RuntimeException(message)
