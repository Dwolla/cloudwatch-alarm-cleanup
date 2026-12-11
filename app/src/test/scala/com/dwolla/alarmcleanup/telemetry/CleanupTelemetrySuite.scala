package com.dwolla.alarmcleanup.telemetry

import cats.effect.IO
import cats.syntax.all.*
import com.dwolla.alarmcleanup.cleanup.CleanupReport
import com.dwolla.alarmcleanup.model.*
import com.dwolla.alarmcleanup.trigger.Trigger
import munit.CatsEffectSuite
import org.typelevel.log4cats.StructuredLogger
import org.typelevel.log4cats.testing.StructuredTestingLogger
import org.typelevel.otel4s.Attributes
import org.typelevel.otel4s.sdk.metrics.data.{MetricData, PointData}
import org.typelevel.otel4s.sdk.testkit.metrics.MetricsTestkit
import org.typelevel.otel4s.sdk.testkit.trace.TracesTestkit
import org.typelevel.otel4s.sdk.trace.data.SpanData

import java.time.Instant

class CleanupTelemetrySuite extends CatsEffectSuite:
  private val instanceId = Ec2InstanceId.from("i-0000000a").getOrElse(fail("bad id"))

  private def alarm(name: String): InstanceAlarm =
    InstanceAlarm(AlarmName(name), AlarmNamespace("System/Linux"), instanceId.instanceId, Instant.EPOCH)

  private val termination = Trigger.Termination(instanceId.instanceId)

  private final case class Probes
    (traces: TracesTestkit[IO], metrics: MetricsTestkit[IO], logger: StructuredTestingLogger[IO])

  private val probes =
    ResourceFunFixture:
      (TracesTestkit.inMemory[IO](), MetricsTestkit.inMemory[IO]())
        .mapN((traces, metrics) => Probes(traces, metrics, StructuredTestingLogger.impl[IO]()))

  private def attributeMap(attributes: Attributes): Map[String, String] =
    attributes.toList.map(attribute => attribute.key.name -> attribute.value.toString).toMap

  /** Records the report inside an invocation span, then returns what the span and the metrics captured.
    */
  private def record(probes: Probes, report: CleanupReport): IO[(SpanData, List[MetricData])] =
    given StructuredLogger[IO] = probes.logger
    for
      instruments <- Instruments.create[IO](using cats.Monad[IO], probes.metrics.meterProvider)
      tracer <- probes.traces.tracerProvider.get("test")
      _ <- tracer.span("invocation").use(CleanupTelemetry.record(report, instruments, _))
      spans <- probes.traces.finishedSpans
      metrics <- probes.metrics.collectMetrics
    yield (spans.head, metrics)

  private def begun(probes: Probes, trigger: Trigger): IO[SpanData] =
    given StructuredLogger[IO] = probes.logger
    for
      tracer <- probes.traces.tracerProvider.get("test")
      _ <- tracer.span("invocation").use(CleanupTelemetry.begin(trigger, _))
      spans <- probes.traces.finishedSpans
    yield spans.head

  /** Each data point's attributes with its value.
    */
  private def counts(metrics: List[MetricData], name: String): List[(Map[String, String], Long)] =
    metrics
      .filter(_.name == name)
      .flatMap(_.data.points.toVector.toList)
      .map:
        case point: PointData.LongNumber => attributeMap(point.attributes) -> point.value
        case other                       => fail(s"expected a long point, got $other")

  probes.test("a termination report records removed and failed counts with trigger termination"): p =>
    val report = CleanupReport(
      termination,
      removed = List(alarm("a1"), alarm("a2")),
      skipped = Nil,
      failed = List(alarm("a3") -> new RuntimeException("boom")),
      orphanedInstances = Set.empty
    )
    record(p, report).map: (span, metrics) =>
      val trigger = Map("alarm_cleanup.trigger" -> "termination")
      assertEquals(counts(metrics, "alarm_cleanup.alarms.removed"), List(trigger -> 2L))
      assertEquals(counts(metrics, "alarm_cleanup.alarms.failed"), List(trigger -> 1L))
      val attributes = attributeMap(span.attributes.elements)
      assertEquals(attributes.get("alarm_cleanup.alarms.removed"), Some("2"))
      assertEquals(attributes.get("alarm_cleanup.alarms.failed"), Some("1"))

  probes.test("a sweep report records orphaned instances"): p =>
    val other = Ec2InstanceId.from("i-0000000b").getOrElse(fail("bad id"))
    val report = CleanupReport(
      Trigger.Sweep,
      removed = List(alarm("a1")),
      skipped = Nil,
      failed = Nil,
      orphanedInstances = Set(instanceId, other)
    )
    record(p, report).map: (span, metrics) =>
      assertEquals(
        counts(metrics, "alarm_cleanup.sweep.orphaned_instances"),
        List(Map("alarm_cleanup.trigger" -> "sweep") -> 2L)
      )
      val attributes = attributeMap(span.attributes.elements)
      assertEquals(attributes.get("alarm_cleanup.sweep.orphaned_instances"), Some("2"))

  probes.test("beginning a termination puts its trigger and instance on the span and logs them"): p =>
    begun(p, termination).flatMap: span =>
      val attributes = attributeMap(span.attributes.elements)
      assertEquals(attributes.get("alarm_cleanup.trigger"), Some("termination"))
      assertEquals(attributes.get("alarm_cleanup.instance_id"), Some("i-0000000a"))
      p.logger.logged.map: logged =>
        assertEquals(
          logged.filter(_.message == LogMessages.CleanupStarted).map(_.ctx),
          Vector(Map("trigger" -> "termination", "instance_id" -> "i-0000000a"))
        )

  probes.test("beginning a sweep puts its trigger on the span and logs it, with no instance"): p =>
    begun(p, Trigger.Sweep).flatMap: span =>
      val attributes = attributeMap(span.attributes.elements)
      assertEquals(attributes.get("alarm_cleanup.trigger"), Some("sweep"))
      assertEquals(attributes.get("alarm_cleanup.instance_id"), None)
      p.logger.logged.map: logged =>
        assertEquals(
          logged.filter(_.message == LogMessages.CleanupStarted).map(_.ctx),
          Vector(Map("trigger" -> "sweep"))
        )

  probes.test("each removed alarm is logged with its name, instance, and trigger"): p =>
    val report = CleanupReport(termination, List(alarm("a1")), Nil, Nil, Set.empty)
    record(p, report) *> p.logger.logged.map: logged =>
      assertEquals(
        logged.filter(_.message == LogMessages.AlarmRemoved).map(_.ctx),
        Vector(Map("alarm_name" -> "a1", "instance_id" -> "i-0000000a", "trigger" -> "termination"))
      )

  probes.test("a complete sweep logs \"sweep completed\" exactly once"): p =>
    val report = CleanupReport(Trigger.Sweep, List(alarm("a1"), alarm("a2")), Nil, Nil, Set(instanceId))
    record(p, report) *> p.logger.logged.map: logged =>
      assertEquals(logged.count(_.message == "sweep completed"), 1)

  probes.test("an incomplete sweep does not log \"sweep completed\""): p =>
    val report =
      CleanupReport(Trigger.Sweep, Nil, Nil, List(alarm("a1") -> new RuntimeException("boom")), Set(instanceId))
    record(p, report) *> p.logger.logged.map: logged =>
      assertEquals(logged.count(_.message == "sweep completed"), 0)

  probes.test("a complete termination does not log \"sweep completed\""): p =>
    record(p, CleanupReport(termination, List(alarm("a1")), Nil, Nil, Set.empty)) *> p.logger.logged.map: logged =>
      assertEquals(logged.count(_.message == "sweep completed"), 0)
end CleanupTelemetrySuite
