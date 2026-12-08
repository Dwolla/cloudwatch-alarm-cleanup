package com.dwolla.alarmcleanup.telemetry

import cats.Monad
import cats.syntax.all.*
import com.dwolla.alarmcleanup.ServiceIdentity
import org.typelevel.otel4s.metrics.{Counter, MeterProvider}

/** The cleanup's own metrics. Each carries the `alarm_cleanup.trigger` attribute, except `throttleRetries`, which
  * carries the AWS operation as `rpc.method`.
  */
final case class Instruments[F[_]](
                                    removed: Counter[F, Long],
                                    failed: Counter[F, Long],
                                    orphanedInstances: Counter[F, Long],
                                    throttleRetries: Counter[F, Long]
)

object Instruments:
  def create[F[_]: Monad: MeterProvider]: F[Instruments[F]] =
    MeterProvider[F]
      .meter(ServiceIdentity.name)
      .get
      .flatMap: meter =>
        (
          meter
            .counter[Long]("alarm_cleanup.alarms.removed")
            .withUnit("{alarm}")
            .withDescription("Alarms resolved and deleted.")
            .create,
          meter
            .counter[Long]("alarm_cleanup.alarms.failed")
            .withUnit("{alarm}")
            .withDescription("Alarms that could not be resolved or deleted.")
            .create,
          meter
            .counter[Long]("alarm_cleanup.sweep.orphaned_instances")
            .withUnit("{instance}")
            .withDescription("Instances a sweep found gone.")
            .create,
          meter
            .counter[Long]("alarm_cleanup.aws.throttle_retries")
            .withUnit("{retry}")
            .withDescription("AWS calls retried after throttling.")
            .create
        ).mapN(Instruments[F](_, _, _, _))
end Instruments
