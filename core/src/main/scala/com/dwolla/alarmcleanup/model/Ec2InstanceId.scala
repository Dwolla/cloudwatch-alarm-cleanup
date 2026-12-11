package com.dwolla.alarmcleanup.model

/** An EC2 instance ID: `i-` followed by 8 or 17 lowercase hex digits.
  */
opaque type Ec2InstanceId = String

object Ec2InstanceId:
  private val Pattern = "i-(?:[0-9a-f]{8}|[0-9a-f]{17})".r

  def from(s: String): Option[Ec2InstanceId] =
    Option.when(Pattern.matches(s))(s)

  extension (i: Ec2InstanceId)
    def value: String = i
    def instanceId: InstanceId = InstanceId(i)
end Ec2InstanceId
