package com.dwolla.alarmcleanup

import io.circe.parser.parse
import munit.FunSuite
import org.apache.logging.log4j.Level
import org.apache.logging.log4j.core.Layout
import org.apache.logging.log4j.core.config.ConfigurationSource
import org.apache.logging.log4j.core.config.xml.XmlConfiguration
import org.apache.logging.log4j.core.impl.Log4jLogEvent
import org.apache.logging.log4j.core.layout.PatternLayout
import org.apache.logging.log4j.layout.template.json.JsonTemplateLayout
import org.apache.logging.log4j.message.SimpleMessage

import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets.UTF_8
import scala.io.Source
import scala.util.Using

/** Lambda picks the log4j2 layout from AWS_LAMBDA_LOG_FORMAT. A missing layout dependency or a misspelled element
  * name only fails inside Lambda, so these load the shipped log4j2.xml with each format selected.
  */
class Log4j2ConfigurationSuite extends FunSuite:

  private val formatExpression = "${env:AWS_LAMBDA_LOG_FORMAT:-TEXT}"

  private def lambdaAppenderLayout(format: String): Layout[?] =
    val xml = Using.resource(Source.fromResource("log4j2.xml"))(_.mkString)
    assert(xml.contains(formatExpression), s"log4j2.xml no longer selects its format with $formatExpression")
    val source = ConfigurationSource(ByteArrayInputStream(xml.replace(formatExpression, format).getBytes(UTF_8)))
    val configuration = XmlConfiguration(null, source)
    configuration.initialize()
    configuration.start()
    try configuration.getAppender[org.apache.logging.log4j.core.appender.AbstractAppender]("Lambda").getLayout
    finally configuration.stop()

  test("the JSON format uses the JSON template layout"):
    assert(lambdaAppenderLayout("JSON").isInstanceOf[JsonTemplateLayout])

  test("the TEXT format uses the pattern layout"):
    assert(lambdaAppenderLayout("TEXT").isInstanceOf[PatternLayout])

  /** The CloudWatch Logs metric filter that counts completed sweeps matches `$.message`.
    */
  test("JSON format puts the message in the \"message\" field"):
    val event = Log4jLogEvent
      .newBuilder()
      .setLoggerName("test")
      .setLevel(Level.INFO)
      .setMessage(SimpleMessage("sweep completed"))
      .build()
    val rendered = lambdaAppenderLayout("JSON").asInstanceOf[JsonTemplateLayout].toSerializable(event)
    val message = parse(rendered).flatMap(_.hcursor.get[String]("message"))
    assertEquals(message, Right("sweep completed"))
end Log4j2ConfigurationSuite
