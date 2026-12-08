package com.dwolla.alarmcleanup.selection

import cats.data.NonEmptyList
import cats.syntax.all.*
import com.dwolla.alarmcleanup.model.*

import java.time.Instant
import scala.concurrent.duration.FiniteDuration

object Selection:
  /** CloudWatch accepts at most this many alarm names in one DeleteAlarms call.
    */
  val MaxDeleteBatch: Int = 100

  /** Every alarm on the instance, whatever its namespace: an instance known to be gone loses all of its alarms.
    */
  def forInstance(id: InstanceId, alarms: List[InstanceAlarm]): List[InstanceAlarm] =
    alarms.filter(_.instanceId == id)

  /** The alarms the sweep may delete once their instance is confirmed gone, grouped by EC2 instance. AWS service
    * alarms, alarms on non-EC2 IDs, and alarms configured within `minAge` are left alone.
    */
  def sweepCandidates(
                       alarms: List[InstanceAlarm],
                       now: Instant,
                       minAge: FiniteDuration,
  ): Map[Ec2InstanceId, NonEmptyList[InstanceAlarm]] =
    val oldestAllowedUpdate = now.minusMillis(minAge.toMillis)
    alarms
      .filterNot(_.namespace.isAwsService)
      .filterNot(_.configurationUpdatedAt.isAfter(oldestAllowedUpdate))
      .mapFilter(alarm => alarm.instanceId.ec2.tupleRight(alarm))
      .groupBy((id, _) => id)
      .view
      .mapValues(_.map((_, alarm) => alarm))
      .flatMap((id, group) => NonEmptyList.fromList(group).tupleLeft(id))
      .toMap

  /** The asked instances that EC2 did not report, or reported terminated.
    */
  def gone(asked: Set[Ec2InstanceId], observed: Map[Ec2InstanceId, InstanceStateName]): Set[Ec2InstanceId] =
    asked.filter(id => observed.get(id).forall(_.isTerminated))

  def deleteBatches(names: List[AlarmName]): List[NonEmptyList[AlarmName]] =
    names.grouped(MaxDeleteBatch).toList.flatMap(NonEmptyList.fromList)
end Selection
