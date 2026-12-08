package com.dwolla.alarmcleanup.model

import java.time.Instant

final case class InstanceAlarm
  (name: AlarmName, namespace: AlarmNamespace, instanceId: InstanceId, configurationUpdatedAt: Instant)
