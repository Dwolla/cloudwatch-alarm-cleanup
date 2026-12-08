package com.dwolla.alarmcleanup.selection

import cats.data.NonEmptyList
import com.dwolla.alarmcleanup.Generators.*
import com.dwolla.alarmcleanup.model.*
import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import org.scalacheck.rng.Seed

import java.time.Instant
import scala.concurrent.duration.*

class SelectionSuite extends ScalaCheckSuite:
  override protected def scalaCheckInitialSeed: String = Seed(1L).toBase64

  private val now = Instant.parse("2026-12-08T12:00:00Z")
  private val minAge = 1.hour
  private val ec2Id = Ec2InstanceId.from("i-0123456789abcdef0").get

  private def alarm(
                     name: String,
                     namespace: String = "System/Linux",
                     instanceId: InstanceId = ec2Id.instanceId,
                     updatedAt: Instant = now.minusSeconds(2.hours.toSeconds),
  ) = InstanceAlarm(AlarmName(name), AlarmNamespace(namespace), instanceId, updatedAt)

  property("forInstance keeps exactly the alarms whose InstanceId equals the id, in any namespace"):
    forAll(instanceId, Gen.listOf(instanceAlarm())): (id, alarms) =>
      val withMatches = alarms ++ alarms.take(3).map(_.copy(instanceId = id))
      Selection.forInstance(id, withMatches) == withMatches.filter(_.instanceId == id)

  test("forInstance keeps AWS/ namespaces and non-EC2 ids"):
    val awsAlarm = alarm("aws", "AWS/EC2")
    val odd = InstanceId("not-ec2")
    val oddAlarm = alarm("odd", instanceId = odd)
    assertEquals(Selection.forInstance(ec2Id.instanceId, List(awsAlarm, oddAlarm)), List(awsAlarm))
    assertEquals(Selection.forInstance(odd, List(awsAlarm, oddAlarm)), List(oddAlarm))

  test("sweepCandidates skips AWS/ namespaces, non-EC2 ids, and alarms updated less than minAge ago"):
    val kept = alarm("kept")
    val atExactlyMinAge = alarm("exact", updatedAt = now.minusMillis(minAge.toMillis))
    val justTooRecent = alarm("recent", updatedAt = now.minusMillis(minAge.toMillis - 1))
    val awsNamespace = alarm("aws", "AWS/Connect")
    val notEc2 = alarm("odd", instanceId = InstanceId("not-ec2"))

    val result =
      Selection.sweepCandidates(List(kept, atExactlyMinAge, justTooRecent, awsNamespace, notEc2), now, minAge)

    assertEquals(result, Map(ec2Id -> NonEmptyList.of(kept, atExactlyMinAge)))

  property("sweepCandidates groups every remaining alarm under its instance"):
    forAll(Gen.listOf(instanceAlarm())): alarms =>
      val result = Selection.sweepCandidates(alarms, now, minAge)
      val expected = alarms.filter: a =>
        !a.namespace.isAwsService && a.instanceId.ec2.isDefined &&
          !a.configurationUpdatedAt.isAfter(now.minusMillis(minAge.toMillis))
      val groupedCorrectly = result.forall((id, group) => group.forall(_.instanceId.ec2.contains(id)))
      groupedCorrectly && result.values.toList.flatMap(_.toList).groupBy(identity).view.mapValues(_.size).toMap ==
        expected.groupBy(identity).view.mapValues(_.size).toMap

  test("gone is the asked ids that were not observed or were observed terminated"):
    val others = List("i-00000001", "i-00000002", "i-00000003", "i-00000004", "i-00000005", "i-00000006", "i-00000007")
      .map(Ec2InstanceId.from(_).get)
    val List(missing, terminated, stopped, stopping, shuttingDown, pending, running) = others: @unchecked
    val observed = Map(
      terminated -> InstanceStateName("terminated"),
      stopped -> InstanceStateName("stopped"),
      stopping -> InstanceStateName("stopping"),
      shuttingDown -> InstanceStateName("shutting-down"),
      pending -> InstanceStateName("pending"),
      running -> InstanceStateName("running"),
    )

    assertEquals(Selection.gone(others.toSet, observed), Set(missing, terminated))

  property("deleteBatches keeps every name once, in order, in batches of at most 100"):
    forAll(Gen.choose(0, 450).flatMap(n => Gen.listOfN(n, alarmName))): names =>
      val batches = Selection.deleteBatches(names)
      batches.flatMap(_.toList) == names && batches.forall(_.size <= Selection.MaxDeleteBatch)

  test("deleteBatches of no names is Nil, and of 250 names is batches of 100, 100, and 50"):
    assertEquals(Selection.deleteBatches(Nil), Nil)
    val names = List.tabulate(250)(i => AlarmName(s"alarm-$i"))
    assertEquals(Selection.deleteBatches(names).map(_.size), List(100, 100, 50))
end SelectionSuite
