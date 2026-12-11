package com.dwolla.alarmcleanup.aws.smithy4s

import cats.effect.{IO, Ref}
import com.amazonaws.ec2.*

/** An EC2 that answers each DescribeInstances request through `describe` and records every request it receives.
  */
final class FakeEc2
  (describe: DescribeInstancesRequest => DescribeInstancesResult, requests: Ref[IO, List[DescribeInstancesRequest]])
    extends EC2[IO]:
  override def describeInstances(
                                  instanceIds: Option[List[InstanceId]],
                                  dryRun: Option[Boolean],
                                  filters: Option[List[Filter]],
                                  nextToken: Option[String],
                                  maxResults: Option[Int]
  ): IO[DescribeInstancesResult] =
    val request = DescribeInstancesRequest(instanceIds, dryRun, filters, nextToken, maxResults)
    requests.update(_ :+ request).as(describe(request))

  def describeInstancesRequests: IO[List[DescribeInstancesRequest]] = requests.get
end FakeEc2

object FakeEc2:
  def apply(describe: DescribeInstancesRequest => DescribeInstancesResult): IO[FakeEc2] =
    Ref.of[IO, List[DescribeInstancesRequest]](Nil).map(new FakeEc2(describe, _))
end FakeEc2
