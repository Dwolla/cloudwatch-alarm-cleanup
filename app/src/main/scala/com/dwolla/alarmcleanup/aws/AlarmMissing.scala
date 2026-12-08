package com.dwolla.alarmcleanup.aws

import com.dwolla.alarmcleanup.model.AlarmName

/** CloudWatch reports that the alarm does not exist (it was deleted since the sweep listed it).
  */
final case class AlarmMissing(alarm: AlarmName)
