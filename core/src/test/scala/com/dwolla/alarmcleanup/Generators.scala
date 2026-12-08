package com.dwolla.alarmcleanup

import com.dwolla.alarmcleanup.model.*
import org.scalacheck.{Arbitrary, Gen}

import java.time.Instant

object Generators:
  private val hexDigit: Gen[Char] = Gen.oneOf("0123456789abcdef")

  val ec2InstanceId: Gen[Ec2InstanceId] =
    for
      length <- Gen.oneOf(8, 17)
      digits <- Gen.stringOfN(length, hexDigit)
    yield Ec2InstanceId.from(s"i-$digits").getOrElse(throw new AssertionError(s"generated invalid id i-$digits"))

  val nonEc2InstanceId: Gen[InstanceId] =
    Gen
      .oneOf(
        Gen.uuid.map(_.toString),
        Gen.stringOfN(12, Gen.alphaNumChar),
      )
      .map(InstanceId(_))

  val instanceId: Gen[InstanceId] =
    Gen.frequency(4 -> ec2InstanceId.map(_.instanceId), 1 -> nonEc2InstanceId)

  val alarmNamespace: Gen[AlarmNamespace] =
    Gen.oneOf("AWS/EC2", "AWS/Connect", "System/Linux", "CWAgent", "Custom/App").map(AlarmNamespace(_))

  val alarmName: Gen[AlarmName] = Gen.stringOfN(12, Gen.alphaNumChar).map(AlarmName(_))

  val instant: Gen[Instant] = Gen.choose(1_700_000_000L, 1_800_000_000L).map(Instant.ofEpochSecond)

  def instanceAlarm(instanceIds: Gen[InstanceId] = instanceId): Gen[InstanceAlarm] =
    for
      name <- alarmName
      namespace <- alarmNamespace
      id <- instanceIds
      updatedAt <- instant
    yield InstanceAlarm(name, namespace, id, updatedAt)

  given Arbitrary[Ec2InstanceId] = Arbitrary(ec2InstanceId)
  given Arbitrary[InstanceId] = Arbitrary(instanceId)
  given Arbitrary[AlarmNamespace] = Arbitrary(alarmNamespace)
  given Arbitrary[AlarmName] = Arbitrary(alarmName)
  given Arbitrary[InstanceAlarm] = Arbitrary(instanceAlarm())
end Generators
