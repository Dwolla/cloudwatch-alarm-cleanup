package com.dwolla.alarmcleanup

import cats.{Functor, MonadThrow}
import cats.effect.*
import cats.effect.std.{Env, Random}
import cats.syntax.all.*
import com.amazonaws.cloudwatch.CloudWatch
import com.amazonaws.ec2.EC2
import com.dwolla.alarmcleanup.aws.smithy4s.{SmithyAlarmStore, SmithyInstanceDirectory}
import com.dwolla.alarmcleanup.aws.{RetryPolicy, ThrottleRetry}
import com.dwolla.alarmcleanup.cleanup.{AlarmCleanup, CleanupIncomplete}
import com.dwolla.alarmcleanup.config.HandlerSettings
import com.dwolla.alarmcleanup.telemetry.{CleanupTelemetry, Instruments, TelemetryFlush}
import com.dwolla.alarmcleanup.trigger.Trigger
import com.dwolla.metrics.smithy.RpcRole
import com.dwolla.metrics.smithy.syntax.*
import com.dwolla.otel4s.oteljava.OtelJavaAtDwolla
import com.dwolla.tracing.DwollaEnvironment
import com.dwolla.tracing.smithy.otel4s.syntax.*
import feral.lambda.{IOLambda, Invocation}
import feral.lambda.otel4s.{EventAttributeSource, TracedHandler}
import io.circe.Json
import org.http4s.ember.client.EmberClientBuilder
import org.typelevel.log4cats.StructuredLogger
import org.typelevel.log4cats.slf4j.Slf4jLogger
import org.typelevel.otel4s.AttributeKey
import org.typelevel.otel4s.metrics.MeterProvider
import org.typelevel.otel4s.oteljava.context.{IOLocalContextStorage, LocalContextProvider}
import org.typelevel.otel4s.trace.{Span, SpanKind, TracerProvider}
import smithy4s.aws.{AwsClient, AwsEnvironment}

/** The Lambda entry point: an Auto Scaling termination event removes that instance's alarms, and the hourly scheduled
  * event sweeps for alarms of instances that are gone. Either fails the invocation when an alarm could not be removed.
  */
class Handler extends IOLambda[Json, Unit]:
  override def handler: Resource[IO, Invocation[IO, Json] => IO[Option[Unit]]] = Handler.resources

object Handler:
  /** The event's own attributes add nothing the cleanup's span records, so the span has none.
    */
  private given EventAttributeSource[Json] = EventAttributeSource.empty[Json](SpanKind.Server)

  /** The log context key for the Lambda request id: the name Lambda's Java runtime gives it, which the text layout
    * prints. log4cats-slf4j replaces the MDC with each line's own context, so the id must be part of that context.
    */
  private val RequestIdKey = "AWSRequestId"

  private val RpcMethod = AttributeKey.string("rpc.method")

  /** The logger for one invocation, every line of which carries the invocation's request id.
    */
  private[alarmcleanup] def invocationLogger[F[_]: Functor]
    (logger: StructuredLogger[F], invocation: Invocation[F, ?]): F[StructuredLogger[F]] =
    invocation.context.map(context => logger.addContext(Map(RequestIdKey -> context.awsRequestId)))

  /** Runs the cleanup the event calls for, records what it did, and then raises [[CleanupIncomplete]] if any alarm
    * could not be removed, so Lambda retries the invocation after the telemetry is in.
    */
  def handle[F[_]: MonadThrow](event: Json, cleanup: AlarmCleanup[F], instruments: Instruments[F], span: Span[F])
                              (using logger: StructuredLogger[F]): F[Unit] =
    Trigger.fromEvent(event) match
      case Left(unrecognized) =>
        logger.error(
          Map(
            "source" -> unrecognized.source.getOrElse("absent"),
            "detail_type" -> unrecognized.detailType.getOrElse("absent")
          )
        )(unrecognized.getMessage) *> unrecognized.raiseError[F, Unit]
      case Right(trigger) =>
        CleanupTelemetry.begin(trigger, span) *>
          cleanup
            .run(trigger)
            .flatTap(CleanupTelemetry.record(_, instruments, span))
            .flatMap(report => new CleanupIncomplete(report).raiseError[F, Unit].unlessA(report.complete))

  private def resources: Resource[IO, Invocation[IO, Json] => IO[Option[Unit]]] =
    for
      settings <- HandlerSettings.load[IO](Env[IO].get).toResource
      version <- Env[IO].get("AWS_LAMBDA_FUNCTION_VERSION").map(_.getOrElse("unknown")).toResource
      given Random[IO] <- Random.scalaUtilRandom[IO].toResource
      logger <- Slf4jLogger.create[IO].toResource
      given LocalContextProvider[IO] = IOLocalContextStorage.localProvider[IO]
      handoff <- Deferred[IO, TelemetryFlush[IO]].toResource
      providers <- OtelJavaAtDwolla[IO](ServiceIdentity.name, version, DwollaEnvironment.Admin).withTracing.withMetrics
        // the providers expose no flush, so it comes from the SDK the hook receives once it has started
        .withStartupHook(otel => TelemetryFlush.fromOpenTelemetry[IO](otel).flatMap(handoff.complete).void.toResource)
        .build
      flush <- handoff.get.toResource
    yield
      val (tracerProvider, meterProvider) = providers
      given TracerProvider[IO] = tracerProvider
      given MeterProvider[IO] = meterProvider
      invocation =>
        given Invocation[IO, Json] = invocation
        invocationLogger(logger, invocation).flatMap: requestLogger =>
          given StructuredLogger[IO] = requestLogger
          flush.after(TracedHandler[IO, Json, Unit](cleanUp(settings, invocation).as(None)))

  /** The Ember client, the AWS clients, and everything `AlarmCleanup` builds on them live for one invocation. The
    * retrying client is the one that is instrumented, so one span and one duration measurement cover an operation
    * including its throttling retries, and `alarm_cleanup.aws.throttle_retries` counts the retries.
    */
  private def cleanUp(settings: HandlerSettings, invocation: Invocation[IO, Json])
                     (using StructuredLogger[IO], TracerProvider[IO], MeterProvider[IO], Random[IO]): IO[Unit] =
    (for
      client <- EmberClientBuilder.default[IO].build
      environment <- AwsEnvironment.default[IO](client, settings.region)
      cloudWatch <- AwsClient(CloudWatch, environment)
      ec2 <- AwsClient(EC2, environment)
    yield (cloudWatch, ec2)).use: (rawCloudWatch, rawEc2) =>
      for
        instruments <- Instruments.create[IO]
        onRetry = (operation: String) => instruments.throttleRetries.add(1L, RpcMethod(operation))
        cloudWatch <- ThrottleRetry
          .cloudWatch[IO](RetryPolicy.default, onRetry)(rawCloudWatch)
          .withMetrics(RpcRole.Client)
          .withSimpleInstrumentation(SpanKind.Client)
        ec2 <- ThrottleRetry
          .ec2[IO](RetryPolicy.default, onRetry)(rawEc2)
          .withMetrics(RpcRole.Client)
          .withSimpleInstrumentation(SpanKind.Client)
        cleanup = AlarmCleanup[IO](
          SmithyAlarmStore[IO](cloudWatch),
          SmithyInstanceDirectory[IO](ec2),
          settings.minAlarmAge
        )
        event <- invocation.event
        tracer <- TracerProvider[IO].get(ServiceIdentity.name)
        span <- tracer.currentSpanOrNoop
        _ <- handle[IO](event, cleanup, instruments, span)
      yield ()
end Handler
