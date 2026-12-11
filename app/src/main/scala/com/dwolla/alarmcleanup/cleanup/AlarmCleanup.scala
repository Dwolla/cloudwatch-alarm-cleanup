package com.dwolla.alarmcleanup.cleanup

import cats.MonadThrow
import cats.data.NonEmptyList
import cats.effect.Clock
import cats.mtl.Handle
import cats.syntax.all.*
import com.dwolla.alarmcleanup.aws.{AlarmMissing, AlarmStore, InstanceDirectory}
import com.dwolla.alarmcleanup.model.*
import com.dwolla.alarmcleanup.selection.Selection
import com.dwolla.alarmcleanup.trigger.Trigger

import scala.concurrent.duration.FiniteDuration

trait AlarmCleanup[F[_]]:
  /** Removes the alarms the trigger calls for. A failure on one alarm or one delete batch is reported, not raised;
    * only a failure to list the alarms or look up the instances is raised, and then nothing has been removed.
    */
  def run(trigger: Trigger): F[CleanupReport]

object AlarmCleanup:
  private enum Resolution:
    case Resolved, Missing
    case Failed(error: Throwable)

  private final case class BatchOutcome
    (removed: List[InstanceAlarm], skipped: List[InstanceAlarm], failed: List[(InstanceAlarm, Throwable)])

  def apply[F[_]: {MonadThrow, Clock}]
    (alarms: AlarmStore[F], instances: InstanceDirectory[F], minAlarmAge: FiniteDuration): AlarmCleanup[F] =
    new AlarmCleanup[F]:
      override def run(trigger: Trigger): F[CleanupReport] =
        trigger match
          case Trigger.Termination(instanceId) =>
            alarms.instanceAlarms
              .map(Selection.forInstance(instanceId, _))
              .flatMap(remove(trigger, _, Set.empty))
          case Trigger.Sweep => sweep

      private def sweep: F[CleanupReport] =
        for
          now <- Clock[F].realTimeInstant
          all <- alarms.instanceAlarms
          candidates = Selection.sweepCandidates(all, now, minAlarmAge)
          observed <- NonEmptyList
            .fromList(candidates.keys.toList)
            .traverse(instances.states)
            .map(_.getOrElse(Map.empty))
          orphaned = Selection.gone(candidates.keySet, observed)
          report <- remove(
            Trigger.Sweep,
            candidates.view.filterKeys(orphaned).values.toList.flatMap(_.toList),
            orphaned
          )
        yield report

      /** Works through the alarms one delete-sized batch at a time: resolves each alarm in the batch, then deletes the
        * resolved ones, so each alarm's OK actions run before it disappears and each finished batch is progress that
        * survives a timeout.
        */
      private def remove
        (trigger: Trigger, doomed: List[InstanceAlarm], orphanedInstances: Set[Ec2InstanceId]): F[CleanupReport] =
        doomed
          .grouped(Selection.MaxDeleteBatch)
          .toList
          .traverse(removeBatch)
          .map: batches =>
            CleanupReport(
              trigger,
              removed = batches.flatMap(_.removed),
              skipped = batches.flatMap(_.skipped),
              failed = batches.flatMap(_.failed),
              orphanedInstances = orphanedInstances,
            )

      private def removeBatch(batch: List[InstanceAlarm]): F[BatchOutcome] =
        for
          resolutions <- batch.traverse(alarm => resolve(alarm).tupleLeft(alarm))
          resolved = resolutions.collect:
            case (alarm, Resolution.Resolved) => alarm
          deleteError <- delete(resolved)
        yield BatchOutcome(
          removed = if deleteError.isEmpty then resolved else Nil,
          skipped = resolutions.collect:
            case (alarm, Resolution.Missing) => alarm
          ,
          failed = resolutions.collect:
            case (alarm, Resolution.Failed(error)) => (alarm, error)
          ++
            deleteError.toList.flatMap(error => resolved.map(_ -> error)),
        )

      private def resolve(alarm: InstanceAlarm): F[Resolution] =
        Handle
          .allow[AlarmMissing]:
            alarms.resolve(alarm.name, alarm.instanceId).as(Resolution.Resolved)
          .rescue(_ => Resolution.Missing.pure[F])
          .handleError(Resolution.Failed(_))

      private def delete(resolved: List[InstanceAlarm]): F[Option[Throwable]] =
        NonEmptyList
          .fromList(resolved.map(_.name))
          .flatTraverse(alarms.delete(_).attempt.map(_.left.toOption))
end AlarmCleanup
