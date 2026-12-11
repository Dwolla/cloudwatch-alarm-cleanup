package com.dwolla.alarmcleanup.aws

import _root_.smithy4s.http.UnknownErrorResponse

import scala.util.matching.Regex

object Throttling:
  private val ThrottlingCodes = Set("Throttling", "ThrottlingException", "RequestLimitExceeded")
  private val ErrorCode: Regex = """<Code>\s*([^<\s]+)\s*</Code>""".r

  /** CloudWatch answers `Throttling` or `ThrottlingException` and EC2 answers `RequestLimitExceeded`. None is a
    * modeled error, so the generated client raises them as an `UnknownErrorResponse` carrying the XML error document.
    */
  def isThrottling(error: Throwable): Boolean =
    error match
      case UnknownErrorResponse(_, _, body) =>
        ErrorCode.findFirstMatchIn(body).exists(code => ThrottlingCodes.contains(code.group(1)))
      case _ => false
end Throttling
