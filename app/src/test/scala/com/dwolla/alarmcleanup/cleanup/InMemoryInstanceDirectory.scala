package com.dwolla.alarmcleanup.cleanup

import cats.data.NonEmptyList
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import com.dwolla.alarmcleanup.aws.InstanceDirectory
import com.dwolla.alarmcleanup.model.*

/** An instance directory that answers from a fixed map (an ID missing from it is unknown to EC2), or fails every
  * lookup with `failure`, and records the IDs it was asked about.
  */
final class InMemoryInstanceDirectory private (
    known: Map[Ec2InstanceId, InstanceStateName],
    failure: Option[Throwable],
    lookups: Ref[IO, List[NonEmptyList[Ec2InstanceId]]],
) extends InstanceDirectory[IO]:
  override def states(ids: NonEmptyList[Ec2InstanceId]): IO[Map[Ec2InstanceId, InstanceStateName]] =
    lookups.update(_ :+ ids) *>
      failure.fold(ids.toList.mapFilter(id => known.get(id).tupleLeft(id)).toMap.pure[IO])(
        _.raiseError[IO, Map[Ec2InstanceId, InstanceStateName]]
      )

  def asked: IO[List[NonEmptyList[Ec2InstanceId]]] = lookups.get
end InMemoryInstanceDirectory

object InMemoryInstanceDirectory:
  def apply(known: Map[Ec2InstanceId, InstanceStateName] = Map.empty): IO[InMemoryInstanceDirectory] =
    Ref.of[IO, List[NonEmptyList[Ec2InstanceId]]](Nil).map(new InMemoryInstanceDirectory(known, None, _))

  def failing(error: Throwable): IO[InMemoryInstanceDirectory] =
    Ref.of[IO, List[NonEmptyList[Ec2InstanceId]]](Nil).map(new InMemoryInstanceDirectory(Map.empty, error.some, _))
end InMemoryInstanceDirectory
