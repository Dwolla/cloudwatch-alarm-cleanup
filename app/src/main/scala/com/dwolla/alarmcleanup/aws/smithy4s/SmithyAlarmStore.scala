package com.dwolla.alarmcleanup.aws.smithy4s

import cats.MonadThrow
import cats.data.NonEmptyList
import cats.mtl.Raise
import cats.mtl.syntax.raise.*
import cats.syntax.all.*
import com.amazonaws.cloudwatch as aws
import com.amazonaws.cloudwatch.CloudWatch
import com.dwolla.alarmcleanup.aws.{AlarmMissing, AlarmStore}
import com.dwolla.alarmcleanup.model.*

object SmithyAlarmStore:
  private val AlarmsPerPage = 100
  private val InstanceIdDimension = "InstanceId"

  def apply[F[_]: MonadThrow](cloudWatch: CloudWatch[F]): AlarmStore[F] =
    new AlarmStore[F]:
      override def instanceAlarms: F[List[InstanceAlarm]] =
        (List.empty[InstanceAlarm], none[aws.NextToken]).tailRecM: (found, token) =>
          cloudWatch
            .describeAlarms(
              alarmTypes = List(aws.AlarmType.MetricAlarm).some,
              maxRecords = aws.MaxRecords(AlarmsPerPage).some,
              nextToken = token
            )
            .map: page =>
              val all = found ++ page.metricAlarms.getOrElse(Nil).flatMap(instanceAlarm)
              page.nextToken.fold(all.asRight)(next => (all, next.some).asLeft)

      override def resolve(alarm: AlarmName, instance: InstanceId)(using Raise[F, AlarmMissing]): F[Unit] =
        cloudWatch
          .setAlarmState(
            aws.AlarmName(alarm.value),
            aws.StateValue.OK,
            aws.StateReason(s"Instance ${instance.value} no longer exists; this alarm is being deleted")
          )
          .recoverWith:
            case _: aws.ResourceNotFound => AlarmMissing(alarm).raise[F, Unit]

      override def delete(batch: NonEmptyList[AlarmName]): F[Unit] =
        cloudWatch.deleteAlarms(batch.toList.map(name => aws.AlarmName(name.value)))

  private def instanceAlarm(alarm: aws.MetricAlarm): Option[InstanceAlarm] =
    (
      alarm.alarmName,
      alarm.namespace,
      alarm.dimensions.getOrElse(Nil).find(_.name.value == InstanceIdDimension),
      alarm.alarmConfigurationUpdatedTimestamp
    ).mapN: (name, namespace, dimension, updatedAt) =>
      InstanceAlarm(
        AlarmName(name.value),
        AlarmNamespace(namespace.value),
        InstanceId(dimension.value.value),
        updatedAt.toInstant
      )
end SmithyAlarmStore
