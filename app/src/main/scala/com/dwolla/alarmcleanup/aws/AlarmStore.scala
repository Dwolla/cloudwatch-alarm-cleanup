package com.dwolla.alarmcleanup.aws

import cats.data.NonEmptyList
import cats.mtl.Raise
import com.dwolla.alarmcleanup.model.*

trait AlarmStore[F[_]]:
  /** Every metric alarm whose top-level dimensions include `InstanceId`, across all pages.
    */
  def instanceAlarms: F[List[InstanceAlarm]]

  /** Sets the alarm to OK, which runs its OK actions, so whatever its ALARM action opened (an incident or a
    * notification, say) is resolved rather than left open after the alarm is gone.
    */
  def resolve(alarm: AlarmName, instance: InstanceId)(using Raise[F, AlarmMissing]): F[Unit]

  /** The caller guarantees the batch holds at most `Selection.MaxDeleteBatch` names.
    */
  def delete(batch: NonEmptyList[AlarmName]): F[Unit]
end AlarmStore
