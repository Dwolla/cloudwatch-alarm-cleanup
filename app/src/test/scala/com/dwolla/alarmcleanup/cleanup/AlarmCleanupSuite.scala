package com.dwolla.alarmcleanup.cleanup

import cats.data.NonEmptyList
import cats.effect.IO
import cats.effect.testkit.TestControl
import com.dwolla.alarmcleanup.FixedSeed
import com.dwolla.alarmcleanup.model.*
import com.dwolla.alarmcleanup.trigger.Trigger
import munit.CatsEffectSuite

import java.time.Instant
import scala.concurrent.duration.*

class AlarmCleanupSuite extends CatsEffectSuite:
  private val minAlarmAge = 1.hour
  private val terminatedId = ec2("i-0000000a")
  private val otherId = ec2("i-0000000b")

  private def ec2(s: String): Ec2InstanceId = Ec2InstanceId.from(s).getOrElse(fail(s"bad id $s"))

  private def alarm(name: String, instance: Ec2InstanceId, updatedAt: Instant = Instant.EPOCH): InstanceAlarm =
    InstanceAlarm(AlarmName(name), AlarmNamespace("System/Linux"), instance.instanceId, updatedAt)

  private def names(batch: NonEmptyList[AlarmName]): List[String] = batch.toList.map(_.value)

  /** Runs the program on a test clock that starts a day past the epoch, so alarms may be dated before "now".
    */
  private def underControl[A](program: Instant => IO[A]): IO[A] =
    TestControl.executeEmbed(
      IO.sleep(1.day) *> IO.realTimeInstant.flatMap(program),
      seed = FixedSeed.testControl,
    )

  private def cleanup(store: InMemoryAlarmStore, directory: InMemoryInstanceDirectory): AlarmCleanup[IO] =
    AlarmCleanup(store, directory, minAlarmAge)

  /** Every resolved alarm was resolved before the delete batch holding it.
    */
  private def assertResolvedBeforeDeleted(calls: List[StoreCall]): Unit =
    calls.zipWithIndex.foreach:
      case (StoreCall.Delete(batch), deleteIndex) =>
        batch.toList.foreach: name =>
          val resolveIndex = calls.indexOf(StoreCall.Resolve(name))
          assert(resolveIndex >= 0 && resolveIndex < deleteIndex, s"${name.value} was not resolved before its delete")
      case _ => ()

  test("a termination resolves then deletes exactly that instance's alarms"):
    val mine = List(alarm("a1", terminatedId), alarm("a2", terminatedId))
    for
      store <- InMemoryAlarmStore(mine :+ alarm("b1", otherId))
      directory <- InMemoryInstanceDirectory()
      report <- cleanup(store, directory).run(Trigger.Termination(terminatedId.instanceId))
      calls <- store.calls
    yield
      assertEquals(report.removed, mine)
      assert(report.complete)
      assertEquals(
        calls.collect:
          case StoreCall.Resolve(n) => n.value
        ,
        List("a1", "a2")
      )
      assertEquals(
        calls.collect:
          case StoreCall.Delete(b) => names(b)
        ,
        List(List("a1", "a2"))
      )
      assertResolvedBeforeDeleted(calls)
    end for

  test("a termination with no alarms calls nothing"):
    for
      store <- InMemoryAlarmStore(List(alarm("b1", otherId)))
      directory <- InMemoryInstanceDirectory()
      report <- cleanup(store, directory).run(Trigger.Termination(terminatedId.instanceId))
      calls <- store.calls
    yield
      assertEquals(calls, Nil)
      assertEquals(report.removed, Nil)
      assert(report.complete)

  test("a termination does not consult EC2"):
    for
      store <- InMemoryAlarmStore(List(alarm("a1", terminatedId)))
      directory <- InMemoryInstanceDirectory.failing(new RuntimeException("EC2 must not be called"))
      _ <- cleanup(store, directory).run(Trigger.Termination(terminatedId.instanceId))
      asked <- directory.asked
    yield assertEquals(asked, Nil)

  test("a sweep removes alarms only for instances EC2 reports missing or terminated"):
    val stoppedId = ec2("i-0000000c")
    val shuttingDownId = ec2("i-0000000d")
    val runningId = ec2("i-0000000e")
    val missingId = ec2("i-0000000f")
    val states = Map(
      terminatedId -> InstanceStateName("terminated"),
      stoppedId -> InstanceStateName("stopped"),
      shuttingDownId -> InstanceStateName("shutting-down"),
      runningId -> InstanceStateName("running"),
    )
    val alarms =
      List(terminatedId, stoppedId, shuttingDownId, runningId, missingId).map(id => alarm(s"alarm-${id.value}", id))
    underControl: _ =>
      for
        store <- InMemoryAlarmStore(alarms)
        directory <- InMemoryInstanceDirectory(states)
        report <- cleanup(store, directory).run(Trigger.Sweep)
        batches <- store.deletedBatches
      yield
        assertEquals(report.orphanedInstances, Set(terminatedId, missingId))
        assertEquals(batches.flatMap(names).toSet, Set("alarm-i-0000000a", "alarm-i-0000000f"))
        assertEquals(report.removed.map(_.name.value).toSet, Set("alarm-i-0000000a", "alarm-i-0000000f"))
        assert(report.complete)

  test("a sweep leaves alarms younger than the minimum age"):
    underControl: now =>
      val young = alarm("young", terminatedId, now.minusSeconds((minAlarmAge - 1.second).toSeconds))
      val old = alarm("old", otherId, now.minusSeconds(minAlarmAge.toSeconds))
      for
        store <- InMemoryAlarmStore(List(young, old))
        directory <- InMemoryInstanceDirectory()
        report <- cleanup(store, directory).run(Trigger.Sweep)
        asked <- directory.asked
      yield
        assertEquals(report.removed, List(old))
        assertEquals(asked.map(_.toList), List(List(otherId)))

  test("a sweep with no candidates never asks EC2"):
    underControl: _ =>
      for
        store <- InMemoryAlarmStore(Nil)
        directory <- InMemoryInstanceDirectory()
        report <- cleanup(store, directory).run(Trigger.Sweep)
        asked <- directory.asked
        calls <- store.calls
      yield
        assertEquals(asked, Nil)
        assertEquals(calls, Nil)
        assert(report.complete)

  test("a failed instance lookup removes nothing"):
    val boom = new RuntimeException("lookup failed")
    underControl: _ =>
      for
        store <- InMemoryAlarmStore(List(alarm("a1", terminatedId)))
        directory <- InMemoryInstanceDirectory.failing(boom)
        outcome <- cleanup(store, directory).run(Trigger.Sweep).attempt
        calls <- store.calls
      yield
        assertEquals(outcome.left.toOption.map(_.getMessage), Some("lookup failed"))
        assertEquals(calls, Nil)

  test("an alarm already gone is skipped"):
    val gone = alarm("gone", terminatedId)
    val kept = alarm("kept", terminatedId)
    for
      store <- InMemoryAlarmStore(List(gone, kept), missing = Set(gone.name))
      directory <- InMemoryInstanceDirectory()
      report <- cleanup(store, directory).run(Trigger.Termination(terminatedId.instanceId))
      batches <- store.deletedBatches
    yield
      assertEquals(report.skipped, List(gone))
      assertEquals(report.removed, List(kept))
      assertEquals(batches.map(names), List(List("kept")))
      assert(report.complete)

  test("a failed resolve keeps that alarm and removes the rest"):
    val broken = alarm("broken", terminatedId)
    val fine = alarm("fine", terminatedId)
    val boom = new RuntimeException("resolve failed")
    for
      store <- InMemoryAlarmStore(List(broken, fine), resolveFailures = Map(broken.name -> boom))
      directory <- InMemoryInstanceDirectory()
      report <- cleanup(store, directory).run(Trigger.Termination(terminatedId.instanceId))
      batches <- store.deletedBatches
    yield
      assertEquals(report.failed, List((broken, boom)))
      assertEquals(report.removed, List(fine))
      assertEquals(batches.map(names), List(List("fine")))
      assert(!report.complete)

  test("a failed delete batch fails its alarms without stopping the other batches"):
    val alarms = (1 to 150).toList.map(n => alarm(f"a$n%03d", terminatedId))
    val boom = new RuntimeException("delete failed")
    for
      store <- InMemoryAlarmStore(alarms, deleteFailures = Map(alarms.head.name -> boom))
      directory <- InMemoryInstanceDirectory()
      report <- cleanup(store, directory).run(Trigger.Termination(terminatedId.instanceId))
      batches <- store.deletedBatches
    yield
      assertEquals(batches.map(_.size), List(100, 50))
      assertEquals(report.failed.map(_._1), alarms.take(100))
      assertEquals(report.failed.map(_._2).distinct, List(boom))
      assertEquals(report.removed, alarms.drop(100))

  test("250 orphaned alarms are resolved and deleted one batch at a time"):
    val alarms = (1 to 250).toList.map(n => alarm(f"a$n%03d", terminatedId))
    underControl: _ =>
      for
        store <- InMemoryAlarmStore(alarms)
        directory <- InMemoryInstanceDirectory()
        report <- cleanup(store, directory).run(Trigger.Sweep)
        calls <- store.calls
      yield
        val expected = alarms
          .grouped(100)
          .toList
          .flatMap: batch =>
            batch.map(a => StoreCall.Resolve(a.name)) :+ StoreCall.Delete(
              NonEmptyList.fromListUnsafe(batch.map(_.name))
            )
        assertEquals(report.removed, alarms)
        assertEquals(calls, expected)
        assertEquals(
          calls.collect:
            case StoreCall.Delete(b) => b.size
          ,
          List(100, 100, 50)
        )

  test("CleanupIncomplete names each failed alarm and its error"):
    val first = alarm("first", terminatedId)
    val second = alarm("second", terminatedId)
    val report = CleanupReport(
      Trigger.Sweep,
      removed = Nil,
      skipped = Nil,
      failed = List(first -> new RuntimeException("boom one"), second -> new RuntimeException("boom two")),
      orphanedInstances = Set(terminatedId),
    )
    val error = CleanupIncomplete(report)
    assertEquals(error.report, report)
    List("first", "boom one", "second", "boom two").foreach: fragment =>
      assert(error.getMessage.contains(fragment), s"message lacks $fragment: ${error.getMessage}")
end AlarmCleanupSuite
