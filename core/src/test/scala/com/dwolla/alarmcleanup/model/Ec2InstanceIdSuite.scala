package com.dwolla.alarmcleanup.model

import munit.ScalaCheckSuite
import org.scalacheck.Gen
import org.scalacheck.Prop.forAll
import org.scalacheck.rng.Seed

class Ec2InstanceIdSuite extends ScalaCheckSuite:
  override protected def scalaCheckInitialSeed: String = Seed(1L).toBase64

  private val hexDigit = Gen.oneOf("0123456789abcdef")

  property("accepts i- with 8 or 17 lowercase hex digits"):
    forAll(Gen.oneOf(8, 17).flatMap(Gen.stringOfN(_, hexDigit))): digits =>
      Ec2InstanceId.from(s"i-$digits").map(_.value) == Some(s"i-$digits")

  test("rejects other lengths, uppercase, non-hex, a missing prefix, and UUIDs"):
    List(
      "i-1234567",
      "i-ABCDEF12",
      "i-0123456789abcdefg",
      "0123456789abcdef0",
      "3f2504e0-4f89-11d3-9a0c-0305e82c3301",
    ).foreach(raw => assertEquals(Ec2InstanceId.from(raw), None, raw))

  test("an InstanceId holding an EC2 id converts to Ec2InstanceId and back"):
    val ec2 = Ec2InstanceId.from("i-0123456789abcdef0").get
    assertEquals(ec2.instanceId.ec2, Some(ec2))
    assertEquals(InstanceId("not-an-instance").ec2, None)
end Ec2InstanceIdSuite
