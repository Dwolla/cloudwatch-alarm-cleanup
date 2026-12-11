package com.dwolla.alarmcleanup.aws

import cats.effect.std.Random
import cats.effect.testkit.TestControl
import cats.effect.{IO, Ref}
import cats.syntax.all.*
import com.dwolla.alarmcleanup.FixedSeed
import munit.CatsEffectSuite
import org.http4s.Status
import _root_.smithy4s.http.UnknownErrorResponse

import scala.concurrent.duration.*

class ThrottleRetrySuite extends CatsEffectSuite:
  private val throttled = UnknownErrorResponse(
    400,
    Map.empty,
    "<ErrorResponse><Error><Type>Sender</Type><Code>Throttling</Code><Message>Rate exceeded</Message></Error></ErrorResponse>"
  )
  private val notThrottled = new RuntimeException("not throttling")
  private val policy = RetryPolicy(maxAttempts = 4, base = 100.millis, cap = 250.millis)

  private def random: IO[Random[IO]] = Random.scalaUtilRandomSeedLong[IO](42L)

  private def underControl[A](program: Random[IO] ?=> IO[A]): IO[A] =
    random.flatMap(r => TestControl.executeEmbed(program(using r), seed = FixedSeed.testControl))

  /** A call that fails with `error` the first `failures` times, then succeeds, noting the time of each attempt.
    */
  private def flaky(failures: Int, error: Throwable): IO[(IO[String], IO[List[FiniteDuration]])] =
    Ref
      .of[IO, List[FiniteDuration]](Nil)
      .map: attempts =>
        val call =
          for
            now <- IO.monotonic
            n <- attempts.modify(earlier => (earlier :+ now, earlier.size))
            result <- if n < failures then error.raiseError[IO, String] else "ok".pure[IO]
          yield result
        (call, attempts.get)

  test("retries a throttled call and returns its first success"):
    val outcome = underControl:
      for
        (call, attempts) <- flaky(2, throttled)
        result <- ThrottleRetry(policy, IO.unit)(call)
        made <- attempts
      yield (result, made.size)
    outcome.assertEquals(("ok", 3))

  test("gives up after maxAttempts and raises the last error"):
    val outcome = underControl:
      for
        (call, attempts) <- flaky(100, throttled)
        error <- ThrottleRetry(policy, IO.unit)(call).attempt
        made <- attempts
      yield (error, made.size)
    outcome.assertEquals((throttled.asLeft, 4))

  test("never retries a non-throttling error"):
    val outcome = underControl:
      for
        (call, attempts) <- flaky(100, notThrottled)
        error <- ThrottleRetry(policy, IO.unit)(call).attempt
        made <- attempts
      yield (error, made.size)
    outcome.assertEquals((notThrottled.asLeft, 1))

  test("every delay is at most min(cap, base * 2^(n-1))"):
    val default = RetryPolicy.default
    val outcome = underControl:
      for
        (call, attempts) <- flaky(100, throttled)
        _ <- ThrottleRetry(default, IO.unit)(call).attempt
        times <- attempts
      yield times.zip(times.tail).map((before, after) => after - before)
    outcome.map: delays =>
      assertEquals(delays.size, default.maxAttempts - 1)
      delays.zipWithIndex.foreach: (delay, index) =>
        val ceiling = default.cap.min(default.base * math.pow(2, index.toDouble))
        assert(delay >= Duration.Zero && delay <= ceiling, s"retry ${index + 1} waited $delay, over $ceiling")

  test("worst-case retry delay fits the budget"):
    assert(RetryPolicy.default.maxTotalDelay <= 30.seconds, RetryPolicy.default.maxTotalDelay)

  test("maxTotalDelay sums the capped ceilings of every retry"):
    assertEquals(policy.maxTotalDelay, 100.millis + 200.millis + 250.millis)

  test("onRetry runs once per retry with the operation name"):
    val outcome = underControl:
      for
        retried <- Ref.of[IO, List[String]](Nil)
        (cw, _, _) <- AwsHttpFake.clients((_, earlier) =>
          if earlier.size < 2 then AwsHttpFake.awsQueryError(Status.BadRequest, "Throttling", "Rate exceeded")
          else AwsHttpFake.describeAlarmsSuccess
        )
        wrapped = ThrottleRetry.cloudWatch[IO](policy, name => retried.update(_ :+ name))(cw)
        _ <- wrapped.describeAlarms()
        names <- retried.get
      yield names
    outcome.assertEquals(List("DescribeAlarms", "DescribeAlarms"))

  test("a throttled EC2 call is retried under its operation name"):
    val outcome = underControl:
      for
        retried <- Ref.of[IO, List[String]](Nil)
        (_, ec2, _) <- AwsHttpFake.clients((_, earlier) =>
          if earlier.isEmpty then
            AwsHttpFake.ec2QueryError(Status.ServiceUnavailable, "RequestLimitExceeded", "Request limit exceeded.")
          else AwsHttpFake.ec2QueryError(Status.InternalServerError, "InternalError", "boom")
        )
        wrapped = ThrottleRetry.ec2[IO](policy, name => retried.update(_ :+ name))(ec2)
        _ <- wrapped.describeInstances().attempt
        names <- retried.get
      yield names
    outcome.assertEquals(List("DescribeInstances"))
end ThrottleRetrySuite
