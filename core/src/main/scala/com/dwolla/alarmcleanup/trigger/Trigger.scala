package com.dwolla.alarmcleanup.trigger

import com.dwolla.alarmcleanup.model.InstanceId
import io.circe.Json

/** What woke the Lambda: an EC2 instance terminating, or the hourly sweep.
  */
enum Trigger:
  case Termination(instanceId: InstanceId)
  case Sweep

object Trigger:
  private val AutoScalingSource = "aws.autoscaling"
  private val TerminationDetailType = "EC2 Instance Terminate Successful"
  private val ScheduleSource = "aws.events"
  private val ScheduleDetailType = "Scheduled Event"

  def fromEvent(event: Json): Either[UnrecognizedEvent, Trigger] =
    val cursor = event.hcursor
    val source = cursor.get[String]("source").toOption
    val detailType = cursor.get[String]("detail-type").toOption

    val recognized = (source, detailType) match
      case (Some(AutoScalingSource), Some(TerminationDetailType)) =>
        cursor
          .downField("detail")
          .get[String]("EC2InstanceId")
          .toOption
          .filter(_.nonEmpty)
          .map(id => Termination(InstanceId(id)))
      case (Some(ScheduleSource), Some(ScheduleDetailType)) => Some(Sweep)
      case _                                                => None

    recognized.toRight(UnrecognizedEvent(source, detailType))
  end fromEvent
end Trigger
