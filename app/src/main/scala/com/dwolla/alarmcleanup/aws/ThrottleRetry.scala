package com.dwolla.alarmcleanup.aws

import cats.effect.Temporal
import cats.effect.std.Random
import cats.syntax.all.*
import com.amazonaws.cloudwatch.CloudWatch
import com.amazonaws.ec2.EC2
import _root_.smithy4s.Service
import _root_.smithy4s.kinds.{FunctorAlgebra, Kind1, PolyFunction5}

import scala.concurrent.duration.*

/** Retries up to `maxAttempts` calls in total, waiting before retry n a random time between zero and
  * `min(cap, base * 2^(n-1))`.
  */
final case class RetryPolicy(maxAttempts: Int, base: FiniteDuration, cap: FiniteDuration):
  def delayCeiling(retry: Int): FiniteDuration =
    // Doubling past 2^30 would overflow nanoseconds long before the cap stops mattering.
    cap.min(base * (1L << (retry - 1).min(30)))

  def maxTotalDelay: FiniteDuration =
    (1 until maxAttempts).map(delayCeiling).foldLeft(Duration.Zero)(_ + _)
end RetryPolicy

object RetryPolicy:
  val default: RetryPolicy = RetryPolicy(8, 200.millis, 5.seconds)

object ThrottleRetry:
  def apply[F[_]: Temporal: Random, A](policy: RetryPolicy, onRetry: F[Unit])(fa: F[A]): F[A] =
    def attempt(number: Int): F[A] =
      fa.handleErrorWith:
        case error if Throttling.isThrottling(error) && number < policy.maxAttempts =>
          for
            delayNanos <- Random[F].betweenLong(0L, policy.delayCeiling(number).toNanos + 1)
            _ <- onRetry
            _ <- Temporal[F].sleep(delayNanos.nanos)
            result <- attempt(number + 1)
          yield result
        case error => error.raiseError[F, A]
    attempt(1)

  def cloudWatch[F[_]: Temporal: Random](policy: RetryPolicy, onRetry: String => F[Unit])
                                        (cw: CloudWatch[F]): CloudWatch[F] =
    everyOperation(CloudWatch, policy, onRetry)(cw)

  def ec2[F[_]: Temporal: Random](policy: RetryPolicy, onRetry: String => F[Unit])(ec2: EC2[F]): EC2[F] =
    everyOperation(EC2, policy, onRetry)(ec2)

  /** Each operation retries on its own, so a throttled page of a listing is retried instead of the whole listing.
    */
  private def everyOperation[Alg[_[_, _, _, _, _]], F[_]: Temporal: Random]
    (service: Service[Alg], policy: RetryPolicy, onRetry: String => F[Unit])
    (client: FunctorAlgebra[Alg, F]): FunctorAlgebra[Alg, F] =
    val operations = service.toPolyFunction[Kind1[F]#toKind5](client)
    service.fromPolyFunction[Kind1[F]#toKind5](
      new PolyFunction5[service.Operation, Kind1[F]#toKind5]:
        def apply[I, E, O, SI, SO](operation: service.Operation[I, E, O, SI, SO]): F[O] =
          ThrottleRetry(policy, onRetry(service.endpoint(operation).id.name))(operations(operation))
    )
end ThrottleRetry
