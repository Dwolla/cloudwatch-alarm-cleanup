package com.dwolla.alarmcleanup.telemetry

import cats.Monad
import cats.syntax.all.*
import com.dwolla.alarmcleanup.cleanup.CleanupReport
import com.dwolla.alarmcleanup.model.*
import com.dwolla.alarmcleanup.trigger.Trigger
import org.typelevel.log4cats.StructuredLogger
import org.typelevel.otel4s.{Attribute, AttributeKey}
import org.typelevel.otel4s.trace.Span

/** Turns what a cleanup run did into counters, invocation span attributes, and log lines.
  */
object CleanupTelemetry:
  private val TriggerKey = AttributeKey.string("alarm_cleanup.trigger")
  private val InstanceIdKey = AttributeKey.string("alarm_cleanup.instance_id")
  private val RemovedKey = AttributeKey.long("alarm_cleanup.alarms.removed")
  private val FailedKey = AttributeKey.long("alarm_cleanup.alarms.failed")
  private val OrphanedKey = AttributeKey.long("alarm_cleanup.sweep.orphaned_instances")

  private def triggerName(trigger: Trigger): String = trigger match
    case Trigger.Termination(_) => "termination"
    case Trigger.Sweep          => "sweep"

  private def instanceAttribute(trigger: Trigger): List[Attribute[?]] = trigger match
    case Trigger.Termination(instanceId) => List(InstanceIdKey(instanceId.value))
    case Trigger.Sweep                   => Nil

  /** Names the trigger (and instance) on the span and in the log before the cleanup runs, so a run that fails before
    * it reports anything is still attributable.
    */
  def begin[F[_]: Monad](trigger: Trigger, span: Span[F])(using logger: StructuredLogger[F]): F[Unit] =
    val instanceContext = trigger match
      case Trigger.Termination(instanceId) => Map("instance_id" -> instanceId.value)
      case Trigger.Sweep                   => Map.empty[String, String]

    span.addAttributes(List[Attribute[?]](TriggerKey(triggerName(trigger))) ++ instanceAttribute(trigger)) *>
      logger.info(Map("trigger" -> triggerName(trigger)) ++ instanceContext)(LogMessages.CleanupStarted)
  end begin

  def record[F[_]: Monad](report: CleanupReport, instruments: Instruments[F], span: Span[F])
                         (using logger: StructuredLogger[F]): F[Unit] =
    val trigger = triggerName(report.trigger)
    val triggerAttribute = TriggerKey(trigger)
    val removed = report.removed.size.toLong
    val failed = report.failed.size.toLong
    val orphaned = report.orphanedInstances.size.toLong

    val orphanedMetrics = report.trigger match
      case Trigger.Sweep => instruments.orphanedInstances.add(orphaned, triggerAttribute)
      case _             => Monad[F].unit

    val removalLogs = report.removed.traverse_ : alarm =>
      logger.info(
        Map("alarm_name" -> alarm.name.value, "instance_id" -> alarm.instanceId.value, "trigger" -> trigger)
      )(LogMessages.AlarmRemoved)

    val sweepCompleted = report.trigger match
      case Trigger.Sweep if report.complete =>
        logger.info(Map("removed" -> removed.toString, "orphaned_instances" -> orphaned.toString))(
          LogMessages.SweepCompleted
        )
      case _ => Monad[F].unit

    span.addAttributes(
      List[Attribute[?]](RemovedKey(removed), FailedKey(failed), OrphanedKey(orphaned))
    ) *>
      instruments.removed.add(removed, triggerAttribute) *>
      instruments.failed.add(failed, triggerAttribute) *>
      orphanedMetrics *>
      removalLogs *>
      sweepCompleted
  end record
end CleanupTelemetry
