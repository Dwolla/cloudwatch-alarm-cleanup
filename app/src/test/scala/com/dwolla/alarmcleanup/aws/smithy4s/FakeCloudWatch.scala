package com.dwolla.alarmcleanup.aws.smithy4s

import cats.effect.{IO, Ref}
import com.amazonaws.cloudwatch.*

/** A CloudWatch that answers each DescribeAlarms request through `describe`, answers SetAlarmState with `setState`, and
  * records every request it receives.
  */
final class FakeCloudWatch(
                            describe: DescribeAlarmsInput => DescribeAlarmsOutput,
                            setState: SetAlarmStateInput => IO[Unit],
                            describeRequests: Ref[IO, List[DescribeAlarmsInput]],
                            setStateRequests: Ref[IO, List[SetAlarmStateInput]],
                            deleteRequests: Ref[IO, List[DeleteAlarmsInput]]
) extends CloudWatch[IO]:
  override def describeAlarms(
                               alarmNames: Option[List[AlarmName]],
                               alarmNamePrefix: Option[AlarmNamePrefix],
                               alarmTypes: Option[List[AlarmType]],
                               childrenOfAlarmName: Option[AlarmName],
                               parentsOfAlarmName: Option[AlarmName],
                               stateValue: Option[StateValue],
                               actionPrefix: Option[ActionPrefix],
                               maxRecords: Option[MaxRecords],
                               nextToken: Option[NextToken]
  ): IO[DescribeAlarmsOutput] =
    val request = DescribeAlarmsInput(
      alarmNames,
      alarmNamePrefix,
      alarmTypes,
      childrenOfAlarmName,
      parentsOfAlarmName,
      stateValue,
      actionPrefix,
      maxRecords,
      nextToken
    )
    describeRequests.update(_ :+ request).as(describe(request))
  end describeAlarms

  override def setAlarmState(
                              alarmName: AlarmName,
                              stateValue: StateValue,
                              stateReason: StateReason,
                              stateReasonData: Option[StateReasonData]
  ): IO[Unit] =
    val request = SetAlarmStateInput(alarmName, stateValue, stateReason, stateReasonData)
    setStateRequests.update(_ :+ request) *> setState(request)

  override def deleteAlarms(alarmNames: List[AlarmName]): IO[Unit] =
    deleteRequests.update(_ :+ DeleteAlarmsInput(alarmNames))

  def describeAlarmsRequests: IO[List[DescribeAlarmsInput]] = describeRequests.get
  def setAlarmStateRequests: IO[List[SetAlarmStateInput]] = setStateRequests.get
  def deleteAlarmsRequests: IO[List[DeleteAlarmsInput]] = deleteRequests.get
end FakeCloudWatch

object FakeCloudWatch:
  def apply(
             describe: DescribeAlarmsInput => DescribeAlarmsOutput = _ => DescribeAlarmsOutput(),
             setState: SetAlarmStateInput => IO[Unit] = _ => IO.unit
  ): IO[FakeCloudWatch] =
    for
      describeRequests <- Ref.of[IO, List[DescribeAlarmsInput]](Nil)
      setStateRequests <- Ref.of[IO, List[SetAlarmStateInput]](Nil)
      deleteRequests <- Ref.of[IO, List[DeleteAlarmsInput]](Nil)
    yield new FakeCloudWatch(describe, setState, describeRequests, setStateRequests, deleteRequests)
end FakeCloudWatch
