val Scala3 = "3.10.0"

ThisBuild / organization := "com.dwolla"
ThisBuild / scalaVersion := Scala3
// The Lambda runs on Java 25, and CI builds on a Java 25 agent.
ThisBuild / tlJdkRelease := Some(25)
ThisBuild / tlFatalWarnings := true
ThisBuild / licenses := Seq(License.MIT)
ThisBuild / startYear := Some(2018)
ThisBuild / homepage := Some(url("https://github.com/Dwolla/cloudwatch-alarm-cleanup"))
ThisBuild / githubWorkflowJavaVersions := Seq(JavaSpec.temurin("25"))
ThisBuild / githubWorkflowBuild := Seq(
  WorkflowStep.Sbt(List("scalafmtCheckAll", "test", "app/Universal/packageBin")),
  WorkflowStep.Use(
    UseRef.Public("actions", "setup-node", "v6"),
    name = Some("Set up Node"),
    params = Map("node-version-file" -> ".nvmrc")
  ),
  WorkflowStep.Run(
    List("npm ci", "npm test", "npx tsc --noEmit"),
    name = Some("Test the CDK stack"),
    workingDirectory = Some("cdk")
  )
)
ThisBuild / githubWorkflowPublishTargetBranches := Nil
ThisBuild / mergifyStewardConfig ~= { _.map(_.withAuthor("dwolla-oss-scala-steward[bot]")) }

val feralVersion = "0.3.1"
val munitVersion = "1.3.6"
val munitScalacheckVersion = "1.3.1"
val munitCatsEffectVersion = "2.2.1"
val scalacheckVersion = "1.20.0"
val catsVersion = "2.13.0"
val circeVersion = "0.14.17"
val catsEffectVersion = "3.7.1"
val catsMtlVersion = "1.7.0"
val http4sVersion = "0.23.38"
val otel4sVersion = "1.2.0"
val openTelemetryJavaVersion = "1.68.0"
// The vendored feral tests assert the faas and messaging attribute names the vendored code emits, which are the
// otel4s 1.1.0 semconv names; semconv 1.2.0 renames them (e.g. faas.invocation_id to faas.invocation.id).
val otel4sSemconvTestVersion = "1.1.0"
val otel4sSdkTestkitVersion = "0.19.5"
val log4catsVersion = "2.8.0"
val natchezTaglessVersion = "0.2.7"
val natchezSmithy4sVersion = "0.1.4"
val dwollaOtelVersion = "0.2.11"
val lambdaLog4j2Version = "1.6.5"
val log4jVersion = "2.26.1"
val javaTimeLiteralsVersion = "1.1.1"

lazy val checkOpenTelemetryVersions =
  taskKey[Unit]("Fails when the stable io.opentelemetry artifacts on the runtime classpath resolve to mixed versions")

lazy val root = project
  .in(file("."))
  .aggregate(feralLambdaOtel4s, core, awsSpecSuppressions, app)
  .settings(
    name := "cloudwatch-alarm-cleanup-root",
    publish / skip := true,
  )

// Vendored from an unreleased feral pull request; see NOTICE.
lazy val feralLambdaOtel4s = project
  .in(file("feral-lambda-otel4s"))
  .enablePlugins(BuildInfoPlugin)
  .settings(
    name := "feral-lambda-otel4s",
    buildInfoPackage := "feral.lambda.otel4s",
    buildInfoKeys := Seq[BuildInfoKey](version),
    // Nothing publishes this module's Scaladoc, and generating it warns about the classpath.
    Compile / packageDoc / mappings := Seq(),
    libraryDependencies ++= Seq(
      "org.typelevel" %% "feral-lambda" % feralVersion,
      "org.typelevel" %% "otel4s-core-trace" % otel4sVersion,
      "org.typelevel" %% "otel4s-sdk-trace-testkit" % otel4sSdkTestkitVersion % Test,
      "org.typelevel" %% "otel4s-semconv-experimental" % otel4sSemconvTestVersion % Test,
      "org.scalameta" %% "munit-scalacheck" % munitScalacheckVersion % Test,
      "org.typelevel" %% "munit-cats-effect" % munitCatsEffectVersion % Test,
    ),
  )

