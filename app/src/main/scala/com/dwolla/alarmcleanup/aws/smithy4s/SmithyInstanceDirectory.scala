package com.dwolla.alarmcleanup.aws.smithy4s

import cats.MonadThrow
import cats.data.NonEmptyList
import cats.syntax.all.*
import com.amazonaws.ec2.{EC2, Filter, Instance}
import com.dwolla.alarmcleanup.aws.{InstanceDescriptionIncomplete, InstanceDirectory}
import com.dwolla.alarmcleanup.model.*

object SmithyInstanceDirectory:
  // Our choice, not an EC2 limit: it keeps each request's filter and each response small.
  private val InstanceIdsPerRequest = 100

  def apply[F[_]: MonadThrow](ec2: EC2[F]): InstanceDirectory[F] =
    new InstanceDirectory[F]:
      override def states(ids: NonEmptyList[Ec2InstanceId]): F[Map[Ec2InstanceId, InstanceStateName]] =
        ids.toList
          .grouped(InstanceIdsPerRequest)
          .toList
          .flatTraverse(batch => describe(batch.map(_.value)))
          .map(_.toMap)

      // An instance-id filter, unlike the instanceIds parameter, matches nothing for an unknown ID instead of failing
      // the whole call.
      private def describe(batch: List[String]): F[List[(Ec2InstanceId, InstanceStateName)]] =
        (List.empty[(Ec2InstanceId, InstanceStateName)], none[String]).tailRecM: (found, token) =>
          ec2
            .describeInstances(
              filters = List(Filter(name = "instance-id".some, values = batch.some)).some,
              nextToken = token
            )
            .flatMap: page =>
              page.reservations
                .getOrElse(Nil)
                .flatMap(_.instances.getOrElse(Nil))
                .traverse(state)
                .liftTo[F]
                .map: described =>
                  val all = found ++ described
                  page.nextToken.fold(all.asRight)(next => (all, next.some).asLeft)

  private def state(instance: Instance): Either[InstanceDescriptionIncomplete, (Ec2InstanceId, InstanceStateName)] =
    for
      rawId <- instance.instanceId.toRight(incomplete("an instance came back with no instance ID"))
      id <- Ec2InstanceId.from(rawId).toRight(incomplete(s"an instance came back with the non-EC2 instance ID $rawId"))
      state <- instance.state.toRight(incomplete(s"instance ${id.value} came back with no state"))
      name <- state.name.toRight(incomplete(s"instance ${id.value} came back with no state name"))
    yield id -> InstanceStateName(name.value)

  private def incomplete(message: String) = InstanceDescriptionIncomplete(message)
end SmithyInstanceDirectory
