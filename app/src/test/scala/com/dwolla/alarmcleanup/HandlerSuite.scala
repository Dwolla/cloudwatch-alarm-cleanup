package com.dwolla.alarmcleanup

import cats.effect.IO
import com.dwolla.alarmcleanup.cleanup.*
import com.dwolla.alarmcleanup.model.*
import com.dwolla.alarmcleanup.telemetry.{Instruments, LogMessages}
import com.dwolla.alarmcleanup.trigger.UnrecognizedEvent
import io.circe.Json
import io.circe.literal.*
import munit.CatsEffectSuite
import org.typelevel.log4cats.StructuredLogger
import org.typelevel.log4cats.testing.StructuredTestingLogger
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.sdk.testkit.trace.TracesTestkit
import org.typelevel.otel4s.trace.Tracer

import java.time.Instant
import scala.concurrent.duration.*

class HandlerSuite extends CatsEffectSuite:
  private val terminated = ec2("i-0000000a")
  private val survivor = ec2("i-0000000b")

  private def ec2(s: String): Ec2InstanceId = Ec2InstanceId.from(s).getOrElse(fail(s"bad id $s"))

  private def alarm(name: String, instance: Ec2InstanceId): InstanceAlarm =
    InstanceAlarm(AlarmName(name), AlarmNamespace("System/Linux"), instance.instanceId, Instant.EPOCH)

  private val terminationEvent: Json =
    json"""{"source": "aws.autoscaling", "detail-type": "EC2 Instance Terminate Successful",
            "detail": {"EC2InstanceId": "i-0000000a"}}"""
  private val scheduledEvent: Json = json"""{"source": "aws.events", "detail-type": "Scheduled Event"}"""

  private final class Harness(val store: InMemoryAlarmStore, val logger: StructuredTestingLogger[IO]):
    def handle(event: Json, directory: InMemoryInstanceDirectory): IO[Unit] =
      given StructuredLogger[IO] = logger
      given MeterProvider[IO] = MeterProvider.noop[IO]
      for
        instruments <- Instruments.create[IO]
        span <- Tracer.noop[IO].currentSpanOrNoop
        _ <- Handler.handle[IO](event, AlarmCleanup(store, directory, 1.hour), instruments, span)
      yield ()

  private def harness
    (alarms: List[InstanceAlarm], resolveFailures: Map[AlarmName, Throwable] = Map.empty): IO[Harness] =
    InMemoryAlarmStore(alarms, resolveFailures = resolveFailures).map(Harness(_, StructuredTestingLogger.impl[IO]()))

  private def deletedNames(h: Harness): IO[List[String]] =
    h.store.deletedBatches.map(_.flatMap(_.toList.map(_.value)))

  test("a termination event removes that instance's alarms"):
    for
      h <- harness(List(alarm("a1", terminated), alarm("a2", terminated), alarm("b1", survivor)))
      directory <- InMemoryInstanceDirectory()
      _ <- h.handle(terminationEvent, directory)
      deleted <- deletedNames(h)
    yield assertEquals(deleted, List("a1", "a2"))

  test("a scheduled event sweeps"):
    val old = alarm("a1", terminated)
    for
      h <- harness(List(old, alarm("b1", survivor)))
      directory <- InMemoryInstanceDirectory(Map(survivor -> InstanceStateName("running")))
      _ <- h.handle(scheduledEvent, directory)
      deleted <- deletedNames(h)
      logged <- h.logger.logged
    yield
      assertEquals(deleted, List("a1"))
      assertEquals(logged.count(_.message == LogMessages.SweepCompleted), 1)

  test("an unrecognized event fails naming its source and detail-type and touches nothing"):
    for
      h <- harness(List(alarm("a1", terminated)))
      directory <- InMemoryInstanceDirectory()
      result <- h.handle(json"""{"source": "aws.ec2", "detail-type": "Something Else"}""", directory).attempt
      calls <- h.store.calls
      asked <- directory.asked
      logged <- h.logger.logged
    yield
      result match
        case Left(error: UnrecognizedEvent) =>
          assert(error.getMessage.contains("aws.ec2"), error.getMessage)
          assert(error.getMessage.contains("Something Else"), error.getMessage)
        case other => fail(s"expected UnrecognizedEvent, got $other")
      assertEquals(calls, Nil)
      assertEquals(asked, Nil)
      assert(logged.exists(_.message.contains("unrecognized event")), logged.toString)

  test("a partial failure removes what it can, records it, then fails the invocation"):
    val failing = alarm("a2", terminated)
    for
      h <- harness(
        List(alarm("a1", terminated), failing, alarm("b1", survivor)),
        resolveFailures = Map(failing.name -> new RuntimeException("resolve refused"))
      )
      directory <- InMemoryInstanceDirectory()
      result <- h.handle(terminationEvent, directory).attempt
      deleted <- deletedNames(h)
      logged <- h.logger.logged
    yield
      result match
        case Left(incomplete: CleanupIncomplete) => assert(incomplete.getMessage.contains("resolve refused"))
        case other                               => fail(s"expected CleanupIncomplete, got $other")
      assertEquals(deleted, List("a1"))
      assertEquals(
        logged.filter(_.message == LogMessages.AlarmRemoved).map(_.ctx.get("alarm_name")),
        Vector(Some("a1"))
      )
    end for

  test("a failed lookup still leaves the trigger on the span and a start line in the log"):
    given logger: StructuredTestingLogger[IO] = StructuredTestingLogger.impl[IO]()
    given MeterProvider[IO] = MeterProvider.noop[IO]
    TracesTestkit
      .inMemory[IO]()
      .use: traces =>
        for
          store <- InMemoryAlarmStore(List(alarm("a1", terminated)))
          directory <- InMemoryInstanceDirectory.failing(new RuntimeException("lookup refused"))
          instruments <- Instruments.create[IO]
          tracer <- traces.tracerProvider.get("test")
          result <- tracer
            .span("invocation")
            .use(Handler.handle[IO](scheduledEvent, AlarmCleanup(store, directory, 1.hour), instruments, _))
            .attempt
          spans <- traces.finishedSpans
          logged <- logger.logged
        yield
          assert(result.isLeft, s"expected the lookup failure, got $result")
          assertEquals(
            spans.head.attributes.elements.toList.map(a => a.key.name -> a.value.toString).toMap,
            Map("alarm_cleanup.trigger" -> "sweep")
          )
          assertEquals(
            logged.filter(_.message == LogMessages.CleanupStarted).map(_.ctx),
            Vector(Map("trigger" -> "sweep"))
          )
end HandlerSuite
