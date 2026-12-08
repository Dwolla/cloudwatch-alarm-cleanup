package com.dwolla.alarmcleanup.telemetry

import cats.effect.*
import cats.effect.syntax.all.*
import cats.syntax.all.*
import io.opentelemetry.api.OpenTelemetry
import io.opentelemetry.sdk.OpenTelemetrySdk
import io.opentelemetry.sdk.common.CompletableResultCode
import org.typelevel.log4cats.Logger

/** Forces both OpenTelemetry providers to export what they hold. Lambda freezes the process once an invocation returns,
  * so anything still buffered would wait for the next invocation, or be lost.
  */
final class TelemetryFlush[F[_]: MonadCancelThrow](tracerProvider: F[Unit], meterProvider: F[Unit]):

  /** Flushes both providers, each attempted whatever happens to the other. A failed flush loses telemetry but never
    * changes the invocation's outcome, so it is logged and absorbed.
    */
  def run(using Logger[F]): F[Unit] =
    List("tracer" -> tracerProvider, "meter" -> meterProvider).traverse_ :
      case (name, flush) =>
        flush.handleErrorWith(Logger[F].warn(_)(s"flushing the $name provider failed"))

  /** Runs `fa` and then flushes, whether `fa` succeeded, failed, or was canceled.
    */
  def after[A](fa: F[A])(using Logger[F]): F[A] =
    fa.guarantee(run)
end TelemetryFlush

object TelemetryFlush:
  /** Flushes the providers of the SDK that `otel` is. `Async` is demanded by `async_`, which adapts the SDK's callback.
    */
  def fromOpenTelemetry[F[_]: Async](otel: OpenTelemetry): F[TelemetryFlush[F]] =
    otel match
      case sdk: OpenTelemetrySdk =>
        new TelemetryFlush[F](
          completed(sdk.getSdkTracerProvider.forceFlush()),
          completed(sdk.getSdkMeterProvider.forceFlush())
        ).pure[F]
      case other =>
        new IllegalStateException(s"expected the OpenTelemetry SDK, got ${other.getClass.getName}")
          .raiseError[F, TelemetryFlush[F]]

  private def completed[F[_]: Async](start: => CompletableResultCode): F[Unit] =
    Async[F].async_ : callback =>
      val result = start
      val _ = result.whenComplete: () =>
        callback(Either.cond(result.isSuccess, (), new RuntimeException("the OpenTelemetry flush did not succeed")))
end TelemetryFlush
