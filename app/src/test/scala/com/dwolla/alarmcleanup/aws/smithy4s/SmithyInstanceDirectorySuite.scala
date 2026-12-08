package com.dwolla.alarmcleanup.aws.smithy4s

import cats.data.NonEmptyList
import cats.syntax.all.*
import com.amazonaws.ec2 as aws
import com.dwolla.alarmcleanup.aws.InstanceDescriptionIncomplete
import com.dwolla.alarmcleanup.model.*
import munit.CatsEffectSuite

class SmithyInstanceDirectorySuite extends CatsEffectSuite:
  private def id(n: Int): Ec2InstanceId = Ec2InstanceId.from(f"i-$n%017x").get

  private def instance(id: Ec2InstanceId, state: aws.InstanceStateName): aws.Instance =
    aws.Instance(
      instanceId = id.value.some,
      state = aws.InstanceState(name = state.some).some
    )

  private def reservation(instances: aws.Instance*): aws.Reservation =
    aws.Reservation(instances = instances.toList.some)

  private def filterValues(request: aws.DescribeInstancesRequest): List[String] =
    request.filters.getOrElse(Nil).flatMap(_.values.getOrElse(Nil))

  test("states filters by instance-id in batches of 100 and follows nextToken"):
    val ids = NonEmptyList.fromListUnsafe((1 to 150).toList.map(id))
    val describe = (request: aws.DescribeInstancesRequest) =>
      val values = filterValues(request)
      val running = values.map(v => instance(Ec2InstanceId.from(v).get, aws.InstanceStateName.running))
      // The first batch of 100 answers in two pages.
      if values.size == 100 && request.nextToken.isEmpty then
        aws.DescribeInstancesResult(nextToken = "more".some, reservations = List(reservation(running.take(60)*)).some)
      else if values.size == 100 then
        aws.DescribeInstancesResult(reservations = List(reservation(running.drop(60)*)).some)
      else aws.DescribeInstancesResult(reservations = List(reservation(running*)).some)
    for
      ec2 <- FakeEc2(describe)
      states <- SmithyInstanceDirectory(ec2).states(ids)
      requests <- ec2.describeInstancesRequests
    yield
      assertEquals(states.keySet, ids.toList.toSet)
      assertEquals(requests.map(filterValues(_).size), List(100, 100, 50))
      assertEquals(requests.map(_.nextToken), List(none, "more".some, none))
      assertEquals(requests.flatMap(filterValues).distinct, ids.toList.map(_.value))
      requests.foreach: request =>
        assertEquals(request.filters.map(_.map(_.name)), List("instance-id".some).some)
        assertEquals(request.instanceIds, None)

  test("states maps every instance in every reservation to its state name"):
    val (a, b, c) = (id(1), id(2), id(3))
    val result = aws.DescribeInstancesResult(reservations =
      List(
        reservation(instance(a, aws.InstanceStateName.running), instance(b, aws.InstanceStateName.shutting_down)),
        reservation(instance(c, aws.InstanceStateName.terminated))
      ).some
    )
    for
      ec2 <- FakeEc2(_ => result)
      states <- SmithyInstanceDirectory(ec2).states(NonEmptyList.of(a, b, c))
    yield assertEquals(
      states,
      Map(
        a -> InstanceStateName("running"),
        b -> InstanceStateName("shutting-down"),
        c -> InstanceStateName("terminated")
      )
    )

  test("an id EC2 does not return is absent from the result"):
    val (known, unknown) = (id(1), id(2))
    val result =
      aws.DescribeInstancesResult(reservations = List(reservation(instance(known, aws.InstanceStateName.stopped))).some)
    for
      ec2 <- FakeEc2(_ => result)
      states <- SmithyInstanceDirectory(ec2).states(NonEmptyList.of(known, unknown))
    yield assertEquals(states, Map(known -> InstanceStateName("stopped")))

  private def lookupFailure(returned: aws.Instance*): cats.effect.IO[InstanceDescriptionIncomplete] =
    val result = aws.DescribeInstancesResult(reservations = List(reservation(returned*)).some)
    FakeEc2(_ => result)
      .flatMap(SmithyInstanceDirectory(_).states(NonEmptyList.of(id(1))))
      .attempt
      .map:
        case Left(e: InstanceDescriptionIncomplete) => e
        case other                                  => fail(s"expected InstanceDescriptionIncomplete, got $other")

  test("an instance without a state fails the lookup"):
    lookupFailure(instance(id(1), aws.InstanceStateName.running).copy(state = None)).map: e =>
      assert(e.getMessage.contains(id(1).value), e.getMessage)
      assert(e.getMessage.contains("state"), e.getMessage)

  test("an instance whose state has no name fails the lookup"):
    lookupFailure(instance(id(1), aws.InstanceStateName.running).copy(state = aws.InstanceState().some)).map: e =>
      assert(e.getMessage.contains(id(1).value), e.getMessage)
      assert(e.getMessage.contains("state name"), e.getMessage)

  test("an instance without an id fails the lookup"):
    lookupFailure(instance(id(1), aws.InstanceStateName.running).copy(instanceId = None)).map: e =>
      assert(e.getMessage.contains("no instance ID"), e.getMessage)

  test("an instance whose id is not EC2-format fails the lookup"):
    lookupFailure(instance(id(1), aws.InstanceStateName.running).copy(instanceId = "not-an-instance".some)).map: e =>
      assert(e.getMessage.contains("not-an-instance"), e.getMessage)
end SmithyInstanceDirectorySuite
