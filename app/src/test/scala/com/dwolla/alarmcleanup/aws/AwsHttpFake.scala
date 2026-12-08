package com.dwolla.alarmcleanup.aws

import cats.effect.{IO, Ref}
import cats.syntax.all.*
import org.http4s.{Header, HttpApp, MediaType, Request, Response, Status}
import org.http4s.client.Client
import org.http4s.headers.`Content-Type`
import org.typelevel.ci.*
import _root_.smithy4s.Timestamp
import _root_.smithy4s.aws.{AwsClient, AwsCredentials, AwsEnvironment, AwsRegion}

/** Real Smithy4s AWS clients over an in-process HTTP server, so a test sees the errors the generated clients raise for
  * the wire responses AWS documents.
  */
object AwsHttpFake:
  /** What the client sent, for tests that pin which protocol Smithy4s chose.
    */
  final case class SeenRequest(contentType: Option[String], body: String)

  private def environment(app: HttpApp[IO]): AwsEnvironment[IO] =
    AwsEnvironment.make[IO](
      Client.fromHttpApp(app),
      AwsRegion.US_EAST_1.pure[IO],
      AwsCredentials.Default("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", None).pure[IO],
      Timestamp(1_700_000_000L, 0).pure[IO]
    )

  /** The CloudWatch and EC2 clients both talk to `answer`, which receives each request and the requests seen so far.
    */
  def clients(
               answer: (Request[IO], List[SeenRequest]) => IO[Response[IO]]
  ): IO[(com.amazonaws.cloudwatch.CloudWatch[IO], com.amazonaws.ec2.EC2[IO], IO[List[SeenRequest]])] =
    Ref
      .of[IO, List[SeenRequest]](Nil)
      .flatMap: seen =>
        val app = HttpApp[IO]: request =>
          for
            body <- request.bodyText.compile.string
            earlier <- seen.getAndUpdate(
              _ :+ SeenRequest(
                request.headers.get(ci"Content-Type").map(_.head.value),
                body
              )
            )
            response <- answer(request, earlier)
          yield response
        val env = environment(app)
        (AwsClient(com.amazonaws.cloudwatch.CloudWatch, env), AwsClient(com.amazonaws.ec2.EC2, env)).tupled.allocated
          .map:
            case ((cloudWatch, ec2), _) => (cloudWatch, ec2, seen.get)

  private def xml(status: Status, body: String): IO[Response[IO]] =
    Response[IO](status, headers = org.http4s.Headers(`Content-Type`(MediaType.text.xml)))
      .withEntity(body)
      .pure[IO]

  /** The error document of the awsQuery protocol, which CloudWatch uses.
    */
  def awsQueryError(status: Status, code: String, message: String): IO[Response[IO]] =
    xml(
      status,
      s"""<ErrorResponse xmlns="http://monitoring.amazonaws.com/doc/2010-08-01/"><Error><Type>Sender</Type><Code>$code</Code><Message>$message</Message></Error><RequestId>00000000-0000-0000-0000-000000000000</RequestId></ErrorResponse>"""
    )

  /** The error document of the ec2Query protocol, which EC2 uses.
    */
  def ec2QueryError(status: Status, code: String, message: String): IO[Response[IO]] =
    xml(
      status,
      s"""<?xml version="1.0" encoding="UTF-8"?><Response><Errors><Error><Code>$code</Code><Message>$message</Message></Error></Errors><RequestID>00000000-0000-0000-0000-000000000000</RequestID></Response>"""
    )

  /** An empty successful DescribeAlarms answer.
    */
  val describeAlarmsSuccess: IO[Response[IO]] =
    xml(
      Status.Ok,
      """<DescribeAlarmsResponse xmlns="http://monitoring.amazonaws.com/doc/2010-08-01/"><DescribeAlarmsResult><MetricAlarms/></DescribeAlarmsResult><ResponseMetadata><RequestId>00000000-0000-0000-0000-000000000000</RequestId></ResponseMetadata></DescribeAlarmsResponse>"""
    )
end AwsHttpFake