// The cleanup's pure model and decisions. It declares only cats-core and circe, so the compiler rejects HTTP,
// telemetry, and AWS client code here.
lazy val core = project
  .in(file("core"))
  .settings(
    name := "cloudwatch-alarm-cleanup-core",
    // Nothing publishes this module's Scaladoc, and generating it warns about the classpath.
    Compile / packageDoc / mappings := Seq(),
    libraryDependencies ++= Seq(
      "org.typelevel" %% "cats-core" % catsVersion,
      "io.circe" %% "circe-core" % circeVersion,
      "io.circe" %% "circe-parser" % circeVersion,
      "io.circe" %% "circe-literal" % circeVersion % Test,
      "org.scalameta" %% "munit" % munitVersion % Test,
      "org.scalameta" %% "munit-scalacheck" % munitScalacheckVersion % Test,
      "org.scalacheck" %% "scalacheck" % scalacheckVersion % Test,
      "dev.holt" %% "java-time-literals" % javaTimeLiteralsVersion % Test,
    ),
  )

// Smithy validation suppressions for the published AWS specs, which Smithy4s validates by themselves before it reads
// this repo's models; see the model file for what is suppressed and why.
lazy val awsSpecSuppressions = project
  .in(file("aws-spec-suppressions"))
  .settings(
    name := "aws-spec-suppressions",
    publish / skip := true,
    // Smithy4s reads models only from jars.
    exportJars := true,
    Compile / packageDoc / mappings := Seq(),
  )

