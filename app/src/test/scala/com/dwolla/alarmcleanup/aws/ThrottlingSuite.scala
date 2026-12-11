package com.dwolla.alarmcleanup.aws

import cats.effect.IO
import cats.syntax.all.*
import com.amazonaws.cloudwatch.{AlarmName, ResourceNotFound, StateReason, StateValue}
import munit.CatsEffectSuite
import org.http4s.Status

class ThrottlingSuite extends CatsEffectSuite:
  private def raisedBy(call: IO[?]): IO[Throwable] =
    call.attempt.flatMap:
      case Left(error) => error.pure[IO]
      case Right(_)    => IO.raiseError(new AssertionError("expected the call to fail"))

  private val describeAlarms = (cw: com.amazonaws.cloudwatch.CloudWatch[IO]) => cw.describeAlarms().void

  test("CloudWatch's Throttling error is throttling"):
    for
      (cw, _, _) <- AwsHttpFake.clients((_, _) =>
        AwsHttpFake.awsQueryError(Status.BadRequest, "Throttling", "Rate exceeded")
      )
      error <- raisedBy(describeAlarms(cw))
    yield assert(Throttling.isThrottling(error), s"not classified as throttling: $error")

  test("CloudWatch's ThrottlingException error is throttling"):
    for
      (cw, _, _) <- AwsHttpFake.clients((_, _) =>
        AwsHttpFake.awsQueryError(Status.BadRequest, "ThrottlingException", "Your request rate is too high")
      )
      error <- raisedBy(describeAlarms(cw))
    yield assert(Throttling.isThrottling(error), s"not classified as throttling: $error")

  test("EC2's RequestLimitExceeded is throttling"):
    for
      (_, ec2, _) <- AwsHttpFake.clients((_, _) =>
        AwsHttpFake.ec2QueryError(Status.ServiceUnavailable, "RequestLimitExceeded", "Request limit exceeded.")
      )
      error <- raisedBy(ec2.describeInstances())
    yield assert(Throttling.isThrottling(error), s"not classified as throttling: $error")

  test("CloudWatch's ResourceNotFound is not throttling"):
    for
      (cw, _, _) <- AwsHttpFake.clients((_, _) =>
        AwsHttpFake.awsQueryError(Status.NotFound, "ResourceNotFound", "No such alarm")
      )
      error <- raisedBy(cw.setAlarmState(AlarmName("a"), StateValue.OK, StateReason("r")))
    yield assert(!Throttling.isThrottling(error), s"classified as throttling: $error")

  test("a 500 InternalFailure is not throttling"):
    for
      (cw, _, _) <- AwsHttpFake.clients((_, _) =>
        AwsHttpFake.awsQueryError(Status.InternalServerError, "InternalFailure", "The request processing has failed")
      )
      error <- raisedBy(describeAlarms(cw))
    yield assert(!Throttling.isThrottling(error), s"classified as throttling: $error")

  test("SetAlarmState's ResourceNotFound from the wire decodes as ResourceNotFound"):
    for
      (cw, _, _) <- AwsHttpFake.clients((_, _) =>
        AwsHttpFake.awsQueryError(Status.NotFound, "ResourceNotFound", "No such alarm")
      )
      error <- raisedBy(cw.setAlarmState(AlarmName("a"), StateValue.OK, StateReason("r")))
    yield assert(error.isInstanceOf[ResourceNotFound], s"decoded as: $error")

  test("the clients speak the query protocols AWS documents for each service"):
    for
      (cw, ec2, seen) <- AwsHttpFake.clients: (_, earlier) =>
        if earlier.isEmpty then AwsHttpFake.awsQueryError(Status.BadRequest, "Throttling", "Rate exceeded")
        else AwsHttpFake.ec2QueryError(Status.ServiceUnavailable, "RequestLimitExceeded", "Request limit exceeded.")
      _ <- raisedBy(describeAlarms(cw))
      _ <- raisedBy(ec2.describeInstances())
      requests <- seen
    yield
      assertEquals(
        requests.map(_.contentType),
        List("application/x-www-form-urlencoded", "application/x-www-form-urlencoded").map(_.some)
      )
      assert(requests.head.body.contains("Action=DescribeAlarms"), requests.head.body)
      assert(requests(1).body.contains("Action=DescribeInstances"), requests(1).body)
end ThrottlingSuite
