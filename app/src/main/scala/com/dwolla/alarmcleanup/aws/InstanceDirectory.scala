package com.dwolla.alarmcleanup.aws

import cats.data.NonEmptyList
import com.dwolla.alarmcleanup.model.*

trait InstanceDirectory[F[_]]:
  /** An ID that EC2 returns nothing for is absent from the result.
    */
  def states(ids: NonEmptyList[Ec2InstanceId]): F[Map[Ec2InstanceId, InstanceStateName]]
