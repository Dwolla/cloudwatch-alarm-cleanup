package com.dwolla.alarmcleanup.trigger

import com.dwolla.alarmcleanup.model.InstanceId
import io.circe.literal.*
import munit.FunSuite

class TriggerSuite extends FunSuite:
  test("a termination event yields Termination of its EC2InstanceId"):
    val event = json"""{
      "version": "0",
      "id": "12345678-1234-1234-1234-123456789012",
      "detail-type": "EC2 Instance Terminate Successful",
      "source": "aws.autoscaling",
      "account": "123456789012",
      "time": "2020-04-30T22:28:29Z",
      "region": "us-west-2",
      "resources": [
        "arn:aws:autoscaling:us-west-2:123456789012:autoScalingGroup:uuid:autoScalingGroupName/my-asg",
        "arn:aws:ec2:us-west-2:123456789012:instance/i-0123456789abcdef0"
      ],
      "detail": {
        "StatusCode": "InProgress",
        "AutoScalingGroupName": "my-asg",
        "ActivityId": "87654321-4321-4321-4321-210987654321",
        "Details": {"Availability Zone": "us-west-2a", "Subnet ID": "subnet-12345678"},
        "RequestId": "12345678-1234-1234-1234-123456789012",
        "EC2InstanceId": "i-0123456789abcdef0",
        "StartTime": "2020-04-30T22:28:29.439Z",
        "EndTime": "2020-04-30T22:28:44.439Z",
        "Cause": "At 2020-04-30T22:28:29Z an instance was taken out of service in response to a user request."
      }
    }"""

    assertEquals(Trigger.fromEvent(event), Right(Trigger.Termination(InstanceId("i-0123456789abcdef0"))))

  test("a scheduled event yields Sweep"):
    val event = json"""{
      "version": "0",
      "id": "53dc4d37-cffa-4f76-80c9-8b7d4a4d2eaa",
      "detail-type": "Scheduled Event",
      "source": "aws.events",
      "account": "123456789012",
      "time": "2020-04-30T22:00:00Z",
      "region": "us-west-2",
      "resources": ["arn:aws:events:us-west-2:123456789012:rule/hourly-sweep"],
      "detail": {}
    }"""

    assertEquals(Trigger.fromEvent(event), Right(Trigger.Sweep))

  test("a launch event is unrecognized, naming its source and detail-type"):
    val event = json"""{
      "detail-type": "EC2 Instance Launch Successful",
      "source": "aws.autoscaling",
      "detail": {"EC2InstanceId": "i-0123456789abcdef0"}
    }"""

    val result = Trigger.fromEvent(event)

    assertEquals(result, Left(UnrecognizedEvent(Some("aws.autoscaling"), Some("EC2 Instance Launch Successful"))))
    assertEquals(
      result.left.map(_.getMessage),
      Left("unrecognized event: source=aws.autoscaling, detail-type=EC2 Instance Launch Successful"),
    )

  test("a termination without EC2InstanceId is unrecognized"):
    val event = json"""{
      "detail-type": "EC2 Instance Terminate Successful",
      "source": "aws.autoscaling",
      "detail": {"AutoScalingGroupName": "my-asg"}
    }"""

    assertEquals(
      Trigger.fromEvent(event),
      Left(UnrecognizedEvent(Some("aws.autoscaling"), Some("EC2 Instance Terminate Successful"))),
    )

  test("a termination with an empty EC2InstanceId is unrecognized"):
    val event = json"""{
      "detail-type": "EC2 Instance Terminate Successful",
      "source": "aws.autoscaling",
      "detail": {"EC2InstanceId": ""}
    }"""

    assert(Trigger.fromEvent(event).isLeft)

  test("an empty object is unrecognized with both fields absent"):
    val result = Trigger.fromEvent(json"{}")

    assertEquals(result, Left(UnrecognizedEvent(None, None)))
    assertEquals(
      result.left.map(_.getMessage),
      Left("unrecognized event: source=absent, detail-type=absent"),
    )
end TriggerSuite
