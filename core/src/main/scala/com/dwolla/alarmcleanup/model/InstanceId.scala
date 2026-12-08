package com.dwolla.alarmcleanup.model

/** The raw value of an alarm's `InstanceId` dimension, which is not necessarily an EC2 instance ID.
  */
opaque type InstanceId = String

object InstanceId:
  def apply(s: String): InstanceId = s

  extension (i: InstanceId)
    def value: String = i
    def ec2: Option[Ec2InstanceId] = Ec2InstanceId.from(i)
end InstanceId
