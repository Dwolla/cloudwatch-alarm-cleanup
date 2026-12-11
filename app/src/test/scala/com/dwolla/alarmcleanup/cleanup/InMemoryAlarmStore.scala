package com.dwolla.alarmcleanup.cleanup

import cats.data.NonEmptyList
import cats.effect.{IO, Ref}
import cats.mtl.Raise
import cats.mtl.syntax.raise.*
import cats.syntax.all.*
import com.dwolla.alarmcleanup.aws.{AlarmMissing, AlarmStore}
import com.dwolla.alarmcleanup.model.*

enum StoreCall:
  case Resolve(alarm: AlarmName)
  case Delete(alarms: NonEmptyList[AlarmName])

/** An alarm store that holds its alarms in memory and logs every resolve and delete call in order.
  *
  * @param missing
  *   alarms whose resolve raises `AlarmMissing`
  * @param resolveFailures
  *   alarms whose resolve fails with the given error
  * @param deleteFailures
  *   alarms that make any delete batch containing them fail with the given error
  */
final class InMemoryAlarmStore private (
    alarms: List[InstanceAlarm],
    missing: Set[AlarmName],
    resolveFailures: Map[AlarmName, Throwable],
    deleteFailures: Map[AlarmName, Throwable],
    callLog: Ref[IO, List[StoreCall]],
) extends AlarmStore[IO]:
  override def instanceAlarms: IO[List[InstanceAlarm]] = alarms.pure[IO]

  override def resolve(alarm: AlarmName, instance: InstanceId)(using Raise[IO, AlarmMissing]): IO[Unit] =
    callLog.update(_ :+ StoreCall.Resolve(alarm)) *>
      (if missing.contains(alarm) then AlarmMissing(alarm).raise[IO, Unit]
       else resolveFailures.get(alarm).traverse_(_.raiseError[IO, Unit]))

  override def delete(batch: NonEmptyList[AlarmName]): IO[Unit] =
    callLog.update(_ :+ StoreCall.Delete(batch)) *>
      batch.toList.collectFirstSome(deleteFailures.get).traverse_(_.raiseError[IO, Unit])

  def calls: IO[List[StoreCall]] = callLog.get

  def deletedBatches: IO[List[NonEmptyList[AlarmName]]] =
    calls.map(_.collect:
      case StoreCall.Delete(batch) => batch)
end InMemoryAlarmStore

object InMemoryAlarmStore:
  def apply(
             alarms: List[InstanceAlarm],
             missing: Set[AlarmName] = Set.empty,
             resolveFailures: Map[AlarmName, Throwable] = Map.empty,
             deleteFailures: Map[AlarmName, Throwable] = Map.empty,
  ): IO[InMemoryAlarmStore] =
    Ref.of[IO, List[StoreCall]](Nil).map(new InMemoryAlarmStore(alarms, missing, resolveFailures, deleteFailures, _))
end InMemoryAlarmStore
