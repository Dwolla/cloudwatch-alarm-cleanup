package com.dwolla.alarmcleanup.aws.smithy4s

import cats.data.NonEmptyList
import cats.effect.IO
import cats.mtl.Handle
import cats.syntax.all.*
import com.amazonaws.cloudwatch as aws
import com.dwolla.alarmcleanup.aws.AlarmMissing
import com.dwolla.alarmcleanup.model.*
import munit.CatsEffectSuite
import smithy4s.Timestamp

class SmithyAlarmStoreSuite extends CatsEffectSuite:
  private def metricAlarm(
                           name: String,
                           namespace: String,
                           dimensions: List[(String, String)],
                           updatedAtEpochSecond: Long = 1_700_000_000L
  ): aws.MetricAlarm =
    aws.MetricAlarm(
      alarmName = aws.AlarmName(name).some,
      namespace = aws.Namespace(namespace).some,
      dimensions = dimensions.map((n, v) => aws.Dimension(aws.DimensionName(n), aws.DimensionValue(v))).some,
      alarmConfigurationUpdatedTimestamp = Timestamp.fromEpochSecond(updatedAtEpochSecond).some
    )

  private def page(alarms: List[aws.MetricAlarm], next: Option[String]): aws.DescribeAlarmsOutput =
    aws.DescribeAlarmsOutput(metricAlarms = alarms.some, nextToken = next.map(aws.NextToken(_)))

  test("instanceAlarms asks for MetricAlarm only, 100 per page, and follows nextToken to the end"):
    val pages = Map(
      none[aws.NextToken] -> page(List(metricAlarm("a1", "AWS/EC2", List("InstanceId" -> "i-1"))), "t1".some),
      aws.NextToken("t1").some -> page(List(metricAlarm("a2", "AWS/EC2", List("InstanceId" -> "i-2"))), "t2".some),
      aws.NextToken("t2").some -> page(List(metricAlarm("a3", "AWS/EC2", List("InstanceId" -> "i-3"))), none)
    )
    for
      cloudWatch <- FakeCloudWatch(describe = request => pages(request.nextToken))
      alarms <- SmithyAlarmStore(cloudWatch).instanceAlarms
      requests <- cloudWatch.describeAlarmsRequests
    yield
      assertEquals(alarms.map(_.name.value), List("a1", "a2", "a3"))
      assertEquals(requests.map(_.nextToken.map(_.value)), List(none, "t1".some, "t2".some))
      requests.foreach: request =>
        assertEquals(request.alarmTypes, List(aws.AlarmType.MetricAlarm).some)
        assertEquals(request.maxRecords.map(_.value), 100.some)

  test(
    "instanceAlarms keeps alarms with an InstanceId dimension and maps name, namespace, value, and AlarmConfigurationUpdatedTimestamp"
  ):
    val alarms = List(
      metricAlarm("keep", "CWAgent", List("AutoScalingGroupName" -> "asg", "InstanceId" -> "i-0123"), 1_700_000_123L),
      metricAlarm("no-dimensions", "AWS/EC2", Nil),
      metricAlarm("asg-only", "AWS/EC2", List("AutoScalingGroupName" -> "asg"))
    )
    for
      cloudWatch <- FakeCloudWatch(describe = _ => page(alarms, none))
      found <- SmithyAlarmStore(cloudWatch).instanceAlarms
    yield assertEquals(
      found,
      List(
        InstanceAlarm(
          AlarmName("keep"),
          AlarmNamespace("CWAgent"),
          InstanceId("i-0123"),
          java.time.Instant.ofEpochSecond(1_700_000_123L)
        )
      )
    )

  test("resolve sets state OK with the reason \"Instance <id> no longer exists; this alarm is being deleted\""):
    for
      cloudWatch <- FakeCloudWatch()
      _ <- Handle
        .allow[AlarmMissing]:
          SmithyAlarmStore(cloudWatch).resolve(AlarmName("a1"), InstanceId("i-0123"))
        .rescue(missing => IO.raiseError(new AssertionError(s"unexpected $missing")))
      requests <- cloudWatch.setAlarmStateRequests
    yield assertEquals(
      requests,
      List(
        aws.SetAlarmStateInput(
          aws.AlarmName("a1"),
          aws.StateValue.OK,
          aws.StateReason("Instance i-0123 no longer exists; this alarm is being deleted")
        )
      )
    )

  test("SetAlarmState ResourceNotFound raises AlarmMissing"):
    for
      cloudWatch <- FakeCloudWatch(setState = _ => IO.raiseError(aws.ResourceNotFound()))
      rescued <- Handle
        .allow[AlarmMissing]:
          SmithyAlarmStore(cloudWatch).resolve(AlarmName("gone"), InstanceId("i-0123")).as("resolved")
        .rescue(missing => IO.pure(missing.alarm.value))
    yield assertEquals(rescued, "gone")

  test("resolve lets every other SetAlarmState failure propagate"):
    val boom = new RuntimeException("boom")
    FakeCloudWatch(setState = _ => IO.raiseError(boom)).flatMap: cloudWatch =>
      Handle
        .allow[AlarmMissing]:
          SmithyAlarmStore(cloudWatch).resolve(AlarmName("a1"), InstanceId("i-0123"))
        .rescue(missing => IO.raiseError(new AssertionError(s"unexpected $missing")))
        .attempt
        .map(result => assertEquals(result, Left(boom)))

  test("delete sends the batch's names in order"):
    for
      cloudWatch <- FakeCloudWatch()
      _ <- SmithyAlarmStore(cloudWatch).delete(NonEmptyList.of("b", "a", "c").map(AlarmName(_)))
      requests <- cloudWatch.deleteAlarmsRequests
    yield assertEquals(requests, List(aws.DeleteAlarmsInput(List("b", "a", "c").map(aws.AlarmName(_)))))
end SmithyAlarmStoreSuite
