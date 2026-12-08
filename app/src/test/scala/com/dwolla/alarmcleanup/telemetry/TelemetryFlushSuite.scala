package com.dwolla.alarmcleanup.telemetry

import cats.effect.{IO, Ref}
import cats.effect.std.Random
import cats.syntax.all.*
import com.dwolla.otel4s.oteljava.OtelJavaAtDwolla
import com.dwolla.tracing.DwollaEnvironment
import io.opentelemetry.api.OpenTelemetry
import munit.CatsEffectSuite
import org.typelevel.log4cats.Logger
import org.typelevel.log4cats.testing.TestingLogger
import org.typelevel.otel4s.oteljava.context.IOLocalContextStorage

class TelemetryFlushSuite extends CatsEffectSuite:
  private final class CountingFlush(tracer: Ref[IO, Int], meter: Ref[IO, Int]):
    val flush: TelemetryFlush[IO] = TelemetryFlush(tracer.update(_ + 1), meter.update(_ + 1))
    val counts: IO[(Int, Int)] = (tracer.get, meter.get).tupled

  private val counting = (Ref.of[IO, Int](0), Ref.of[IO, Int](0)).mapN(new CountingFlush(_, _))
  private given Logger[IO] = TestingLogger.impl[IO]()

  test("the providers are flushed even when the run raises"):
    for
      fake <- counting
      result <- fake.flush.after(new RuntimeException("cleanup blew up").raiseError[IO, Unit]).attempt
      counts <- fake.counts
    yield
      assert(result.isLeft)
      assertEquals(counts, (1, 1))

  test("the providers are flushed once after a successful run, and the run's value is kept"):
    for
      fake <- counting
      value <- fake.flush.after(42.pure[IO])
      counts <- fake.counts
    yield
      assertEquals(value, 42)
      assertEquals(counts, (1, 1))

  test("the providers are flushed after the run has finished, not before"):
    for
      order <- Ref.of[IO, List[String]](Nil)
      flush = TelemetryFlush[IO](order.update(_ :+ "tracer"), order.update(_ :+ "meter"))
      _ <- flush.after(order.update(_ :+ "run"))
      seen <- order.get
    yield assertEquals(seen, List("run", "tracer", "meter"))

  test("a failing tracer flush neither skips the meter flush nor fails the invocation"):
    for
      meter <- Ref.of[IO, Int](0)
      flush = TelemetryFlush[IO](
        new RuntimeException("collector unreachable").raiseError[IO, Unit],
        meter.update(_ + 1)
      )
      value <- flush.after("ran".pure[IO])
      flushed <- meter.get
    yield
      assertEquals(value, "ran")
      assertEquals(flushed, 1)

  test("a failing flush is logged"):
    val logger = TestingLogger.impl[IO]()
    for
      _ <- TelemetryFlush[IO](new RuntimeException("collector unreachable").raiseError[IO, Unit], IO.unit)
        .after(IO.unit)(using logger)
      logged <- logger.logged
    yield assert(logged.exists(_.message.contains("tracer")), logged.toString)

  /** The Dwolla otel4s builder hands the startup hook the SDK it started, with exporters switched off by the standard
    * OTel environment variables (set for the forked test JVM in build.sbt).
    */
  private def startedSdk: IO[OpenTelemetry] =
    Random
      .scalaUtilRandomSeedLong[IO](20261118L)
      .flatMap: random =>
        given Random[IO] = random
        given org.typelevel.otel4s.oteljava.context.LocalContextProvider[IO] = IOLocalContextStorage.localProvider[IO]
        Ref
          .of[IO, Option[OpenTelemetry]](None)
          .flatMap: started =>
            OtelJavaAtDwolla[IO]("telemetry-flush-suite", "test", DwollaEnvironment.Local).withTracing.withMetrics
              .withStartupHook(otel => started.set(otel.some).toResource)
              .build
              .use_ *> started.get.flatMap(_.liftTo[IO](new IllegalStateException("the startup hook did not run")))

  test("the SDK that the Dwolla builder starts can be flushed through TelemetryFlush"):
    startedSdk.flatMap: otel =>
      TelemetryFlush.fromOpenTelemetry[IO](otel).flatMap(_.run)
end TelemetryFlushSuite