lazy val app = project
  .in(file("app"))
  .enablePlugins(JavaAppPackaging, Smithy4sCodegenPlugin)
  // A Lambda zip has a handler class, not a main class, so there is no start script to generate; without these the
  // packager warns "no main class" for each script type.
  .disablePlugins(
    com.typesafe.sbt.packager.archetypes.scripts.BashStartScriptPlugin,
    com.typesafe.sbt.packager.archetypes.scripts.BatStartScriptPlugin
  )
  .dependsOn(feralLambdaOtel4s, awsSpecSuppressions, core % "compile->compile;test->test")
  .settings(
    name := "cloudwatch-alarm-cleanup",
    maintainer := "Dwolla Engineering",
    topLevelDirectory := None,
    Universal / packageName := "cloudwatch-alarm-cleanup",
    // Nothing publishes the app's Scaladoc.
    Compile / packageDoc / mappings := Seq(),
    // Generated code is not ours to fix; keep fatal warnings for everything else.
    scalacOptions += "-Wconf:src=.*/src_managed/.*:s",
    smithy4sAwsSpecs ++= Seq(AWS.cloudwatch, AWS.ec2),
    // The OTel SDK reads the standard OTEL_* variables; HandlerSuite starts one, so the forked test JVM switches its
    // exporters off the way the CDK stack does for the Lambda.
    Test / fork := true,
    // otel4s's IOLocal context storage refuses to start without it; the Lambda sets it through JAVA_TOOL_OPTIONS.
    Test / javaOptions += "-Dcats.effect.trackFiberContext=true",
    Test / envVars ++= Map(
      "OTEL_TRACES_EXPORTER" -> "none",
      "OTEL_METRICS_EXPORTER" -> "none",
      "OTEL_LOGS_EXPORTER" -> "none"
    ),
    // dwolla-otel4s-oteljava is built on otel4s 1.1.0; keep every otel4s artifact on one version.
    dependencyOverrides ++= Seq(
      "otel4s-core",
      "otel4s-core-logs",
      "otel4s-oteljava",
      "otel4s-oteljava-logs",
      "otel4s-oteljava-metrics",
      "otel4s-oteljava-trace"
    )
      .map(artifact => "org.typelevel" %% artifact % otel4sVersion),
    // sbt 1 has no BOM import, and an SDK and exporters on different versions fail at export; pin them to one version.
    dependencyOverrides ++= Seq(
      "opentelemetry-api",
      "opentelemetry-common",
      "opentelemetry-context",
      "opentelemetry-exporter-common",
      "opentelemetry-exporter-otlp",
      "opentelemetry-exporter-otlp-common",
      "opentelemetry-exporter-sender-okhttp",
      "opentelemetry-extension-trace-propagators",
      "opentelemetry-sdk",
      "opentelemetry-sdk-common",
      "opentelemetry-sdk-extension-autoconfigure",
      "opentelemetry-sdk-extension-autoconfigure-spi",
      "opentelemetry-sdk-logs",
      "opentelemetry-sdk-metrics",
      "opentelemetry-sdk-trace"
    )
      .map(artifact => "io.opentelemetry" % artifact % openTelemetryJavaVersion),
    // OpenTelemetry Java's stable artifacts are released together and only work at one version; -alpha artifacts
    // version separately.
    checkOpenTelemetryVersions := {
      val stableOpenTelemetry = update.value
        .configuration(Runtime)
        .toVector
        .flatMap(_.modules)
        .filterNot(_.evicted)
        .map(_.module)
        .filter(module => module.organization == "io.opentelemetry" && !module.revision.contains("-alpha"))
      if (stableOpenTelemetry.map(_.revision).distinct.size > 1)
        throw new MessageOnlyException(
          stableOpenTelemetry
            .sortBy(_.name)
            .map(module => s"  ${module.name} ${module.revision}")
            .mkString("io.opentelemetry artifacts on the runtime classpath have mixed versions:\n", "\n", "")
        )
    },
    Universal / packageBin := (Universal / packageBin).dependsOn(checkOpenTelemetryVersions).value,
    libraryDependencies ++= Seq(
      "io.circe" %% "circe-parser" % circeVersion,
      "org.http4s" %% "http4s-ember-client" % http4sVersion,
      "com.disneystreaming.smithy4s" %% "smithy4s-aws-http4s" % smithy4sVersion.value,
      "org.typelevel" %% "cats-mtl" % catsMtlVersion,
      "org.typelevel" %% "log4cats-core" % log4catsVersion,
      "org.typelevel" %% "log4cats-slf4j" % log4catsVersion,
      "com.dwolla" %% "dwolla-otel4s-oteljava" % dwollaOtelVersion,
      "org.typelevel" %% "otel4s-oteljava-context-storage" % otel4sVersion,
      // The Lambda runtime's log4j2 appender sends slf4j logging to CloudWatch.
      "com.amazonaws" % "aws-lambda-java-log4j2" % lambdaLog4j2Version % Runtime,
      "org.apache.logging.log4j" % "log4j-slf4j2-impl" % log4jVersion % Runtime,
      // Renders the JSON format's events with the layout shipped in aws-lambda-java-log4j2.
      "org.apache.logging.log4j" % "log4j-layout-template-json" % log4jVersion % Runtime,
      "org.typelevel" %% "otel4s-core-trace" % otel4sVersion,
      "org.typelevel" %% "otel4s-core-metrics" % otel4sVersion,
      "com.dwolla" %% "otel4s-tagless" % natchezTaglessVersion,
      "com.dwolla" %% "otel4s-tagless-metrics" % natchezTaglessVersion,
      "com.dwolla" %% "otel4s-smithy4s" % natchezSmithy4sVersion,
      "com.dwolla" %% "otel4s-smithy4s-metrics" % natchezSmithy4sVersion,
      "org.typelevel" %% "log4cats-testing" % log4catsVersion % Test,
      "org.typelevel" %% "otel4s-sdk-trace-testkit" % otel4sSdkTestkitVersion % Test,
      "org.typelevel" %% "otel4s-sdk-metrics-testkit" % otel4sSdkTestkitVersion % Test,
      "org.typelevel" %% "munit-cats-effect" % munitCatsEffectVersion % Test,
      "org.typelevel" %% "cats-effect-testkit" % catsEffectVersion % Test,
      "io.circe" %% "circe-literal" % circeVersion % Test,
      "org.scalameta" %% "munit-scalacheck" % munitScalacheckVersion % Test,
      "org.scalacheck" %% "scalacheck" % scalacheckVersion % Test,
    ),
  )
