package com.dwolla.alarmcleanup.cleanup

import com.dwolla.alarmcleanup.model.*
import com.dwolla.alarmcleanup.trigger.Trigger

/** What a cleanup run did.
  *
  * @param removed
  *   alarms that were set to OK and deleted
  * @param skipped
  *   alarms that were already gone when the run tried to resolve them
  * @param failed
  *   alarms whose resolve or delete failed, with the error
  * @param orphanedInstances
  *   the instances the sweep found gone; empty for a termination
  */
final case class CleanupReport(
                                trigger: Trigger,
                                removed: List[InstanceAlarm],
                                skipped: List[InstanceAlarm],
                                failed: List[(InstanceAlarm, Throwable)],
                                orphanedInstances: Set[Ec2InstanceId],
):
  def complete: Boolean = failed.isEmpty
end CleanupReport
